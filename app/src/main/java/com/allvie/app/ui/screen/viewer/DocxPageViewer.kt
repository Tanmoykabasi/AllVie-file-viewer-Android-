package com.allvie.app.ui.screen.viewer

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.allvie.app.ui.theme.allVieOutlineColor
import com.allvie.app.ui.theme.allViePanelColor
import kotlinx.coroutines.delay

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DocxPageViewer(
    pageCount: Int,
    currentPage: Int,
    renderPageBitmap: suspend (Int, Int, Int, Boolean) -> Bitmap?,
    preloadPages: (Int, Int, Int, Int, Boolean) -> Unit,
    onPageChange: (Int) -> Unit,
    onClose: () -> Unit
) {
    if (pageCount <= 0) return

    val safePage = currentPage.coerceIn(0, pageCount - 1)
    val orientation = LocalConfiguration.current.orientation
    val pagerState = rememberPagerState(initialPage = safePage, pageCount = { pageCount })
    var indicatorVisible by rememberSaveable { mutableStateOf(true) }
    var indicatorToken by rememberSaveable { mutableIntStateOf(0) }
    var zoomResetToken by rememberSaveable { mutableIntStateOf(0) }
    var activePageZoom by remember(pagerState.currentPage) { mutableStateOf(1f) }

    fun showIndicator() {
        indicatorVisible = true
        indicatorToken += 1
    }

    BackHandler(onBack = onClose)

    LaunchedEffect(currentPage, pageCount) {
        if (pagerState.currentPage != safePage) {
            pagerState.scrollToPage(safePage)
        }
    }

    LaunchedEffect(pagerState.currentPage, orientation, pageCount) {
        zoomResetToken += 1
        val page = pagerState.currentPage.coerceIn(0, pageCount - 1)
        onPageChange(page)
        preloadPages(page, pageCount, DOCX_RENDER_WIDTH, DOCX_RENDER_HEIGHT, false)
        showIndicator()
    }

    LaunchedEffect(pagerState.isScrollInProgress) {
        if (pagerState.isScrollInProgress) zoomResetToken += 1
    }

    LaunchedEffect(indicatorVisible, indicatorToken) {
        if (indicatorVisible) {
            delay(3_000)
            indicatorVisible = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.88f))
            .testTag("docx-page-viewer")
            .semantics { paneTitle = "Document page viewer" }
            .pointerInput(pageCount) { detectTapGestures { showIndicator() } }
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            userScrollEnabled = activePageZoom <= 1.01f
        ) { page ->
            ZoomableOfficePage(
                pageIndex = page,
                resetKey = zoomResetToken,
                renderPageBitmap = {
                    renderPageBitmap(it, DOCX_RENDER_WIDTH, DOCX_RENDER_HEIGHT, false)
                        ?.takeUnless { bitmap -> bitmap.isRecycled }
                },
                fallbackAspect = DOCX_RENDER_WIDTH.toFloat() / DOCX_RENDER_HEIGHT,
                contentDescription = "Document page ${page + 1} of $pageCount",
                failureText = "Unable to render page ${page + 1}",
                panInAllDirections = true,
                onZoomChange = { next ->
                    if (page == pagerState.currentPage) activePageZoom = next
                },
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .testTag("docx-zoom-page-$page")
            )
        }

        if (indicatorVisible) {
            Surface(
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
                shape = RoundedCornerShape(99.dp),
                color = allViePanelColor(alphaLight = 0.9f, alphaDark = 0.96f),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, allVieOutlineColor(alphaLight = 0.16f, alphaDark = 0.28f)),
                tonalElevation = 2.dp,
                shadowElevation = 6.dp
            ) {
                Text(
                    text = "Page ${pagerState.currentPage.coerceIn(0, pageCount - 1) + 1} / $pageCount",
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        IconButton(
            onClick = onClose,
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close page viewer",
                tint = Color.White
            )
        }
    }
}
