package com.allvie.app

import android.app.Application
import com.allvie.app.data.repository.HistoryRepository
import dagger.hilt.android.HiltAndroidApp
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@HiltAndroidApp
class AllVieApplication : Application() {

    @Inject
    lateinit var historyRepository: HistoryRepository

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recentsValidationInFlight = AtomicBoolean(false)

    /**
     * Re-checks every stored Recents reference against its original file off the main thread.
     * Missing files are removed; temporary permission or storage failures keep entries intact.
     */
    fun validateRecentsInBackground() {
        if (!recentsValidationInFlight.compareAndSet(false, true)) return
        backgroundScope.launch {
            try {
                historyRepository.pruneMissingRecents()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed background check must never interfere with the app.
            } finally {
                recentsValidationInFlight.set(false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        validateRecentsInBackground()
    }
}
