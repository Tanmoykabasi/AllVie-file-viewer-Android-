package com.allvie.app

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import com.allvie.app.data.preferences.UserPreferencesRepository
import com.allvie.app.domain.model.LayoutMode
import com.allvie.app.domain.model.ThemeMode
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullscreenPreferencesTest {
    @Test
    fun absentSettingIsOffAndRoundtripPreservesExistingPreferences() = runBlocking {
        val directory = java.nio.file.Files.createTempDirectory("allvie-fullscreen").toFile()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(directory, "test.preferences_pb") }
        val repository = UserPreferencesRepository(store)
        val field = com.allvie.app.domain.model.UserPreferences::class.java.getDeclaredField("fullscreenEnabled").apply { isAccessible = true }
        try {
            assertFalse(field.getBoolean(repository.preferencesFlow.first()))
            repository.setThemeMode(ThemeMode.DARK)
            repository.setLayoutMode(LayoutMode.LIST)
            repository.setFullscreenEnabled(true)
            val enabled = repository.preferencesFlow.first()
            assertTrue(field.getBoolean(enabled))
            assertEquals(ThemeMode.DARK, enabled.themeMode)
            assertEquals(LayoutMode.LIST, enabled.layoutMode)
            repository.setFullscreenEnabled(false)
            assertFalse(field.getBoolean(repository.preferencesFlow.first()))
            repository.setFullscreenEnabled(true)
            scope.cancel()
            scope.coroutineContext[kotlinx.coroutines.Job]?.join()
            val reopenedScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            try {
                val reopened = UserPreferencesRepository(PreferenceDataStoreFactory.create(scope = reopenedScope) {
                    File(directory, "test.preferences_pb")
                })
                val restored = reopened.preferencesFlow.first()
                assertTrue(field.getBoolean(restored))
                assertEquals(ThemeMode.DARK, restored.themeMode)
                assertEquals(LayoutMode.LIST, restored.layoutMode)
            } finally {
                reopenedScope.cancel()
                reopenedScope.coroutineContext[kotlinx.coroutines.Job]?.join()
            }
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }
}
