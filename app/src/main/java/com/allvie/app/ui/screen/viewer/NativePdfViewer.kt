package com.allvie.app.ui.screen.viewer

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.allvie.app.data.repository.PdfPageRenderer
import com.allvie.app.data.repository.PdfPageSize
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.components.EmptyState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Composable
internal fun NativePdfViewer(
    file: FileItem,
    onScrollDelta: (Int) -> Unit,
    onOpened: () -> Unit,
    onOpenExternally: () -> Unit
) {
    val context = LocalContext.current
    var renderer by remember(file.uriString) { mutableStateOf<PdfPageRenderer?>(null) }
    var error by remember(file.uriString) { mutableStateOf<String?>(null) }
    var identity by remember(context, file.uriString) { mutableStateOf<PdfIdentity?>(null) }
    LaunchedEffect(context, file.uriString) {
        identity = withContext(Dispatchers.IO) { resolvePdfIdentity(context, file.uriString) }
    }
    val positionStore = remember(context, identity) {
        identity?.let { resolved -> PdfPositionStore(context, resolved.tokens) }
    }
    LaunchedEffect(file.uriString) {
        var owned: PdfPageRenderer? = null
        try {
            withContext(Dispatchers.IO) {
                val openingContext = coroutineContext
                owned = PdfPageRenderer.open(context, Uri.parse(file.uriString)) { openingContext.ensureActive() }
            }
            renderer = requireNotNull(owned)
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = if (failure is SecurityException || failure is java.io.FileNotFoundException) {
                com.allvie.app.data.repository.ExternalFileImporter.SELECTED_FILE_NOT_FOUND
            } else failure.message ?: "Unable to open this PDF."
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { owned?.close() }
        }
    }
    val active = renderer
    when {
        error != null -> EmptyState(
            title = "Unable to render PDF",
            body = error.orEmpty(),
            actionLabel = "Open with app",
            onAction = onOpenExternally,
            modifier = Modifier.fillMaxSize().padding(top = 92.dp)
        )
        active == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else -> PdfDocumentReader(
            pageSizes = active.pageSizes,
            documentKey = file.uriString,
            renderPage = { index, width -> active.renderPage(index, width) },
            onScrollDelta = onScrollDelta,
            onOpened = onOpened,
            onOpenExternally = onOpenExternally,
            positionStore = positionStore
        )
    }
}

@Composable
internal fun PdfDocumentReader(
    pageSizes: List<PdfPageSize>,
    documentKey: String,
    renderPage: suspend (Int, Int) -> Bitmap,
    onScrollDelta: (Int) -> Unit,
    onOpened: () -> Unit,
    onOpenExternally: () -> Unit,
    positionStore: PdfPositionStore? = null
) {
    if (pageSizes.isEmpty()) return
    val listState = rememberSaveable(documentKey, saver = LazyListState.Saver) { LazyListState() }
    var zoom by rememberSaveable(documentKey) { mutableStateOf(1f) }
    var panX by remember(documentKey) { mutableStateOf(0f) }
    var controlsVisible by remember(documentKey) { mutableStateOf(true) }
    var touching by remember(documentKey) { mutableStateOf(false) }
    var interactionVersion by remember(documentKey) { mutableStateOf(0) }
    val controlsAlpha by animateFloatAsState(
        targetValue = if (controlsVisible) 1f else 0f,
        animationSpec = tween(150),
        label = "pdfControlsAlpha"
    )
    val renderMutex = remember(documentKey) { Mutex() }
    val currentRender by rememberUpdatedState(renderPage)
    val currentOpened by rememberUpdatedState(onOpened)
    val currentScroll by rememberUpdatedState(onScrollDelta)
    val seeks = remember(documentKey) { Channel<Int>(Channel.CONFLATED) }
    val currentPage by remember(listState, pageSizes) {
        derivedStateOf {
            val layout = listState.layoutInfo
            layout.visibleItemsInfo.maxByOrNull {
                (min(it.offset + it.size, layout.viewportEndOffset) - max(it.offset, layout.viewportStartOffset)).coerceAtLeast(0)
            }?.index?.coerceIn(0, pageSizes.lastIndex) ?: 0
        }
    }
    LaunchedEffect(documentKey, interactionVersion, touching, listState.isScrollInProgress) {
        if (touching || listState.isScrollInProgress) {
            controlsVisible = true
        } else {
            delay(2_300)
            controlsVisible = false
        }
    }
    LaunchedEffect(seeks, listState) {
        try {
            for (target in seeks) {
                listState.scrollToItem(target.coerceIn(0, pageSizes.lastIndex))
            }
        } finally { seeks.close() }
    }
    val positionRestored = remember(listState, documentKey) { mutableStateOf(false) }
    LaunchedEffect(listState, pageSizes.size, positionStore) {
        if (positionStore == null) return@LaunchedEffect
        val saved = withContext(Dispatchers.IO) { positionStore.read(pageSizes.size) }
        val atStart = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        if (atStart && (saved.pageIndex != 0 || saved.offset != 0)) {
            listState.scrollToItem(saved.pageIndex.coerceIn(0, pageSizes.lastIndex), saved.offset)
        }
        positionRestored.value = true
    }
    LaunchedEffect(listState, positionStore) {
        if (positionStore == null) return@LaunchedEffect
        try {
            snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
                .distinctUntilChanged()
                .collectLatest { (index, offset) ->
                    if (!positionRestored.value) return@collectLatest
                    delay(250)
                    withContext(Dispatchers.IO) { positionStore.write(index, offset) }
                }
        } finally {
            if (positionRestored.value) {
                val index = listState.firstVisibleItemIndex
                val offset = listState.firstVisibleItemScrollOffset
                withContext(NonCancellable + Dispatchers.IO) { positionStore.write(index, offset) }
            }
        }
    }
    LaunchedEffect(listState) {
        var lastIndex = listState.firstVisibleItemIndex
        var lastOffset = listState.firstVisibleItemScrollOffset
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .distinctUntilChanged().collect { (index, offset) ->
                val delta = if (index == lastIndex) offset - lastOffset else if (index > lastIndex) 100 else -100
                if (delta != 0) currentScroll(delta)
                lastIndex = index
                lastOffset = offset
            }
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black).clipToBounds()
            .pointerInput(documentKey) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    touching = true
                    controlsVisible = true
                    interactionVersion += 1
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                        } while (event.changes.any { it.pressed })
                    } finally {
                        touching = false
                        interactionVersion += 1
                    }
                }
            }
    ) {
        val density = LocalDensity.current
        val viewportWidth = with(density) { (maxWidth - 16.dp).toPx() }
        val renderWidth = pdfRenderWidth(viewportWidth, zoom)
        val displayedWidth = (maxWidth - 16.dp).coerceAtLeast(1.dp)
        val viewportCenterX = with(density) { maxWidth.toPx() / 2f }
        fun captureZoomAnchor(centroid: Offset): PdfZoomAnchor? {
            val layout = listState.layoutInfo
            val centroidY = centroid.y - layout.beforeContentPadding
            val page = layout.visibleItemsInfo.minByOrNull {
                when {
                    centroidY < it.offset -> it.offset - centroidY
                    centroidY > it.offset + it.size -> centroidY - it.offset - it.size
                    else -> 0f
                }
            } ?: return null
            return pdfZoomAnchor(page.index, page.offset, centroid.x - viewportCenterX, centroidY, zoom, panX)
        }
        fun changeZoom(target: Float, anchor: PdfZoomAnchor, centroid: Offset) {
            if (!target.isFinite() || !centroid.x.isFinite() || !centroid.y.isFinite()) return
            val next = target.coerceIn(1f, 4f)
            zoom = next
            panX = anchor.panX(centroid.x - viewportCenterX, next, viewportWidth)
            // Apply the page anchor with the new item heights in the same remeasure.
            listState.requestScrollToItem(anchor.pageIndex,
                anchor.scrollOffset(centroid.y - listState.layoutInfo.beforeContentPadding, next))
        }
        val beginZoom by rememberUpdatedState<(Offset) -> PdfZoomAnchor?> { captureZoomAnchor(it) }
        val pinchZoom by rememberUpdatedState<(Float, PdfZoomAnchor, Offset) -> Unit> { factor, anchor, centroid ->
            changeZoom(zoom * factor, anchor, centroid)
        }
        val toggleZoom by rememberUpdatedState<(Offset) -> Unit> { centroid ->
            captureZoomAnchor(centroid)?.let { changeZoom(if (zoom > 1f) 1f else 2f, it, centroid) }
        }
        val panHorizontal by rememberUpdatedState<(Float) -> Unit> { delta ->
            panX = pdfClampedPan(panX + delta, viewportWidth, zoom)
        }
        val currentZoom by rememberUpdatedState(zoom)
        LaunchedEffect(documentKey, currentPage, renderWidth, listState.isScrollInProgress) {
            if (listState.isScrollInProgress) return@LaunchedEffect
            delay(250)
            listOf(currentPage + 1, currentPage - 1).filter { it in pageSizes.indices }.forEach { index ->
                try {
                    renderMutex.withLock {
                        withContext(Dispatchers.IO) {
                            ensureActive()
                            currentRender(index, renderWidth)
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("pdf-page-list")
                .semantics { stateDescription = "Zoom ${(zoom * 100).toInt()}%" }
                .pointerInput(documentKey) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var pinching = false
                        var zoomAnchor: PdfZoomAnchor? = null
                        var pinchIds: Set<PointerId>? = null
                        var pinchEnded = false
                        var horizontal = false
                        var totalX = 0f
                        var totalY = 0f
                        do {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.count { it.pressed }
                            val ids = pinchIds
                            if (ids != null && event.changes.count { it.id in ids && it.pressed } < 2) pinchEnded = true
                            if (pressed >= 2 && !pinchEnded) {
                                pinching = true
                                horizontal = false
                                // Keep the original pair; extra fingers must not change the zoom's focal point.
                                val pair = event.changes.filter { if (ids == null) it.pressed else it.id in ids }.take(2)
                                if (pair.size == 2 && pair.all { it.pressed && it.previousPressed }) {
                                    val previousCenter = (pair[0].previousPosition + pair[1].previousPosition) / 2f
                                    if (zoomAnchor == null) {
                                        zoomAnchor = beginZoom(previousCenter)
                                        pinchIds = pair.map { it.id }.toSet()
                                    }
                                    val previousSpan = (pair[0].previousPosition - pair[1].previousPosition).getDistance()
                                    val span = (pair[0].position - pair[1].position).getDistance()
                                    val factor = if (previousSpan > 0f) span / previousSpan else 1f
                                    val centroid = (pair[0].position + pair[1].position) / 2f
                                    zoomAnchor?.let { pinchZoom(factor, it, centroid) }
                                }
                                event.changes.forEach { it.consume() }
                            } else if (!pinching && pressed == 1 && currentZoom > 1f) {
                                val change = event.changes.first { it.pressed }
                                val movement = change.positionChange()
                                totalX += movement.x
                                totalY += movement.y
                                if (!horizontal && abs(totalX) > viewConfiguration.touchSlop && abs(totalX) > abs(totalY)) {
                                    horizontal = true
                                }
                                if (horizontal) {
                                    panHorizontal(movement.x)
                                    change.consume()
                                }
                            } else if (pinching) {
                                event.changes.forEach { it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }
                .pointerInput(documentKey) { detectTapGestures(onDoubleTap = { toggleZoom(it) }) },
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 92.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(pageSizes, key = { index, _ -> index }) { index, size ->
                val height = displayedWidth * (size.height.toFloat() / size.width) * zoom
                PdfPageContent(
                    index = index,
                    renderWidth = renderWidth,
                    documentKey = documentKey,
                    visible = listState.layoutInfo.visibleItemsInfo.any { it.index == index },
                    modifier = Modifier.fillMaxWidth().height(height).clipToBounds(),
                    imageModifier = Modifier.requiredWidth(displayedWidth * zoom).height(height)
                        .graphicsLayer { translationX = panX },
                    render = { page, width ->
                        renderMutex.withLock {
                            withContext(Dispatchers.IO) { ensureActive(); currentRender(page, width) }
                        }
                    },
                    onOpened = { currentOpened() },
                    onOpenExternally = onOpenExternally
                )
            }
        }
        if (controlsVisible || controlsAlpha > 0f) PdfPageScrubber(
            currentPage = currentPage,
            pageCount = pageSizes.size,
            onSeek = {
                controlsVisible = true
                interactionVersion += 1
                panX = 0f
                seeks.trySend(it)
            },
            modifier = Modifier.align(Alignment.CenterEnd).padding(top = 92.dp, bottom = 20.dp)
                .graphicsLayer { alpha = controlsAlpha }
        )
    }
}

@Composable
private fun PdfPageContent(
    index: Int,
    renderWidth: Int,
    documentKey: String,
    visible: Boolean,
    modifier: Modifier,
    imageModifier: Modifier,
    render: suspend (Int, Int) -> Bitmap,
    onOpened: () -> Unit,
    onOpenExternally: () -> Unit
) {
    var bitmap by remember(documentKey, index) { mutableStateOf<Bitmap?>(null) }
    var error by remember(documentKey, index) { mutableStateOf<String?>(null) }
    val latestRender by rememberUpdatedState(render)
    val latestOpened by rememberUpdatedState(onOpened)
    LaunchedEffect(documentKey, index, renderWidth) {
        error = null
        try {
            if (!visible) delay(100)
            bitmap = latestRender(index, renderWidth)
            latestOpened()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "Unable to render this page." }
    }
    Box(modifier.background(Color.White), contentAlignment = Alignment.Center) {
        val image = bitmap
        when {
            image != null && !image.isRecycled -> Image(
                bitmap = image.asImageBitmap(),
                contentDescription = "PDF page ${index + 1}",
                modifier = imageModifier,
                contentScale = ContentScale.FillBounds
            )
            error != null -> EmptyState(
                title = "Page ${index + 1} unavailable",
                body = error.orEmpty(),
                actionLabel = "Open with app",
                onAction = onOpenExternally,
                modifier = Modifier.fillMaxSize()
            )
            else -> CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        }
    }
}
