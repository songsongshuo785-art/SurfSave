package com.myAllVideoBrowser.util

import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticLogRedactionTest {
    @Test
    fun host_neverIncludesPathQueryOrSignedToken() {
        assertEquals(
            "cdn.hdcdn.store",
            DiagnosticLogRedaction.host(
                "https://cdn.hdcdn.store/1798520348/token/hls/1268900/index0.ts?sig=secret#frag"
            )
        )
        assertEquals("unknown", DiagnosticLogRedaction.host(null))
        assertEquals("unknown", DiagnosticLogRedaction.host(""))
        assertEquals("unknown", DiagnosticLogRedaction.host("not a url"))
    }

    @Test
    fun headerNames_areSortedDeduplicatedAndNeverCarryValues() {
        assertEquals(
            "User-Agent,origin",
            DiagnosticLogRedaction.headerNames(
                listOf("origin", "User-Agent", "User-Agent", " ", "\t")
            )
        )
        assertEquals("none", DiagnosticLogRedaction.headerNames(emptyList()))
    }

    @Test
    fun errorTypeOmitsMessageAndNestedCause() {
        val cause = IllegalArgumentException("Cookie: private")
        val error = java.io.IOException("https://media.example/file?token=secret", cause)
        assertEquals("IOException", DiagnosticLogRedaction.errorType(error))
        assertEquals("unknown", DiagnosticLogRedaction.errorType(null))
    }
}
