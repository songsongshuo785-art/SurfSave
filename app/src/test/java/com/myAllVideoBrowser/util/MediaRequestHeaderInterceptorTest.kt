package com.myAllVideoBrowser.util

import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaRequestHeaderInterceptorTest {
    private val pageUrl = "https://hsex.men/video-1268900.htm"
    private val credentialOriginUrl = "https://media.example/master.m3u8"

    private fun request(url: String, headers: Map<String, String> = emptyMap()): Request =
        Request.Builder().url(url).headers(headers.toHeaders()).build()

    @Test
    fun sameOriginRequest_keepsCredentialsAndAddsPageOrigin() {
        val stored = mapOf(
            "Cookie" to "session=1",
            "Authorization" to "Bearer token",
            "User-Agent" to "SurfSave",
            "Referer" to pageUrl
        )

        val result = MediaRequestHeaderInterceptor.applyToRequest(
            request("https://media.example/master.m3u8"),
            stored,
            credentialOriginUrl
        )

        assertEquals("session=1", result.headers["Cookie"])
        assertEquals("Bearer token", result.headers["Authorization"])
        assertEquals("SurfSave", result.headers["User-Agent"])
        assertEquals(pageUrl, result.headers["Referer"])
        assertEquals("https://hsex.men", result.headers["Origin"])
    }

    @Test
    fun crossOriginSegment_stripsCredentialsAndKeepsSafeContext() {
        val stored = mapOf(
            "Cookie" to "session=1",
            "Authorization" to "Bearer token",
            "User-Agent" to "SurfSave",
            "Referer" to pageUrl
        )

        val result = MediaRequestHeaderInterceptor.applyToRequest(
            request("https://segment.cdn.example/index0.ts"),
            stored,
            credentialOriginUrl
        )

        assertNull(result.headers["Cookie"])
        assertNull(result.headers["Authorization"])
        assertEquals("SurfSave", result.headers["User-Agent"])
        assertEquals(pageUrl, result.headers["Referer"])
        assertEquals("https://hsex.men", result.headers["Origin"])
    }

    @Test
    fun protocolHeadersGeneratedByMedia3_arePreservedAndNotOverriddenByStoredHeaders() {
        val stored = mapOf(
            "Cookie" to "session=1",
            "User-Agent" to "SurfSave",
            "Referer" to pageUrl,
            "Range" to "bytes=0-1",
            "Accept-Encoding" to "br"
        )
        val original = request(
            "https://segment.cdn.example/index0.ts",
            mapOf(
                "Range" to "bytes=100-199",
                "Accept-Encoding" to "gzip"
            )
        )

        val result = MediaRequestHeaderInterceptor.applyToRequest(
            original,
            stored,
            credentialOriginUrl
        )

        assertEquals("bytes=100-199", result.headers["Range"])
        assertEquals("gzip", result.headers["Accept-Encoding"])
        assertEquals("SurfSave", result.headers["User-Agent"])
        assertNull(result.headers["Cookie"])
    }

    @Test
    fun crossHostRedirect_stripsCredentialsOnRedirectedHopAndKeepsRange() {
        val origin = MockWebServer()
        val destination = MockWebServer()
        origin.start()
        destination.start()
        try {
            origin.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", destination.url("/segment.ts"))
            )
            destination.enqueue(MockResponse().setBody("segment"))

            val stored = mapOf(
                "Cookie" to "session=private",
                "Authorization" to "Bearer private",
                "User-Agent" to "SurfSave test",
                "Referer" to pageUrl
            )
            val client = OkHttpClient.Builder()
                .addNetworkInterceptor(
                    MediaRequestHeaderInterceptor(stored, origin.url("/master.m3u8").toString())
                )
                .build()
            val request = Request.Builder()
                .url(origin.url("/segment.ts"))
                .header("Range", "bytes=0-10")
                .build()

            client.newCall(request).execute().use { response ->
                assertEquals("segment", response.body?.string())
            }

            val first = origin.takeRequest()
            assertEquals("session=private", first.getHeader("Cookie"))
            assertEquals("Bearer private", first.getHeader("Authorization"))
            assertEquals("bytes=0-10", first.getHeader("Range"))
            assertEquals("https://hsex.men", first.getHeader("Origin"))

            val redirected = destination.takeRequest()
            assertNull(redirected.getHeader("Cookie"))
            assertNull(redirected.getHeader("Authorization"))
            assertEquals("SurfSave test", redirected.getHeader("User-Agent"))
            assertEquals(pageUrl, redirected.getHeader("Referer"))
            assertEquals("https://hsex.men", redirected.getHeader("Origin"))
            assertEquals("bytes=0-10", redirected.getHeader("Range"))
        } finally {
            origin.shutdown()
            destination.shutdown()
        }
    }
}
