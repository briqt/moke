// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#include <ghostty/vt.h>
#include <stdlib.h>

enum { QUERY_PREFIX_CAP = 256 };

// Keep the upstream tagged unions and type-dependent getters on the C side.
typedef void (*Emit)(void *, unsigned, const uint8_t *, size_t);
typedef struct {
    GhosttyTerminal term;
    GhosttyRenderState render;
    GhosttyRenderStateRowIterator iterator;
    GhosttyTrackedGridRef mark;
    GhosttySizeReportSize size;
    Emit emit;
    bool primary_query;
    bool primary_only, local_reset;
    uint32_t observed;
    uint8_t preferred_cursor;
    uint64_t input_revision, encoding_revision, layout_revision;
    void *sink; // Borrowed only for the duration of a mutating call.
} Vt;

extern void moke_vt_set_cursor_shape(GhosttyTerminal, uint8_t);
extern uint32_t moke_vt_input_snapshot(GhosttyTerminal);
extern void moke_vt_set_observer(GhosttyTerminal, void *, void (*)(void *, uint8_t, uint16_t, uint32_t));

// One observer drives both frame revisions and the ordered mutation stream.
// Local reset uses several private control sequences but is one atomic action.
static void emit_colors(Vt *v) {
    GhosttyColorRgb colors[259] = {0};
    GhosttyResult cursor = ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_COLOR_CURSOR, colors+258);
    if ((cursor != GHOSTTY_SUCCESS && cursor != GHOSTTY_NO_VALUE) ||
        ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_COLOR_PALETTE, colors) ||
        ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_COLOR_FOREGROUND, colors+256) ||
        ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_COLOR_BACKGROUND, colors+257)) {
        v->emit(v->sink, 7, NULL, 0);
        return;
    }
    v->emit(v->sink, 6, (const uint8_t *)colors, sizeof(colors));
}

void vt_set_cursor_shape(Vt *v, uint8_t shape) {
    v->preferred_cursor = shape;
    moke_vt_set_cursor_shape(v->term, shape);
}

// How the wheel is reported, in seven bits: the encoding, and whether the mouse
// mode has one. Modes 1000, 1002 and 1003 report it alike.
static uint32_t wheel_state(uint32_t now) {
    const uint32_t mouse = (now >> 12) & 7; // 1 is mode 9, without a wheel.
    return ((now >> 12) & 0x70) | (mouse > 2 ? 2 : mouse);
}

static void frame_change(void *data, uint8_t operation, uint16_t id, uint32_t value) {
    Vt *v = data;
    if (v->local_reset) return;
    uint32_t now = moke_vt_input_snapshot(v->term);
    uint32_t changed = now ^ v->observed;
    v->observed = now;
    bool reset = operation == 3 || operation == 7 || operation == 8;
    // Restore at the execution point. A later DECSCUSR in this same
    // write must still win, including an explicit reset to block.
    if (reset) moke_vt_set_cursor_shape(v->term, v->preferred_cursor);
    // Application cursor/keypad, focus, alternate scroll and screen, then the
    // mouse enums.
    const uint32_t routing = 0x8f, mouse = 0x77000;
    if (reset || (changed & routing)) v->input_revision++;
    if (reset || (changed & (routing | mouse | (1u << 4)))) v->encoding_revision++;
    if (reset || (changed & (1u << 7))) v->layout_revision++;
    if (!v->sink) return;
    uint8_t event[] = {operation, id, id >> 8, value != 0, changed, changed >> 8,
                       changed >> 16, now, now >> 8, now >> 16};
    v->emit(v->sink, 5, event, sizeof(event));
    if (reset || operation == 6) emit_colors(v);
}

uint32_t vt_input_state(Vt *v) { return moke_vt_input_snapshot(v->term); }

void vt_frame_revisions(Vt *v, uint64_t *out) {
    // Programs set their mouse modes again now and then, and tmux takes the mouse
    // off first for each new size. A scroll under way has to outlive that, so
    // the mouse counts by what it is and not by how often it changed.
    out[0] = v->input_revision << 8 | wheel_state(v->observed);
    out[1] = v->encoding_revision;
    out[2] = v->layout_revision;
}

static void reply(GhosttyTerminal t, void *data, const uint8_t *p, size_t n) {
    (void)t;
    Vt *v = data;
    if (v->sink) v->emit(v->sink, v->primary_query ? 4 : 0, p, n);
}

static void bell(GhosttyTerminal t, void *data) {
    (void)t;
    Vt *v = data;
    if (v->sink) v->emit(v->sink, 1, NULL, 0);
}

static void title(GhosttyTerminal t, void *data) {
    Vt *v = data;
    GhosttyString s;
    if (v->sink && !ghostty_terminal_get(t, GHOSTTY_TERMINAL_DATA_TITLE, &s))
        v->emit(v->sink, 2, s.ptr, s.len);
}

static void reset(GhosttyTerminal t, void *data) {
    (void)t;
    Vt *v = data;
    frame_change(v, 7, 0, 0);
}

static bool size_report(GhosttyTerminal t, void *data, GhosttySizeReportSize *out) {
    (void)t;
    *out = ((Vt *)data)->size;
    return true;
}

void vt_free(Vt *v) {
    if (!v) return;
    if (v->mark) ghostty_tracked_grid_ref_free(v->mark);
    ghostty_render_state_row_iterator_free(v->iterator);
    ghostty_render_state_free(v->render);
    ghostty_terminal_free(v->term);
    free(v);
}

#define SET(k, val) ghostty_terminal_set(v->term, GHOSTTY_TERMINAL_OPT_##k, val)
#define GET(k, ptr) ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_##k, ptr)

// Both new and restored terminals need fresh render handles and callbacks.
// Nothing borrowed from a previous owner may be retained by a decoded grid.
static Vt *attach(GhosttyTerminal term, size_t history, Emit emit) {
    Vt *v = calloc(1, sizeof(*v));
    if (!v) {
        ghostty_terminal_free(term);
        return NULL;
    }
    v->term = term;
    v->emit = emit;
    size_t prefix_cap = QUERY_PREFIX_CAP;
    size_t bytes = history ? SIZE_MAX : 0;
    if (ghostty_render_state_new(NULL, &v->render) ||
        ghostty_render_state_row_iterator_new(NULL, &v->iterator) ||
        SET(CONTINUATION_MAX_BYTES, &prefix_cap) ||
        SET(USERDATA, v) || SET(WRITE_PTY, reply) || SET(BELL, bell) ||
        SET(TITLE_CHANGED, title) || SET(RESET, reset) || SET(SIZE, size_report) ||
        SET(SCROLLBACK_MAX_LINES, &history) || SET(SCROLLBACK_MAX_BYTES, &bytes)) {
        vt_free(v);
        return NULL;
    }
    return v;
}

static void observe(Vt *v) {
    v->observed = moke_vt_input_snapshot(v->term);
    moke_vt_set_observer(v->term, v, frame_change);
}

Vt *vt_new(uint16_t cols, uint16_t rows, size_t history, Emit emit) {
    GhosttyTerminal term = NULL;
    if (ghostty_terminal_new(NULL, &term, cols, rows)) return NULL;
    Vt *v = attach(term, history, emit);
    if (!v) return NULL;
    GhosttyTerminalModeConfig cluster = {GHOSTTY_MODE_GRAPHEME_CLUSTER, false};
    GhosttyTerminalModeConfig scroll = {GHOSTTY_MODE_MOUSE_ALTERNATE_SCROLL, false};
    GhosttyColorRgb light = {255,255,255}, dark = {0,0,0};
    if (SET(COLOR_FOREGROUND, &light) || SET(COLOR_BACKGROUND, &dark) ||
        SET(COLOR_CURSOR, &light) || SET(MODE_DEFAULT, &scroll) || SET(MODE_DEFAULT, &cluster)) {
        vt_free(v);
        return NULL;
    }
    observe(v);
    return v;
}

bool vt_ground(Vt *v) {
    bool ground;
    size_t pending;
    return !GET(VT_GROUND, &ground) && ground &&
           !ghostty_terminal_continuation_buf(v->term, NULL, 0, &pending) && !pending;
}

// The row of the cursor. Unlike vt_view this copies nothing else, so it may
// follow each write.
bool vt_cursor_row(Vt *v, uint16_t *y) { return !GET(CURSOR_Y, y); }

// Whether a program still says that it updates the screen.
bool vt_updates(Vt *v) {
    GhosttyTerminalModeConfig mode = {ghostty_mode_new(2026, false), false};
    return !GET(MODE, &mode) && mode.value;
}

bool vt_checkpoint(Vt *v, uint8_t *buf, size_t len, size_t *written) {
    if (!vt_ground(v)) return false;
    GhosttyResult result = ghostty_snapshot_encode_buf(v->term, buf, len, written);
    return result == (buf ? GHOSTTY_SUCCESS : GHOSTTY_OUT_OF_SPACE);
}

Vt *vt_restore(const uint8_t *buf, size_t len, Emit emit) {
    GhosttySnapshotDecoder decoder = NULL;
    GhosttyTerminal term = NULL;
    size_t none = 0;
    if (ghostty_snapshot_decoder_new_buf(NULL, &decoder, buf, len)) return NULL;
    bool failed = ghostty_snapshot_decoder_set(decoder,
        GHOSTTY_SNAPSHOT_DECODER_OPT_MAX_CONTINUATION_BYTES, &none) ||
        ghostty_snapshot_decoder_decode(decoder, &term);
    ghostty_snapshot_decoder_free(decoder);
    if (failed) return NULL;
    Vt *v = attach(term, 0, emit);
    if (!v) return NULL;
    if (GET(COLS, &v->size.columns) || GET(ROWS, &v->size.rows)) {
        vt_free(v);
        return NULL;
    }
    v->size.cell_width = v->size.cell_height = 1;
    v->primary_only = true;
    observe(v);
    return v;
}

bool vt_limit(Vt *v, size_t history) {
    size_t bytes = history ? SIZE_MAX : 0;
    return !SET(SCROLLBACK_MAX_LINES, &history) && !SET(SCROLLBACK_MAX_BYTES, &bytes);
}

bool vt_resize(Vt *v, void *sink, uint16_t cols, uint16_t rows, uint32_t w, uint32_t h) {
    v->size = (GhosttySizeReportSize){rows, cols, w, h};
    v->sink = sink;
    GhosttyResult rc = ghostty_terminal_resize(v->term, cols, rows, w, h);
    v->sink = NULL;
    return rc == GHOSTTY_SUCCESS;
}

// ESC Z and primary CSI queries produce identical reports. Only mark a
// recognized CSI final with an omitted or zero first parameter.
static bool primary_query(Vt *v) {
    uint8_t seq[QUERY_PREFIX_CAP];
    size_t len;
    if (ghostty_terminal_continuation_buf(v->term, seq, sizeof(seq), &len) ||
        len < 2 || seq[0] != 0x1b || seq[1] != '[') return false;
    for (size_t i = 2; i < len && seq[i] != ';'; i++) {
        if (seq[i] >= 0x20 && seq[i] != 0x7f && seq[i] != '0') return false;
    }
    return true;
}

void vt_complete(Vt *v, void *sink, const uint8_t *p, size_t n) {
    v->sink = sink;
    ghostty_terminal_vt_write(v->term, p, n);
    v->sink = NULL;
}

void vt_local_reset(Vt *v, void *sink, const uint8_t *p, size_t n) {
    v->local_reset = true;
    ghostty_terminal_vt_write(v->term, p, n);
    v->local_reset = false;
    v->sink = sink;
    frame_change(v, 8, 0, 0);
    v->sink = NULL;
}

// Whether a taller or reflowed grid may take rows back out of history.
bool vt_pull_history(Vt *v, bool enabled) {
    return !SET(RESIZE_PULL_SCROLLBACK, &enabled);
}

void vt_primary_only(Vt *v, bool enabled) {
    v->primary_only = enabled;
}

// A screen-synchronizing transport keeps its local history on the primary
// grid. Remove only the switch parameters, preserving other mode changes.
static bool filter_screen_switch(Vt *v, void *sink, uint8_t final) {
    uint8_t seq[QUERY_PREFIX_CAP];
    size_t len;
    if (ghostty_terminal_continuation_buf(v->term, seq, sizeof(seq), &len) ||
        len < 4 || seq[0] != 27 || seq[1] != '[' || seq[2] != '?') return false;
    uint8_t kept[QUERY_PREFIX_CAP + 2] = {24, 27, '[', '?'};
    size_t count = 4;
    bool removed = false;
    for (size_t i = 3; i < len;) {
        size_t start = i;
        unsigned mode = 0;
        while (i < len && seq[i] >= '0' && seq[i] <= '9') {
            mode = mode * 10 + (seq[i++] - '0');
            if (mode > 65535) return false;
        }
        if (i == start || (i < len && seq[i] != ';')) return false;
        if (mode == 47 || mode == 1047 || mode == 1049) {
            removed = true;
        } else {
            if (count > 4) kept[count++] = ';';
            while (start < i) kept[count++] = seq[start++];
        }
        i++;
    }
    if (!removed) return false;
    if (count == 4) count = 1;
    else kept[count++] = final;
    vt_complete(v, sink, kept, count);
    return true;
}

// The parser identifies split OSC and DCS introducers. Cancel OSC before
// the payload reaches it. DCS stays with the parser for normal processing.
int vt_write(Vt *v, void *sink, const uint8_t *p, size_t n, size_t *used) {
    // Isolate a possible DA final. Keep ordinary text in the batched path.
    // OSC can stop the write early. Bound lookahead on OSC-heavy streams.
    if (n > 4096) n = 4096;
    uint32_t boundaries = 0;
    // The bytes that are looked at below. Any other one passes in a single step.
    static const bool marked[256] = {[']'] = 1, [0x9d] = 1, ['P'] = 1, [0x90] = 1,
        ['h'] = 1, ['l'] = 1, ['r'] = 1, ['c'] = 1, ['J'] = 1};
    for (size_t i = 0; i < n; i++) {
        if (!marked[p[i]]) continue;
        // Include split ESC introducers and both single-byte forms. If
        // neither string can start, use the ordinary streaming decoder.
        if (p[i] == ']' || p[i] == 0x9d) boundaries |= GHOSTTY_TERMINAL_BOUNDARY_OSC_START;
        if (p[i] == 'P' || p[i] == 0x90) boundaries |= GHOSTTY_TERMINAL_BOUNDARY_DCS_START;
        // Stop at a possible switch final so a tracked row never measures
        // movement on a different grid. The observer decides if it switched.
        const bool screen_mode = p[i] == 'h' || p[i] == 'l' || p[i] == 'r';
        const bool erase = p[i] == 'J';
        if (p[i] != 'c' && !screen_mode && !erase) continue;
        if (erase && i > 0) {
            // Stop after a possible clear of the history, before more output fills it again.
            if (p[i - 1] != '3' && p[i - 1] > 0x1f && p[i - 1] != 0x7f) continue;
            n = i + 1;
            break;
        }
        if (i == 0) {
            bool ground;
            if (GET(VT_GROUND, &ground)) return -1;
            if (!ground) {
                n = 1;
                if (erase) break;
                if (v->primary_only && screen_mode && filter_screen_switch(v, sink, p[i])) {
                    *used = 1;
                    return 0;
                }
                v->primary_query = !screen_mode && primary_query(v);
                break;
            }
        } else {
            const uint8_t prev = p[i - 1];
            if (prev <= 0x1f || prev == 0x7f || prev == '[' || prev == ';' ||
                (prev >= '0' && prev <= '9')) {
                n = i;
                break;
            }
        }
    }
    if (!boundaries) {
        vt_complete(v, sink, p, n);
        v->primary_query = false;
        *used = n;
        return 0;
    }
    GhosttyTerminalWriteStop stop = GHOSTTY_INIT_SIZED(GhosttyTerminalWriteStop);
    v->sink = sink;
    GhosttyResult rc = ghostty_terminal_vt_write_until(v->term, p, n,
        boundaries, &stop);
    v->primary_query = false;
    v->sink = NULL;
    *used = stop.consumed;
    if (rc == GHOSTTY_NO_VALUE) return 0;
    if (rc != GHOSTTY_SUCCESS) return -1;
    if (stop.reached & GHOSTTY_TERMINAL_BOUNDARY_OSC_START) {
        ghostty_terminal_vt_write(v->term, (const uint8_t *)"\030", 1);
        return stop.introducer == GHOSTTY_TERMINAL_STRING_INTRODUCER_ESC ? 1 : 3;
    }
    return stop.introducer == GHOSTTY_TERMINAL_STRING_INTRODUCER_ESC ? 2 : 0;
}

bool vt_screen(Vt *v, size_t *history, bool *alternate) {
    bool failed;
    GhosttyTerminalScreen screen;
    if (GET(VT_PROCESSING_ERROR, &failed) || failed ||
        GET(SCROLLBACK_ROWS, history) || GET(ACTIVE_SCREEN, &screen)) return false;
    *alternate = screen == GHOSTTY_TERMINAL_SCREEN_ALTERNATE;
    return true;
}

// Keep one tracked handle for scrolling. Reposition it relative to the
// active grid instead of walking the history and allocating it per write.
bool vt_mark_row(Vt *v, uint16_t row) {
    GhosttyPoint top = {.tag = GHOSTTY_POINT_TAG_ACTIVE};
    top.value.coordinate.y = row;
    if (v->mark) return !ghostty_tracked_grid_ref_set(v->mark, v->term, top);
    return !ghostty_terminal_grid_ref_track(v->term, top, &v->mark);
}

bool vt_mark_y(Vt *v, uint32_t *y) {
    GhosttyPointCoordinate pos;
    if (!v->mark || ghostty_tracked_grid_ref_point(v->mark, GHOSTTY_POINT_TAG_SCREEN, &pos)) return false;
    *y = pos.y;
    return true;
}

GhosttyTrackedGridRef vt_directory_mark(Vt *v) {
    GhosttyPoint p = {.tag = GHOSTTY_POINT_TAG_ACTIVE};
    GhosttyTrackedGridRef ref = NULL;
    uint16_t y;
    if (GET(CURSOR_Y, &y)) return NULL;
    p.value.coordinate.y = y;
    if (ghostty_terminal_grid_ref_track(v->term, p, &ref)) return NULL;
    return ref;
}

static GhosttyPoint point(uint16_t x, uint32_t y) {
    return (GhosttyPoint){.tag = GHOSTTY_POINT_TAG_SCREEN,
                          .value.coordinate = {.x = x, .y = y}};
}

GhosttyTrackedGridRef vt_track(Vt *v, uint16_t x, uint32_t y) {
    GhosttyTrackedGridRef ref = NULL;
    if (ghostty_terminal_grid_ref_track(v->term, point(x, y), &ref)) return NULL;
    return ref;
}

bool vt_resolve(GhosttyTrackedGridRef ref, uint16_t *x, uint32_t *y) {
    GhosttyPointCoordinate pos;
    if (ghostty_tracked_grid_ref_point(ref, GHOSTTY_POINT_TAG_SCREEN, &pos)) return false;
    *x = pos.x;
    *y = pos.y;
    return true;
}

typedef struct {
    uint16_t x, y;
    uint8_t shape, visible, pending, keyboard, blinking;
    uint8_t colors[259][3];
    uint8_t modes[10];
} View;

bool vt_view(Vt *v, View *out) {
    GhosttyCursorStyle shape;
    bool visible, pending, blinking;
    if (ghostty_render_state_update(v->render, v->term) ||
        ghostty_render_state_get(v->render, GHOSTTY_RENDER_STATE_DATA_CURSOR_VISUAL_STYLE, &shape) ||
        ghostty_render_state_get(v->render, GHOSTTY_RENDER_STATE_DATA_CURSOR_BLINKING, &blinking) ||
        GET(CURSOR_X, &out->x) || GET(CURSOR_Y, &out->y) ||
        GET(CURSOR_VISIBLE, &visible) || GET(CURSOR_PENDING_WRAP, &pending) ||
        GET(KITTY_KEYBOARD_FLAGS, &out->keyboard) || GET(COLOR_PALETTE, out->colors))
        return false;
    out->visible = visible;
    out->blinking = blinking;
    out->pending = pending;
    out->shape = shape;
    if (GET(COLOR_FOREGROUND, out->colors[256])) return false;
    if (GET(COLOR_BACKGROUND, out->colors[257])) return false;
    GhosttyResult color = GET(COLOR_CURSOR, out->colors[258]);
    if (color != GHOSTTY_SUCCESS && color != GHOSTTY_NO_VALUE) return false;
    const uint16_t modes[] = {1, 66, 1000, 1002, 1003, 1006, 1007, 2004, 2027, 5};
    for (size_t i = 0; i < sizeof(out->modes); i++) {
        GhosttyTerminalModeConfig mode = {ghostty_mode_new(modes[i], false), false};
        if (GET(MODE, &mode)) return false;
        out->modes[i] = mode.value;
    }
    uint32_t state = moke_vt_input_snapshot(v->term);
    unsigned mouse = (state >> 12) & 7;
    out->modes[2] = mouse != 0;
    out->modes[3] = mouse == 3;
    out->modes[4] = mouse == 4;
    out->modes[5] = ((state >> 16) & 7) == 2;
    return true;
}

// Copy only stable identifiers and flags. Iterator views are borrowed
// from the last render update and must be rebound before each use.
typedef struct {
    GhosttyRenderStateRowId id;
    uint8_t dirty, wrapped, padded;
} RowStamp;

bool vt_stamps(Vt *v, uint16_t first, RowStamp *out, size_t count) {
    GhosttyRenderStateDirty dirty;
    uint16_t cols;
    if (GET(COLS, &cols) || !cols ||
        ghostty_render_state_get(v->render, GHOSTTY_RENDER_STATE_DATA_DIRTY, &dirty) ||
        ghostty_render_state_get(v->render, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &v->iterator))
        return false;
    for (size_t i = 0; i < first; i++)
        if (!ghostty_render_state_row_iterator_next(v->iterator)) return false;
    for (size_t i = 0; i < count; i++) {
        bool changed;
        if (!ghostty_render_state_row_iterator_next(v->iterator) ||
            ghostty_render_state_row_get(v->iterator, GHOSTTY_RENDER_STATE_ROW_DATA_ID, &out[i].id) ||
            ghostty_render_state_row_get(v->iterator, GHOSTTY_RENDER_STATE_ROW_DATA_DIRTY, &changed))
            return false;
        out[i].dirty = changed || dirty == GHOSTTY_RENDER_STATE_DIRTY_FULL;
        // Wrap and trailing padding can change without a visual dirty
        // signal. Read both from the last column of the live grid.
        GhosttyPoint pos = {.tag = GHOSTTY_POINT_TAG_ACTIVE};
        pos.value.coordinate.x = cols - 1;
        pos.value.coordinate.y = first + i;
        GhosttyGridRef ref;
        GhosttyRow row;
        GhosttyCell cell;
        GhosttyCellWide wide;
        bool wrapped;
        if (ghostty_terminal_grid_ref(v->term, pos, &ref) ||
            ghostty_grid_ref_row(&ref, &row) ||
            ghostty_row_get(row, GHOSTTY_ROW_DATA_WRAP, &wrapped) ||
            ghostty_grid_ref_cell(&ref, &cell) ||
            ghostty_cell_get(cell, GHOSTTY_CELL_DATA_WIDE, &wide)) return false;
        out[i].wrapped = wrapped;
        out[i].padded = wide == GHOSTTY_CELL_WIDE_SPACER_HEAD;
    }
    return true;
}

bool vt_clean(Vt *v) {
    return !ghostty_render_state_clean(v->render);
}

bool vt_palette(Vt *v, const uint8_t colors[259][3]) {
    return !SET(COLOR_PALETTE, colors) && !SET(COLOR_FOREGROUND, colors[256]) &&
           !SET(COLOR_BACKGROUND, colors[257]) && !SET(COLOR_CURSOR, colors[258]);
}

static int32_t color(GhosttyStyleColor c) {
    if (c.tag == GHOSTTY_STYLE_COLOR_PALETTE) return c.value.palette;
    if (c.tag != GHOSTTY_STYLE_COLOR_RGB) return -1;
    GhosttyColorRgb rgb = c.value.rgb;
    return 0x1000000 | (rgb.r << 16) | (rgb.g << 8) | rgb.b;
}

typedef struct {
    int32_t fg, bg, underline;
    uint16_t flags;
    uint8_t wide, wrap, protected_cell;
    size_t chars, uri;
} Cell;

bool vt_pen(Vt *v, Cell *out) {
    GhosttyStyle style;
    if (GET(CURSOR_SGR_STYLE, &style)) return false;
    out->fg = color(style.fg_color);
    out->bg = color(style.bg_color);
    out->underline = color(style.underline_color);
    out->flags = style.flags;
    return true;
}

// Whether any cell of a row of the screen has text from x on, and where the
// first one is. Rows count from the top of the screen, as it is near.
bool vt_text(Vt *v, uint16_t *x, uint16_t y, uint16_t end) {
    for (; *x < end; ++*x) {
        GhosttyPoint at = {.tag = GHOSTTY_POINT_TAG_ACTIVE};
        at.value.coordinate.x = *x;
        at.value.coordinate.y = y;
        GhosttyGridRef ref;
        GhosttyCell cell;
        bool text = false;
        if (ghostty_terminal_grid_ref(v->term, at, &ref) || ghostty_grid_ref_cell(&ref, &cell) ||
            ghostty_cell_get(cell, GHOSTTY_CELL_DATA_HAS_TEXT, &text)) return false;
        if (text) return true;
    }
    return false;
}

// No grid reference survives the call. An insufficient buffer returns its
// required length without exposing a partial cluster or truncated URI.
int vt_cell(Vt *v, uint16_t x, uint32_t y, Cell *out,
            uint32_t *chars, size_t cap, uint8_t *uri, size_t bytes) {
    GhosttyGridRef ref;
    GhosttyRow row;
    GhosttyCell cell;
    GhosttyStyle style;
    GhosttyCellWide wide;
    GhosttyCellContentTag tag;
    bool wrap = false, protected_cell;
    if (ghostty_terminal_grid_ref(v->term, point(x, y), &ref) ||
        ghostty_grid_ref_cell(&ref, &cell) || ghostty_grid_ref_style(&ref, &style) ||
        ghostty_cell_get(cell, GHOSTTY_CELL_DATA_WIDE, &wide) ||
        ghostty_cell_get(cell, GHOSTTY_CELL_DATA_PROTECTED, &protected_cell) ||
        ghostty_cell_get(cell, GHOSTTY_CELL_DATA_CONTENT_TAG, &tag)) return -1;
    if (x == 0 && (ghostty_grid_ref_row(&ref, &row) ||
                   ghostty_row_get(row, GHOSTTY_ROW_DATA_WRAP, &wrap))) return -1;
    if (tag == GHOSTTY_CELL_CONTENT_BG_COLOR_PALETTE) {
        style.bg_color.tag = GHOSTTY_STYLE_COLOR_PALETTE;
        if (ghostty_cell_get(cell, GHOSTTY_CELL_DATA_COLOR_PALETTE, &style.bg_color.value.palette)) return -1;
    } else if (tag == GHOSTTY_CELL_CONTENT_BG_COLOR_RGB) {
        style.bg_color.tag = GHOSTTY_STYLE_COLOR_RGB;
        if (ghostty_cell_get(cell, GHOSTTY_CELL_DATA_COLOR_RGB, &style.bg_color.value.rgb)) return -1;
    }
    out->fg = color(style.fg_color);
    out->bg = color(style.bg_color);
    out->underline = color(style.underline_color);
    out->flags = style.flags;
    out->wide = wide;
    out->wrap = wrap;
    out->protected_cell = protected_cell;
    GhosttyResult a = ghostty_grid_ref_graphemes(&ref, chars, cap, &out->chars);
    GhosttyResult b = GHOSTTY_SUCCESS;
    if (uri) {
        b = ghostty_grid_ref_hyperlink_uri(&ref, uri, bytes, &out->uri);
        if (!b && !out->uri) {
            bool linked;
            if (ghostty_cell_get(cell, GHOSTTY_CELL_DATA_HAS_HYPERLINK, &linked)) return -1;
            if (linked) {
                out->uri = 1;
                if (bytes) uri[0] = 0xff;
                else b = GHOSTTY_OUT_OF_SPACE;
            }
        }
    }
    if ((a && a != GHOSTTY_OUT_OF_SPACE) || (b && b != GHOSTTY_OUT_OF_SPACE)) return -1;
    return a || b;
}

#ifdef VT_REPLAY
GhosttyTerminal vt_probe_terminal(Vt *v) { return v->term; }
#endif
