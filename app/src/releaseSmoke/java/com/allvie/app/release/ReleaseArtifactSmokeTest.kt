package com.allvie.app.release

import android.app.Activity
import android.content.Intent
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** No app class references: the exact installed R8 APK is exercised through Android's UI. */
@RunWith(AndroidJUnit4::class)
class ReleaseArtifactSmokeTest {
    @Test(timeout = 120_000)
    fun installedReleaseOpensDocumentsAndUpdatesRecents() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("com.allvie.app", context.packageName)
        assertEquals("4.2", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
        val root = File(context.cacheDir, "release-smoke-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val monitor = instrumentation.addMonitor("com.allvie.app.MainActivity", null, false)
        var activity: Activity? = null
        fun find(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (index in 0 until node.childCount) find(node.getChild(index), label)?.let { return it }
            return null
        }
        fun await(label: String): AccessibilityNodeInfo {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                find(instrumentation.uiAutomation.rootInActiveWindow, label)?.let { return it }
                SystemClock.sleep(50)
            }
            throw AssertionError("Release screen did not show: $label")
        }
        fun click(label: String) {
            var node: AccessibilityNodeInfo? = await(label)
            while (node != null) {
                if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                node = node.parent
            }
            throw AssertionError("Release control is not clickable: $label")
        }
        fun open(file: File, mime: String, expected: String) {
            val uri = Uri.Builder().scheme("content").authority("${context.packageName}.fileprovider")
                .appendPath("cache_files").appendPath(root.name).appendPath(file.name).build()
            val intent = Intent(Intent.ACTION_VIEW).setClassName(context.packageName, "com.allvie.app.MainActivity")
                .setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (activity == null) {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                activity = monitor.waitForActivityWithTimeout(10_000)
                    ?: throw AssertionError("Release activity did not launch")
            } else instrumentation.runOnMainSync { instrumentation.callActivityOnNewIntent(activity, intent) }
            await(expected)
        }
        try {
            val text = File(root, "release-text.txt").apply { writeText("AllVie 4.2 release text passed") }
            open(text, "text/plain", text.readText())
            click("Back")
            click("Recents")
            await(text.name)
            click(text.name)
            await(text.readText())

            val pdf = File(root, "release-pdf.pdf")
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, 480, 1).create())
                page.canvas.drawColor(android.graphics.Color.WHITE)
                document.finishPage(page)
                pdf.outputStream().use(document::writeTo)
            } finally { document.close() }
            open(pdf, "application/pdf", "PDF page 1")

            val xlsx = zip(File(root, "release-grid.xlsx"), mapOf(
                "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>""",
                "_rels/.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
                "xl/workbook.xml" to """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Release sheet" sheetId="1" r:id="rId1"/></sheets></workbook>""",
                "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
                "xl/worksheets/sheet1.xml" to """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><dimension ref="A1"/><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>Release grid passed</t></is></c></row></sheetData></worksheet>"""
            ))
            open(xlsx, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "A1, Release grid passed")

            val docx = zip(File(root, "release-word.docx"), mapOf(
                "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
                "_rels/.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
                "word/document.xml" to """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>AllVie 4.2 release Word passed</w:t></w:r></w:p><w:sectPr><w:pgSz w:w="12240" w:h="15840"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>"""
            ))
            open(docx, "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "Page 1 of 1")
        } finally {
            instrumentation.removeMonitor(monitor)
            instrumentation.runOnMainSync { activity?.finish() }
            root.deleteRecursively()
        }
    }

    private fun zip(file: File, entries: Map<String, String>): File = file.apply {
        ZipOutputStream(outputStream()).use { output ->
            entries.forEach { (name, xml) ->
                output.putNextEntry(ZipEntry(name))
                output.write(xml.toByteArray(Charsets.UTF_8))
                output.closeEntry()
            }
        }
    }
}
