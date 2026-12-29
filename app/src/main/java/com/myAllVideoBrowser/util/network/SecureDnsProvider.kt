package com.myAllVideoBrowser.util.network

/** Enum names are persisted in preferences. */
enum class SecureDnsProvider(val url: String) {
    CLOUDFLARE("https://cloudflare-dns.com/dns-query"),
    QUAD9("https://dns.quad9.net/dns-query"),
    ADGUARD("https://dns.adguard-dns.com/dns-query"),
    CUSTOM("");

    fun getCleanUrl(customUrlForProvider: String? = null): String? {
        val urlToParse = if (this == CUSTOM) {
            customUrlForProvider ?: return null
        } else {
            this.url
        }

        if (urlToParse.isBlank()) return null

        // Check if it's a DNS Stamp and decode it
        return if (urlToParse.startsWith("sdns://")) {
            DnsStampHelper.decodeDnsStamp(urlToParse)?.toString()
        } else {
            // It's already a clean URL, so return it directly
            urlToParse
        }
    }
}
