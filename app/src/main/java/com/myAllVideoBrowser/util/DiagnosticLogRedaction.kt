package com.myAllVideoBrowser.util

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Helpers for diagnostic log lines that must never contain full signed URLs or header values. */
internal object DiagnosticLogRedaction {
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
