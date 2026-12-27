package com.allvie.app.util

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FileNamesTest {
    @Test fun normalRenameKeepsOriginalExtensionWhenMissing() {
        assertEquals("Quarterly report.pdf", FileNames.renameName(" Quarterly report ", "old.pdf"))
        assertEquals("new.txt", FileNames.renameName("new.txt", "old.pdf"))
    }

    @Test fun renameRejectsTraversalAndPathNamesBeforeNormalization() {
        listOf("", " ", ".", "..", "../outside", "sub/name", "sub\\name", "/absolute.txt", "C:report", "bad\u0000name", "bad\nname").forEach { name ->
            assertThrows(name, IllegalArgumentException::class.java) { FileNames.renameName(name, "original.pdf") }
        }
    }

    @Test fun percentLookingNamesAreNotDecoded() {
        assertEquals("report%20final.pdf", FileNames.renameName("report%20final", "old.pdf"))
    }

    @Test fun canonicalIdentityMergesAliasesButNotDifferentFolders() {
        val root = File(System.getProperty("java.io.tmpdir"), "allvie-identity")
        assertEquals(FileNames.pathIdentity(File(root, "folder/../report.txt").path), FileNames.pathIdentity(File(root, "report.txt").path))
        assertNotEquals(FileNames.pathIdentity(File(root, "one/report.txt").path), FileNames.pathIdentity(File(root, "two/report.txt").path))
    }
}
