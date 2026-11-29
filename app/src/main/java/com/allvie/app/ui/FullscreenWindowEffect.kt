package com.allvie.app.ui

import android.app.Activity
import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

internal val LocalFullscreenEnabled = staticCompositionLocalOf { false }

@Composable
internal fun FullscreenDialogEffect(darkTheme: Boolean) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    val enabled = LocalFullscreenEnabled.current
    DisposableEffect(window, enabled) {
        WindowCompat.setDecorFitsSystemWindows(window, !enabled)
        onDispose { }
    }
    FullscreenWindowEffect(window, enabled, darkTheme)
}

@Composable
internal fun FullscreenWindowEffect(activity: Activity, enabled: Boolean, darkTheme: Boolean) {
    FullscreenWindowEffect(activity.window, enabled, darkTheme)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FullscreenWindowEffect(window: Window, enabled: Boolean, darkTheme: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val keyboardVisible = WindowInsets.isImeVisible
    val latestEnabled = rememberUpdatedState(enabled)
    val latestDarkTheme = rememberUpdatedState(darkTheme)

    fun applyPolicy() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.isAppearanceLightStatusBars = !latestDarkTheme.value
        controller.isAppearanceLightNavigationBars = !latestDarkTheme.value
        if (latestEnabled.value) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    LaunchedEffect(enabled, darkTheme) { applyPolicy() }
    LaunchedEffect(keyboardVisible) {
        if (!keyboardVisible) applyPolicy()
    }
    DisposableEffect(window, lifecycle) {
        val decor = window.decorView
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) applyPolicy()
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) applyPolicy()
        }
        decor.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        lifecycle.addObserver(observer)
        onDispose {
            if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            lifecycle.removeObserver(observer)
        }
    }
}
