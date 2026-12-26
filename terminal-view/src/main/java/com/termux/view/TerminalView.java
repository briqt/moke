package com.termux.view;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.ActionMode;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.accessibility.AccessibilityManager;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.util.IdentityHashMap;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.termux.view.TerminalEngine.Screen;
import com.termux.view.textselection.SelectionContent;
import com.termux.view.textselection.TextSelectionCursorController;

/** View displaying and interacting with a {@link TerminalSession}. */
public final class TerminalView extends View {

    /** Log terminal view key and IME events. */
    private static boolean TERMINAL_VIEW_KEY_LOGGING_ENABLED = false;

    TerminalInputConnection mCurrentInputConnection;

    /** The currently displayed terminal session, whose emulator is {@link #mEmulator}. */
    public TerminalSession mTermSession;
    /** Our terminal emulator whose session is {@link #mTermSession}. */
    public TerminalEngine mEmulator;

    public TerminalRenderer mRenderer;
    private TerminalRenderer.GlyphPainter glyphPainter;

    public void setGlyphPainter(TerminalRenderer.GlyphPainter painter) {
        glyphPainter = painter;
        invalidate();
    }

    public TerminalViewClient mClient;

    private TextSelectionCursorController mTextSelectionCursorController;

    private Handler mTerminalCursorBlinkerHandler;
    private TerminalCursorBlinkerRunnable mTerminalCursorBlinkerRunnable;
    private int mTerminalCursorBlinkerRate = TERMINAL_CURSOR_BLINK_RATE_DEFAULT;
    /** Last requested blinker state; resumed when the window becomes visible again. */
    private boolean mTerminalCursorBlinkerWanted;
    private boolean mCursorInvisibleIgnoreOnce;
    public static final int TERMINAL_CURSOR_BLINK_RATE_MIN = 100;
    public static final int TERMINAL_CURSOR_BLINK_RATE_MAX = 2000;
    public static final int TERMINAL_CURSOR_BLINK_RATE_DEFAULT = 500;

    /** The top row of text to display. Ranges from -activeTranscriptRows to 0. */
    int mTopRow;

    float mScaleFactor = 1.f;
    final GestureAndScaleRecognizer mGestureRecognizer;

    private final IdentityHashMap<Screen, ScrollViewport> mViewports = new IdentityHashMap<>();
    private ScrollViewport mViewport = new ScrollViewport();
    private Screen mViewportBuffer;
    private final ScrollMotion mMotion = new ScrollMotion();
    private ScrollGesture mScrollGesture;
    // A replacement View for the same session must never recycle the old binding or scroll gesture ID.
    private static final java.util.concurrent.atomic.AtomicLong NEXT_BINDING = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong NEXT_SCROLL_GESTURE = new java.util.concurrent.atomic.AtomicLong();
    private boolean mDetached;
    private long mBindingGeneration;
    private long mObservedInputGeneration = -1;
    private int mObservedScrollMode;
    private int mGeometryLineHeight;
    private float mGeometryFontWidth;
    private boolean mFontGeometryDirty;
    private float mTouchStartX, mTouchStartY;
    /** The rows there were when the finger came down. */
    private int mTouchStartRows;
    private boolean mTouchBeganOnGrid;
    private boolean mTouchBeganShifted;
    private boolean mMouseStopSequence;
    private int mMouseButton;
    private final ScrollMotion.WheelAccumulator mPhysicalWheel = new ScrollMotion.WheelAccumulator();
    private int mUserInputDepth;
    private boolean mScrollFramePosted, mPreserveScaleOnCancel;
    private double mPendingScrollPixels;
    /** The wheel had to wait until the present grid is drawn, and not all that the finger did has gone out since. */
    private boolean mScrollBehind;
    /** Since when it waits for this grid, or 0. After so long a wait nobody expects what the finger did before. */
    private long mScrollWaitSince;
    private static final long MAX_SCROLL_WAIT_MILLIS = 250;

    /** Lets the wheel wait: it turns in a cell, which is another one for the program as long as the last grid is drawn. */
    private boolean waitForGrid(ScrollGesture gesture) {
        if (gesture.action != MokeScroll.ACTION_WHEEL || mEmulator.isGridDrawn()) return false;
        mScrollBehind = true;
        if (mScrollWaitSince == 0) mScrollWaitSince = SystemClock.uptimeMillis();
        return true;
    }

    /** The present grid is drawn: what waited for it goes out now. */
    private void endScrollWait() {
        long now = SystemClock.uptimeMillis();
        if (now - mScrollWaitSince > MAX_SCROLL_WAIT_MILLIS) {
            cancelScrollMotion();
            return;
        }
        mScrollWaitSince = 0;
        mMotion.resume(now);
        if (mScrollFramePosted) return;
        mScrollFramePosted = true;
        post(mScrollFrame);
    }

    /** The screen was switched, reset or cleared: what a program was to scroll before is not meant for what comes. */
    public void onEngineScreenLeft() {
        if (mScrollGesture != null && mScrollGesture.action != MokeScroll.ACTION_LOCAL) cancelScrollMotion();
    }

    private void postScrollFrame() {
        if (!mScrollFramePosted) {
            mScrollFramePosted = true;
            postOnAnimation(mScrollFrame);
        }
    }

    private final Runnable mScrollFrame = new Runnable() {
        @Override public void run() {
            mScrollFramePosted = false;
            ScrollGesture gesture = mScrollGesture;
            if (gesture == null || !isScrollValid(gesture)) { cancelScrollMotion(); checkInputContext(); return; }
            if (waitForGrid(gesture)) return;
            double pixels = mPendingScrollPixels + mMotion.step(SystemClock.uptimeMillis());
            mPendingScrollPixels = 0;
            if (mScrollBehind) {
                double bound = gesture.unitPixels * ScrollMotion.MAX_UNITS_PER_FRAME;
                mPendingScrollPixels = pixels - Math.max(-bound, Math.min(bound, pixels));
                pixels -= mPendingScrollPixels;
                mScrollBehind = mPendingScrollPixels != 0;
                if (mScrollBehind) postScrollFrame();
            }
            dispatchScrollPixels(gesture, pixels);
            if (mMotion.isRunning() && isScrollValid(gesture)) postScrollFrame();
        }
    };

    /** How far past an edge a selection handle has the rows move fastest. */
    private static final float EDGE_REACH_DP = 48f;
    /** When the rows last moved under a selection handle held past an edge, or -1 while they stand still. */
    private long mEdgeScrollAt = -1;
    private final Runnable mEdgeScrollFrame = new Runnable() {
        @Override public void run() {
            double speed = mEdgeScrollAt < 0 ? 0 : edgeSpeed();
            if (speed == 0) { stopEdgeScroll(); return; }
            long now = SystemClock.uptimeMillis();
            double pixels = EdgeScroll.pixels(speed, now - mEdgeScrollAt, mRenderer.mFontLineSpacing);
            mEdgeScrollAt = now;
            // Following the content may end the selection, and the scrolling with it.
            if (pixels != 0 && scrollLocal(pixels) && mEdgeScrollAt >= 0) mTextSelectionCursorController.onEdgeScrolled();
            if (mEdgeScrollAt >= 0) postOnAnimation(this);
        }
    };

    /** Rows per second to scroll at for the selection handle being dragged; zero away from the edges or at an end. */
    private double edgeSpeed() {
        if (mEmulator == null || mRenderer == null || mDetached || !isSelectingText()
            || mEmulator.isAlternateBufferActive()) return 0;
        float shift = getTranslationY();
        float gridTop = mRenderer.mFontLineSpacingAndAscent;
        float top = Math.max(gridTop, effectiveSearchOverlayPx() - shift);
        float bottom = Math.min(getHeight() - shift, gridTop + mEmulator.getRows() * mRenderer.mFontLineSpacing);
        float reach = EDGE_REACH_DP * getResources().getDisplayMetrics().density;
        double speed = mTextSelectionCursorController.edgeSpeed(top, bottom, reach);
        return mViewport.canMove(speed) ? speed : 0;
    }

    /** A selection handle moved: past an edge the local history goes on under it until it comes back or lifts. */
    public void updateEdgeScroll() {
        if (mEdgeScrollAt >= 0 || edgeSpeed() == 0) return;
        mEdgeScrollAt = SystemClock.uptimeMillis();
        postOnAnimation(mEdgeScrollFrame);
    }

    public void stopEdgeScroll() {
        if (mEdgeScrollAt < 0) return;
        mEdgeScrollAt = -1;
        removeCallbacks(mEdgeScrollFrame);
    }

    /** If non-zero, this is the last unicode code point received if that was a combining character. */
    int mCombiningAccent;

    /**
     * The current AutoFill type returned for {@link View#getAutofillType()} by {@link #getAutofillType()}.
     *
     * The default is {@link #AUTOFILL_TYPE_NONE} so that AutoFill UI, like toolbar above keyboard
     * is not shown automatically, like on Activity starts/View create. This value should be updated
     * to required value, like {@link #AUTOFILL_TYPE_TEXT} before calling
     * {@link AutofillManager#requestAutofill(View)} so that AutoFill UI shows. The updated value
     * set will automatically be restored to {@link #AUTOFILL_TYPE_NONE} in
     * {@link #autofill(AutofillValue)} so that AutoFill UI isn't shown anymore by calling
     * {@link #resetAutoFill()}.
     */
    @RequiresApi(api = Build.VERSION_CODES.O)
    private int mAutoFillType = AUTOFILL_TYPE_NONE;

    /**
     * The current AutoFill type returned for {@link View#getImportantForAutofill()} by
     * {@link #getImportantForAutofill()}.
     *
     * The default is {@link #IMPORTANT_FOR_AUTOFILL_NO} so that view is not considered important
     * for AutoFill. This value should be updated to required value, like
     * {@link #IMPORTANT_FOR_AUTOFILL_YES} before calling {@link AutofillManager#requestAutofill(View)}
     * so that Android and apps consider the view as important for AutoFill to process the request.
     * The updated value set will automatically be restored to {@link #IMPORTANT_FOR_AUTOFILL_NO} in
     * {@link #autofill(AutofillValue)} by calling {@link #resetAutoFill()}.
     */
    @RequiresApi(api = Build.VERSION_CODES.O)
    private int mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_NO;

    /**
     * The current AutoFill hints returned for {@link View#getAutofillHints()} ()} by {@link #getAutofillHints()} ()}.
     *
     * The default is an empty `string[]`. This value should be updated to required value. The
     * updated value set will automatically be restored an empty `string[]` in
     * {@link #autofill(AutofillValue)} by calling {@link #resetAutoFill()}.
     */
    private String[] mAutoFillHints = new String[0];

    private final boolean mAccessibilityEnabled;

    /** The {@link KeyEvent} is generated from a virtual keyboard, like manually with the {@link KeyEvent#KeyEvent(int, int)} constructor. */
    public final static int KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD = KeyCharacterMap.VIRTUAL_KEYBOARD; // -1

    /** The {@link KeyEvent} is generated from a non-physical device, like if 0 value is returned by {@link KeyEvent#getDeviceId()}. */
    public final static int KEY_EVENT_SOURCE_SOFT_KEYBOARD = 0;

    private static final String LOG_TAG = "TerminalView";

    public TerminalView(Context context, AttributeSet attributes) { // NO_UCD (unused code)
        super(context, attributes);
        mGestureRecognizer = new GestureAndScaleRecognizer(context, new GestureAndScaleRecognizer.Listener() {
            @Override public boolean onUp(MotionEvent event) {
                if (mEmulator == null || checkInputContext()) return true;
                // A tap with handles has just one meaning. Consume it before double-tap confirmation.
                SelectionContent held = heldSelectionContent();
                if (held != null) {
                    removeCallbacks(mShowFloatingToolbar);
                    held.onDismissTap();
                    return true;
                }
                if (!isSelectingText() && mEmulator.isMouseTrackingActive()) {
                    if (mTouchBeganShifted || mClosingShiftPx != 0) return true;
                    followCurrentScreen();
                    clickMouse(event);
                    requestFocus();
                    mClient.onMouseTap(event);
                    return true;
                }
                return false;
            }

            @Override public boolean onSingleTapUp(MotionEvent event) {
                if (mEmulator == null) return true;
                if (checkInputContext()) return true;
                if (isSelectingText()) {
                    // A slow tap may be confirmed during UP, before onUp handles it.
                } else if (mTouchBeganShifted || mClosingShiftPx != 0) {
                    return true;
                } else if (mEmulator.isMouseTrackingActive()) {
                    // Remote input and local keyboard activation share the tap, without link handling.
                    followCurrentScreen();
                    clickMouse(event);
                    requestFocus();
                    mClient.onMouseTap(event);
                } else {
                    requestFocus();
                    mClient.onSingleTapUp(event);
                }
                return true;
            }

            @Override public boolean onScroll(MotionEvent event, float dx, float dy) {
                if (mEmulator == null) return true;
                if (mScrollGesture == null) {
                    if (checkInputContext()) return true;
                    mScrollGesture = new ScrollGesture(mTouchStartX, mTouchStartY, isSelectingText());
                }
                queueScrollPixels(mScrollGesture, dy);
                return true;
            }

            @Override public boolean onScale(float focusX, float focusY, float scale) {
                if (mEmulator == null || isSelectingText()) return true;
                mScaleFactor *= scale;
                mScaleFactor = mClient.onScale(mScaleFactor);
                return true;
            }

            @Override public boolean onFling(MotionEvent event, float vx, float vy) {
                ScrollGesture gesture = mScrollGesture;
                if (gesture == null || !isScrollValid(gesture) || isSelectingText() || gesture.action == MokeScroll.ACTION_NONE) return true;
                recordUserViewportAction();
                mMotion.start(-vy, SystemClock.uptimeMillis(), gesture.action != MokeScroll.ACTION_LOCAL, gesture.unitPixels);
                postScrollFrame();
                return true;
            }

            @Override public boolean onDown(float x, float y) {
                boolean stopping = mMotion.isRunning() || mScrollBehind;
                cancelScrollMotion();
                mTouchBeganShifted = mClosingShiftPx != 0;
                mTouchBeganOnGrid = isAlignedGridDrawn();
                if (mTextSelectionCursorController != null) mTextSelectionCursorController.endDrag();
                checkInputContext();
                mTouchStartX = x;
                mTouchStartY = y;
                mTouchStartRows = mEmulator == null ? 0 : mEmulator.getRows();
                // The next rows are here by the time the finger has moved far enough to scroll.
                if (mEmulator != null && mTermSession != null && MokeScroll.ACTION_LOCAL
                    == mEmulator.route(mokeScrollMode, isSelectingText(), mTermSession.isRunning())) {
                    syncViewport();
                    refreshViewportAnchor(true);
                }
                return stopping;
            }

            @Override public void onCancel() { cancelScrollMotion(); }
            @Override public boolean onDoubleTap(MotionEvent event) { return true; }

            @Override public void onLongPress(MotionEvent event) {
                cancelScrollMotion();
                if (!mGestureRecognizer.isInProgress() && !mTouchBeganShifted && isGridTouch(event)) mClient.onLongPress(event);
            }
        });
        AccessibilityManager am = (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
        mAccessibilityEnabled = am.isEnabled();
    }



    /**
     * @param client The {@link TerminalViewClient} interface implementation to allow
     *                           for communication between {@link TerminalView} and its client.
     */
    public void setTerminalViewClient(TerminalViewClient client) {
        this.mClient = client;
    }

    /**
     * Sets whether terminal view key logging is enabled or not.
     *
     * @param value The boolean value that defines the state.
     */
    public void setIsTerminalViewKeyLoggingEnabled(boolean value) {
        TERMINAL_VIEW_KEY_LOGGING_ENABLED = value;
    }



    /**
     * Attach a {@link TerminalSession} to this view.
     *
     * @param session The {@link TerminalSession} this view will be displaying.
     */
    public boolean attachSession(TerminalSession session) {
        if (session == mTermSession) return false;
        mokeCancelScroll();
        forceStopTextSelection();
        if (mEmulator != null) mEmulator.detachView(mBindingGeneration);
        mBindingGeneration = NEXT_BINDING.incrementAndGet();
        mViewports.clear();
        mViewport = new ScrollViewport();
        mViewportBuffer = null;
        mInstalledFrame = mDrawnFrame = null;
        mClosingShiftPx = 0;
        mMokeSearchResult = null;
        mMokeSearchPending = null;
        recordUserViewportAction();
        mObservedInputGeneration = -1;
        mTopRow = 0;
        mokeNotifiedTopRow = Integer.MIN_VALUE;

        mTermSession = session;
        mEmulator = null;
        mCombiningAccent = 0;
        updateSearchOverlayTranslation();

        updateSize();

        // Wait with enabling the scrollbar until we have a terminal to get scroll position from.
        setVerticalScrollBarEnabled(true);

        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        // Ensure that inputType is only set if TerminalView is selected view with the keyboard and
        // an alternate view is not selected, like an EditText. This is necessary if an activity is
        // initially started with the alternate view or if activity is returned to from another app
        // and the alternate view was the one selected the last time.
        if (mClient.isTerminalViewSelected()) {
            if (mClient.shouldEnforceCharBasedInput()) {
                // Some keyboards seems do not reset the internal state on TYPE_NULL.
                // Affects mostly Samsung stock keyboards.
                // https://github.com/termux/termux-app/issues/686
                // However, this is not a valid value as per AOSP since `InputType.TYPE_CLASS_*` is
                // not set and it logs a warning:
                // W/InputAttributes: Unexpected input class: inputType=0x00080090 imeOptions=0x02000000
                // https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:packages/inputmethods/LatinIME/java/src/com/android/inputmethod/latin/InputAttributes.java;l=79
                outAttrs.inputType = InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            } else {
                // Using InputType.NULL is the most correct input type and avoids issues with other hacks.
                //
                // Previous keyboard issues:
                // https://github.com/termux/termux-packages/issues/25
                // https://github.com/termux/termux-app/issues/87.
                // https://github.com/termux/termux-app/issues/126.
                // https://github.com/termux/termux-app/issues/137 (japanese chars and TYPE_NULL).
                outAttrs.inputType = InputType.TYPE_NULL;
            }
        } else {
            // Corresponds to android:inputType="text"
            outAttrs.inputType =  InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL;
        }

        // Note that IME_ACTION_NONE cannot be used as that makes it impossible to input newlines using the on-screen
        // keyboard on Android TV (see https://github.com/termux/termux-app/issues/221).
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN;

        TerminalInputConnection connection = new TerminalInputConnection(this) {

            @Override
            public boolean finishComposingText() {
                beginBatchEdit();
                try {
                    if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) mClient.logInfo(LOG_TAG, "IME: finishComposingText()");
                    super.finishComposingText();

                    sendTextToTerminal(getEditable());
                    getEditable().clear();
                    return true;
                } finally {
                    endBatchEdit();
                }
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                beginBatchEdit();
                try {
                    if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
                        mClient.logInfo(LOG_TAG, "IME: commitText(\"" + text + "\", " + newCursorPosition + ")");
                    }
                    super.commitText(text, newCursorPosition);

                    if (mEmulator == null) return true;

                    Editable content = getEditable();
                    sendTextToTerminal(content);
                    content.clear();
                    return true;
                } finally {
                    endBatchEdit();
                }
            }

            /**
             * Some input methods send their Enter while a word is still open, and keep the word. A key goes straight to
             * the terminal: the window would queue it once more, and the text that comes next could overtake it there.
             */
            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (event.isSystem()) return super.sendKeyEvent(event);
                if (event.getAction() != KeyEvent.ACTION_UP && !KeyEvent.isModifierKey(event.getKeyCode())) mClient.submitComposition();
                dispatchKeyEvent(event);
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int leftLength, int rightLength) {
                beginBatchEdit();
                try {
                    if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
                        mClient.logInfo(LOG_TAG, "IME: deleteSurroundingText(" + leftLength + ", " + rightLength + ")");
                    }
                    // The stock Samsung keyboard with 'Auto check spelling' enabled sends leftLength > 1.
                    KeyEvent deleteKey = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL);
                    // It deletes before a word that is open, which stays open.
                    for (int i = 0; i < leftLength; i++) dispatchKeyEvent(deleteKey);
                    return super.deleteSurroundingText(leftLength, rightLength);
                } finally {
                    endBatchEdit();
                }
            }

            void sendTextToTerminal(CharSequence text) {
                final int textLengthInChars = text.length();
                if (textLengthInChars == 0) return;
                mokePrepareForUserInput();
                stopTextSelectionMode();
                mUserInputDepth++;
                try {
                for (int i = 0; i < textLengthInChars; i++) {
                    char firstChar = text.charAt(i);
                    int codePoint;
                    if (Character.isHighSurrogate(firstChar)) {
                        if (++i < textLengthInChars) {
                            codePoint = Character.toCodePoint(firstChar, text.charAt(i));
                        } else {
                            // At end of string, with no low surrogate following the high:
                            codePoint = 0xfffd;
                        }
                    } else {
                        codePoint = firstChar;
                    }

                    // Check onKeyDown() for details.
                    if (mClient.readShiftKey())
                        codePoint = Character.toUpperCase(codePoint);

                    boolean ctrlHeld = false;
                    if (codePoint <= 31 && codePoint != 27) {
                        if (codePoint == '\n') {
                            // The AOSP keyboard and descendants seems to send \n as text when the enter key is pressed,
                            // instead of a key event like most other keyboard apps. A terminal expects \r for the enter
                            // key (although when icrnl is enabled this doesn't make a difference - run 'stty -icrnl' to
                            // check the behaviour).
                            codePoint = '\r';
                        }

                        // E.g. penti keyboard for ctrl input.
                        ctrlHeld = true;
                        switch (codePoint) {
                            case 31:
                                codePoint = '_';
                                break;
                            case 30:
                                codePoint = '^';
                                break;
                            case 29:
                                codePoint = ']';
                                break;
                            case 28:
                                codePoint = '\\';
                                break;
                            default:
                                codePoint += 96;
                                break;
                        }
                    }

                    inputCodePoint(KEY_EVENT_SOURCE_SOFT_KEYBOARD, codePoint, ctrlHeld, false);
                }
                } finally {
                    mUserInputDepth--;
                }
            }

        };
        mCurrentInputConnection = connection;
        connection.initializeEditorInfo(outAttrs);
        return connection;
    }

    @Override
    protected int computeVerticalScrollRange() {
        return mEmulator == null || mRenderer == null ? 1 : mEmulator.getScreen().getActiveRows() * mRenderer.mFontLineSpacing;
    }

    @Override
    protected int computeVerticalScrollExtent() {
        return mEmulator == null || mRenderer == null ? 1 : mEmulator.getRows() * mRenderer.mFontLineSpacing;
    }

    @Override
    protected int computeVerticalScrollOffset() {
        return mEmulator == null || mRenderer == null ? 1 : (int) Math.round((mEmulator.getScreen().getActiveTranscriptRows() + mViewport.position()) * mRenderer.mFontLineSpacing);
    }

    public void onScreenUpdated() {
        onEngineUpdated();
        invalidate();
        describeContent();
    }

    /** The engine has moved on. What it looks like now comes with a frame, and until then nothing new can be drawn. */
    public void onEngineUpdated() {
        if (mEmulator == null) return;

        checkInputContext();
        syncViewport();
        // Following/Reading is explicit. Normal output never turns Reading into Following.
        scheduleMokeSearchRefresh();
    }

    /**
     * Sets the text size, which in turn sets the number of rows and columns.
     *
     * @param textSize the new font size, in density-independent pixels.
     */
    // moke 扩展：行距倍数 / 字间距（em），随渲染器一并生效；默认值等价上游。
    private float mLineSpacingMul = 1f;
    private float mLetterSpacingEm = 0f;

    public void setTextSize(int textSize) {
        if (mRenderer != null && mRenderer.mTextSize == textSize) return;
        mFontGeometryDirty = true;
        mRenderer = new TerminalRenderer(textSize, mRenderer == null ? Typeface.MONOSPACE : mRenderer.mTypeface, mLineSpacingMul, mLetterSpacingEm);
        updateSize();
    }

    public void setTypeface(Typeface newTypeface) {
        if (java.util.Objects.equals(mRenderer.mTypeface, newTypeface)) return;
        mFontGeometryDirty = true;
        mRenderer = new TerminalRenderer(mRenderer.mTextSize, newTypeface, mLineSpacingMul, mLetterSpacingEm);
        updateSize();
        invalidate();
    }

    /** moke 扩展：设置行距倍数与字间距（em），重建渲染器并重算行列。 */
    public void setFontSpacing(float lineSpacingMul, float letterSpacingEm) {
        if (mLineSpacingMul == lineSpacingMul && mLetterSpacingEm == letterSpacingEm) return;
        mFontGeometryDirty = true;
        mLineSpacingMul = lineSpacingMul;
        mLetterSpacingEm = letterSpacingEm;
        if (mRenderer != null) {
            mRenderer = new TerminalRenderer(mRenderer.mTextSize, mRenderer.mTypeface, mLineSpacingMul, mLetterSpacingEm);
            updateSize();
            invalidate();
        }
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public boolean isOpaque() {
        return true;
    }

    public long getBindingGeneration() { return mBindingGeneration; }

    /** Whether the drawn grid aligns with view coordinates (not mid-resize and not shifted above a closing IME). */
    private boolean isAlignedGridDrawn() {
        return mEmulator != null && mEmulator.isGridDrawn() && mClosingShiftPx == 0;
    }

    public boolean isGridTouch(MotionEvent event) {
        if (mEmulator == null || mRenderer == null || mClosingShiftPx != 0 || mTouchBeganShifted) return false;
        int col = getCursorX(event.getX()), row = getCursorY(event.getY());
        return event.getY() >= 0 && event.getY() < getHeight() && col >= 0 && col < mEmulator.getColumns()
            && row >= -mEmulator.getScreen().getActiveTranscriptRows() && row < mEmulator.getRows();
    }

    /**
     * Get the zero indexed column and row of the terminal view for the
     * position of the event.
     *
     * @param event The event with the position to get the column and row for.
     * @param relativeToScroll If true the column number will take the scroll
     * position into account. E.g. if scrolled 3 lines up and the event
     * position is in the top left, column will be -3 if relativeToScroll is
     * true and 0 if relativeToScroll is false.
     * @return Array with the column and row.
     */
    public int[] getColumnAndRow(MotionEvent event, boolean relativeToScroll) {
        int column = (int) Math.floor(event.getX() / mRenderer.mFontWidth);
        int row = relativeToScroll ? getCursorY(event.getY()) : currentScreenRow(event.getY());
        if (relativeToScroll && mEmulator != null) {
            column = Math.max(0, Math.min(mEmulator.getColumns() - 1, column));
            row = Math.max(-mEmulator.getScreen().getActiveTranscriptRows(), Math.min(mEmulator.getRows() - 1, row));
        }
        return new int[] { column, row };
    }

    /** The engine that was told of a press and of no release yet, its screen then, and the cell it was told of last. */
    private TerminalEngine mMousePressed;
    private long mMouseScreen;
    private int mMouseX, mMouseY;

    /** A tap is a click only if the present grid was drawn when the finger came down: it aimed at what was there then. */
    private void clickMouse(MotionEvent e) {
        if (!mTouchBeganOnGrid) return;
        pressMouse(e);
        releaseMouse(e);
    }

    /** A program is told of cells of its own grid only: while another one is drawn, of no press and no move. */
    private void pressMouse(MotionEvent e) {
        if (!isAlignedGridDrawn()) return;
        releaseMouse(null);
        mMousePressed = mEmulator;
        mMouseScreen = mEmulator.getScreenEpoch();
        sendMouse(e, TerminalEngine.MOUSE_LEFT_BUTTON, true);
    }

    private void moveMouse(MotionEvent e) {
        if (mMousePressed == mEmulator && isAlignedGridDrawn())
            sendMouse(e, TerminalEngine.MOUSE_LEFT_BUTTON_MOVED, true);
    }

    /**
     * Every press that was sent has an end, at the last cell sent if there is no {@code e} in the grid drawn. Only a
     * program that is gone or listens no more hears nothing of it: whatever reads its input now would.
     */
    private void releaseMouse(@Nullable MotionEvent e) {
        TerminalEngine pressed = mMousePressed;
        if (pressed == null) return;
        mMousePressed = null;
        if (pressed.getScreenEpoch() != mMouseScreen || !pressed.isMouseTrackingActive()) return;
        if (e != null && pressed == mEmulator && isAlignedGridDrawn()) sendMouse(e, TerminalEngine.MOUSE_LEFT_BUTTON, false);
        else pressed.sendMouseEvent(TerminalEngine.MOUSE_LEFT_BUTTON, mMouseX, mMouseY, false);
    }

    private void sendMouse(MotionEvent e, int button, boolean pressed) {
        int[] columnAndRow = getColumnAndRow(e, false);
        mMouseX = columnAndRow[0] + 1;
        mMouseY = columnAndRow[1] + 1;
        mEmulator.sendMouseEvent(button, mMouseX, mMouseY, pressed);
    }

    /** Current-connection temporary override: 0 automatic, 1 wheel, 2 arrow keys. */
    public int mokeScrollMode;
    public Runnable mokeOnUserInput;
    public Runnable mokeOnInputContextChanged;
    public java.util.function.IntConsumer mokeOnTopRowChanged;
    private int mokeNotifiedTopRow;

    public interface MokeSearchListener {
        void onSearchStateChanged(int currentOneBased, int total);
    }

    /** Default clearance for the floating find bar before its host reports a measured height. */
    private static final float DEFAULT_SEARCH_OVERLAY_DP = 84f;
    /** Host-measured pixel height covered at the top by the find bar; -1 falls back while a query is active. */
    private int mSearchTopOverlayPx = -1;
    /** Newest frame installed by the engine on the UI thread; drives whole-view find-bar translation. */
    private DrawSource mInstalledFrame;
    /** Where the view began on the screen at ACTION_DOWN, so that a view that moves under a finger does not scroll. */
    private float mTouchOffset;
    private static float touchOffset(MotionEvent event) { return event.getRawY() - event.getY(); }
    public MokeSearchListener mokeSearchListener;
    /** Monotonic counter bumped on user viewport actions, screen switches, and session switches. */
    private long mViewportActionSerial;
    private String mMokeSearchQuery = "";
    private TerminalEngine.Search mMokeSearchResult;
    private TerminalEngine.Search mMokeSearchPending;
    private boolean mMokeSearchRefreshPosted;
    private final SearchFollow mSearchFollow = new SearchFollow();
    private final SearchFollow.Sink mSearchSink = new SearchFollow.Sink() {
        @Override public void reveal(int row) { revealMokeMatch(row); }
        @Override public void show(int current, int total) { notifyMokeSearch(current, total); }
    };
    private final Runnable mMokeSearchRefreshRunnable = () -> {
        mMokeSearchRefreshPosted = false;
        if (!mMokeSearchQuery.isEmpty()) {
            recomputeMokeSearch();
            invalidate();
        }
    };

    /** Returns the focused match row if it sits completely visible below [overlayPx] within [viewHeightPx], else MIN_VALUE. */
    private int visibleFocusedSearchRow(int viewHeightPx, int overlayPx) {
        if (mEmulator == null || mRenderer == null || mMokeSearchQuery.isEmpty()
            || mMokeSearchResult == null || !mMokeSearchResult.complete() || mMokeSearchResult.count() <= 0) {
            return Integer.MIN_VALUE;
        }
        Object target = mMokeSearchResult.target(mMokeSearchResult.focus());
        if (target == null || mMokeSearchResult.placement(target) != TerminalEngine.Search.PLACE) {
            return Integer.MIN_VALUE;
        }
        int row = mMokeSearchResult.row(target);
        int lineHeight = mRenderer.mFontLineSpacing;
        int gridTop = mRenderer.mFontLineSpacingAndAscent;
        if (lineHeight <= 0) return Integer.MIN_VALUE;
        int height = viewHeightPx > 0 ? viewHeightPx : gridTop + mEmulator.getRows() * lineHeight;
        float shift = SearchOverlayShift.translationY(
            true,
            overlayPx,
            height,
            lineHeight,
            gridTop,
            mViewport.topRow(),
            mEmulator.getRows(),
            (float) mViewport.fraction(),
            mEmulator.getScreen().getActiveTranscriptRows(),
            row
        );
        float rowTop = mViewport.rowTop(row, lineHeight, gridTop) + shift;
        float rowBottom = rowTop + lineHeight;
        int safeTop = Math.min(Math.max(gridTop, Math.max(0, overlayPx)), Math.max(gridTop, height - lineHeight));
        return (rowTop >= safeTop - 1f && rowBottom <= height + 1f) ? row : Integer.MIN_VALUE;
    }

    /** Sets the pixel height covered at the top of the view by the floating find bar (0 when closed). */
    public void setMokeSearchTopOverlayPx(int overlayPx) {
        int normalized = Math.max(0, overlayPx);
        if (mSearchTopOverlayPx == normalized) return;
        int oldOverlayPx = effectiveSearchOverlayPx();
        mSearchTopOverlayPx = normalized;
        int newOverlayPx = effectiveSearchOverlayPx();
        if (newOverlayPx > oldOverlayPx) {
            int focusedRow = visibleFocusedSearchRow(getHeight(), oldOverlayPx);
            if (focusedRow != Integer.MIN_VALUE) {
                revealMokeMatch(focusedRow);
            }
        }
        updateSearchOverlayTranslation();
    }

    /** Installs the engine's newest frame on the UI thread and updates whole-view find-bar shift in the same step. */
    public void onEngineFrameInstalled(@Nullable DrawSource frame) {
        if (mDetached || mEmulator == null) return;
        if (frame != null && frame.binding() != mBindingGeneration) return;
        mInstalledFrame = frame;
        updateSearchOverlayTranslation();
    }

    /** Current whole-view vertical shift for the floating find bar, in terminal rows. */
    public float getSearchOverlayShiftRows() {
        float shift = getTranslationY();
        if (shift <= 0f || mRenderer == null || mRenderer.mFontLineSpacing <= 0) return 0f;
        return shift / (float) mRenderer.mFontLineSpacing;
    }

    private void updateSearchOverlayTranslation() {
        float next = computeSearchOverlayTranslationY();
        if (Float.compare(getTranslationY(), next) != 0) {
            setTranslationY(next);
            if (!mDetached && mInstalledFrame != null && mEmulator != null) {
                invalidate();
            }
        }
    }

    private float computeSearchOverlayTranslationY() {
        if (mDetached || mEmulator == null || mRenderer == null || mInstalledFrame == null) {
            return 0f;
        }
        DrawSource frame = mInstalledFrame;
        if (frame.binding() != mBindingGeneration
            || frame.alternate() != mEmulator.isAlternateBufferActive()
            || frame.screenEpoch() != mEmulator.getScreenEpoch()) {
            return 0f;
        }
        int overlayPx = effectiveSearchOverlayPx();
        boolean searchOpen = !mMokeSearchQuery.isEmpty() && overlayPx > 0;
        if (!searchOpen) return 0f;
        TerminalRenderer renderer = rendererOf(frame);
        return SearchOverlayShift.translationY(
            true,
            overlayPx,
            getHeight(),
            renderer.mFontLineSpacing,
            renderer.mFontLineSpacingAndAscent,
            frame.firstRow(),
            frame.rowCount(),
            frame.fraction(),
            frame.historyDepth(),
            frame.searchFocusRow()
        );
    }

    private int effectiveSearchOverlayPx() {
        if (mSearchTopOverlayPx >= 0) return mSearchTopOverlayPx;
        if (mMokeSearchQuery.isEmpty()) return 0;
        float density = getResources() != null ? getResources().getDisplayMetrics().density : 2.75f;
        return Math.round(DEFAULT_SEARCH_OVERLAY_DP * density);
    }

    public void setMokeSearchQuery(@Nullable String query) {
        String normalized = query == null ? "" : query;
        if (normalized.equals(mMokeSearchQuery)) return;
        mMokeSearchQuery = normalized;
        removeCallbacks(mMokeSearchRefreshRunnable);
        mMokeSearchRefreshPosted = false;
        mSearchFollow.stop();
        if (normalized.isEmpty()) {
            if (mEmulator != null) mEmulator.clearSearch();
            mMokeSearchResult = null;
            mMokeSearchPending = null;
            updateSearchOverlayTranslation();
            notifyMokeSearch(0, 0);
            invalidate();
            return;
        }
        mMokeSearchResult = null;
        mMokeSearchPending = null;
        mViewportActionSerial++;
        mSearchFollow.start();
        recomputeMokeSearch();
        updateSearchOverlayTranslation();
        invalidate();
    }

    public void clearMokeSearch() {
        setMokeSearchQuery("");
    }

    public void findMokeSearchNext() {
        stepMokeSearch(1);
    }

    public void findMokeSearchPrev() {
        stepMokeSearch(-1);
    }

    public void onSearchStep(TerminalEngine.Search result) {
        if (result != mMokeSearchResult || mDetached) return;
        if (mSearchFollow.step(result, mSearchSink)) {
            mViewportActionSerial++;
        }
        updateSearchOverlayTranslation();
        invalidate();
    }

    private void stepMokeSearch(int delta) {
        if (mMokeSearchQuery.isEmpty() || mEmulator == null) return;
        Screen screen = mEmulator.getScreen();
        if (mMokeSearchResult == null || mMokeSearchResult.screen() != screen
            || mMokeSearchResult.generation() != screen.getHistoryGeneration()
            || mMokeSearchResult.shift() != screen.getHistoryShift()) {
            recomputeMokeSearch();
        }
        if (mMokeSearchResult == null || mMokeSearchResult.count() == 0) return;
        recordUserViewportAction();
        // An engine that steps asynchronously reports through onSearchStep instead.
        if (mMokeSearchResult.step(delta > 0) < 0) return;
        mSearchFollow.step(mMokeSearchResult, mSearchSink);
        updateSearchOverlayTranslation();
        invalidate();
    }

    /** Delivers a completed engine search pass before its frame is requested so SearchFollow can position first. */
    public boolean onSearchResult(TerminalEngine.Search result) {
        if (mDetached || mEmulator == null || mMokeSearchQuery.isEmpty()) return false;
        if (result != mMokeSearchPending && result != mMokeSearchResult) return false;
        return applyMokeSearch(result);
    }

    /** The engine has a newer search result or a pass to run: pick it up shortly. */
    public void onSearchUpdated() {
        if (!mDetached && mEmulator != null) scheduleMokeSearchRefresh();
    }

    private void scheduleMokeSearchRefresh() {
        if (mMokeSearchQuery.isEmpty() || mMokeSearchRefreshPosted
            || (!mSearchFollow.waiting() && !mEmulator.needsSearchRefresh())) return;
        mMokeSearchRefreshPosted = true;
        postDelayed(mMokeSearchRefreshRunnable, 60L);
    }

    private void recomputeMokeSearch() {
        if (mMokeSearchQuery.isEmpty() || mEmulator == null) {
            mMokeSearchResult = null;
            mMokeSearchPending = null;
            notifyMokeSearch(0, 0);
            return;
        }
        if (mDetached) return;
        mEmulator.viewport(mBindingGeneration, mTopRow, (float) mViewport.fraction());
        TerminalEngine.Search res = mEmulator.search(mMokeSearchQuery);
        mMokeSearchPending = res;
        applyMokeSearch(res);
    }

    private boolean applyMokeSearch(TerminalEngine.Search res) {
        if (!mSearchFollow.refresh(res, mSearchSink)) {
            if (mMokeSearchPending == res && !mMokeSearchQuery.isEmpty() && !mDetached) {
                mMokeSearchResult = null;
                removeCallbacks(mMokeSearchRefreshRunnable);
                mMokeSearchRefreshPosted = true;
                postOnAnimation(mMokeSearchRefreshRunnable);
            }
            return false;
        }
        if (mMokeSearchPending != res || mMokeSearchQuery.isEmpty() || mDetached) return false;
        mMokeSearchResult = res;
        if (!mSearchFollow.waiting()) {
            removeCallbacks(mMokeSearchRefreshRunnable);
            mMokeSearchRefreshPosted = false;
        }
        updateSearchOverlayTranslation();
        return true;
    }

    /** Moves [row], already placed on the shown screen, into the part of the viewport the find bar leaves free. */
    private void revealMokeMatch(int row) {
        if (mEmulator == null || mRenderer == null) return;
        syncViewport();
        double target = SearchOverlayShift.revealTarget(
            row,
            mViewport.position(),
            mEmulator.getScreen().getActiveTranscriptRows(),
            mEmulator.getRows(),
            effectiveSearchOverlayPx(),
            getHeight(),
            mRenderer.mFontLineSpacing,
            mRenderer.mFontLineSpacingAndAscent
        );
        if (!Double.isNaN(target)) {
            mokeCancelScroll();
            setViewportPosition(target);
        } else {
            updateSearchOverlayTranslation();
        }
    }

    private void notifyMokeSearch(int current, int total) {
        if (mokeSearchListener != null) {
            mokeSearchListener.onSearchStateChanged(current, total);
        }
    }

    public void setMokeScrollMode(int mode) {
        if (mode < MokeScroll.MODE_SMART || mode > MokeScroll.MODE_ARROWS) mode = MokeScroll.MODE_SMART;
        if (mokeScrollMode == mode && mObservedScrollMode == mode) return;
        mokeScrollMode = mObservedScrollMode = mode;
        if (mEmulator != null) mObservedInputGeneration = mEmulator.getInputModeGeneration();
        mokeCancelScroll();
    }

    /** Invalidate queued scroll writes as well as every view-side continuation and delayed tap. */
    public void mokeCancelScroll() {
        cancelScrollMotion();
        releaseMouse(null);
        mMouseButton = 0;
        if (mGestureRecognizer != null && !mPreserveScaleOnCancel) mGestureRecognizer.cancel();
    }

    private void cancelScrollMotion() {
        stopEdgeScroll();
        mMotion.cancel();
        removeCallbacks(mScrollFrame);
        mScrollFramePosted = false;
        mPendingScrollPixels = 0;
        mScrollBehind = false;
        mScrollWaitSince = 0;
        if (mScrollGesture != null) {
            mScrollGesture.cancelled = true;
            mScrollGesture.emulator.cancelScroll(mScrollGesture.id);
        }
        mScrollGesture = null;
        mPhysicalWheel.clear();
    }

    /** Call immediately before actual external keyboard/text/paste submission, never for protocol replies. */
    public void mokePrepareForUserInput() {
        if (mUserInputDepth != 0) return;
        mUserInputDepth++;
        try {
            forceStopTextSelection();
            mokeScrollToBottom();
            if (mokeOnUserInput != null) mokeOnUserInput.run();
        } finally {
            mUserInputDepth--;
        }
    }

    /**
     * Submits the text the input method is still composing, so that input from outside it comes after that text.
     * Returns whether there was any: the input method keeps its own copy and then has to be restarted.
     */
    public boolean mokeSubmitComposition() {
        return mokeComposing() && mCurrentInputConnection.finishComposingText();
    }

    /** Forgets that text instead. Restarting alone would submit it, as the old connection does when it closes. */
    public boolean mokeDropComposition() {
        if (!mokeComposing()) return false;
        mCurrentInputConnection.getEditable().clear();
        return true;
    }

    private boolean mokeComposing() {
        TerminalInputConnection connection = mCurrentInputConnection;
        return connection != null && BaseInputConnection.getComposingSpanStart(connection.getEditable()) >= 0;
    }

    public void mokeScrollToBottom() {
        mokeCancelScroll();
        forceStopTextSelection();
        followCurrentScreen();
    }

    public long getViewportActionSerial() {
        return mViewportActionSerial;
    }

    private void recordUserViewportAction() {
        mViewportActionSerial++;
        mSearchFollow.cancelReposition();
    }

    private void followCurrentScreen() {
        recordUserViewportAction();
        if (mEmulator != null) syncViewport();
        mViewport.follow();
        mTopRow = 0;
        refreshViewportAnchor();
        updateSearchOverlayTranslation();
        invalidate();
    }

    private void mokeNotifyTopRow() {
        final int row = mEmulator.getDrawnRow();
        if (mokeOnTopRowChanged == null || row == TerminalEngine.NOT_DRAWN || row == mokeNotifiedTopRow) return;
        final long binding = mBindingGeneration;
        mokeNotifiedTopRow = row;
        post(() -> {
            if (binding == mBindingGeneration && row == mokeNotifiedTopRow && mokeOnTopRowChanged != null)
                mokeOnTopRowChanged.accept(row);
        });
    }

    public void onEngineControl(TerminalEngine.Control control) {
        if (mEmulator == null) return;
        checkInputContext();
        if (control == TerminalEngine.Control.MOUSE_OFF) {
            // It may be on again by now. A scroll goes on then, but what a tap aimed at may be gone.
            if (!isSelectingText() && !mGestureRecognizer.isInProgress()) mGestureRecognizer.dragOnly();
            releaseMouse(null);
            mMouseButton = 0;
        }
        if (control == TerminalEngine.Control.SCREEN || control == TerminalEngine.Control.RESET) {
            recordUserViewportAction();
            forceStopTextSelection();
            updateSearchOverlayTranslation();
        }
    }

    private boolean checkInputContext() {
        if (mEmulator == null) return false;
        long generation = mEmulator.getInputModeGeneration();
        boolean changed = mObservedInputGeneration != -1 && mObservedInputGeneration != generation;
        boolean modeChanged = mObservedScrollMode != mokeScrollMode;
        if (changed || modeChanged) mokeCancelScroll();
        mObservedScrollMode = mokeScrollMode;
        mObservedInputGeneration = generation;
        // Set the snapshot before notifying: the app may synchronously reset the override.
        if (changed && mokeOnInputContextChanged != null) mokeOnInputContextChanged.run();
        return changed || modeChanged;
    }

    private void syncViewport() {
        Screen screen = mEmulator.getScreen();
        if (mViewportBuffer != screen) {
            if (mViewportBuffer != null) recordUserViewportAction();
            if (isSelectingText()) forceStopTextSelection();
            mViewportBuffer = screen;
            mViewport = mViewports.computeIfAbsent(screen, ignored -> new ScrollViewport());
        }
        if (isSelectingText()) mViewport.hold();
        if (mViewport.hasObservation() && mViewport.historyGeneration() != screen.getHistoryGeneration()) {
            // Another grid, or more than one since, maybe while the other screen was shown.
            double row = mViewport.isFollowing() ? Double.NaN
                : mEmulator.rowNow(mViewport.historyGeneration(), mViewport.contentPosition());
            if (!Double.isNaN(row)) {
                mViewport.restore(row, screen.getHistoryShift(), screen.getHistoryGeneration(),
                    screen.getActiveTranscriptRows());
            }
            forceStopTextSelection();
        }
        long delta = mViewport.observe(screen.getHistoryShift(), screen.getHistoryGeneration(), screen.getActiveTranscriptRows());
        if (isSelectingText() && (delta == Long.MIN_VALUE || delta > Integer.MAX_VALUE)) {
            forceStopTextSelection();
        }
        mTopRow = mViewport.topRow();
        refreshViewportAnchor();
        updateSearchOverlayTranslation();
        if (mScrollGesture != null && !isScrollValid(mScrollGesture)) mokeCancelScroll();
    }

    private void refreshViewportAnchor() {
        refreshViewportAnchor(false);
    }

    private void refreshViewportAnchor(boolean scrolling) {
        if (mEmulator == null || mDetached) return;
        int row = mViewport.topRow();
        float fraction = (float) mViewport.fraction();
        if (scrolling) mEmulator.scroll(mBindingGeneration, row, fraction);
        else mEmulator.viewport(mBindingGeneration, row, fraction);
        if (mViewport.isFollowing()) mEmulator.follow();
        else mEmulator.readFrom(row);
    }

    private int currentScreenRow(float y) {
        return (int) Math.floor((y - mRenderer.mFontLineSpacingAndAscent) / mRenderer.mFontLineSpacing);
    }

    private final class ScrollGesture {
        final TerminalSession session = mTermSession;
        final TerminalEngine emulator = mEmulator;
        final Screen screen = mEmulator.getScreen();
        final long inputGeneration = mEmulator.getInputModeGeneration();
        final long binding = mBindingGeneration;
        final int mode = mokeScrollMode;
        final boolean running = session.isRunning();
        final int action;
        int x, y;
        final double unitPixels;
        final boolean physical;
        final long id = NEXT_SCROLL_GESTURE.incrementAndGet();
        boolean cancelled;
        final ScrollMotion.Quantizer quantizer = new ScrollMotion.Quantizer();

        ScrollGesture(float px, float py, boolean selection) { this(px, py, selection, false); }

        ScrollGesture(float px, float py, boolean selection, boolean physicalWheel) {
            physical = physicalWheel;
            action = emulator.route(mode, selection, running);
            if (action == MokeScroll.ACTION_WHEEL || action == MokeScroll.ACTION_ARROWS) followCurrentScreen();
            place(px, py, physicalWheel ? 0 : mTouchStartRows);
            // One wheel notch or arrow key per line height, as touchpads do. A program that scrolls several
            // rows per notch moves faster than the finger. No phone-side acceleration is added.
            unitPixels = mRenderer.mFontLineSpacing;
        }

        /**
         * The cell at that point. Where a view of {@code startRows} rows has become shorter than that, it is as far down
         * as it was: the last row is often no part of what scrolls.
         */
        void place(float px, float py, int startRows) {
            int rows = emulator.getRows(), row = currentScreenRow(py) + 1;
            // By the middle of the row, so that the first row below a half stays below it.
            if (row > rows && startRows > rows) row = (2 * row - 1) * rows / (2 * startRows) + 1;
            x = Math.max(1, Math.min(emulator.getColumns(), (int) Math.floor(px / mRenderer.mFontWidth) + 1));
            y = Math.max(1, Math.min(rows, row));
        }
    }

    /**
     * The grid has other columns or rows. A finger that is down goes on from where it came down, and what a finger did
     * waits for the new grid as it did for the last one. Whatever else there was to a touch ends.
     */
    private void regridTouch(boolean selecting) {
        releaseMouse(null);
        mMouseButton = 0;
        if (selecting) mGestureRecognizer.cancel();
        else mGestureRecognizer.dragOnly();
        // A finger may be up again before anything it did has gone out.
        boolean owed = mScrollBehind || mPendingScrollPixels != 0;
        if (mScrollGesture == null || !owed && !mGestureRecognizer.isDragging()) {
            cancelScrollMotion();
            return;
        }
        if (mScrollWaitSince != 0) mScrollWaitSince = SystemClock.uptimeMillis();
        mScrollGesture.place(mTouchStartX, mTouchStartY, mTouchStartRows);
    }

    /** Another history generation ends no gesture: the engine may only now take over a size that the view had before it. */
    private boolean isScrollValid(ScrollGesture gesture) {
        return !gesture.cancelled && gesture.session == mTermSession && gesture.emulator == mEmulator
            && gesture.binding == mBindingGeneration
            && gesture.running == gesture.session.isRunning()
            && gesture.mode == mokeScrollMode && gesture.screen == mEmulator.getScreen()
            && gesture.inputGeneration == mEmulator.getInputModeGeneration();
    }

    private void queueScrollPixels(ScrollGesture gesture, double pixels) {
        if (gesture.action == MokeScroll.ACTION_LOCAL) {
            dispatchScrollPixels(gesture, pixels);
        } else if (gesture.action != MokeScroll.ACTION_NONE) {
            waitForGrid(gesture);
            // A busy UI cannot accumulate an unbounded amount of old input between frames.
            double bound = gesture.unitPixels
                * (mScrollBehind ? ScrollMotion.MAX_UNITS_PER_GESTURE : ScrollMotion.MAX_UNITS_PER_FRAME);
            mPendingScrollPixels = Math.max(-bound, Math.min(bound, mPendingScrollPixels + pixels));
            postScrollFrame();
        }
    }

    private void dispatchScrollPixels(ScrollGesture gesture, double pixels) {
        if (!isScrollValid(gesture)) { mokeCancelScroll(); checkInputContext(); return; }
        if (pixels == 0) return;
        if (gesture.action == MokeScroll.ACTION_LOCAL) {
            if (!scrollLocal(pixels)) mMotion.cancel();
        } else if (gesture.action != MokeScroll.ACTION_NONE) {
            int units = gesture.quantizer.add(pixels, gesture.unitPixels, ScrollMotion.MAX_UNITS_PER_FRAME);
            if (units != 0) recordUserViewportAction();
            dispatchRemoteUnits(gesture, units, gesture.x, gesture.y);
        }
    }

    /** Moves the local history under a finger. Returns whether it moved. */
    private boolean scrollLocal(double pixels) {
        recordUserViewportAction();
        syncViewport();
        boolean moved = mViewport.movePixels(pixels, mRenderer.mFontLineSpacing);
        mTopRow = mViewport.topRow();
        refreshViewportAnchor(true);
        updateSearchOverlayTranslation();
        if (!awakenScrollBars()) invalidate();
        return moved;
    }

    private void dispatchRemoteUnits(ScrollGesture gesture, int units, int x, int y) {
        if (units == 0 || !isScrollValid(gesture)) return;
        gesture.emulator.sendScrollIntent(gesture.action == MokeScroll.ACTION_ARROWS,
            Integer.signum(units) * Math.min(Math.abs(units), ScrollMotion.MAX_UNITS_PER_FRAME), x, y, gesture.id);
    }

    /** Row adapter retained for callers/tests; asynchronous work keeps only the frozen snapshot. */
    void doScroll(MotionEvent event, int rowsDown) {
        if (mEmulator == null || rowsDown == 0) return;
        cancelScrollMotion();
        checkInputContext();
        mScrollGesture = new ScrollGesture(event.getX(), event.getY(), isSelectingText());
        queueScrollPixels(mScrollGesture, (double) rowsDown * mRenderer.mFontLineSpacing);
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        if (mEmulator == null || !event.isFromSource(InputDevice.SOURCE_MOUSE)
            || event.getActionMasked() != MotionEvent.ACTION_SCROLL) return false;
        float axis = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        if (axis == 0 || !Float.isFinite(axis)) return true;
        checkInputContext();
        if (mScrollGesture == null || !mScrollGesture.physical || !isScrollValid(mScrollGesture)) {
            cancelScrollMotion();
            mScrollGesture = new ScrollGesture(event.getX(), event.getY(), isSelectingText(), true);
        }
        if (mScrollGesture.action == MokeScroll.ACTION_LOCAL) {
            dispatchScrollPixels(mScrollGesture, -axis * 3.0 * mRenderer.mFontLineSpacing);
        } else if (mScrollGesture.action != MokeScroll.ACTION_NONE) {
            boolean arrows = mScrollGesture.action == MokeScroll.ACTION_ARROWS;
            if (!arrows && !mEmulator.isGridDrawn()) {
                // What turns before the present grid is drawn is dropped, with what was left of a notch: nobody can
                // tell which cell it is meant for.
                mPhysicalWheel.clear();
                return true;
            }
            int units = mPhysicalWheel.add(-axis, ScrollMotion.MAX_UNITS_PER_FRAME);
            if (units != 0) {
                recordUserViewportAction();
                // Each physical event targets its own cell, never the previous touch's starting pane.
                int x = Math.max(1, Math.min(mEmulator.getColumns(), getCursorX(event.getX()) + 1));
                int y = Math.max(1, Math.min(mEmulator.getRows(), currentScreenRow(event.getY()) + 1));
                mEmulator.sendScrollIntent(arrows, units, x, y, mScrollGesture.id);
            }
        }
        return true;
    }

    private boolean dispatchToGestureRecognizer(MotionEvent event, boolean checkDrag) {
        float deltaY = touchOffset(event) - mTouchOffset;
        if (deltaY == 0f) {
            mGestureRecognizer.onTouchEvent(event);
            return checkDrag && mGestureRecognizer.isDrag(event);
        }
        MotionEvent adjusted = MotionEvent.obtain(event);
        adjusted.offsetLocation(0f, deltaY);
        try {
            mGestureRecognizer.onTouchEvent(adjusted);
            return checkDrag && mGestureRecognizer.isDrag(adjusted);
        } finally {
            adjusted.recycle();
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    @TargetApi(23)
    public boolean onTouchEvent(MotionEvent event) {
        if (mEmulator == null) return true;
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mTouchOffset = touchOffset(event);
        }
        checkInputContext();
        if (isSelectingText()) {
            // Schedule the restore before UP so a dismissal can cancel it. Let the recognizer
            // distinguish a drag from tap jitter before hiding the toolbar on MOVE.
            if (action != MotionEvent.ACTION_MOVE) updateFloatingToolbarVisibility(event);
            if (dispatchToGestureRecognizer(event, action == MotionEvent.ACTION_MOVE)) hideFloatingToolbar();
            return true;
        }
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            if (action == MotionEvent.ACTION_DOWN) {
                mMouseStopSequence = mMotion.isRunning() || mScrollBehind;
                cancelScrollMotion();
                mMouseButton = event.isButtonPressed(MotionEvent.BUTTON_SECONDARY) ? MotionEvent.BUTTON_SECONDARY
                    : event.isButtonPressed(MotionEvent.BUTTON_TERTIARY) ? MotionEvent.BUTTON_TERTIARY : MotionEvent.BUTTON_PRIMARY;
            }
            int button = mMouseButton;
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mMouseButton = 0;
            if (button == 0) return true;
            if (mMouseStopSequence) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mMouseStopSequence = false;
                return true;
            }
            if (button == MotionEvent.BUTTON_SECONDARY) {
                mGestureRecognizer.cancel();
                if (action == MotionEvent.ACTION_DOWN) showContextMenu();
                return true;
            }
            if (button == MotionEvent.BUTTON_TERTIARY) {
                mGestureRecognizer.cancel();
                if (action != MotionEvent.ACTION_DOWN) return true;
                if (mTermSession != null) mTermSession.onPasteTextFromClipboard();
                return true;
            }
            if (mEmulator.isMouseTrackingActive()) {
                mGestureRecognizer.cancel();
                if (action == MotionEvent.ACTION_DOWN) followCurrentScreen();
                if (action == MotionEvent.ACTION_DOWN) pressMouse(event);
                else if (action == MotionEvent.ACTION_UP) releaseMouse(event);
                else if (action == MotionEvent.ACTION_CANCEL) releaseMouse(null);
                else if (action == MotionEvent.ACTION_MOVE && event.isButtonPressed(MotionEvent.BUTTON_PRIMARY)) moveMouse(event);
                return true;
            }
        }
        dispatchToGestureRecognizer(event, false);
        return true;
    }

    private boolean mSelectionBackDown;

    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyPreIme(keyCode=" + keyCode + ", event=" + event + ")");
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            cancelRequestAutoFill();
            if (isSelectingText() || (mSelectionBackDown && event.getAction() == KeyEvent.ACTION_UP)) {
                mSelectionBackDown = event.getAction() == KeyEvent.ACTION_DOWN;
                dismissTextSelectionMode();
                return true;
            } else if (mClient.shouldBackButtonBeMappedToEscape()) {
                // Intercept back button to treat it as escape:
                switch (event.getAction()) {
                    case KeyEvent.ACTION_DOWN:
                        return onKeyDown(keyCode, event);
                    case KeyEvent.ACTION_UP:
                        return onKeyUp(keyCode, event);
                }
            }
        } else if (mClient.shouldUseCtrlSpaceWorkaround() &&
                   keyCode == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed()) {
            /* ctrl+space does not work on some ROMs without this workaround.
               However, this breaks it on devices where it works out of the box. */
            return onKeyDown(keyCode, event);
        }
        return super.onKeyPreIme(keyCode, event);
    }

    /**
     * Key presses in software keyboards will generally NOT trigger this listener, although some
     * may elect to do so in some situations. Do not rely on this to catch software key presses.
     * Gboard calls this when shouldEnforceCharBasedInput() is disabled (InputType.TYPE_NULL) instead
     * of calling commitText(), with deviceId=-1. However, Hacker's Keyboard, OpenBoard, LG Keyboard
     * call commitText().
     *
     * This function may also be called directly without android calling it, like by
     * `TerminalExtraKeys` which generates a KeyEvent manually which uses {@link KeyCharacterMap#VIRTUAL_KEYBOARD}
     * as the device (deviceId=-1), as does Gboard. That would normally use mappings defined in
     * `/system/usr/keychars/Virtual.kcm`. You can run `dumpsys input` to find the `KeyCharacterMapFile`
     * used by virtual keyboard or hardware keyboard. Note that virtual keyboard device is not the
     * same as software keyboard, like Gboard, etc. Its a fake device used for generating events and
     * for testing.
     *
     * We handle shift key in `commitText()` to convert codepoint to uppercase case there with a
     * call to {@link Character#toUpperCase(int)}, but here we instead rely on getUnicodeChar() for
     * conversion of keyCode, for both hardware keyboard shift key (via effectiveMetaState) and
     * `mClient.readShiftKey()`, based on value in kcm files.
     * This may result in different behaviour depending on keyboard and android kcm files set for the
     * InputDevice for the event passed to this function. This will likely be an issue for non-english
     * languages since `Virtual.kcm` in english only by default or at least in AOSP. For both hardware
     * shift key (via effectiveMetaState) and `mClient.readShiftKey()`, `getUnicodeChar()` is used
     * for shift specific behaviour which usually is to uppercase.
     *
     * For fn key on hardware keyboard, android checks kcm files for hardware keyboards, which is
     * `Generic.kcm` by default, unless a vendor specific one is defined. The event passed will have
     * {@link KeyEvent#META_FUNCTION_ON} set. If the kcm file only defines a single character or unicode
     * code point `\\uxxxx`, then only one event is passed with that value. However, if kcm defines
     * a `fallback` key for fn or others, like `key DPAD_UP { ... fn: fallback PAGE_UP }`, then
     * android will first pass an event with original key `DPAD_UP` and {@link KeyEvent#META_FUNCTION_ON}
     * set. But this function will not consume it and android will pass another event with `PAGE_UP`
     * and {@link KeyEvent#META_FUNCTION_ON} not set, which will be consumed.
     *
     * Now there are some other issues as well, firstly ctrl and alt flags are not passed to
     * `getUnicodeChar()`, so modified key values in kcm are not used. Secondly, if the kcm file
     * for other modifiers like shift or fn define a non-alphabet, like { fn: '\u0015' } to act as
     * DPAD_LEFT, the `getUnicodeChar()` will correctly return `21` as the code point but action will
     * not happen because the `handleKeyCode()` function that transforms DPAD_LEFT to `\033[D`
     * escape sequence for the terminal to perform the left action would not be called since its
     * called before `getUnicodeChar()` and terminal will instead get `21 0x15 Negative Acknowledgement`.
     * The solution to such issues is calling `getUnicodeChar()` before the call to `handleKeyCode()`
     * if user has defined a custom kcm file, like done in POC mentioned in #2237. Note that
     * Hacker's Keyboard calls `commitText()` so don't test fn/shift with it for this function.
     * https://github.com/termux/termux-app/pull/2237
     * https://github.com/agnostic-apollo/termux-app/blob/terminal-code-point-custom-mapping/terminal-view/src/main/java/com/termux/view/TerminalView.java
     *
     * Key Character Map (kcm) and Key Layout (kl) files info:
     * https://source.android.com/devices/input/key-character-map-files
     * https://source.android.com/devices/input/key-layout-files
     * https://source.android.com/devices/input/keyboard-devices
     * AOSP kcm and kl files:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/data/keyboards
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/packages/InputDevices/res/raw
     *
     * KeyCodes:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/view/KeyEvent.java
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/native/include/android/keycodes.h
     *
     * `dumpsys input`:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/services/inputflinger/reader/EventHub.cpp;l=1917
     *
     * Loading of keymap:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/services/inputflinger/reader/EventHub.cpp;l=1644
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/Keyboard.cpp;l=41
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/InputDevice.cpp
     * OVERLAY keymaps for hardware keyboards may be combined as well:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=165
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=831
     *
     * Parse kcm file:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=727
     * Parse key value:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=981
     *
     * `KeyEvent.getUnicodeChar()`
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/view/KeyEvent.java;l=2716
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/core/java/android/view/KeyCharacterMap.java;l=368
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/jni/android_view_KeyCharacterMap.cpp;l=117
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=231
     *
     * Keyboard layouts advertised by applications, like for hardware keyboards via #ACTION_QUERY_KEYBOARD_LAYOUTS
     * Config is stored in `/data/system/input-manager-state.xml`
     * https://github.com/ris58h/custom-keyboard-layout
     * Loading from apps:
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=1221
     * Set:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/hardware/input/InputManager.java;l=89
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/hardware/input/InputManager.java;l=543
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:packages/apps/Settings/src/com/android/settings/inputmethod/KeyboardLayoutDialogFragment.java;l=167
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=1385
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/PersistentDataStore.java
     * Get overlay keyboard layout
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=2158
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/services/core/jni/com_android_server_input_InputManagerService.cpp;l=616
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyDown(keyCode=" + keyCode + ", isSystem()=" + event.isSystem() + ", event=" + event + ")");
        if (mEmulator == null) return true;
        if (mClient.onKeyDown(keyCode, event, mTermSession)) {
            invalidate();
            return true;
        } else if (event.isSystem() && (!mClient.shouldBackButtonBeMappedToEscape() || keyCode != KeyEvent.KEYCODE_BACK)) {
            return super.onKeyDown(keyCode, event);
        } else if (event.getAction() == KeyEvent.ACTION_MULTIPLE && keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            if (!TextUtils.isEmpty(event.getCharacters())) {
                mokePrepareForUserInput();
                mTermSession.write(event.getCharacters());
            }
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) {
            return super.onKeyDown(keyCode, event);
        }

        final int metaState = event.getMetaState();
        final boolean controlDown = event.isCtrlPressed() || mClient.readControlKey();
        final boolean leftAltDown = (metaState & KeyEvent.META_ALT_LEFT_ON) != 0 || mClient.readAltKey();
        final boolean shiftDown = event.isShiftPressed() || mClient.readShiftKey();
        final boolean rightAltDownFromEvent = (metaState & KeyEvent.META_ALT_RIGHT_ON) != 0;

        int keyMod = 0;
        if (controlDown) keyMod |= TerminalEngine.KEYMOD_CTRL;
        if (event.isAltPressed() || leftAltDown) keyMod |= TerminalEngine.KEYMOD_ALT;
        if (shiftDown) keyMod |= TerminalEngine.KEYMOD_SHIFT;
        if (event.isNumLockOn()) keyMod |= TerminalEngine.KEYMOD_NUM_LOCK;
        // https://github.com/termux/termux-app/issues/731
        if (!event.isFunctionPressed() && handleKeyCode(keyCode, keyMod)) {
            if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) mClient.logInfo(LOG_TAG, "handleKeyCode() took key event");
            return true;
        }

        // Clear Ctrl since we handle that ourselves:
        int bitsToClear = KeyEvent.META_CTRL_MASK;
        if (rightAltDownFromEvent) {
            // Let right Alt/Alt Gr be used to compose characters.
        } else {
            // Use left alt to send to terminal (e.g. Left Alt+B to jump back a word), so remove:
            bitsToClear |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        }
        int effectiveMetaState = event.getMetaState() & ~bitsToClear;

        if (shiftDown) effectiveMetaState |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        if (mClient.readFnKey()) effectiveMetaState |= KeyEvent.META_FUNCTION_ON;

        int result = event.getUnicodeChar(effectiveMetaState);
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "KeyEvent#getUnicodeChar(" + effectiveMetaState + ") returned: " + result);
        if (result == 0) {
            return false;
        }

        int oldCombiningAccent = mCombiningAccent;
        if ((result & KeyCharacterMap.COMBINING_ACCENT) != 0) {
            // If entered combining accent previously, write it out:
            if (mCombiningAccent != 0)
                inputCodePoint(event.getDeviceId(), mCombiningAccent, controlDown, leftAltDown);
            mCombiningAccent = result & KeyCharacterMap.COMBINING_ACCENT_MASK;
        } else {
            if (mCombiningAccent != 0) {
                int combinedChar = KeyCharacterMap.getDeadChar(mCombiningAccent, result);
                if (combinedChar > 0) result = combinedChar;
                mCombiningAccent = 0;
            }
            inputCodePoint(event.getDeviceId(), result, controlDown, leftAltDown);
        }

        if (mCombiningAccent != oldCombiningAccent) invalidate();

        return true;
    }

    public void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent, boolean leftAltDownFromEvent) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
            mClient.logInfo(LOG_TAG, "inputCodePoint(eventSource=" + eventSource + ", codePoint=" + codePoint + ", controlDownFromEvent=" + controlDownFromEvent + ", leftAltDownFromEvent="
                + leftAltDownFromEvent + ")");
        }

        if (mTermSession == null) return;

        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        if (mEmulator != null)
            mEmulator.setCursorBlinkState(true);

        final boolean controlDown = controlDownFromEvent || mClient.readControlKey();
        final boolean altDown = leftAltDownFromEvent || mClient.readAltKey();

        if (mClient.onCodePoint(codePoint, controlDown, mTermSession)) return;

        if (codePoint >= 0) {
            mokePrepareForUserInput();
            mTermSession.writeCharacter(codePoint, eventSource > KEY_EVENT_SOURCE_SOFT_KEYBOARD, controlDown, altDown);
        }
    }

    /** Input the specified keyCode if applicable and return if the input was consumed. */
    public boolean handleKeyCode(int keyCode, int keyMod) {
        if (mTermSession == null || mEmulator == null) return false;
        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        if (mEmulator != null)
            mEmulator.setCursorBlinkState(true);

        if (handleKeyCodeAction(keyCode, keyMod))
            return true;

        if (mEmulator.sendKeyIntent(keyCode, keyMod)) {
            mokePrepareForUserInput();
            return true;
        }
        return false;
    }

    public boolean handleKeyCodeAction(int keyCode, int keyMod) {
        boolean shiftDown = (keyMod & TerminalEngine.KEYMOD_SHIFT) != 0;

        switch (keyCode) {
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                // shift+page_up and shift+page_down should scroll scrollback history instead of
                // scrolling command history or changing pages
                if (shiftDown) {
                    recordUserViewportAction();
                    mokeCancelScroll();
                    syncViewport();
                    mViewport.movePixels((keyCode == KeyEvent.KEYCODE_PAGE_UP ? -1.0 : 1.0)
                        * mEmulator.getRows() * mRenderer.mFontLineSpacing, mRenderer.mFontLineSpacing);
                    mTopRow = mViewport.topRow();
                    refreshViewportAnchor();
                    updateSearchOverlayTranslation();
                    if (!awakenScrollBars()) invalidate();
                    return true;
                }
        }

       return false;
    }

    /**
     * Called when a key is released in the view.
     *
     * @param keyCode The keycode of the key which was released.
     * @param event   A {@link KeyEvent} describing the event.
     * @return Whether the event was handled.
     */
    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyUp(keyCode=" + keyCode + ", event=" + event + ")");

        // Do not return for KEYCODE_BACK and send it to the client since user may be trying
        // to exit the activity.
        if (mEmulator == null && keyCode != KeyEvent.KEYCODE_BACK) return true;

        if (mClient.onKeyUp(keyCode, event)) {
            invalidate();
            return true;
        } else if (event.isSystem()) {
            // Let system key events through.
            return super.onKeyUp(keyCode, event);
        }

        return true;
    }

    /** A grid that was asked for, and what draws it. */
    private static final class Grid {
        final int columns, rows;
        final TerminalRenderer renderer;
        Grid(int columns, int rows, TerminalRenderer renderer) {
            this.columns = columns;
            this.rows = rows;
            this.renderer = renderer;
        }
    }
    /** More than there can be between a frame and the newest size. */
    private static final int MAX_GRIDS = 16;
    /** The last ones, newest first. Frames of them may still come, or be all there is to draw. */
    private final java.util.ArrayDeque<Grid> mGrids = new java.util.ArrayDeque<>();
    /** What is drawn, and with what: it can be drawn again however many sizes there were since. */
    private DrawSource mDrawnFrame;
    private TerminalRenderer mDrawnRenderer;

    private void noteGrid(int columns, int rows) {
        Grid last = mGrids.peekFirst();
        if (last != null && last.columns == columns && last.rows == rows) mGrids.removeFirst();
        mGrids.addFirst(new Grid(columns, rows, mRenderer));
        if (mGrids.size() > MAX_GRIDS) mGrids.removeLast();
    }

    /** What draws {@code frame} in the grid it was made for. */
    private TerminalRenderer rendererOf(DrawSource frame) {
        if (frame == mDrawnFrame) return mDrawnRenderer;
        for (Grid grid : mGrids)
            if (grid.columns == frame.columns() && grid.rows == frame.terminalRows()) return grid.renderer;
        return mRenderer;
    }

    /**
     * This is called during layout when the size of this view has changed. If you were just added to the view
     * hierarchy, you're called with the old values of 0.
     */
    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        boolean heightChanged = oldh > 0 && h > 0 && h != oldh;
        int focusedRow = Integer.MIN_VALUE;
        boolean keepFocusVisible = false;
        if (heightChanged && !mMokeSearchQuery.isEmpty() && mEmulator != null && mRenderer != null) {
            syncViewport();
            if (mSearchFollow.waiting()) {
                keepFocusVisible = true;
            } else {
                focusedRow = visibleFocusedSearchRow(oldh, effectiveSearchOverlayPx());
                keepFocusVisible = focusedRow != Integer.MIN_VALUE;
            }
        }
        boolean gridResized = updateSize(keepFocusVisible);
        if (keepFocusVisible && !gridResized && focusedRow != Integer.MIN_VALUE) {
            revealMokeMatch(focusedRow);
        }
        updateSearchOverlayTranslation();
    }

    /** Pixel height needed for fully visible rows, independent of the emulator's minimum row count. */
    public int getHeightForTerminalRows(int rows) {
        if (mRenderer == null || rows <= 0) return 0;
        return mRenderer.mFontLineSpacingAndAscent + rows * mRenderer.mFontLineSpacing;
    }

    /** Check if the terminal size in rows and columns should be updated. */
    public void updateSize() {
        updateSize(false);
    }

    private boolean updateSize(boolean repositionSearchFocus) {
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (viewWidth == 0 || viewHeight == 0 || mTermSession == null || mRenderer == null) return false;
        boolean fontChanged = mFontGeometryDirty
            || mRenderer.mFontLineSpacing != mGeometryLineHeight || mRenderer.mFontWidth != mGeometryFontWidth;
        if (fontChanged) {
            mFontGeometryDirty = false;
            cancelScrollMotion();
            releaseMouse(null);
            // Font changes made by an active pinch must not end that pinch after its first frame.
            if (!mGestureRecognizer.isInProgress()) mGestureRecognizer.cancel();
            mGeometryLineHeight = mRenderer.mFontLineSpacing;
            mGeometryFontWidth = mRenderer.mFontWidth;
        }

        // Set to 80 and 24 if you want to enable vttest.
        int newColumns = mRenderer.columns(viewWidth);
        int newRows = mRenderer.rows(viewHeight);
        noteGrid(newColumns, newRows);

        if (mEmulator == null || (newColumns != mEmulator.getColumns() || newRows != mEmulator.getRows())) {
            boolean resizingExisting = mEmulator != null;
            long resizeBefore = resizingExisting ? mEmulator.getResizeSequence() : 0L;
            boolean selecting = isSelectingText();
            if (resizingExisting) {
                syncViewport();
                forceStopTextSelection();
            }
            mTermSession.updateSize(newColumns, newRows, (int) mRenderer.getFontWidth(), mRenderer.getFontLineSpacing());
            mEmulator = mTermSession.getEmulator();
            if (mEmulator == null) return false;
            long resizeAfter = mEmulator.getResizeSequence();
            boolean gridResized = resizingExisting && resizeAfter != resizeBefore;
            if (gridResized && (repositionSearchFocus || mSearchFollow.hasPendingReposition())) {
                mSearchFollow.repositionFor(resizeAfter);
            }
            mPreserveScaleOnCancel = mGestureRecognizer.isInProgress();
            if (!mPreserveScaleOnCancel) regridTouch(selecting);
            else cancelScrollMotion();
            try {
                checkInputContext();
                // What is read stays the same rows until the engine has the new size and says where they are then.
                syncViewport();
            } finally {
                mPreserveScaleOnCancel = false;
            }
            mClient.onEmulatorSet();

            if (mTerminalCursorBlinkerRunnable != null)
                mTerminalCursorBlinkerRunnable.setEmulator(mEmulator);

            scrollTo(0, 0);
            if (!mMokeSearchQuery.isEmpty()) recomputeMokeSearch();
            invalidate();
            updateSearchOverlayTranslation();
            return gridResized;
        }
        updateSearchOverlayTranslation();
        return false;
    }

    private int mMokeVisibleHeightPx = 0;
    /** Vertical canvas shift applied to the last drawn frame while the closing IME clips the view. */
    private int mClosingShiftPx = 0;

    /**
     * Vertical pixels currently uncovered above the closing IME (0 when the full view is visible).
     * While smaller than the view height, primary-screen draws shift up by whole rows so the active
     * bottom lines stay above the controls instead of jumping under the receding keyboard.
     */
    public void setMokeVisibleHeightPx(int visibleHeightPx) {
        if (visibleHeightPx <= 0) mClosingShiftPx = 0;
        if (mMokeVisibleHeightPx != visibleHeightPx) {
            mMokeVisibleHeightPx = visibleHeightPx;
            invalidate();
        }
    }

    /** Pixel shift needed to keep [usedRows] aligned to [visibleRows] whole rows without half-row jumps. */
    public static int closingShiftPx(int usedRows, int visibleRows, int lineSpacing) {
        if (usedRows <= 0 || visibleRows <= 0 || lineSpacing <= 0) return 0;
        return Math.max(0, usedRows - visibleRows) * lineSpacing;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mEmulator == null || mDetached) {
            mClosingShiftPx = 0;
            canvas.drawColor(0XFF000000);
        } else {
            checkInputContext();
            syncViewport();
            // Render and hit-test with the same fractional viewport, only for local history.
            if (mTextSelectionCursorController != null) {
                mTextSelectionCursorController.validateContent();
            }
            boolean trace = android.os.Trace.isEnabled() && getContext().getApplicationInfo().isProfileableByShell();
            if (trace) android.os.Trace.beginSection("Terminal.render.vtf1");
            try {
                DrawSource frame = mEmulator.frame(mBindingGeneration, mTopRow, (float) mViewport.fraction());
                TerminalRenderer renderer = mRenderer;
                if (frame == null) {
                    frame = mEmulator.earlierFrame(mBindingGeneration);
                    if (frame == null) {
                        mInstalledFrame = mDrawnFrame = null;
                        mClosingShiftPx = 0;
                        return;
                    }
                    renderer = rendererOf(frame);
                    mEmulator.fit(frame, renderer.rows(getHeight()));
                }
                mInstalledFrame = frame;
                updateSearchOverlayTranslation();
                int visH = mMokeVisibleHeightPx;
                int imeShiftPx = (visH > 0 && visH < getHeight() && !frame.alternate() && mTopRow == 0)
                    ? closingShiftPx(frame.usedRows(), renderer.rows(visH), renderer.mFontLineSpacing)
                    : 0;
                boolean shifted = imeShiftPx > 0 && visH > renderer.mFontLineSpacingAndAscent;
                mClosingShiftPx = shifted ? imeShiftPx : 0;
                if (shifted) {
                    canvas.save();
                    canvas.clipRect(0, renderer.mFontLineSpacingAndAscent, getWidth(), visH);
                    canvas.translate(0, -imeShiftPx);
                }
                renderer.render(frame, canvas, glyphPainter);
                if (shifted) {
                    canvas.restore();
                }
                mDrawnFrame = frame;
                mDrawnRenderer = renderer;
                mEmulator.displayed(frame);
            } finally {
                if (trace) android.os.Trace.endSection();
            }

            if (mScrollWaitSince != 0 && mEmulator.isGridDrawn()) endScrollWait();

            // render the text selection handles
            renderTextSelection();
            mokeNotifyTopRow();
        }
    }

    public TerminalSession getCurrentSession() {
        return mTermSession;
    }

    /** Whether an accessibility service reads this view's content. */
    public boolean describesContent() {
        return mAccessibilityEnabled;
    }

    /** Describes what is drawn now, without waiting for the engine. */
    public void describeContent() {
        if (mAccessibilityEnabled && mEmulator != null) setContentDescription(getText());
    }

    private CharSequence getText() {
        return mEmulator.visibleText(mEmulator.getDrawnRow());
    }

    public int getCursorX(float x) {
        return (int) Math.floor(x / mRenderer.mFontWidth);
    }

    public int getCursorY(float y) {
        return mViewport.rowAt(y, mRenderer.mFontLineSpacing, mRenderer.mFontLineSpacingAndAscent);
    }

    public int getPointX(int cx) {
        if (cx > mEmulator.getColumns()) {
            cx = mEmulator.getColumns();
        }
        return Math.round(cx * mRenderer.mFontWidth);
    }

    public int getPointY(int cy) {
        return Math.round(mViewport.rowTop(cy, mRenderer.mFontLineSpacing, mRenderer.mFontLineSpacingAndAscent));
    }

    public int getTopRow() {
        return mTopRow;
    }

    public void setTopRow(int row) {
        recordUserViewportAction();
        setViewportPosition(row);
    }

    /**
     * Completes an asynchronous engine resize while a search is shown: ignores stale requests or requests superseded
     * by a later user viewport action, otherwise confirms any search reposition bound to this request.
     */
    public void onEngineResizeApplied(long request, long actionSerial, long appliedGeneration) {
        if (mDetached || mEmulator == null || request != mEmulator.getResizeSequence()) return;
        if (actionSerial < 0L || actionSerial != mViewportActionSerial) {
            mSearchFollow.cancelReposition();
            return;
        }
        if (mSearchFollow.confirmReposition(request, appliedGeneration)) recheckMokeSearchAfterResize();
    }

    private void recheckMokeSearchAfterResize() {
        if (mMokeSearchQuery.isEmpty() || mEmulator == null || mDetached) return;
        recomputeMokeSearch();
        invalidate();
        if (mSearchFollow.waiting()) {
            scheduleMokeSearchRefresh();
        }
    }

    private void setViewportPosition(double row) {
        if (mEmulator != null) syncViewport();
        mViewport.setPosition(row);
        if (isSelectingText()) mViewport.hold();
        mTopRow = mViewport.topRow();
        refreshViewportAnchor();
        updateSearchOverlayTranslation();
        // Its rows may be here already, and then no frame comes that would draw them.
        invalidate();
    }

    /**
     * Define functions required for AutoFill API
     */
    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public void autofill(AutofillValue value) {
        if (value.isText() && !TextUtils.isEmpty(value.getTextValue())) {
            mokePrepareForUserInput();
            mTermSession.write(value.getTextValue().toString());
        }

        resetAutoFill();
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public int getAutofillType() {
        return mAutoFillType;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public String[] getAutofillHints() {
        return mAutoFillHints;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public AutofillValue getAutofillValue() {
        return AutofillValue.forText("");
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public int getImportantForAutofill() {
        return mAutoFillImportance;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private synchronized void resetAutoFill() {
        // Restore none type so that AutoFill UI isn't shown anymore.
        mAutoFillType = AUTOFILL_TYPE_NONE;
        mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_NO;
        mAutoFillHints = new String[0];
    }

    public AutofillManager getAutoFillManagerService() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null;

        try {
            Context context = getContext();
            if (context == null) return null;
            return context.getSystemService(AutofillManager.class);
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to get AutofillManager service", e);
            return null;
        }
    }

    public boolean isAutoFillEnabled() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            return autofillManager != null && autofillManager.isEnabled();
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to check if Autofill is enabled", e);
            return false;
        }
    }

    public synchronized void requestAutoFillUsername() {
        requestAutoFill(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new String[]{View.AUTOFILL_HINT_USERNAME} :
                null);
    }

    public synchronized void requestAutoFillPassword() {
        requestAutoFill(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new String[]{View.AUTOFILL_HINT_PASSWORD} :
            null);
    }

    public synchronized void requestAutoFill(String[] autoFillHints) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        if (autoFillHints == null || autoFillHints.length < 1) return;

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                // Update type that will be returned by `getAutofillType()` so that AutoFill UI is shown.
                mAutoFillType = AUTOFILL_TYPE_TEXT;
                // Update importance that will be returned by `getImportantForAutofill()` so that
                // AutoFill considers the view as important.
                mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_YES;
                // Update hints that will be returned by `getAutofillHints()` for which to show AutoFill UI.
                mAutoFillHints = autoFillHints;
                autofillManager.requestAutofill(this);
            }
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to request Autofill", e);
        }
    }

    public synchronized void cancelRequestAutoFill() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        if (mAutoFillType == AUTOFILL_TYPE_NONE) return;

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                resetAutoFill();
                autofillManager.cancel();
            }
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to cancel Autofill request", e);
        }
    }





    /**
     * Set terminal cursor blinker rate. It must be between {@link #TERMINAL_CURSOR_BLINK_RATE_MIN}
     * and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}, otherwise it will be disabled.
     *
     * The {@link #setTerminalCursorBlinkerState(boolean, boolean)} must be called after this
     * for changes to take effect if not disabling.
     *
     * @param blinkRate The value to set.
     * @return Returns {@code true} if setting blinker rate was successfully set, otherwise [@code false}.
     */
    public synchronized boolean setTerminalCursorBlinkerRate(int blinkRate) {
        boolean result;

        // If cursor blinking rate is not valid
        if (blinkRate != 0 && (blinkRate < TERMINAL_CURSOR_BLINK_RATE_MIN || blinkRate > TERMINAL_CURSOR_BLINK_RATE_MAX)) {
            mClient.logError(LOG_TAG, "The cursor blink rate must be in between " + TERMINAL_CURSOR_BLINK_RATE_MIN + "-" + TERMINAL_CURSOR_BLINK_RATE_MAX + ": " + blinkRate);
            mTerminalCursorBlinkerRate = 0;
            result = false;
        } else {
            mClient.logVerbose(LOG_TAG, "Setting cursor blinker rate to " + blinkRate);
            mTerminalCursorBlinkerRate = blinkRate;
            result = true;
        }

        if (mTerminalCursorBlinkerRate == 0) {
            mClient.logVerbose(LOG_TAG, "Cursor blinker disabled");
            stopTerminalCursorBlinker();
        }

        return result;
    }

    /**
     * Sets whether cursor blinker should be started or stopped. Cursor blinker will only be
     * started if {@link #mTerminalCursorBlinkerRate} does not equal 0 and is between
     * {@link #TERMINAL_CURSOR_BLINK_RATE_MIN} and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}.
     *
     * This should be called when the view holding this activity is resumed or stopped so that
     * cursor blinker does not run when activity is not visible. If you call this on onResume()
     * to start cursor blinking, then ensure that {@link #mEmulator} is set, otherwise wait for the
     * {@link TerminalViewClient#onEmulatorSet()} event after calling {@link #attachSession(TerminalSession)}
     * for the first session added in the activity since blinking will not start if {@link #mEmulator}
     * is not set, like if activity is started again after exiting it with double back press. Do not
     * call this directly after {@link #attachSession(TerminalSession)} since {@link #updateSize()}
     * may return without setting {@link #mEmulator} since width/height may be 0. Its called again in
     * {@link #onSizeChanged(int, int, int, int)}. Calling on onResume() if emulator is already set
     * is necessary, since onEmulatorSet() may not be called after activity is started after device
     * display timeout with double tap and not power button.
     *
     * How cursor blinker starting works is by registering a {@link Runnable} with the looper of
     * the main thread of the app which when run, toggles the cursor blinking state and re-registers
     * itself to be called with the delay set by {@link #mTerminalCursorBlinkerRate}. When cursor
     * blinking needs to be disabled, we just cancel any callbacks registered. We don't run our own
     * "thread" and let the thread for the main looper do the work for us, whose usage is also
     * required to update the UI, since it also handles other calls to update the UI as well based
     * on a queue.
     *
     * Note that when moving cursor in text editors like nano, the cursor state is quickly
     * toggled `-> off -> on`, which would call this very quickly sequentially. So that if cursor
     * is moved 2 or more times quickly, like long hold on arrow keys, it would trigger
     * `-> off -> on -> off -> on -> ...`, and the "on" callback at index 2 is automatically
     * cancelled by next "off" callback at index 3 before getting a chance to be run. For this case
     * we log only if {@link #TERMINAL_VIEW_KEY_LOGGING_ENABLED} is enabled, otherwise would clutter
     * the log. We don't start the blinking with a delay to immediately show cursor in case it was
     * previously not visible.
     *
     * @param start If cursor blinker should be started or stopped.
     * @param startOnlyIfCursorEnabled If set to {@code true}, then it will also be checked if the
     *                                 cursor is even enabled by {@link TerminalEngine} before
     *                                 starting the cursor blinker.
     */
    public synchronized void setTerminalCursorBlinkerState(boolean start, boolean startOnlyIfCursorEnabled) {
        mTerminalCursorBlinkerWanted = start;
        // Stop any existing cursor blinker callbacks
        stopTerminalCursorBlinker();

        if (mEmulator == null) return;

        mEmulator.setCursorBlinkingEnabled(false);
        // Show the steady cursor now; an idle screen may otherwise keep the hidden phase.
        invalidate();

        if (start) {
            // If cursor blinker is not enabled or is not valid
            if (mTerminalCursorBlinkerRate < TERMINAL_CURSOR_BLINK_RATE_MIN || mTerminalCursorBlinkerRate > TERMINAL_CURSOR_BLINK_RATE_MAX)
                return;
            // If cursor blinder is to be started only if cursor is enabled
            else if (startOnlyIfCursorEnabled && ! mEmulator.isCursorEnabled()) {
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
                    mClient.logVerbose(LOG_TAG, "Ignoring call to start cursor blinker since cursor is not enabled");
                return;
            }

            // Start cursor blinker runnable
            if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
                mClient.logVerbose(LOG_TAG, "Starting cursor blinker with the blink rate " + mTerminalCursorBlinkerRate);
            if (mTerminalCursorBlinkerHandler == null)
                mTerminalCursorBlinkerHandler = new Handler(Looper.getMainLooper());
            if (getWindowVisibility() != VISIBLE) return;
            mTerminalCursorBlinkerRunnable = new TerminalCursorBlinkerRunnable(mEmulator, mTerminalCursorBlinkerRate);
            mEmulator.setCursorBlinkingEnabled(true);
            mTerminalCursorBlinkerRunnable.run();
        }
    }

    /**
     * Cancel the terminal cursor blinker callbacks
     */
    private void stopTerminalCursorBlinker() {
        if (mTerminalCursorBlinkerHandler != null && mTerminalCursorBlinkerRunnable != null) {
            if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
                mClient.logVerbose(LOG_TAG, "Stopping cursor blinker");
            mTerminalCursorBlinkerHandler.removeCallbacks(mTerminalCursorBlinkerRunnable);
        }
    }

    private class TerminalCursorBlinkerRunnable implements Runnable {

        private TerminalEngine mEmulator;
        private final int mBlinkRate;

        // Initialize with false so that initial blink state is visible after toggling
        boolean mCursorVisible = false;

        public TerminalCursorBlinkerRunnable(TerminalEngine emulator, int blinkRate) {
            mEmulator = emulator;
            mBlinkRate = blinkRate;
        }

        public void setEmulator(TerminalEngine emulator) {
            mEmulator = emulator;
        }

        public void run() {
            try {
                if (mEmulator != null) {
                    // Toggle the blink state and then invalidate() the view so
                    // that onDraw() is called, which then calls TerminalRenderer.render()
                    // which checks with DrawSource.cursorVisible() to decide whether
                    // to draw the cursor or not
                    mCursorVisible = !mCursorVisible;
                    //mClient.logVerbose(LOG_TAG, "Toggling cursor blink state to " + mCursorVisible);
                    mEmulator.setCursorBlinkState(mCursorVisible);
                    // A hidden cursor looks the same in both phases.
                    if (mEmulator.isCursorEnabled()) invalidate();
                }
            } finally {
                // Recall the Runnable after mBlinkRate milliseconds to toggle the blink state
                mTerminalCursorBlinkerHandler.postDelayed(this, mBlinkRate);
            }
        }
    }



    /**
     * Define functions required for text selection and its handles.
     */
    TextSelectionCursorController getTextSelectionCursorController() {
        if (mTextSelectionCursorController == null) {
            mTextSelectionCursorController = new TextSelectionCursorController(this);

            final ViewTreeObserver observer = getViewTreeObserver();
            if (observer != null) {
                observer.addOnTouchModeChangeListener(mTextSelectionCursorController);
            }
        }

        return mTextSelectionCursorController;
    }

    private boolean hideTextSelectionCursors() {
        return getTextSelectionCursorController().hide();
    }

    private void renderTextSelection() {
        if (mTextSelectionCursorController != null)
            mTextSelectionCursorController.render();
    }

    public boolean isSelectingText() {
        if (mTextSelectionCursorController != null) {
            return mTextSelectionCursorController.isActive();
        } else {
            return false;
        }
    }

    public void validateSelectionContent() {
        if (mTextSelectionCursorController != null) {
            mTextSelectionCursorController.validateContent();
        }
    }

    private ActionMode getTextSelectionActionMode() {
        if (mTextSelectionCursorController != null) {
            return mTextSelectionCursorController.getActionMode();
        } else {
            return null;
        }
    }

    /** The last viewport action before a selection took the screen off the output it followed, or -1. */
    private long mHeldFrom = -1;

    /**
     * Show a selection the engine holds, once a drawn [frame] carries it. Rows are that frame's rows. [origin] is the
     * content at the top of the frame that was pressed, as its first row plus fraction plus history shift.
     */
    public void startHeldSelection(SelectionContent content, DrawSource frame, double origin,
                                   int y1, int x1, int y2, int x2) {
        if (isSelectingText() || !requestFocus()) return;
        cancelScrollMotion();
        mGestureRecognizer.claimSelection();
        syncViewport();
        boolean following = mViewport.isFollowing();
        mViewport.hold();
        refreshViewportAnchor();
        getTextSelectionCursorController().showHeld(content, frame.firstRow() + frame.fraction(), y1, x1, y2, x2);
        // Output since the press has moved a followed screen on: go back to the rows under the finger.
        if (following) setViewportPosition(origin - mEmulator.getScreen().getHistoryShift());
        mHeldFrom = following ? mViewportActionSerial : -1;
        mClient.copyModeChanged(isSelectingText());
        invalidate();
    }

    /** Follows the output again if only a selection that is gone now had stopped that. */
    public void followAfterSelection() {
        if (!isSelectingText() && mHeldFrom >= 0 && mHeldFrom == mViewportActionSerial) followCurrentScreen();
    }

    /** Move the handles of an engine-held selection to the record of the drawn [frame], in its rows. */
    public void updateHeldSelection(DrawSource frame, int y1, int x1, int y2, int x2) {
        if (isSelectingText() && mTextSelectionCursorController != null)
            mTextSelectionCursorController.updateHeld(frame.firstRow() + frame.fraction(), y1, x1, y2, x2);
    }

    /** The engine turned the held selection into a plain range. */
    public void freeHeldSelection() {
        if (isSelectingText() && mTextSelectionCursorController != null) mTextSelectionCursorController.freeHeld();
    }

    /** The content of the engine-held selection being shown, or null. */
    @Nullable
    public SelectionContent heldSelectionContent() {
        return mTextSelectionCursorController != null ? mTextSelectionCursorController.heldContent() : null;
    }

    /** The fraction of a row the viewport is scrolled past its top row. */
    public float viewportFraction() {
        return (float) mViewport.fraction();
    }

    /** The place of the viewport in the content of the present history generation. */
    public double contentPosition() {
        return mViewport.contentPosition();
    }

    /** The top pixel of [row] of a frame whose first row plus fraction is [base], as the renderer draws it. */
    public int framePointY(double base, int row) {
        return (int) Math.round(mRenderer.mFontLineSpacingAndAscent + (row - base) * mRenderer.mFontLineSpacing);
    }

    /** The row of [frame] drawn at view pixel [y], using that frame's own first row and fraction. */
    public int frameRowAt(DrawSource frame, float y) {
        TerminalRenderer renderer = rendererOf(frame);
        return (int) Math.floor((y - renderer.mFontLineSpacingAndAscent) / renderer.mFontLineSpacing
            + frame.firstRow() + frame.fraction());
    }

    /** The column of [frame] drawn at view pixel [x]. */
    public int frameColumnAt(DrawSource frame, float x) {
        return (int) Math.floor(x / rendererOf(frame).mFontWidth);
    }

    public void stopTextSelectionMode() {
        if (hideTextSelectionCursors()) {
            mClient.copyModeChanged(isSelectingText());
            invalidate();
        }
    }

    /** Explicit Back dismissal: bypass the 300ms initial-touch guard so a single Back gesture exits selection. */
    public void dismissTextSelectionMode() {
        forceStopTextSelection();
    }

    private void forceStopTextSelection() {
        if (mTextSelectionCursorController != null && mTextSelectionCursorController.hide(true)) {
            mClient.copyModeChanged(false);
            invalidate();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mDetached = false;
        mInstalledFrame = mDrawnFrame = null;
        mClosingShiftPx = 0;
        if (mEmulator != null) mEmulator.detachView(mBindingGeneration);
        mBindingGeneration = NEXT_BINDING.incrementAndGet();
        updateSearchOverlayTranslation();
        if (mEmulator != null) {
            // Register the binding now. Leave the reading anchor alone until the viewport is synchronized.
            mEmulator.viewport(mBindingGeneration, mViewport.topRow(), (float) mViewport.fraction());
            if (!mMokeSearchQuery.isEmpty()) recomputeMokeSearch();
        }
        mokeCancelScroll();
        mokeNotifiedTopRow = Integer.MIN_VALUE;

        if (mTextSelectionCursorController != null) {
            getViewTreeObserver().addOnTouchModeChangeListener(mTextSelectionCursorController);
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            if (mTerminalCursorBlinkerWanted) setTerminalCursorBlinkerState(true, false);
        } else {
            stopTerminalCursorBlinker();
            if (mEmulator != null) mEmulator.setCursorBlinkState(true);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopTerminalCursorBlinker();
        mDetached = true;
        mInstalledFrame = mDrawnFrame = null;
        mClosingShiftPx = 0;
        mMokeSearchResult = null;
        mMokeSearchPending = null;
        recordUserViewportAction();
        if (mEmulator != null) mEmulator.detachView(mBindingGeneration);
        mBindingGeneration = NEXT_BINDING.incrementAndGet();
        updateSearchOverlayTranslation();
        mokeCancelScroll();
        removeCallbacks(mMokeSearchRefreshRunnable);
        mMokeSearchRefreshPosted = false;
        removeCallbacks(mShowFloatingToolbar);
        forceStopTextSelection();
        super.onDetachedFromWindow();

        if (mTextSelectionCursorController != null) {
            // Might solve the following exception
            // android.view.WindowLeaked: Activity com.termux.app.TermuxActivity has leaked window android.widget.PopupWindow
            stopTextSelectionMode();

            getViewTreeObserver().removeOnTouchModeChangeListener(mTextSelectionCursorController);
            mTextSelectionCursorController.onDetached();
        }
    }



    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) mokeCancelScroll();
    }

    @Override protected void onFocusChanged(boolean gainFocus, int direction, android.graphics.Rect previous) {
        super.onFocusChanged(gainFocus, direction, previous);
        if (!gainFocus) mokeCancelScroll();
    }

    /**
     * Define functions required for long hold toolbar.
     */
    private final Runnable mShowFloatingToolbar = new Runnable() {
        @RequiresApi(api = Build.VERSION_CODES.M)
        @Override
        public void run() {
            if (getTextSelectionActionMode() != null) {
                getTextSelectionActionMode().hide(0);  // hide off.
            }
        }
    };

    @RequiresApi(api = Build.VERSION_CODES.M)
    private void showFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            int delay = ViewConfiguration.getDoubleTapTimeout();
            postDelayed(mShowFloatingToolbar, delay);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.M)
    void hideFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            removeCallbacks(mShowFloatingToolbar);
            getTextSelectionActionMode().hide(-1);
        }
    }

    public void updateFloatingToolbarVisibility(MotionEvent event) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && getTextSelectionActionMode() != null) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    hideFloatingToolbar();
                    break;
                case MotionEvent.ACTION_UP:  // fall through
                case MotionEvent.ACTION_CANCEL:
                    showFloatingToolbar();
            }
        }
    }

}
