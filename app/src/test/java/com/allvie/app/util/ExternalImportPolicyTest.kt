package com.allvie.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

class ExternalImportPolicyTest {
    @Test fun usefulResolverMimeBeatsGenericIncomingMime() {
        assertEquals("application/pdf", ExternalImportPolicy.mimeType("application/octet-stream", "application/pdf", "Report"))
    }

    @Test fun usefulIncomingMimeTakesPrecedence() {
        assertEquals("text/plain", ExternalImportPolicy.mimeType("text/plain", "application/pdf", "Report.pdf"))
    }

    @Test fun csvExtensionSuppliesMime() {
        assertEquals("text/csv", ExternalImportPolicy.mimeType(null, null, "report.csv"))
    }

    @Test fun genericMimeFallsBackToCaseInsensitiveExtension() {
        assertEquals("application/pdf", ExternalImportPolicy.mimeType("*/*", "application/octet-stream", "REPORT.PDF"))
    }

    @Test fun mimeParametersAndWhitespaceAreNormalized() {
        assertEquals("text/plain", ExternalImportPolicy.mimeType(" TEXT/PLAIN; charset=UTF-8 ", null, "Report"))
    }

    @Test fun malformedMimeFallsBackToProvider() {
        assertEquals("text/csv", ExternalImportPolicy.mimeType("unknown", "text/csv", "Report"))
    }

    @Test fun unknownExtensionAndMissingMimeRemainGeneric() {
        assertEquals("application/octet-stream", ExternalImportPolicy.mimeType(null, null, "report.unknown"))
    }
}
