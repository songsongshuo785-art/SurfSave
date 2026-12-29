package com.myAllVideoBrowser.util.media.adapters.kvs

import org.junit.Assert.*
import org.junit.Test

class KvsAttachmentSessionTest {
    @Test fun staleCaptureAndLateAcknowledgementCannotReplaceANewDocument() {
        val page = "https://example.org/watch"
        val store = KvsAttachmentSession()
        val payload = KvsFlashvarsAdapter.Payload(page, emptyList(), 0, 0, 0)
        val first = KvsAttachmentSession.Capture(page, page, payload)
        val second = KvsAttachmentSession.Capture(page, page, payload)
        store.begin(1)
        assertTrue(store.record(1, first))
        assertSame(first, store.pending(1, page))
        assertNull(store.pending(1, "$page/other"))
        store.begin(2)
        assertFalse(store.record(1, first))
        assertNull(store.pending(2, page))
        assertTrue(store.record(2, second))
        store.applied(1, first, "id")
        store.applied(2, first, "id")
        assertFalse(store.wasApplied(2, page, "id"))
        store.applied(2, second, "id")
        assertTrue(store.wasApplied(2, page, "id"))
        assertFalse(store.wasApplied(2, page, "other"))
    }
}
