package com.myAllVideoBrowser.util.downloaders

import com.myAllVideoBrowser.DLApplication
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

class DownloadTaskLoggerTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun writtenLogOmitsRawRequestDetailsAndExceptionText() {
        val app = Mockito.mock(DLApplication::class.java)
        Mockito.`when`(app.filesDir).thenReturn(directory.root)
        val logger = DownloadTaskLogger(app)
        val failure = DownloadHttpException(403, "private-remote-error")
        failure.initCause(IllegalStateException("private-cause"))
        logger.error(
            "task",
            "transfer https://private-path.test/media/secret-address?custom=private-key\n" +
                "Authorization: Bearer private-token\nCookie: id=private-value\n" +
                "response ?arbitrary=private-parameter",
            failure
        )
        val written = logger.readTail("task")
        assertTrue(written.contains("transfer"))
        assertTrue(written.contains("DownloadHttpException"))
        assertTrue(written.contains("403"))
        assertFalse(written.contains("secret-address"))
        assertFalse(written.contains("private-"))
        assertFalse(written.contains("https://"))
        assertFalse(written.contains("Caused by"))
    }

    @Test
    fun redact_hidesSensitiveHeadersAndQueryParams() {
        val raw = """
            Cookie: session=secret; secondary=also-secret
            Authorization: Bearer abc
            https://example.com/video.mp4?token=secret&quality=720&signature=abc
        """.trimIndent()

        val redacted = DownloadTaskLogger.redact(raw)

        assertFalse(redacted.contains("session=secret"))
        assertFalse(redacted.contains("also-secret"))
        assertFalse(redacted.contains("Bearer abc"))
        assertFalse(redacted.contains("token=secret"))
        assertFalse(redacted.contains("signature=abc"))
        assertTrue(redacted.contains("quality=720"))
        assertTrue(redacted.contains("<redacted>"))
    }
}
