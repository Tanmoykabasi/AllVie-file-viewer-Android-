package com.allvie.app

import android.view.inspector.WindowInspector
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasSetTextAction
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.allvie.app.ui.FullscreenWindowEffect
import com.allvie.app.ui.LocalFullscreenEnabled
import com.allvie.app.ui.components.RenameFileDialog
import org.junit.Rule
import org.junit.Test

class FullscreenDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun renameDialogKeepsFullscreenAndKeyboardUsable() {
        check(compose.activity.packageName == "com.allvie.app.qa")
        compose.runOnUiThread {
            compose.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val visible = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                FullscreenWindowEffect(compose.activity, enabled = true, darkTheme = false)
                CompositionLocalProvider(LocalFullscreenEnabled provides true) {
                    if (visible.value) RenameFileDialog("QA document.txt", onDismiss = { visible.value = false }, onConfirm = {})
                }
            }
        }
        try {
            awaitInsets { insets -> !insets.isVisible(WindowInsetsCompat.Type.statusBars()) && !insets.isVisible(WindowInsetsCompat.Type.navigationBars()) }
            compose.onNode(hasSetTextAction()).performClick().performTextInput(" keyboard")
            compose.waitUntil(5_000) { roots().any { ViewCompat.getRootWindowInsets(it)?.isVisible(WindowInsetsCompat.Type.ime()) == true } }
            compose.runOnIdle {
                val keyboard = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                roots().forEach { root -> keyboard.hideSoftInputFromWindow(root.windowToken, 0) }
            }
            compose.waitUntil(5_000) { roots().none { ViewCompat.getRootWindowInsets(it)?.isVisible(WindowInsetsCompat.Type.ime()) == true } }
            awaitInsets { insets -> !insets.isVisible(WindowInsetsCompat.Type.statusBars()) && !insets.isVisible(WindowInsetsCompat.Type.navigationBars()) }
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            awaitInsets { insets -> !insets.isVisible(WindowInsetsCompat.Type.statusBars()) && !insets.isVisible(WindowInsetsCompat.Type.navigationBars()) }
        } finally {
            compose.runOnIdle { visible.value = false }
        }
    }

    private fun roots() = WindowInspector.getGlobalWindowViews().filter { it.isShown }

    private fun awaitInsets(matches: (WindowInsetsCompat) -> Boolean) {
        try {
            compose.waitUntil(5_000) {
                val windows = roots()
                windows.isNotEmpty() && windows.all { root -> ViewCompat.getRootWindowInsets(root)?.let(matches) == true }
            }
        } catch (failure: Exception) {
            throw AssertionError(roots().joinToString { root ->
                val insets = ViewCompat.getRootWindowInsets(root)
                "${root.layoutParams}: status=${insets?.isVisible(WindowInsetsCompat.Type.statusBars())}, nav=${insets?.isVisible(WindowInsetsCompat.Type.navigationBars())}"
            }, failure)
        }
    }
}
