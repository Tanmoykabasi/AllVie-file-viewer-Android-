package com.allvie.app.ui.screen.viewer

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.allvie.app.data.repository.ExternalFileImporter
import com.allvie.app.data.repository.HistoryRepository
import kotlinx.coroutines.CancellationException
import com.allvie.app.data.repository.FileRepository
import com.allvie.app.data.repository.DocxRenderer
import com.allvie.app.data.repository.PoiSlideBitmapRenderer
import com.allvie.app.data.repository.PresentationSlideData
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.components.EmptyState
import com.allvie.app.ui.theme.allVieOutlineColor
import com.allvie.app.ui.theme.allViePanelColor
import com.allvie.app.util.shareFile
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class OfficeKind {
    DOCUMENT,
    SPREADSHEET,
    PRESENTATION,
    UNKNOWN
}

private enum class PresentationMode {
    LIST,
    VIEW,
    PLAY
}

private const val PRESENTATION_RENDER_WIDTH = 1920
private const val PRESENTATION_RENDER_HEIGHT = 1080
internal const val DOCX_RENDER_WIDTH = 1440
internal const val DOCX_RENDER_HEIGHT = 1864
private const val HEADER_SCROLL_THRESHOLD_PX = 8
private val VIEWER_HEADER_OVERLAY_TOP_PADDING = 92.dp
private const val LAZY_LIST_SCROLL_INDEX_WEIGHT = 100_000
private const val PDF_SCROLL_POSITION_WEIGHT = 10_000

data class ViewerUiState(
    val file: FileItem,
    val textContent: String? = null,
    val tableRows: List<List<String>> = emptyList(),
    val slides: List<PresentationSlideData> = emptyList(),
    val documentPageCount: Int = 0,
    val isLoading: Boolean = false,
    val error: String? = null
)

internal fun viewerFileFromArguments(savedStateHandle: SavedStateHandle): FileItem {
    val name = savedStateHandle.get<String>("name").orEmpty()
    val mime = savedStateHandle.get<String>("mime").orEmpty()
    return FileItem(
        uriString = savedStateHandle.get<String>("uri").orEmpty(),
        displayName = name.ifBlank { "Untitled" },
        mimeType = mime,
        category = FileCategory.resolve(savedStateHandle.get<String>("category"), mime, name),
        size = savedStateHandle.get<Long>("size") ?: 0L,
        lastModified = savedStateHandle.get<Long>("modified") ?: 0L,
        pathLabel = savedStateHandle.get<String>("path").orEmpty()
    )
}

@HiltViewModel
class ViewerViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val fileRepository: FileRepository,
    private val docxRenderer: DocxRenderer,
    private val slideBitmapRenderer: PoiSlideBitmapRenderer,
    private val historyRepository: HistoryRepository,
    private val importer: ExternalFileImporter,
    @ApplicationContext private val applicationContext: Context
) : ViewModel() {

    private val file = viewerFileFromArguments(savedStateHandle)
    private var recentRecorded = false

    private val officeKind = detectOfficeKind(file.displayName, file.mimeType)
    private var preloadJob: Job? = null
    private var documentPreloadJob: Job? = null

    private val _uiState = MutableStateFlow(
        ViewerUiState(
            file = file,
            isLoading = file.uriString.isNotBlank() &&
                (file.category == FileCategory.TEXT || file.category == FileCategory.OFFICE ||
                    file.category == FileCategory.PDF),
            error = if (file.uriString.isBlank()) ExternalFileImporter.SELECTED_FILE_NOT_FOUND else null
        )
    )
    val uiState: StateFlow<ViewerUiState> = _uiState.asStateFlow()

    init {
        if (file.uriString.isNotBlank()) {
            importer.retain(file.uriString)
            viewModelScope.launch {
                val available = fileRepository.isFileAccessible(file.uriString)
                if (!available) {
                    _uiState.value = _uiState.value.copy(
                        textContent = null,
                        tableRows = emptyList(),
                        slides = emptyList(),
                        documentPageCount = 0,
                        isLoading = false,
                        error = ExternalFileImporter.SELECTED_FILE_NOT_FOUND
                    )
                    return@launch
                }
                when (file.category) {
                    FileCategory.TEXT -> loadTextContent()
                    FileCategory.OFFICE -> loadOfficeContent()
                    FileCategory.PDF -> _uiState.value = _uiState.value.copy(isLoading = false, error = null)
                    else -> Unit
                }
            }
        }
    }

    /** Shared success boundary used by native PDF and text/Office loaders. */
    fun onContentOpened() {
        if (recentRecorded || file.uriString.isBlank()) return
        recentRecorded = true
        val recording = historyRepository.recordRecent(file)
        viewModelScope.launch {
            try {
                recording.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                recentRecorded = false
                Toast.makeText(applicationContext, "Opened document, but unable to save it to Recents.", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCleared() {
        importer.release(file.uriString)
        super.onCleared()
    }

    private fun loadTextContent() {
        viewModelScope.launch {
            runCatching {
                fileRepository.loadTextContent(file.uriString)
            }.onSuccess { text ->
                _uiState.value = _uiState.value.copy(
                    textContent = text,
                    tableRows = emptyList(),
                    slides = emptyList(),
                    documentPageCount = 0,
                    isLoading = false,
                    error = null
                )
                onContentOpened()
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable
                _uiState.value = _uiState.value.copy(
                    textContent = null,
                    tableRows = emptyList(),
                    slides = emptyList(),
                    documentPageCount = 0,
                    isLoading = false,
                    error = throwable.message ?: "Unable to load this text file."
                )
            }
        }
    }

    private fun loadOfficeContent() {
        viewModelScope.launch {
            if (officeKind == OfficeKind.SPREADSHEET && spreadsheetFormat(file.displayName, file.mimeType) != null) {
                // The native reader owns its cancellable workbook session and records successful sheet opens.
                _uiState.value = _uiState.value.copy(isLoading = false, error = null)
                return@launch
            }
            if (officeKind == OfficeKind.PRESENTATION) {
                loadPresentationContent()
                return@launch
            }

            if (officeKind == OfficeKind.DOCUMENT) {
                loadDocumentContent()
                return@launch
            }

            runCatching {
                fileRepository.loadOfficeContent(
                    uriString = file.uriString,
                    displayName = file.displayName,
                    mimeType = file.mimeType
                )
            }.onSuccess { preview ->
                when (officeKind) {
                    OfficeKind.SPREADSHEET -> {
                        val rows = parseSpreadsheetRows(preview)
                        _uiState.value = _uiState.value.copy(
                            textContent = if (rows.isEmpty()) preview else null,
                            tableRows = rows,
                            slides = emptyList(),
                            documentPageCount = 0,
                            isLoading = false,
                            error = null
                        )
                    }

                    OfficeKind.DOCUMENT,
                    OfficeKind.UNKNOWN,
                    OfficeKind.PRESENTATION -> {
                        _uiState.value = _uiState.value.copy(
                            textContent = preview,
                            tableRows = emptyList(),
                            slides = emptyList(),
                            documentPageCount = 0,
                            isLoading = false,
                            error = null
                        )
                    }
                }
                onContentOpened()
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable
                _uiState.value = _uiState.value.copy(
                    textContent = null,
                    tableRows = emptyList(),
                    slides = emptyList(),
                    documentPageCount = 0,
                    isLoading = false,
                    error = throwable.message ?: "Unable to preview this Office file."
                )
            }
        }
    }

    private suspend fun loadDocumentContent() {
        runCatching {
            docxRenderer.readPageCount(
                uriString = file.uriString,
                displayName = file.displayName,
                mimeType = file.mimeType,
                targetWidth = DOCX_RENDER_WIDTH,
                targetHeight = DOCX_RENDER_HEIGHT
            )
        }.onSuccess { pageCount ->
            _uiState.value = _uiState.value.copy(
                textContent = null,
                tableRows = emptyList(),
                slides = emptyList(),
                documentPageCount = pageCount,
                isLoading = false,
                error = if (pageCount > 0) {
                    null
                } else {
                    "Legacy .doc format: Open with external app for best compatibility."
                }
            )
        }.onFailure { throwable ->
            if (throwable is CancellationException) throw throwable
            _uiState.value = _uiState.value.copy(
                textContent = null,
                tableRows = emptyList(),
                slides = emptyList(),
                documentPageCount = 0,
                isLoading = false,
                error = throwable.message ?: "Unable to render this document."
            )
        }
    }

    private suspend fun loadPresentationContent() {
        runCatching {
            val slideCount = slideBitmapRenderer.readSlideCount(
                uriString = file.uriString,
                displayName = file.displayName,
                mimeType = file.mimeType
            )
            buildPresentationPlaceholders(slideCount)
        }.onSuccess { slides ->
            val normalizedSlides = normalizePresentationSlides(slides)
            if (normalizedSlides.isNotEmpty()) {
                _uiState.value = _uiState.value.copy(
                    textContent = null,
                    tableRows = emptyList(),
                    slides = normalizedSlides,
                    documentPageCount = 0,
                    isLoading = false,
                    error = null
                )
            } else {
                runCatching {
                    fileRepository.loadOfficeContent(
                        uriString = file.uriString,
                        displayName = file.displayName,
                        mimeType = file.mimeType
                    )
                }.onSuccess { preview ->
                    val fallbackSlides = normalizePresentationSlides(fallbackTextToSlides(preview))
                    _uiState.value = _uiState.value.copy(
                        textContent = if (fallbackSlides.isEmpty()) preview.ifBlank { null } else null,
                        tableRows = emptyList(),
                        slides = fallbackSlides,
                        documentPageCount = 0,
                        isLoading = false,
                        error = if (fallbackSlides.isEmpty() && preview.isBlank()) {
                            "Unable to read slides from this presentation."
                        } else {
                            null
                        }
                    )
                    if (_uiState.value.error == null) onContentOpened()
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    _uiState.value = _uiState.value.copy(
                        textContent = null,
                        tableRows = emptyList(),
                        slides = emptyList(),
                        documentPageCount = 0,
                        isLoading = false,
                        error = throwable.message ?: "Unable to preview this presentation."
                    )
                }
            }
        }.onFailure { throwable ->
            if (throwable is CancellationException) throw throwable
            _uiState.value = _uiState.value.copy(
                textContent = null,
                tableRows = emptyList(),
                slides = emptyList(),
                documentPageCount = 0,
                isLoading = false,
                error = throwable.message ?: "Unable to preview this presentation."
            )
        }
    }

    suspend fun renderDocumentPageBitmap(
        position: Int,
        targetWidth: Int,
        targetHeight: Int,
        darkMode: Boolean
    ): Bitmap? {
        return try {
            val bitmap = docxRenderer.renderPageBitmap(
                uriString = file.uriString,
                displayName = file.displayName,
                mimeType = file.mimeType,
                position = position,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                darkMode = darkMode
            )
            if (bitmap != null && !bitmap.isRecycled) withContext(Dispatchers.Main) { onContentOpened() }
            bitmap
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _uiState.value = _uiState.value.copy(error = failure.message ?: "Unable to render this document page.")
            null
        }
    }

    fun preloadDocumentPages(
        centerPosition: Int,
        pageCount: Int,
        targetWidth: Int = DOCX_RENDER_WIDTH,
        targetHeight: Int = DOCX_RENDER_HEIGHT,
        darkMode: Boolean
    ) {
        if (pageCount <= 0) return
        documentPreloadJob?.cancel()
        documentPreloadJob = viewModelScope.launch {
            try {
                docxRenderer.preloadAround(
                    uriString = file.uriString,
                    displayName = file.displayName,
                    mimeType = file.mimeType,
                    centerPosition = centerPosition.coerceIn(0, pageCount - 1),
                    pageCount = pageCount,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight,
                    darkMode = darkMode
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _uiState.value = _uiState.value.copy(error = failure.message ?: "Unable to render this document.")
            }
        }
    }

    suspend fun renderPresentationSlideBitmap(
        position: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap? {
        return try {
            val bitmap = slideBitmapRenderer.renderSlideBitmap(
                uriString = file.uriString,
                displayName = file.displayName,
                mimeType = file.mimeType,
                position = position,
                targetWidth = targetWidth,
                targetHeight = targetHeight
            )
            if (bitmap != null && !bitmap.isRecycled) withContext(Dispatchers.Main) { onContentOpened() }
            bitmap
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _uiState.value = _uiState.value.copy(error = failure.message ?: "Unable to render this slide.")
            null
        }
    }

    fun preloadPresentationSlides(
        centerPosition: Int,
        slideCount: Int,
        targetWidth: Int = PRESENTATION_RENDER_WIDTH,
        targetHeight: Int = PRESENTATION_RENDER_HEIGHT
    ) {
        if (slideCount <= 0) return
        preloadJob?.cancel()
        preloadJob = viewModelScope.launch {
            try {
                slideBitmapRenderer.preloadAround(
                    uriString = file.uriString,
                    displayName = file.displayName,
                    mimeType = file.mimeType,
                    centerPosition = centerPosition.coerceIn(0, slideCount - 1),
                    slideCount = slideCount,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _uiState.value = _uiState.value.copy(error = failure.message ?: "Unable to render this presentation.")
            }
        }
    }

    fun clearPresentationRenderCache() {
        preloadJob?.cancel()
        preloadJob = null
        slideBitmapRenderer.clear()
    }

    fun clearDocumentRenderCache() {
        documentPreloadJob?.cancel()
        documentPreloadJob = null
        docxRenderer.clear()
    }

    private fun buildPresentationPlaceholders(slideCount: Int): List<PresentationSlideData> {
        if (slideCount <= 0) return emptyList()
        return List(slideCount.coerceAtMost(300)) { index ->
            PresentationSlideData(index = index + 1, text = "Slide ${index + 1}")
        }
    }

    private fun normalizePresentationSlides(slides: List<PresentationSlideData>): List<PresentationSlideData> {
        if (slides.isEmpty()) return emptyList()

        return slides
            .filter { slide ->
                slide.text.isNotBlank() || slide.imageUris.isNotEmpty() || slide.elements.isNotEmpty()
            }
            .mapIndexed { index, slide ->
                slide.copy(
                    index = index + 1,
                    widthEmu = slide.widthEmu.coerceAtLeast(1L),
                    heightEmu = slide.heightEmu.coerceAtLeast(1L)
                )
            }
    }

    private fun parseSpreadsheetRows(content: String): List<List<String>> {
        if (content.isBlank()) return emptyList()

        return content.lineSequence()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .map { line ->
                when {
                    line.startsWith("Sheet ", ignoreCase = true) -> listOf(line)
                    '\t' in line -> line.split('\t').map { it.trim() }
                    else -> listOf(line)
                }
            }
            .take(240)
            .toList()
    }
}

@Composable
fun ViewerScreen(
    onBack: () -> Unit,
    viewModel: ViewerViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    ViewerScreenContent(
        state = state,
        onBack = onBack,
        onContentOpened = viewModel::onContentOpened,
        renderDocumentPageBitmap = viewModel::renderDocumentPageBitmap,
        preloadDocumentPages = viewModel::preloadDocumentPages,
        renderPresentationSlideBitmap = viewModel::renderPresentationSlideBitmap,
        preloadPresentationSlides = viewModel::preloadPresentationSlides,
        clearPresentationRenderCache = viewModel::clearPresentationRenderCache,
        clearDocumentRenderCache = viewModel::clearDocumentRenderCache
    )
}

@Composable
internal fun ViewerScreenContent(
    state: ViewerUiState,
    onBack: () -> Unit,
    onContentOpened: () -> Unit = {},
    renderDocumentPageBitmap: suspend (Int, Int, Int, Boolean) -> Bitmap? = { _, _, _, _ -> null },
    preloadDocumentPages: (Int, Int, Int, Int, Boolean) -> Unit = { _, _, _, _, _ -> },
    renderPresentationSlideBitmap: suspend (Int, Int, Int) -> Bitmap? = { _, _, _ -> null },
    preloadPresentationSlides: (Int, Int) -> Unit = { _, _ -> },
    clearPresentationRenderCache: () -> Unit = {},
    clearDocumentRenderCache: () -> Unit = {}
) {
    val context = LocalContext.current
    val officeKind = remember(state.file.displayName, state.file.mimeType) {
        detectOfficeKind(state.file.displayName, state.file.mimeType)
    }
    val isPresentationViewer = state.file.category == FileCategory.OFFICE && officeKind == OfficeKind.PRESENTATION
    var presentationModeIndex by rememberSaveable(state.file.uriString) {
        mutableIntStateOf(PresentationMode.LIST.ordinal)
    }
    val presentationMode = PresentationMode.entries.getOrElse(presentationModeIndex) { PresentationMode.LIST }
    var activeSlide by rememberSaveable(state.file.uriString) { mutableIntStateOf(0) }
    val isImmersivePresentation = isPresentationViewer && presentationMode != PresentationMode.LIST
    var documentPageViewerVisible by rememberSaveable(state.file.uriString) { mutableStateOf(false) }
    var activeDocumentPage by rememberSaveable(state.file.uriString) { mutableIntStateOf(0) }
    val isDocumentViewer = state.file.category == FileCategory.OFFICE && officeKind == OfficeKind.DOCUMENT
    // Match the content branch: no DOCX overlay exists during global loading/error/unavailability.
    val documentPreviewAvailable = isDocumentViewer && !state.isLoading && state.error == null &&
        state.documentPageCount > 0
    val isImmersiveDocument = documentPreviewAvailable && documentPageViewerVisible
    val isSpreadsheetViewer = state.file.category == FileCategory.OFFICE && officeKind == OfficeKind.SPREADSHEET
    var headerVisible by rememberSaveable(state.file.uriString) { mutableStateOf(true) }
    val headerHeight = 64.dp
    val headerMargin = 16.dp
    val headerOffsetY by animateDpAsState(
        targetValue = if (isSpreadsheetViewer || headerVisible) 0.dp else -headerHeight,
        label = "viewerHeaderOffset"
    )
    val isOfficePageHeader = isPresentationViewer || isDocumentViewer
    // Remove the Office header once it is out of view, including its drawing and touch targets.
    val showHeader = !isOfficePageHeader || headerVisible || headerOffsetY > -headerHeight

    fun handleViewerScroll(delta: Int) {
        if (isSpreadsheetViewer) return
        when {
            delta > HEADER_SCROLL_THRESHOLD_PX -> headerVisible = false
            delta < -HEADER_SCROLL_THRESHOLD_PX -> headerVisible = true
        }
    }

    LaunchedEffect(state.file.uriString, documentPreviewAvailable, state.documentPageCount) {
        if (!documentPreviewAvailable) {
            activeDocumentPage = 0
            documentPageViewerVisible = false
            // Unlike an ordinary close, this removes the list and its scroll-to-reveal navigation.
            if (isDocumentViewer) headerVisible = true
        } else {
            activeDocumentPage = activeDocumentPage.coerceIn(0, state.documentPageCount - 1)
        }
    }

    DisposableEffect(state.file.uriString) {
        onDispose {
            clearPresentationRenderCache()
            clearDocumentRenderCache()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clipToBounds()
        ) {
            when {
                state.isLoading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }

                state.error != null -> {
                    EmptyState(
                        title = if (state.file.category == FileCategory.OFFICE) {
                            "Unable to open Office file"
                        } else {
                            "Unable to open file"
                        },
                        body = state.error.orEmpty(),
                        modifier = Modifier.fillMaxSize()
                    )
                }

                state.file.category == FileCategory.PDF -> {
                    NativePdfViewer(
                        file = state.file,
                        onScrollDelta = ::handleViewerScroll,
                        onOpened = onContentOpened,
                        onOpenExternally = {
                            if (!openPdfExternally(context, state.file)) {
                                Toast.makeText(context, "Unable to open this PDF with another app.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }

                state.file.category == FileCategory.TEXT -> {
                    PlainTextPreview(
                        content = state.textContent.orEmpty(),
                        onScrollDelta = ::handleViewerScroll
                    )
                }

                state.file.category == FileCategory.OFFICE -> {
                    when (officeKind) {
                        OfficeKind.SPREADSHEET -> {
                            if (spreadsheetFormat(state.file.displayName, state.file.mimeType) != null) {
                                NativeWorkbookViewer(
                                    file = state.file,
                                    onScrollDelta = ::handleViewerScroll,
                                    onOpened = onContentOpened,
                                    modifier = Modifier.background(MaterialTheme.colorScheme.background)
                                        .padding(top = headerMargin + headerHeight),
                                    onOpenExternally = {
                                        if (!openSpreadsheetExternally(context, state.file)) {
                                            Toast.makeText(context, "No compatible spreadsheet app is available.", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                )
                            } else if (state.tableRows.isNotEmpty()) {
                                SpreadsheetPreview(
                                    title = "Spreadsheet Preview",
                                    rows = state.tableRows,
                                    onScrollDelta = ::handleViewerScroll
                                )
                            } else {
                                PlainTextPreview(
                                    title = "Spreadsheet Preview",
                                    content = state.textContent.orEmpty(),
                                    onScrollDelta = ::handleViewerScroll
                                )
                            }
                        }

                        OfficeKind.PRESENTATION -> {
                            PresentationPreview(
                                slides = state.slides,
                                fallbackText = state.textContent.orEmpty(),
                                mode = presentationMode,
                                activeSlide = activeSlide,
                                renderSlideBitmap = renderPresentationSlideBitmap,
                                preloadSlides = preloadPresentationSlides,
                                onOpenSlide = { target ->
                                    if (state.slides.isNotEmpty()) {
                                        activeSlide = target.coerceIn(0, state.slides.lastIndex)
                                        presentationModeIndex = PresentationMode.VIEW.ordinal
                                    }
                                },
                                onSlideChange = { target ->
                                    if (state.slides.isNotEmpty()) {
                                        activeSlide = target.coerceIn(0, state.slides.lastIndex)
                                    }
                                },
                                onCloseViewer = { presentationModeIndex = PresentationMode.LIST.ordinal },
                                onScrollDelta = ::handleViewerScroll
                            )
                        }

                        OfficeKind.DOCUMENT -> {
                            key(state.file.uriString) {
                                DocxPreview(
                                    pageCount = state.documentPageCount,
                                    renderPageBitmap = renderDocumentPageBitmap,
                                    preloadPages = preloadDocumentPages,
                                    onScrollDelta = ::handleViewerScroll,
                                    currentPage = activeDocumentPage,
                                    pageViewerVisible = isImmersiveDocument,
                                    onOpenPage = { target ->
                                        if (documentPreviewAvailable) {
                                            activeDocumentPage = target.coerceIn(0, state.documentPageCount - 1)
                                            documentPageViewerVisible = true
                                        }
                                    },
                                    onPageChange = { target ->
                                        if (state.documentPageCount > 0) {
                                            activeDocumentPage = target.coerceIn(0, state.documentPageCount - 1)
                                        }
                                    },
                                    onClosePageViewer = { documentPageViewerVisible = false }
                                )
                            }
                        }

                        OfficeKind.UNKNOWN -> {
                            PlainTextPreview(
                                title = "Office Preview",
                                content = state.textContent.orEmpty(),
                                onScrollDelta = ::handleViewerScroll
                            )
                        }
                    }
                }

                else -> {
                    EmptyState(
                        title = "Preview not available",
                        body = "This file type is not supported for preview.",
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        if (showHeader && !isImmersivePresentation && !isImmersiveDocument) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(headerMargin)
                    .height(headerHeight)
                    .clipToBounds()
            ) {
                ViewerHeader(
                    file = state.file,
                    isPresentation = isPresentationViewer,
                    canPlay = isPresentationViewer && state.slides.isNotEmpty(),
                    shadowElevation = if (isOfficePageHeader || state.file.category == FileCategory.PDF) 0.dp else 6.dp,
                    modifier = Modifier.offset(y = headerOffsetY),
                    onBack = onBack,
                    onShare = {
                        if (!shareFile(context, state.file)) {
                            Toast.makeText(context, "Unable to share this file.", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onPlay = {
                        if (state.slides.isNotEmpty()) {
                            activeSlide = activeSlide.coerceIn(0, state.slides.lastIndex)
                            presentationModeIndex = PresentationMode.PLAY.ordinal
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun ViewerHeader(
    file: FileItem,
    isPresentation: Boolean,
    canPlay: Boolean,
    shadowElevation: Dp = 6.dp,
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onShare: () -> Unit,
    onPlay: () -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth().testTag("viewer-header"),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 2.dp,
        shadowElevation = shadowElevation
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(imageVector = Icons.Rounded.ArrowBack, contentDescription = "Back")
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth(if (canPlay) 0.64f else 0.74f)
                    .padding(end = 8.dp)
            ) {
                Text(
                    text = file.displayName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (!isPresentation) {
                    Text(
                        text = file.category.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(onClick = onShare) {
                Icon(imageVector = Icons.Rounded.Share, contentDescription = "Share")
            }
            if (canPlay) {
                IconButton(onClick = onPlay) {
                    Icon(imageVector = Icons.Rounded.PlayArrow, contentDescription = "Play presentation")
                }
            }
        }
    }
}

@Composable
private fun PresentationSideBar(
    currentIndex: Int,
    totalSlides: Int,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.width(46.dp),
        shape = RoundedCornerShape(18.dp),
        color = allViePanelColor(alphaLight = 0.88f, alphaDark = 0.96f),
        border = BorderStroke(1.dp, allVieOutlineColor(alphaLight = 0.16f, alphaDark = 0.28f)),
        tonalElevation = 2.dp,
        shadowElevation = 6.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)
        ) {
            IconButton(
                onClick = onPrevious,
                enabled = currentIndex > 0
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowUp,
                    contentDescription = "Previous slide"
                )
            }
            Text(
                text = "${currentIndex + 1}/$totalSlides",
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center
            )
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(84.dp)
                    .background(
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f),
                        shape = RoundedCornerShape(99.dp)
                    ),
                contentAlignment = Alignment.TopCenter
            ) {
                val progress = if (totalSlides > 1) {
                    currentIndex.toFloat() / (totalSlides - 1).toFloat()
                } else {
                    0f
                }
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height((84.dp * progress).coerceAtLeast(6.dp))
                        .background(
                            color = MaterialTheme.colorScheme.primary,
                            shape = RoundedCornerShape(99.dp)
                        )
                )
            }
            IconButton(
                onClick = onNext,
                enabled = currentIndex < totalSlides - 1
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Next slide"
                )
            }
        }
    }
}

@Composable
private fun PdfPageSideBar(
    currentPage: Int,
    totalPages: Int,
    isVisible: Boolean,
    onSeekPage: (Int) -> Unit,
    onInteraction: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!isVisible || totalPages <= 0) return

    var trackHeightPx by remember(totalPages) { mutableIntStateOf(1) }
    val thumbHeight = 34.dp
    val bubbleHeight = 34.dp
    val density = LocalDensity.current
    val thumbHeightPx = with(density) { thumbHeight.toPx() }
    val bubbleHeightPx = with(density) { bubbleHeight.toPx() }
    val maxThumbOffsetPx = (trackHeightPx.toFloat() - thumbHeightPx).coerceAtLeast(0f)

    val pageFraction = if (totalPages > 1) {
        currentPage.coerceIn(0, totalPages - 1).toFloat() / (totalPages - 1).toFloat()
    } else {
        0f
    }
    val thumbOffsetPx = maxThumbOffsetPx * pageFraction
    val bubbleOffsetPx = (thumbOffsetPx + (thumbHeightPx / 2f) - (bubbleHeightPx / 2f))
        .coerceIn(0f, (trackHeightPx.toFloat() - bubbleHeightPx).coerceAtLeast(0f))
    val pageIndicatorTextColor = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) {
        Color.White
    } else {
        Color.Black
    }

    fun seekByY(y: Float) {
        if (totalPages <= 1) return
        val normalized = if (trackHeightPx > 0) {
            y.coerceIn(0f, trackHeightPx.toFloat()) / trackHeightPx.toFloat()
        } else {
            0f
        }
        val target = ((totalPages - 1) * normalized).roundToInt().coerceIn(0, totalPages - 1)
        onSeekPage(target)
        onInteraction()
    }

    Box(
        modifier = modifier
            .width(62.dp)
            .fillMaxHeight(0.56f)
            .pointerInput(totalPages) {
                detectTapGestures { offset ->
                    seekByY(offset.y)
                }
            }
            .pointerInput(totalPages) {
                detectVerticalDragGestures(
                    onDragStart = { offset -> seekByY(offset.y) },
                    onVerticalDrag = { change, _ -> seekByY(change.position.y) }
                )
            }
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(4.dp)
                .fillMaxHeight()
                .background(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f),
                    shape = RoundedCornerShape(99.dp)
                )
                .onSizeChanged { size ->
                    trackHeightPx = size.height.coerceAtLeast(1)
                }
        )

        Surface(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(y = with(density) { thumbOffsetPx.toDp() })
                .width(12.dp)
                .height(thumbHeight),
            shape = RoundedCornerShape(99.dp),
            color = MaterialTheme.colorScheme.primary,
            shadowElevation = 2.dp
        ) {}

        Surface(
            modifier = Modifier
                .align(Alignment.TopStart)
                .offset(y = with(density) { bubbleOffsetPx.toDp() })
                .height(bubbleHeight),
            shape = RoundedCornerShape(99.dp),
            color = allViePanelColor(alphaLight = 0.9f, alphaDark = 0.96f),
            border = BorderStroke(1.dp, allVieOutlineColor(alphaLight = 0.16f, alphaDark = 0.28f)),
            tonalElevation = 2.dp,
            shadowElevation = 6.dp
        ) {
            Text(
                text = "${currentPage + 1}/$totalPages",
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelLarge,
                color = pageIndicatorTextColor
            )
        }
    }
}

@Composable
private fun ScrollPositionSideBar(
    currentScroll: Int,
    maxScroll: Int,
    isVisible: Boolean,
    onSeekScroll: (Int) -> Unit,
    onInteraction: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!isVisible || maxScroll <= 0) return

    var trackHeightPx by remember(maxScroll) { mutableIntStateOf(1) }
    val thumbHeight = 34.dp
    val bubbleHeight = 34.dp
    val density = LocalDensity.current
    val thumbHeightPx = with(density) { thumbHeight.toPx() }
    val bubbleHeightPx = with(density) { bubbleHeight.toPx() }
    val maxThumbOffsetPx = (trackHeightPx.toFloat() - thumbHeightPx).coerceAtLeast(0f)
    val scrollFraction = currentScroll.coerceIn(0, maxScroll).toFloat() / maxScroll.toFloat()
    val thumbOffsetPx = maxThumbOffsetPx * scrollFraction
    val bubbleOffsetPx = (thumbOffsetPx + (thumbHeightPx / 2f) - (bubbleHeightPx / 2f))
        .coerceIn(0f, (trackHeightPx.toFloat() - bubbleHeightPx).coerceAtLeast(0f))
    val labelTextColor = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) {
        Color.White
    } else {
        Color.Black
    }
    val percent = (scrollFraction * 100f).roundToInt().coerceIn(0, 100)

    fun seekByY(y: Float) {
        val normalized = if (trackHeightPx > 0) {
            y.coerceIn(0f, trackHeightPx.toFloat()) / trackHeightPx.toFloat()
        } else {
            0f
        }
        val target = (maxScroll * normalized).roundToInt().coerceIn(0, maxScroll)
        onSeekScroll(target)
        onInteraction()
    }

    Box(
        modifier = modifier
            .width(62.dp)
            .fillMaxHeight(0.56f)
            .pointerInput(maxScroll) {
                detectTapGestures { offset ->
                    seekByY(offset.y)
                }
            }
            .pointerInput(maxScroll) {
                detectVerticalDragGestures(
                    onDragStart = { offset -> seekByY(offset.y) },
                    onVerticalDrag = { change, _ -> seekByY(change.position.y) }
                )
            }
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(4.dp)
                .fillMaxHeight()
                .background(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f),
                    shape = RoundedCornerShape(99.dp)
                )
                .onSizeChanged { size ->
                    trackHeightPx = size.height.coerceAtLeast(1)
                }
        )

        Surface(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(y = with(density) { thumbOffsetPx.toDp() })
                .width(12.dp)
                .height(thumbHeight),
            shape = RoundedCornerShape(99.dp),
            color = MaterialTheme.colorScheme.primary,
            shadowElevation = 2.dp
        ) {}

        Surface(
            modifier = Modifier
                .align(Alignment.TopStart)
                .offset(y = with(density) { bubbleOffsetPx.toDp() })
                .height(bubbleHeight),
            shape = RoundedCornerShape(99.dp),
            color = allViePanelColor(alphaLight = 0.9f, alphaDark = 0.96f),
            border = BorderStroke(1.dp, allVieOutlineColor(alphaLight = 0.16f, alphaDark = 0.28f)),
            tonalElevation = 2.dp,
            shadowElevation = 6.dp
        ) {
            Text(
                text = "$percent%",
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelLarge,
                color = labelTextColor
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DocxPreview(
    pageCount: Int,
    renderPageBitmap: suspend (Int, Int, Int, Boolean) -> Bitmap?,
    preloadPages: (Int, Int, Int, Int, Boolean) -> Unit,
    onScrollDelta: (Int) -> Unit,
    currentPage: Int = 0,
    pageViewerVisible: Boolean = false,
    onOpenPage: (Int) -> Unit = {},
    onPageChange: (Int) -> Unit = {},
    onClosePageViewer: () -> Unit = {}
) {
    if (pageCount <= 0) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = MaterialTheme.shapes.large,
            color = allViePanelColor(alphaLight = 0.72f, alphaDark = 0.94f),
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            EmptyState(
                title = "Document preview unavailable",
                body = "Unable to render this document.",
                modifier = Modifier.fillMaxSize()
            )
        }
        return
    }

    val listState = rememberSaveable(saver = LazyListState.Saver) {
        LazyListState()
    }
    // Preserve document colors independently of the app theme.
    val isDarkDocument = false
    val listScrollPosition = (listState.firstVisibleItemIndex * LAZY_LIST_SCROLL_INDEX_WEIGHT) +
        listState.firstVisibleItemScrollOffset

    ReportScrollDelta(
        position = listScrollPosition,
        key = pageCount,
        onScrollDelta = onScrollDelta
    )

    LaunchedEffect(pageCount, listState.firstVisibleItemIndex, isDarkDocument) {
        preloadPages(
            listState.firstVisibleItemIndex.coerceIn(0, pageCount - 1),
            pageCount,
            DOCX_RENDER_WIDTH,
            DOCX_RENDER_HEIGHT,
            isDarkDocument
        )
    }

    Box(Modifier.fillMaxSize()) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = MaterialTheme.shapes.large,
            color = Color.Black,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            LazyColumn(
                state = listState,
                userScrollEnabled = !pageViewerVisible,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("docx-page-list")
                    .semantics {
                        stateDescription = "First visible page ${listState.firstVisibleItemIndex + 1}, offset ${listState.firstVisibleItemScrollOffset}"
                        if (pageViewerVisible) invisibleToUser()
                    },
                contentPadding = PaddingValues(
                    start = 10.dp,
                    top = VIEWER_HEADER_OVERLAY_TOP_PADDING,
                    end = 10.dp,
                    bottom = 18.dp
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(count = pageCount, key = { index -> index }) { index ->
                    DocxPageBitmapCard(
                        pageIndex = index,
                        pageCount = pageCount,
                        darkMode = isDarkDocument,
                        renderPageBitmap = renderPageBitmap,
                        onOpenPage = { if (!pageViewerVisible && index in 0 until pageCount) onOpenPage(index) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        if (pageViewerVisible) {
            DocxPageViewer(
                pageCount = pageCount,
                currentPage = currentPage,
                renderPageBitmap = renderPageBitmap,
                preloadPages = preloadPages,
                onPageChange = onPageChange,
                onClose = onClosePageViewer
            )
        }
    }
}

@Composable
private fun DocxPageBitmapCard(
    pageIndex: Int,
    pageCount: Int,
    darkMode: Boolean,
    renderPageBitmap: suspend (Int, Int, Int, Boolean) -> Bitmap?,
    onOpenPage: () -> Unit,
    modifier: Modifier = Modifier
) {
    var bitmap by remember(pageIndex, darkMode) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(pageIndex, darkMode) { mutableStateOf(false) }

    LaunchedEffect(pageIndex, darkMode) {
        bitmap = null
        failed = false
        bitmap = withContext(Dispatchers.IO) {
            renderPageBitmap(pageIndex, DOCX_RENDER_WIDTH, DOCX_RENDER_HEIGHT, darkMode)
                ?.takeUnless { it.isRecycled }
        }
        failed = bitmap == null
    }

    Surface(
        modifier = modifier
            .aspectRatio(DOCX_RENDER_WIDTH.toFloat() / DOCX_RENDER_HEIGHT.toFloat())
            .clickable(onClick = onOpenPage),
        shape = RoundedCornerShape(6.dp),
        color = if (darkMode) Color.Black else Color.White,
        tonalElevation = 1.dp,
        shadowElevation = 3.dp,
        border = BorderStroke(1.dp, allVieOutlineColor(alphaLight = 0.16f, alphaDark = 0.28f))
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val rendered = bitmap
            when {
                rendered != null && !rendered.isRecycled -> {
                    Image(
                        bitmap = rendered.asImageBitmap(),
                        contentDescription = "Page ${pageIndex + 1} of $pageCount",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds
                    )
                }

                failed -> {
                    Text(
                        text = "Unable to render page ${pageIndex + 1}",
                        color = if (darkMode) Color.White else Color.Black,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }

                else -> {
                    CircularProgressIndicator()
                }
            }
        }

    }
}

@Composable
private fun ReportScrollDelta(
    position: Int,
    key: Any?,
    onScrollDelta: (Int) -> Unit
) {
    var lastPosition by remember(key) { mutableIntStateOf(position) }

    LaunchedEffect(position, key) {
        val delta = position - lastPosition
        if (delta != 0) {
            onScrollDelta(delta)
            lastPosition = position
        }
    }
}

@Composable
private fun PlainTextPreview(
    title: String? = null,
    content: String,
    onScrollDelta: (Int) -> Unit
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val scrollMax = max(scrollState.maxValue, 0)
    var controlsVisible by remember(content) { mutableStateOf(true) }
    var controlsToken by remember(content) { mutableIntStateOf(0) }

    fun showControls() {
        controlsVisible = true
        controlsToken += 1
    }

    LaunchedEffect(scrollState.value, scrollMax) {
        if (scrollMax > 0) {
            showControls()
        }
    }
    ReportScrollDelta(
        position = scrollState.value,
        key = content,
        onScrollDelta = onScrollDelta
    )

    LaunchedEffect(controlsVisible, controlsToken, scrollMax) {
        if (controlsVisible && scrollMax > 0) {
            delay(3_000)
            controlsVisible = false
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = MaterialTheme.shapes.large,
        color = allViePanelColor(alphaLight = 0.72f, alphaDark = 0.94f),
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(
                        start = 20.dp,
                        top = VIEWER_HEADER_OVERLAY_TOP_PADDING + 20.dp,
                        end = 46.dp,
                        bottom = 20.dp
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (title != null) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                SelectionContainer {
                    Text(
                        text = content.ifBlank { "No readable content found in this file." },
                        style = MaterialTheme.typography.bodyLarge,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            ScrollPositionSideBar(
                currentScroll = scrollState.value,
                maxScroll = scrollMax,
                isVisible = controlsVisible,
                onSeekScroll = { target ->
                    scope.launch {
                        scrollState.scrollTo(target.coerceIn(0, scrollMax))
                    }
                },
                onInteraction = { showControls() },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp)
            )
        }
    }
}
@Composable
private fun PresentationPreview(
    slides: List<PresentationSlideData>,
    fallbackText: String,
    mode: PresentationMode,
    activeSlide: Int,
    renderSlideBitmap: suspend (Int, Int, Int) -> Bitmap?,
    preloadSlides: (Int, Int) -> Unit,
    onOpenSlide: (Int) -> Unit,
    onSlideChange: (Int) -> Unit,
    onCloseViewer: () -> Unit,
    onScrollDelta: (Int) -> Unit
) {
    val resolvedSlides = remember(slides, fallbackText) {
        val baseSlides = if (slides.isNotEmpty()) {
            slides
        } else {
            fallbackTextToSlides(fallbackText)
        }
        preparePresentationSlides(baseSlides)
    }

    LaunchedEffect(resolvedSlides.size, activeSlide, mode) {
        if (resolvedSlides.isNotEmpty() && mode != PresentationMode.LIST) {
            preloadSlides(activeSlide.coerceIn(0, resolvedSlides.lastIndex), resolvedSlides.size)
        }
    }

    if (resolvedSlides.isEmpty()) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = MaterialTheme.shapes.large,
            color = allViePanelColor(alphaLight = 0.72f, alphaDark = 0.94f),
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            EmptyState(
                title = "Presentation preview unavailable",
                body = "Unable to read slides from this presentation.",
                modifier = Modifier.fillMaxSize()
            )
        }
        return
    }

    when (mode) {
        PresentationMode.VIEW -> {
            PresentationSlideViewer(
                slideCount = resolvedSlides.size,
                currentSlide = activeSlide.coerceIn(0, resolvedSlides.lastIndex),
                renderSlideBitmap = renderSlideBitmap,
                preloadSlides = preloadSlides,
                onSlideChange = onSlideChange,
                onClose = onCloseViewer
            )
            return
        }

        PresentationMode.PLAY -> {
            PresentationPlayMode(
                slides = resolvedSlides,
                currentSlide = activeSlide.coerceIn(0, resolvedSlides.lastIndex),
                renderSlideBitmap = renderSlideBitmap,
                preloadSlides = preloadSlides,
                onSlideChange = onSlideChange,
                onExit = onCloseViewer
            )
            return
        }

        PresentationMode.LIST -> Unit
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = MaterialTheme.shapes.large,
        color = Color.Black,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        val listState = rememberSaveable(saver = LazyListState.Saver) {
            LazyListState()
        }
        val listScrollPosition = (listState.firstVisibleItemIndex * LAZY_LIST_SCROLL_INDEX_WEIGHT) +
            listState.firstVisibleItemScrollOffset

        ReportScrollDelta(
            position = listScrollPosition,
            key = resolvedSlides.size,
            onScrollDelta = onScrollDelta
        )

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 10.dp,
                top = VIEWER_HEADER_OVERLAY_TOP_PADDING,
                end = 10.dp,
                bottom = 18.dp
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(items = resolvedSlides, key = { listIndex, _ -> listIndex }) { listIndex, _ ->
                PresentationSlideBitmapCard(
                    slideIndex = listIndex,
                    renderSlideBitmap = renderSlideBitmap,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onOpenSlide(listIndex) }
                )
            }
        }
    }
}

@Composable
private fun PresentationSlideBitmapCard(
    slideIndex: Int,
    renderSlideBitmap: suspend (Int, Int, Int) -> Bitmap?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var bitmap by remember(slideIndex) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(slideIndex) { mutableStateOf(false) }

    LaunchedEffect(slideIndex) {
        bitmap = null
        failed = false
        bitmap = withContext(Dispatchers.IO) {
            renderSlideBitmap(slideIndex, 1280, 720)
        }
        failed = bitmap == null
    }

    val rendered = bitmap
    val cardAspect = if (rendered != null && !rendered.isRecycled && rendered.height > 0) {
        (rendered.width.toFloat() / rendered.height.toFloat()).coerceIn(0.5f, 3f)
    } else {
        16f / 9f
    }

    Surface(
        modifier = modifier
            .aspectRatio(cardAspect)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(6.dp),
        color = Color.White,
        tonalElevation = 1.dp,
        shadowElevation = 3.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds(),
            contentAlignment = Alignment.Center
        ) {
            val rendered = bitmap
            when {
                rendered != null && !rendered.isRecycled -> {
                    Image(
                        bitmap = rendered.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds
                    )
                }

                failed -> {
                    Text(
                        text = "Unable to render slide ${slideIndex + 1}",
                        color = Color.Black,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }

                else -> {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PresentationSlideViewer(
    slideCount: Int,
    currentSlide: Int,
    renderSlideBitmap: suspend (Int, Int, Int) -> Bitmap?,
    preloadSlides: (Int, Int) -> Unit,
    onSlideChange: (Int) -> Unit,
    onClose: () -> Unit
) {
    val safeSlide = currentSlide.coerceIn(0, slideCount - 1)
    val configuration = LocalConfiguration.current
    val pagerState = rememberPagerState(
        initialPage = safeSlide,
        pageCount = { slideCount }
    )
    var indicatorVisible by rememberSaveable { mutableStateOf(true) }
    var indicatorToken by rememberSaveable { mutableIntStateOf(0) }
    var zoomResetToken by rememberSaveable { mutableIntStateOf(0) }
    var activeSlideZoom by remember(pagerState.currentPage) { mutableStateOf(1f) }

    fun showIndicator() {
        indicatorVisible = true
        indicatorToken += 1
    }

    LaunchedEffect(currentSlide, slideCount) {
        val target = currentSlide.coerceIn(0, slideCount - 1)
        if (pagerState.currentPage != target) {
            pagerState.scrollToPage(target)
        }
    }

    LaunchedEffect(pagerState.currentPage, configuration.orientation) {
        zoomResetToken += 1
        onSlideChange(pagerState.currentPage)
        preloadSlides(pagerState.currentPage, slideCount)
        showIndicator()
    }

    LaunchedEffect(pagerState.isScrollInProgress) {
        if (pagerState.isScrollInProgress) {
            zoomResetToken += 1
        }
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
            .pointerInput(slideCount) {
                detectTapGestures { showIndicator() }
            }
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            userScrollEnabled = activeSlideZoom <= 1.01f
        ) { page ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
            ) {
                ZoomablePresentationSlide(
                    slideIndex = page,
                    resetKey = zoomResetToken,
                    renderSlideBitmap = renderSlideBitmap,
                    onZoomChange = { next ->
                        if (page == pagerState.currentPage) activeSlideZoom = next
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .clipToBounds()
                )
            }
        }

        if (indicatorVisible) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp),
                shape = RoundedCornerShape(99.dp),
                color = allViePanelColor(alphaLight = 0.9f, alphaDark = 0.96f),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, allVieOutlineColor(alphaLight = 0.16f, alphaDark = 0.28f)),
                tonalElevation = 2.dp,
                shadowElevation = 6.dp
            ) {
                Text(
                    text = "Slide ${pagerState.currentPage + 1} / $slideCount",
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        IconButton(
            onClick = onClose,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Close slide viewer",
                tint = Color.White
            )
        }
    }
}

@Composable
private fun ZoomablePresentationSlide(
    slideIndex: Int,
    resetKey: Int,
    renderSlideBitmap: suspend (Int, Int, Int) -> Bitmap?,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    ZoomableOfficePage(
        pageIndex = slideIndex,
        resetKey = resetKey,
        renderPageBitmap = { renderSlideBitmap(it, PRESENTATION_RENDER_WIDTH, PRESENTATION_RENDER_HEIGHT) },
        fallbackAspect = 16f / 9f,
        contentDescription = null,
        failureText = "Unable to render slide ${slideIndex + 1}",
        panInAllDirections = true,
        onZoomChange = onZoomChange,
        modifier = modifier.testTag("pptx-zoom-slide-$slideIndex")
    )
}

@Composable
private fun PresentationPlayMode(
    slides: List<PresentationSlideData>,
    currentSlide: Int,
    renderSlideBitmap: suspend (Int, Int, Int) -> Bitmap?,
    preloadSlides: (Int, Int) -> Unit,
    onSlideChange: (Int) -> Unit,
    onExit: () -> Unit
) {
    val slideIndex = currentSlide.coerceIn(0, slides.lastIndex)
    val configuration = LocalConfiguration.current
    val leftTapInteraction = remember { MutableInteractionSource() }
    val rightTapInteraction = remember { MutableInteractionSource() }
    var renderedBitmap by remember(slideIndex) { mutableStateOf<Bitmap?>(null) }
    var renderFailed by remember(slideIndex) { mutableStateOf(false) }
    var controlsVisible by rememberSaveable { mutableStateOf(true) }
    var controlsToken by rememberSaveable { mutableIntStateOf(0) }

    fun showControls() {
        controlsVisible = true
        controlsToken += 1
    }

    LaunchedEffect(slideIndex) {
        renderedBitmap = null
        renderFailed = false
        renderedBitmap = withContext(Dispatchers.IO) {
            renderSlideBitmap(slideIndex, PRESENTATION_RENDER_WIDTH, PRESENTATION_RENDER_HEIGHT)
        }
        renderFailed = renderedBitmap == null
    }

    LaunchedEffect(slideIndex, configuration.orientation) {
        preloadSlides(slideIndex, slides.size)
        showControls()
    }

    LaunchedEffect(controlsVisible, controlsToken) {
        if (controlsVisible) {
            delay(3_000)
            controlsVisible = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.85f))
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
        ) {
            val containerAspect = if (constraints.maxHeight > 0) {
                constraints.maxWidth.toFloat() / constraints.maxHeight.toFloat()
            } else {
                16f / 9f
            }
            val bitmap = renderedBitmap
            val slideAspect = if (bitmap != null && !bitmap.isRecycled && bitmap.height > 0) {
                (bitmap.width.toFloat() / bitmap.height.toFloat()).coerceIn(0.5f, 3f)
            } else {
                16f / 9f
            }
            val slideModifier = if (containerAspect > slideAspect) {
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(slideAspect)
            } else {
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(slideAspect)
            }

            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                when {
                    bitmap != null && !bitmap.isRecycled -> {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = slideModifier
                        )
                    }

                    renderFailed -> {
                        Text(
                            text = "Unable to render slide ${slideIndex + 1}",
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

        Box(
            modifier = Modifier
                .fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxWidth(0.5f)
                    .fillMaxHeight()
                    .clickable(
                        interactionSource = leftTapInteraction,
                        indication = null
                    ) {
                        showControls()
                        if (slideIndex > 0) {
                            onSlideChange(slideIndex - 1)
                        }
                    }
            )
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxWidth(0.5f)
                    .fillMaxHeight()
                    .clickable(
                        interactionSource = rightTapInteraction,
                        indication = null
                    ) {
                        showControls()
                        if (slideIndex < slides.lastIndex) {
                            onSlideChange(slideIndex + 1)
                        }
                    }
            )
        }

        if (controlsVisible) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(99.dp),
                    color = Color.Black.copy(alpha = 0.44f),
                    contentColor = Color.White
                ) {
                    Text(
                        text = "Slide ${slideIndex + 1} / ${slides.size}",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White
                    )
                }
                IconButton(onClick = onExit) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Exit presentation",
                        tint = Color.White
                    )
                }
            }
        }

    }
}

private fun preparePresentationSlides(slides: List<PresentationSlideData>): List<PresentationSlideData> {
    if (slides.isEmpty()) return emptyList()

    return slides
        .filter { slide ->
            slide.text.isNotBlank() ||
                slide.imageUris.isNotEmpty() ||
                slide.elements.isNotEmpty() ||
                !slide.renderedImageUri.isNullOrBlank()
        }
        .mapIndexed { index, slide ->
            slide.copy(
                index = index + 1,
                widthEmu = slide.widthEmu.coerceAtLeast(1L),
                heightEmu = slide.heightEmu.coerceAtLeast(1L)
            )
        }
}

private fun fallbackTextToSlides(content: String): List<PresentationSlideData> {
    if (content.isBlank()) return emptyList()

    val normalized = content.replace("\r\n", "\n").trim()
    val markerRegex = Regex("(?m)^Slide\\s+\\d+\\b.*$")
    val markers = markerRegex.findAll(normalized).toList()

    if (markers.isEmpty()) {
        return normalized
            .split("\n\n")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(120)
            .mapIndexed { index, body ->
                PresentationSlideData(index = index + 1, text = body)
            }
    }

    val slides = mutableListOf<PresentationSlideData>()
    markers.forEachIndexed { markerIndex, match ->
        val start = match.range.first
        val end = if (markerIndex + 1 < markers.size) {
            markers[markerIndex + 1].range.first
        } else {
            normalized.length
        }
        val chunk = normalized.substring(start, end).trim()
        if (chunk.isNotBlank()) {
            val label = match.value
            val number = Regex("\\d+").find(label)?.value?.toIntOrNull() ?: (markerIndex + 1)
            val body = chunk.replaceFirst(Regex("^Slide\\s+\\d+\\s*\\n?"), "").trim()
            slides.add(PresentationSlideData(index = number, text = body.ifBlank { chunk }))
        }
    }

    return slides.take(120)
}
@Composable
private fun SpreadsheetPreview(
    title: String,
    rows: List<List<String>>,
    onScrollDelta: (Int) -> Unit
) {
    val horizontal = rememberScrollState()
    val vertical = rememberScrollState()
    val scope = rememberCoroutineScope()
    val scrollMax = max(vertical.maxValue, 0)
    var controlsVisible by remember(rows) { mutableStateOf(true) }
    var controlsToken by remember(rows) { mutableIntStateOf(0) }

    fun showControls() {
        controlsVisible = true
        controlsToken += 1
    }

    LaunchedEffect(vertical.value, scrollMax) {
        if (scrollMax > 0) {
            showControls()
        }
    }
    ReportScrollDelta(
        position = vertical.value,
        key = rows,
        onScrollDelta = onScrollDelta
    )

    LaunchedEffect(controlsVisible, controlsToken, scrollMax) {
        if (controlsVisible && scrollMax > 0) {
            delay(3_000)
            controlsVisible = false
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = MaterialTheme.shapes.large,
        color = allViePanelColor(alphaLight = 0.72f, alphaDark = 0.94f)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = VIEWER_HEADER_OVERLAY_TOP_PADDING)
                    .padding(12.dp)
                    .padding(end = 26.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .horizontalScroll(horizontal)
                        .verticalScroll(vertical),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    rows.forEachIndexed { rowIndex, row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (row.isEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                ) {
                                    Text(
                                        text = " ",
                                        modifier = Modifier
                                            .widthIn(min = 120.dp)
                                            .padding(horizontal = 8.dp, vertical = 6.dp)
                                    )
                                }
                            } else {
                                row.forEach { cell ->
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (rowIndex == 0) {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.30f)
                                        },
                                        contentColor = MaterialTheme.colorScheme.onSurface
                                    ) {
                                        Text(
                                            text = cell.ifBlank { " " },
                                            modifier = Modifier
                                                .widthIn(min = 120.dp, max = 260.dp)
                                                .padding(horizontal = 8.dp, vertical = 6.dp),
                                            maxLines = 4,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ScrollPositionSideBar(
                currentScroll = vertical.value,
                maxScroll = scrollMax,
                isVisible = controlsVisible,
                onSeekScroll = { target ->
                    scope.launch {
                        vertical.scrollTo(target.coerceIn(0, scrollMax))
                    }
                },
                onInteraction = { showControls() },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp)
            )
        }
    }
}

private fun openPdfExternally(context: Context, file: FileItem): Boolean {
    val sourceUri = runCatching { Uri.parse(file.uriString) }.getOrNull() ?: return false
    val viewUri = when (sourceUri.scheme?.lowercase(Locale.ROOT)) {
        "file" -> {
            val localFile = File(sourceUri.path.orEmpty())
            if (!localFile.isFile) return false
            runCatching {
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    localFile
                )
            }.getOrNull() ?: return false
        }
        else -> sourceUri
    }

    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(viewUri, "application/pdf")
        clipData = ClipData.newUri(context.contentResolver, file.displayName, viewUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    return runCatching {
        context.startActivity(intent)
        true
    }.getOrElse { false }
}

private fun detectOfficeKind(displayName: String, mimeType: String): OfficeKind {
    if (spreadsheetFormat(displayName, mimeType) == SpreadsheetFormat.CSV) return OfficeKind.SPREADSHEET
    val extension = displayName.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
    return when (extension) {
        "doc", "docx" -> OfficeKind.DOCUMENT
        "ppt", "pptx" -> OfficeKind.PRESENTATION
        "xls", "xlsx" -> OfficeKind.SPREADSHEET
        else -> {
            val normalizedMime = mimeType.lowercase(Locale.ROOT)
            when {
                "word" in normalizedMime -> OfficeKind.DOCUMENT
                "powerpoint" in normalizedMime || "presentation" in normalizedMime -> OfficeKind.PRESENTATION
                "excel" in normalizedMime || "spreadsheet" in normalizedMime -> OfficeKind.SPREADSHEET
                else -> OfficeKind.UNKNOWN
            }
        }
    }
}


