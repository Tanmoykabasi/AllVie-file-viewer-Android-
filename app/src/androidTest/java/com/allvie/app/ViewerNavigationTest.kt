package com.allvie.app

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.allvie.app.data.repository.PresentationSlideData
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.ViewerDestination
import com.allvie.app.ui.screen.viewer.ViewerScreenContent
import com.allvie.app.ui.screen.viewer.ViewerUiState
import com.allvie.app.ui.screen.viewer.viewerFileFromArguments
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ViewerNavigationTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun docxRemovesHeaderAfterHidingAndRevealsItOnReverseScroll() = assertOfficeHeaderAutoHide("docx")

    @Test fun pptRemovesHeaderAfterHidingAndRevealsItOnReverseScroll() = assertOfficeHeaderAutoHide("ppt")

    @Test fun pptxRemovesHeaderAfterHidingAndRevealsItOnReverseScroll() = assertOfficeHeaderAutoHide("pptx")

    private fun assertOfficeHeaderAutoHide(extension: String) {
        val file = FileItem("content://qa-fixture/AutoHide.$extension", "AutoHide.$extension",
            "application/octet-stream", FileCategory.OFFICE, 0, 0, "QA")
        val isDocument = extension == "docx"
        val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        composeRule.setContent {
            MaterialTheme {
                ViewerScreenContent(
                    state = ViewerUiState(file = file, documentPageCount = if (isDocument) 8 else 0,
                        slides = if (isDocument) emptyList() else List(8) { PresentationSlideData(it, text = "Slide ${it + 1}") }),
                    onBack = {},
                    renderDocumentPageBitmap = { _, _, _, _ -> bitmap },
                    renderPresentationSlideBitmap = { _, _, _ -> bitmap }
                )
            }
        }
        val back = composeRule.onNodeWithContentDescription("Back")
        back.assertIsDisplayed()
        composeRule.onRoot().performTouchInput {
            swipe(Offset(width / 2f, height * .75f), Offset(width / 2f, height * .35f), durationMillis = 600)
        }
        back.assertDoesNotExist()
        composeRule.onRoot().performTouchInput {
            swipe(Offset(width / 2f, height * .4f), Offset(width / 2f, height * .6f), durationMillis = 600)
        }
        back.assertIsDisplayed()
    }

    @Test fun reservedUriAndDisplayNameAreDecodedExactlyOnce() {
        lateinit var controller: NavHostController
        composeRule.setContent {
            controller = rememberNavController()
            NavHost(controller, "files") {
                composable("files") {}
                composable(ViewerDestination.route, arguments = ViewerDestination.arguments) {}
            }
        }
        val file = FileItem("content://provider/document/literal%252F%20a+%23?x=a%26b", "Report%20&+#雪.txt",
            "text/plain", FileCategory.TEXT, 17, 123, "Folder & Imports")
        composeRule.runOnIdle { controller.navigate(ViewerDestination.createRoute(file)) }
        composeRule.runOnIdle {
            val arguments = controller.currentBackStackEntry!!.arguments!!
            val state = SavedStateHandle(arguments.keySet().associateWith { arguments.get(it) })
            val restored = viewerFileFromArguments(state)
            assertEquals(file, restored)
        }
    }
}
