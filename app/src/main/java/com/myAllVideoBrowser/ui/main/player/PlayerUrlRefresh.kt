package com.myAllVideoBrowser.ui.main.player

import android.net.Uri
import android.webkit.CookieManager
import com.myAllVideoBrowser.data.repository.VideoRepository
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.MediaRequestHeaderPolicy
import com.myAllVideoBrowser.util.PlaybackRequestContextPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/** A single attempt per playback session, even when multiple HTTP errors arrive together. */
internal class PlayerUrlRefresh(
    private val repository: VideoRepository,
    private val cookie: (String) -> String? = { CookieManager.getInstance().getCookie(it) },
    private val io: CoroutineDispatcher = Dispatchers.IO
) {
    private var attempted = false

    fun claim(input: PlaybackInput, status: Int?): Boolean {
        if (attempted || input.source != VideoPlayerFragment.SOURCE_BROWSER ||
            (status != 401 && status != 403)
        ) return false
        attempted = true
        return true
    }

    suspend fun refresh(input: PlaybackInput): PlaybackInput? {
        val plan = PlaybackRefreshPlanResolver.resolve(input.superX, input.kind)
        val target = PlaybackRefreshSourceResolver.resolve(
            plan, input.pageUrl, input.entryUrl, input.url.toString(), input.extractorInput
        ) ?: return null
        return try {
            val request = buildRefreshRequest(input, plan, target)
            val format = withContext(io) {
                val result = if (plan.useSuperXDetector) {
                    repository.refreshVideoInfoBySuperXDetector(request, plan.isHls, plan.isDash, false)
                } else {
                    repository.getVideoInfo(request, plan.isHls || plan.isDash, false)
                }
                PlaybackFormatRefreshMatcher.find(
                    result?.formats?.formats.orEmpty(), input.formatId, input.height, input.kind
                )
            } ?: return null
            val url = format.url?.takeIf(String::isNotBlank)
                ?: format.manifestUrl?.takeIf(String::isNotBlank) ?: return null
            val groups = PlaybackRequestContextPolicy.resolveHeaderGroups(
                format, input.pageUrl, plan.useSuperXDetector, url, cookie
            )
            input.copy(
                url = Uri.parse(url),
                headers = groups.mediaHeaders.toMap(),
                kind = PlaybackMediaKindResolver.resolve(format),
                formatId = format.formatId.orEmpty(),
                height = format.height,
                extractedAt = System.currentTimeMillis(),
                pageUrl = groups.sourcePageUrl.ifBlank { input.pageUrl },
                entryUrl = if (plan.useSuperXDetector) groups.manifestEntryUrl else input.entryUrl,
                entryHeaders = if (plan.useSuperXDetector) groups.manifestEntryHeaders.toMap() else input.entryHeaders
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.w("PLAYER_REFRESH: failed kind=${input.kind} error=${error.javaClass.simpleName}")
            null
        }
    }

    private fun buildRefreshRequest(
        input: PlaybackInput, plan: PlaybackRefreshPlan, targetUrl: String
    ): Request {
        if (plan.useSuperXDetector) {
            val entryCookie = cookie(targetUrl)
            val entryHeaders = MediaRequestHeaderPolicy.forPlayback(
                input.entryHeaders,
                entryCookie,
                input.pageUrl.takeIf { MediaRequestHeaderPolicy.originOf(it) != null },
                targetUrl
            )
            val scoped = MediaRequestHeaderPolicy.forTarget(
                entryHeaders,
                targetUrl,
                targetUrl
            )
            return Request.Builder().url(targetUrl).get().apply {
                scoped.forEach { (name, value) -> header(name, value) }
            }.build()
        }

        val sourceCookie = cookie(targetUrl)
        val userAgent = input.headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
        return Request.Builder().url(targetUrl).get().apply {
            if (!userAgent.isNullOrBlank()) header("User-Agent", userAgent)
            if (!sourceCookie.isNullOrBlank()) header("Cookie", sourceCookie)
        }.build()
    }
}
