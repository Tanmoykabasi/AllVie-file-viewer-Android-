package com.allvie.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import com.allvie.app.ui.FullscreenWindowEffect
import com.allvie.app.ui.LocalFullscreenEnabled
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.allvie.app.data.preferences.UserPreferencesRepository
import com.allvie.app.data.repository.ExternalFileImporter
import com.allvie.app.domain.model.FileItem
import com.allvie.app.domain.model.UserPreferences
import com.allvie.app.ui.AllVieApp
import com.allvie.app.ui.theme.AllVieTheme
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface ExternalImportState {
    data object Idle : ExternalImportState
    data class Importing(val bytesCopied: Long = 0, val totalBytes: Long? = null) : ExternalImportState
    data class Ready(val requestId: Long, val file: FileItem) : ExternalImportState
    data class Failed(val message: String) : ExternalImportState
}

@HiltViewModel
class ExternalImportViewModel @Inject constructor(
    private val importer: ExternalFileImporter,
    private val savedStateHandle: SavedStateHandle
) : ViewModel() {
    private val _state = MutableStateFlow<ExternalImportState>(ExternalImportState.Idle)
    val state: StateFlow<ExternalImportState> = _state.asStateFlow()
    private var job: Job? = null
    private var requestId = 0L
    private var launchSubmitted = false

    fun handleLaunchIntent(intent: Intent) {
        if (launchSubmitted || savedStateHandle.get<Boolean>("externalIntentConsumed") == true) return
        launchSubmitted = true
        handleIntent(intent)
    }

    fun handleIntent(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        open(uri, intent.type, intent.flags)
    }

    fun open(uri: Uri, mimeType: String?, flags: Int) {
        cancel()
        savedStateHandle["externalIntentConsumed"] = false
        val id = ++requestId
        _state.value = ExternalImportState.Importing()
        job = viewModelScope.launch {
            try {
                val file = importer.import(uri, mimeType, flags) { copied, total ->
                    if (id == requestId) _state.value = ExternalImportState.Importing(copied, total)
                }
                if (id == requestId) {
                    importer.retain(file.uriString)
                    _state.value = ExternalImportState.Ready(id, file)
                }
            } catch (_: TimeoutCancellationException) {
                if (id == requestId) _state.value = ExternalImportState.Failed("Import timed out. Try another document provider.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (id == requestId) _state.value = ExternalImportState.Failed(failure.message ?: "Unable to import the selected document.")
            }
        }
    }

    fun consume(id: Long) {
        val ready = _state.value as? ExternalImportState.Ready ?: return
        if (ready.requestId != id) return
        importer.release(ready.file.uriString)
        _state.value = ExternalImportState.Idle
        savedStateHandle["externalIntentConsumed"] = true
    }

    fun cancel() {
        requestId++
        job?.cancel()
        job = null
        (_state.value as? ExternalImportState.Ready)?.let { importer.release(it.file.uriString) }
        _state.value = ExternalImportState.Idle
        savedStateHandle["externalIntentConsumed"] = true
    }

    fun clearError() { _state.value = ExternalImportState.Idle }

    override fun onCleared() {
        (_state.value as? ExternalImportState.Ready)?.let { importer.release(it.file.uriString) }
        super.onCleared()
    }
}

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var preferencesRepository: UserPreferencesRepository
    private val importViewModel: ExternalImportViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        removeSystemBarScrims()
        importViewModel.handleLaunchIntent(intent)
        setContent {
            val preferences by preferencesRepository.preferencesFlow.collectAsStateWithLifecycle(initialValue = UserPreferences())
            val importState by importViewModel.state.collectAsStateWithLifecycle()
            var hasStorageAccess by remember { mutableStateOf(applicationContext.hasStorageAccess()) }
            val readPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                hasStorageAccess = applicationContext.hasStorageAccess()
            }
            val allFilesAccessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                hasStorageAccess = applicationContext.hasStorageAccess()
            }
            val requestStorageAccess: () -> Unit = {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                        if (Environment.isExternalStorageManager()) hasStorageAccess = true
                        else {
                            val target = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName"))
                            try { allFilesAccessLauncher.launch(target) }
                            catch (_: android.content.ActivityNotFoundException) {
                                try { allFilesAccessLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                                catch (_: android.content.ActivityNotFoundException) {
                                    android.widget.Toast.makeText(this, "Storage access settings are unavailable on this device.", android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                    Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && !Environment.isExternalStorageLegacy() -> Unit
                    else -> readPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
            DisposableEffect(this@MainActivity) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) hasStorageAccess = applicationContext.hasStorageAccess()
                }
                lifecycle.addObserver(observer)
                onDispose { lifecycle.removeObserver(observer) }
            }
            AllVieTheme(themeMode = preferences.themeMode) {
                FullscreenWindowEffect(
                    activity = this@MainActivity,
                    enabled = preferences.fullscreenEnabled,
                    darkTheme = MaterialTheme.colorScheme.background.luminance() < 0.5f
                )
                CompositionLocalProvider(LocalFullscreenEnabled provides preferences.fullscreenEnabled) {
                    AllVieApp(
                        fullscreenEnabled = preferences.fullscreenEnabled,
                        hasStorageAccess = hasStorageAccess,
                        onRequestStorageAccess = requestStorageAccess,
                        importState = importState,
                        onCancelImport = importViewModel::cancel,
                        onImportConsumed = importViewModel::consume,
                        onClearImportError = importViewModel::clearError
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        importViewModel.handleIntent(intent)
    }

    private fun removeSystemBarScrims() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
    }
}

internal fun Context.hasStorageAccess(): Boolean = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
    Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && !Environment.isExternalStorageLegacy() -> false
    else -> ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}
