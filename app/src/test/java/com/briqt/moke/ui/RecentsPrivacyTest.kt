package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecentsPrivacyTest {
    class Page : ComponentActivity() {
        var pictured = true
        override fun setRecentsScreenshotEnabled(enabled: Boolean) { pictured = enabled }
    }

    @Test fun onlyASecretInPlainViewKeepsThePageOutOfRecents() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        var password by mutableStateOf("")
        var revealed by mutableStateOf(false)
        var imported by mutableStateOf("")
        var layer by mutableStateOf(false)
        val controller = Robolectric.buildActivity(Page::class.java).setup()
        val page = controller.get()
        val secret = KeyboardOptions(keyboardType = KeyboardType.Password)
        fun expect(pictured: Boolean, change: () -> Unit) {
            change()
            repeat(4) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            }
            assertEquals(pictured, page.pictured)
            // The user's own screenshots are not affected.
            assertEquals(0, page.window.attributes.flags and FLAG_SECURE)
        }
        try {
            page.setContent {
                MokeTheme {
                    Column {
                        FormTextField("root", {}, "user")
                        FormTextField(password, {}, "password", keyboardOptions = secret,
                            visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation())
                        if (layer) FullScreenLayer { FormTextField(imported, {}, "key", keyboardOptions = secret) }
                    }
                }
            }
            expect(true) {}
            expect(true) { revealed = true }
            expect(false) { password = "sample" }
            expect(false) { layer = true; imported = "sample" }
            // One of two is gone, by hiding it or by leaving its page.
            expect(false) { revealed = false }
            expect(false) { revealed = true }
            expect(false) { layer = false }
            expect(true) { revealed = false }
            expect(false) { layer = true }
            expect(true) { layer = false }
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    @Test fun beforeAndroid13TheWindowRefusesScreenshotsUntilTheLastSecretIsGone() {
        val controller = Robolectric.buildActivity(Page::class.java).setup()
        val window = controller.get().window
        for ((on, expected) in listOf(true to FLAG_SECURE, true to FLAG_SECURE, false to FLAG_SECURE, false to 0, true to FLAG_SECURE, false to 0)) {
            window.refuseScreenshots(on)
            assertEquals(expected, window.attributes.flags and FLAG_SECURE)
        }
        controller.pause().stop().destroy()
    }
}
