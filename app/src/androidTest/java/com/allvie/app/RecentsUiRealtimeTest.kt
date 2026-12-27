package com.allvie.app

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Reads the Android accessibility tree without waiting for Compose animations to become idle. */
@RunWith(AndroidJUnit4::class)
class RecentsUiRealtimeTest {
    @Test(timeout = 60_000)
    fun openingAndReopeningDocumentsUpdatesVisibleRecentsInTheSameSession() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        assertEquals("com.allvie.app.qa", context.packageName)
        val history = (context as AllVieApplication).historyRepository
        val id = "recents-${UUID.randomUUID().toString().take(8)}"
        val root = File(context.cacheDir, id).apply { check(mkdirs()) }
        val first = File(root, "$id-first.txt").apply { writeText("First live Recents document $id") }
        val second = File(root, "$id-second.txt").apply { writeText("Second live Recents document $id") }
        val uris = listOf(first, second).associateWith {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
        }
        fun intent(file: File) = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW).setDataAndType(uris.getValue(file), "text/plain")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString() == text || node.contentDescription?.toString() == text) return node
            for (index in 0 until node.childCount) find(node.getChild(index), text)?.let { return it }
            return null
        }
        fun awaitNode(text: String): AccessibilityNodeInfo {
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < deadline) {
                find(instrumentation.uiAutomation.rootInActiveWindow, text)?.let { return it }
                SystemClock.sleep(50)
            }
            throw AssertionError("Expected visible Android screen text: $text")
        }
        fun click(text: String) {
            var node: AccessibilityNodeInfo? = awaitNode(text)
            while (node != null) {
                if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                node = node.parent
            }
            throw AssertionError("Expected clickable Android screen text: $text")
        }
        fun assertBefore(earlier: File, later: File) {
            val a = Rect().also { awaitNode(earlier.name).getBoundsInScreen(it) }
            val b = Rect().also { awaitNode(later.name).getBoundsInScreen(it) }
            assertTrue("${earlier.name} must appear before ${later.name}",
                a.top < b.top || (a.top == b.top && a.left < b.left))
        }
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        var activity: MainActivity? = null
        try {
            context.startActivity(intent(first).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            activity = monitor.waitForActivityWithTimeout(10_000) as? MainActivity
                ?: throw AssertionError("QA activity did not launch")
            awaitNode(first.readText())
            click("Back")
            click("Recents")
            awaitNode(first.name)
            instrumentation.runOnMainSync { instrumentation.callActivityOnNewIntent(activity, intent(second)) }
            awaitNode(second.readText())
            click("Back")
            assertBefore(second, first)
            click(first.name)
            awaitNode(first.readText())
            click("Back")
            assertBefore(first, second)
        } finally {
            instrumentation.removeMonitor(monitor)
            instrumentation.runOnMainSync { activity?.finish() }
            runBlocking { withTimeout(10_000) { uris.values.forEach { history.removeFile(it.toString()) } } }
            root.deleteRecursively()
        }
    }
}
