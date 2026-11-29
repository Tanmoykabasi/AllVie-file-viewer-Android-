package com.allvie.app.ui.screen.viewer

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ZoomableOfficePage(
    pageIndex: Int,
    resetKey: Int,
    renderPageBitmap: suspend (Int) -> Bitmap?,
    fallbackAspect: Float,
    contentDescription: String?,
    failureText: String,
    panInAllDirections: Boolean = false,
    onZoomChange: (Float) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var bitmap by remember(pageIndex) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(pageIndex) { mutableStateOf(false) }
    var zoom by rememberSaveable(pageIndex) { mutableStateOf(1f) }
    var panX by rememberSaveable(pageIndex) { mutableStateOf(0f) }
    var panY by rememberSaveable(pageIndex) { mutableStateOf(0f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val currentZoomChange by rememberUpdatedState(onZoomChange)

    LaunchedEffect(pageIndex, zoom) {
        currentZoomChange(zoom)
    }

    LaunchedEffect(pageIndex) {
        bitmap = null
        failed = false
        bitmap = withContext(Dispatchers.IO) {
            renderPageBitmap(pageIndex)
        }
        failed = bitmap == null
    }

    LaunchedEffect(pageIndex, resetKey) {
        zoom = 1f
        panX = 0f
        panY = 0f
    }

    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        val transformed = OfficePageZoom(zoom, panX, panY).transform(
            zoomChange, panChange.x, panChange.y, viewportSize.width, viewportSize.height
        )
        zoom = transformed.zoom
        panX = transformed.panX
        panY = transformed.panY
    }

    val transformModifier = Modifier.transformable(
        state = transformState,
        enabled = bitmap?.isRecycled == false,
        canPan = { panChange ->
            zoom > 1.01f && (panInAllDirections || abs(panChange.y) >= abs(panChange.x))
        }
    )

    BoxWithConstraints(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { size ->
                viewportSize = size
                val clamped = OfficePageZoom(zoom, panX, panY).clamp(size.width, size.height)
                panX = clamped.panX
                panY = clamped.panY
            }
            .semantics { stateDescription = "Zoom ${zoom}" }
            .then(if (panInAllDirections) transformModifier else Modifier),
        contentAlignment = Alignment.Center
    ) {
        val containerAspect = if (constraints.maxHeight > 0) {
            constraints.maxWidth.toFloat() / constraints.maxHeight.toFloat()
        } else {
            fallbackAspect
        }
        val rendered = bitmap
        val pageAspect = if (rendered != null && !rendered.isRecycled && rendered.height > 0) {
            (rendered.width.toFloat() / rendered.height.toFloat()).coerceIn(0.5f, 3f)
        } else {
            fallbackAspect
        }
        val pageModifier = if (containerAspect > pageAspect) {
            Modifier
                .fillMaxHeight()
                .aspectRatio(pageAspect)
        } else {
            Modifier
                .fillMaxWidth()
                .aspectRatio(pageAspect)
        }
        when {
            rendered != null && !rendered.isRecycled -> {
                Image(
                    bitmap = rendered.asImageBitmap(),
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Fit,
                    modifier = pageModifier
                        .graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = panX
                            translationY = panY
                        }
                        .then(if (panInAllDirections) Modifier else transformModifier)
                )
            }

            failed -> {
                Text(
                    text = failureText,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
            }

            else -> {
                CircularProgressIndicator(color = Color.White)
            }
        }
    }
}
