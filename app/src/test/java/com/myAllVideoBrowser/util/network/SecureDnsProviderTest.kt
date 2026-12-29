package com.myAllVideoBrowser.util.network

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SecureDnsProviderTest {
    @Test
    fun persistedNamesResolveToTheSameEndpoints() {
        assertEquals(
            mapOf(
                "CLOUDFLARE" to "https://cloudflare-dns.com/dns-query",
                "QUAD9" to "https://dns.quad9.net/dns-query",
                "ADGUARD" to "https://dns.adguard-dns.com/dns-query",
                "CUSTOM" to null
            ),
            SecureDnsProvider.entries.associate { it.name to it.getCleanUrl() }
        )
    }

    @Test
    fun customEndpointAcceptsBothDnsStampAndLiteralAddress() {
        val provider = SecureDnsProvider.CUSTOM
        val literal = "https://dns.example/dns-query"
        assertEquals(literal, provider.getCleanUrl(literal))
        assertEquals(
            "https://dns.example:443/dns-query",
            provider.getCleanUrl("sdns://AgAAAAAAAAAAAAALZG5zLmV4YW1wbGUKL2Rucy1xdWVyeQ")
        )
        assertNull(provider.getCleanUrl("   "))
        assertNull(provider.getCleanUrl("sdns://"))
    }
}
