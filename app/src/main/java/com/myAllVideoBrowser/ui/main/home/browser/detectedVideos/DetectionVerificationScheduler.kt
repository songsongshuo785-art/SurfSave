package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.repository.VideoRepository
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.scheduler.BaseSchedulers
import com.myAllVideoBrowser.util.scheduler.awaitScheduled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.Request

internal data class VerifyRequestContext(
    val request: Request,
    val isM3u8: Boolean,
    val isMpd: Boolean,
    val hlsTitle: String?,
    val pageGeneration: Long,
    val runId: Long = 0
) {
    val url get() = request.url.toString()

    fun upgrade(incoming: VerifyRequestContext): VerifyRequestContext? {
        if (incoming.pageGeneration != pageGeneration) return null
        val next = DetectionRequestContextPolicy.mergeVerifyContext(
            active = request,
            incoming = incoming.request,
            activeIsM3u8 = isM3u8,
            incomingIsM3u8 = incoming.isM3u8,
            activeIsMpd = isMpd,
            incomingIsMpd = incoming.isMpd
        ) ?: return null
        return copy(
            request = next.request, isM3u8 = next.isM3u8, isMpd = next.isMpd,
            hlsTitle = incoming.hlsTitle?.takeIf(String::isNotBlank) ?: hlsTitle
        )
    }

    override fun toString() = "Verify(host=${request.url.host}, generation=$pageGeneration, run=$runId)"
}

/** The activity map, the pending upgrade and the run identity change in a single transaction.
 * A lazy job may be installed under the lock. Starting it or cancelling another job may call
 * completion handlers synchronously, so both operations always happen after leaving the lock.
 */
internal class DetectionVerificationScheduler(
    private val scope: CoroutineScope,
    private val schedulers: BaseSchedulers,
    private val repository: VideoRepository,
    private val currentGeneration: () -> Long,
    private val useLegacy: () -> Boolean,
    private val checkAudio: () -> Boolean,
    private val activeChanged: (VerifyRequestContext?) -> Unit,
    private val publish: (VerifyRequestContext, Result<VideoInfo?>) -> Unit
) {
    private class Run(val context: VerifyRequestContext, val job: Job) {
        var pending: VerifyRequestContext? = null
    }

    private val ownership = VerifyRunOwnership()
    private val active = mutableMapOf<String, Run>()
    private val lock = Any()

    fun loadingUrls(): Set<String> = synchronized(lock) {
        val generation = currentGeneration()
        active.values.filter { it.context.pageGeneration == generation }
            .mapTo(linkedSetOf()) { it.context.url }
    }

    fun owns(request: VerifyRequestContext): Boolean =
        currentGeneration() == request.pageGeneration &&
            ownership.isOwner(request.url, request.pageGeneration, request.runId)

    fun submit(input: VerifyRequestContext) {
        val (next, replaced) = synchronized(lock) {
            if (input.pageGeneration != currentGeneration()) return
            val current = active[input.url]
            when (val claim = ownership.claim(input.url, input.pageGeneration)) {
                is VerifyRunOwnership.ClaimResult.Stale -> return
                is VerifyRunOwnership.ClaimResult.Duplicate -> {
                    val run = checkNotNull(current)
                    val upgraded = run.context.upgrade(input) ?: return
                    val pending = run.pending
                    run.pending = if (pending == null) upgraded else pending.upgrade(upgraded) ?: pending
                    return
                }
                is VerifyRunOwnership.ClaimResult.Granted -> {
                    val installed = install(input.copy(runId = claim.runId))
                    installed to current?.job
                }
            }
        }
        replaced?.cancel()
        start(next)
    }

    private fun install(context: VerifyRequestContext): Run {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                schedulers.videoService.awaitScheduled {
                    if (!owns(context)) null else verify(context)
                }.let { Result.success(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLogger.e("DETECTION_TASK: $context error=${error.javaClass.simpleName}")
                Result.failure(error)
            }
            schedulers.mainThread.awaitScheduled {
                if (owns(context)) publish(context, result)
            }
        }
        return Run(context, job).also { active[context.url] = it }
    }

    private fun verify(context: VerifyRequestContext): VideoInfo? {
        val audio = checkAudio()
        val info = if (!useLegacy() && (context.isM3u8 || context.isMpd)) {
            repository.getVideoInfoBySuperXDetector(context.request, context.isM3u8, context.isMpd, audio)
        } else {
            repository.getVideoInfo(context.request, false, audio)
        }
        return if (info?.isM3u8 == true && !context.hlsTitle.isNullOrEmpty()) {
            info.copy(title = context.hlsTitle)
        } else info
    }

    private fun start(run: Run) {
        run.job.invokeOnCompletion { failure -> finish(run.context, failure == null) }
        if (!owns(run.context)) {
            run.job.cancel()
            return
        }
        activeChanged(run.context)
        run.job.start()
    }

    private fun finish(context: VerifyRequestContext, allowUpgrade: Boolean) {
        val next = synchronized(lock) {
            if (!ownership.releaseIfOwner(context.url, context.pageGeneration, context.runId)) return
            val pending = active.remove(context.url)?.pending
            if (allowUpgrade && pending != null && pending.pageGeneration == currentGeneration()) {
                val claim = ownership.claim(pending.url, pending.pageGeneration)
                check(claim is VerifyRunOwnership.ClaimResult.Granted)
                install(pending.copy(runId = claim.runId))
            } else null
        }
        if (next != null) start(next) else activeChanged(null)
    }

    fun cancelAll() {
        val jobs = synchronized(lock) {
            ownership.clear()
            active.values.map { it.job }.also { active.clear() }
        }
        jobs.forEach { it.cancel() }
        activeChanged(null)
    }
}
