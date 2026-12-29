package com.myAllVideoBrowser.util.media.adapters.kvs

/** Both page-first and candidate-first arrivals converge on the same document-local payload. */
internal class KvsAttachmentSession {
    class Capture(val page: String, val source: String, val payload: KvsFlashvarsAdapter.Payload)

    private var generation = -1L
    private var captured: Capture? = null
    private var attachedId: String? = null

    fun begin(next: Long) {
        generation = next
        captured = null
        attachedId = null
    }

    fun record(expected: Long, capture: Capture): Boolean {
        if (expected != generation) return false
        if (captured?.page != capture.page) attachedId = null
        captured = capture
        return true
    }

    fun pending(expected: Long, page: String): Capture? =
        captured?.takeIf { expected == generation && page == it.page }

    fun wasApplied(expected: Long, page: String, id: String) =
        pending(expected, page) != null && id == attachedId

    fun applied(expected: Long, capture: Capture, id: String) {
        if (expected == generation && capture === captured) attachedId = id
    }
}
