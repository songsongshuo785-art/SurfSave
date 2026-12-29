package com.myAllVideoBrowser.util

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Helpers for diagnostic log lines that must never contain full signed URLs or header values. */
internal object DiagnosticLogRedaction {
    /** Throwable messages, causes and stack traces may include request URLs or credentials. */
    fun errorType(error: Throwable?): String =
        error?.javaClass?.simpleName?.takeIf { it.isNotBlank() } ?: "unknown"

    fun host(url: String?): String =
        url?.trim()?.toHttpUrlOrNull()?.host ?: "unknown"

    fun headerNames(names: Collection<String>): String =
        names.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .joinToString(",")
            .ifBlank { "none" }
}
