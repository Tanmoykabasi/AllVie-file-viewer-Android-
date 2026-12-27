package com.allvie.app

import android.content.Intent
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class FileTabNavigationLayoutTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun recentsCollectionReachesBottomNavigation() = assertCollectionReachesTab("Recents", "recents-collection")

    @Test
    fun bookmarksCollectionReachesBottomNavigation() = assertCollectionReachesTab("Bookmarks", "bookmarks-collection")

    private fun assertCollectionReachesTab(tab: String, collectionTag: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.allvie.app.qa")
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val tabItem = compose.onNode(hasText(tab) and hasClickAction())
            tabItem.performClick()
            compose.waitForIdle()
            val collection = compose.onNodeWithTag(collectionTag).assertIsDisplayed().fetchSemanticsNode()
            assertEquals(
                "$tab collection must meet the bottom navigation boundary",
                tabItem.fetchSemanticsNode().boundsInRoot.top,
                collection.boundsInRoot.bottom,
                1f
            )
        }
    }
}
