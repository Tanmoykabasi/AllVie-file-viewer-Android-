package com.allvie.app

import android.content.Intent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextInput
import androidx.core.view.WindowCompat
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test

class FullscreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun settingHidesAndRestoresBarsAndSurvivesRecreation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.allvie.app.qa")
        val scenario = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        lateinit var repository: com.allvie.app.data.preferences.UserPreferencesRepository
        scenario.onActivity { repository = it.preferencesRepository }
        val initial = runBlocking { repository.preferencesFlow.first().fullscreenEnabled }
        runBlocking { repository.setFullscreenEnabled(false) }
        try {
            compose.onNode(hasText("Settings") and hasClickAction()).performClick()
            compose.onNodeWithText("Full screen").assertIsDisplayed()
            compose.onNodeWithTag("fullscreen-switch").performClick()
            compose.waitUntil(5_000) { runBlocking { repository.preferencesFlow.first().fullscreenEnabled } }
            compose.waitForIdle()
            compose.onNodeWithTag("fullscreen-switch").assertIsOn()
            awaitBars(scenario, visible = false)
            compose.onNodeWithText("Files").assertIsDisplayed()
            scenario.recreate()
            compose.waitForIdle()
            compose.onNode(hasText("Settings") and hasClickAction()).performClick()
            compose.onNodeWithTag("fullscreen-switch").assertIsOn()
            awaitBars(scenario, visible = false)
            compose.onNodeWithTag("fullscreen-switch").performClick()
            compose.waitUntil(5_000) { runBlocking { !repository.preferencesFlow.first().fullscreenEnabled } }
            compose.waitForIdle()
            compose.onNodeWithTag("fullscreen-switch").assertIsOff()
            awaitBars(scenario, visible = true)
        } finally {
            runBlocking { repository.setFullscreenEnabled(initial) }
            scenario.close()
        }
    }

    private fun awaitKeyboard(scenario: ActivityScenario<MainActivity>, visible: Boolean) {
        compose.waitUntil(timeoutMillis = 5_000) {
            var matches = false
            scenario.onActivity { activity ->
                matches = ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == visible
            }
            matches
        }
    }

    private fun awaitBars(scenario: ActivityScenario<MainActivity>, visible: Boolean) {
        compose.waitUntil(timeoutMillis = 5_000) {
            var matches = false
            scenario.onActivity { activity ->
                val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                matches = insets != null &&
                    insets.isVisible(WindowInsetsCompat.Type.statusBars()) == visible &&
                    insets.isVisible(WindowInsetsCompat.Type.navigationBars()) == visible
            }
            matches
        }
    }
}
