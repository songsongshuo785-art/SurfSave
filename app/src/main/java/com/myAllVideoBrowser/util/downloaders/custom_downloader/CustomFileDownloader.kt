package com.myAllVideoBrowser.util.downloaders.custom_downloader

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.downloaders.DownloadHttpException
import com.myAllVideoBrowser.util.downloaders.DownloadRetryPolicy
import com.myAllVideoBrowser.util.downloaders.DownloadTaskLogger
import com.myAllVideoBrowser.util.downloaders.super_x_downloader.ScopedHttpRequestExecutor
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.random.Random
import okhttp3.Call
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

interface DownloadListener {
    fun onSuccess()

    fun onFailure(e: Throwable)

    fun onProgressUpdate(downloadedBytes: Long, totalBytes: Long)

    fun onChunkProgressUpdate(downloadedBytes: Long, allBytesChunk: Long, chunkIndex: Int)

    fun onChunkFailure(e: Throwable, index: CustomFileDownloader.Chunk)
}

class CustomFileDownloader(
    private val url: URL,
    private val file: File,
    private val threadCount: Int,
    private val headers: Map<String, String>,
    private val client: OkHttpClient,
    private val listener: DownloadListener?,
    private val isForceStreamDownloadMode: Boolean,
    private val credentialOriginUrl: String? = null,
    private val controlsPrepared: Boolean = false,
    private val dashLegacyFile: File? = null,
) {
    private val executorService: ExecutorService = Executors.newFixedThreadPool(threadCount)
    private val isPaused = AtomicBoolean(false)

    private val isSaved = AtomicBoolean(false)
    private val isCanceled = AtomicBoolean(false)
    private val isSystemInterrupted = AtomicBoolean(false)
    private val activeCalls = CopyOnWriteArrayList<Call>()
    private val isTerminalCallbackDelivered = AtomicBoolean(false)
    private var lastProgressUpdate = AtomicLong(0L)
    private val totalBytesAll = AtomicLong(0L)
    private lateinit var totalBytesChunks: AtomicLongArray
    private lateinit var copiedBytesChunks: AtomicLongArray
    private lateinit var activeResourceIdentity: ResourceIdentity
    private val callBackIntervalMin = 1000

    companion object {
        const val PAUSE_ACTION = "PAUSE_ACTION"

        const val STOPPED_AND_SAVE_ACTION = "STOPPED_AND_SAVE_ACTION"

        const val CANCELED_ACTION = "CANCELED_ACTION"

        internal const val SYSTEM_INTERRUPTED_ACTION = "SYSTEM_INTERRUPTED_ACTION"

        private val CONTENT_RANGE_PATTERN =
            Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)
        private const val RANGE_LAYOUT_FILE_NAME = "range_layout_v1.json"
        private const val RANGE_LAYOUT_SCHEMA_VERSION = 1
        private const val MAX_CHUNK_RETRIES = 3

        fun pause(fileToPause: File) {
            if (fileToPause.isDirectory) {
                throw Error("fileToPause is directory")
            }
            File(fileToPause.parentFile, Helper.PAUSE_FILE_NAME).createNewFile()
        }

        fun pauseByDownloadsFolder(directoryToPause: File) {
            if (!directoryToPause.isDirectory) {
                throw Error("fileToPause is not dir")
            }
            File(directoryToPause.parentFile, Helper.PAUSE_FILE_NAME).createNewFile()
        }

        fun stopAndSave(fileToSave: File) {
            if (fileToSave.isDirectory) {
                throw Error("fileToSave is directory")
            }
            val isPaused = Helper.isPaused(fileToSave)
            File(fileToSave.parentFile, Helper.SAVE_FILE_NAME).createNewFile()
            if (isPaused) {
                Helper.unPause(fileToSave)
            }
        }

        fun isPaused(fileToPause: File): Boolean {
            if (fileToPause.isDirectory) {
                throw Error("fileToPause is directory")
            }
            return Helper.isPaused(fileToPause)
        }

        fun isStoppedAndSave(fileToSave: File): Boolean {
            if (fileToSave.isDirectory) {
                throw Error("File is directory")
            }

            return Helper.isSave(fileToSave)
        }

        internal fun resetControls(file: File) {
            Helper.unPause(file)
            Helper.unStopAndSave(file)
        }

        fun cancel(fileToCancel: File) {
            if (fileToCancel.isDirectory) {
                throw Error("File is directory")
            }

            val downloadDirectory = fileToCancel.parentFile ?: return
            File(downloadDirectory, Helper.CANCEL_FILE_NAME).createNewFile()
            if (!downloadDirectory.deleteRecursively() && downloadDirectory.exists()) {
                // Windows/JVM tests and some filesystems cannot unlink an open file. Keep an
                // explicit marker so the active downloader still observes the cancellation.
                File(downloadDirectory, Helper.CANCEL_FILE_NAME).createNewFile()
            }
        }

        fun cancelByDownloadDirectory(dirToCancel: File) {
            if (!dirToCancel.isDirectory) {
                throw Error("File is not dir")
            }

            dirToCancel.deleteRecursively()
        }
    }

    private val totalCopiedBytes: Long
        get() {
            if (!::copiedBytesChunks.isInitialized) return 0L
            var sum = 0L
            for (i in 0..<copiedBytesChunks.length()) {
                val value = copiedBytesChunks.get(i)
                sum += value
            }

            return sum
        }

    fun download() {
        var failure = try {
            downloadInternal()
            null
        } catch (e: Throwable) {
            unwrapExecutionException(e)
        } finally {
            stopChunkExecutor()
            awaitChunkShutdown()
        }
        if (isSystemInterrupted.get()) {
            failure = DownloadControlException(SYSTEM_INTERRUPTED_ACTION)
        }

        if (failure == null) {
            deliverSuccess()
        } else {
            deliverFailure(failure)
        }
    }

    fun interruptForSystemStop() {
        isSystemInterrupted.set(true)
        activeCalls.forEach(Call::cancel)
        stopChunkExecutor()
    }

    // When a layout made with more threads is resumed, a range can be queued while this
    // execution waits in Future.get(). shutdownNow removes it but does not cancel its Future.
    private fun stopChunkExecutor() {
        executorService.shutdownNow().forEach { queued ->
            (queued as? Future<*>)?.cancel(false)
        }
    }

    /** A canceled Future need not have returned from its final write or progress callback. */
    private fun awaitChunkShutdown() {
        var interrupted = false
        while (!executorService.isTerminated) {
            try {
                executorService.awaitTermination(1, TimeUnit.SECONDS)
            } catch (stop: InterruptedException) {
                interrupted = true
                // shutdownNow() already interrupted the engine. Only unblock outstanding I/O.
                isSystemInterrupted.set(true)
                activeCalls.forEach(Call::cancel)
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun downloadInternal() {
        if (!controlsPrepared) resetControls(file)
        throwIfControlRequested()
        val resourceIdentity = inspectResource()
        throwIfControlRequested()
        activeResourceIdentity = resourceIdentity
        val contentSize = resourceIdentity.totalLength
        totalBytesAll.set(contentSize)

        val supportsRange = contentSize > 0L && isUrlSupportingBytesRangeHeader(contentSize)
        throwIfControlRequested()
        prepareDashRanges(resourceIdentity, supportsRange)
        RandomAccessFile(file, "rw").use { randomAccessFile ->
            val fileChannel = randomAccessFile.channel
            val useRegularStream =
                !supportsRange || (threadCount == 1 && isForceStreamDownloadMode)

            if (useRegularStream) {
                val storedLayout = readStoredRangeLayout()
                if (!supportsRange &&
                    storedLayout != null &&
                    storedLayout.matches(url.toString(), resourceIdentity)
                ) {
                    AppLogger.d(
                        "Range temporarily unavailable while a valid resume state exists; preserving resume data."
                    )
                    throw DownloadHttpException(
                        503,
                        "Range temporarily unavailable while a valid resume state exists"
                    )
                }
                AppLogger.d("Range download unavailable, using a single stream.")
                clearRangeResumeState()
                totalBytesChunks = AtomicLongArray(1)
                copiedBytesChunks = AtomicLongArray(1)
                val result = executorService.submit {
                    downloadRegularStream(fileChannel)
                }
                awaitFuture(result)
            } else {
                randomAccessFile.setLength(contentSize)
                downloadRanges(resourceIdentity, fileChannel)
            }
        }

        throwIfControlRequested()
    }

    private fun downloadRanges(resourceIdentity: ResourceIdentity, fileChannel: FileChannel) {
        val ranges = loadOrCreateRangeLayout(resourceIdentity, fileChannel)
        totalBytesChunks = AtomicLongArray(ranges.size)
        copiedBytesChunks = AtomicLongArray(ranges.size)

        val chunkFutureMap = mutableMapOf<Chunk, Future<*>>()
        AppLogger.d(
            "Start downloading chunks: ${ranges.size} concurrency: $threadCount ranges: $ranges"
        )
        ranges.forEachIndexed { index, range ->
            val chunk = Chunk(index, range, range.last - range.first + 1)
            chunkFutureMap[chunk] = executorService.submit {
                downloadChunk(range, fileChannel, index)
            }
        }

        var firstFailure: Throwable? = null
        chunkFutureMap.forEach { (chunk, future) ->
            try {
                awaitFuture(future)
            } catch (e: Throwable) {
                val failure = unwrapExecutionException(e)
                if (firstFailure == null) {
                    firstFailure = failure
                }
                onChunkFailure(failure, chunk)
            }
        }

        throwIfControlRequested()
        firstFailure?.let {
            throw it
        }
    }

    private fun awaitFuture(future: Future<*>) {
        try {
            future.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }

    private fun unwrapExecutionException(error: Throwable): Throwable {
        return if (error is ExecutionException && error.cause != null) {
            error.cause!!
        } else {
            error
        }
    }

    private fun downloadRegularStream(fileChannel: FileChannel) {
        val req = getOkRequest()
        execute(req) { res ->
            if (!res.isSuccessful) {
                throw DownloadHttpException(res.code, "Failed to download file: ${res.code}")
            }
            if (res.code == 206) {
                throw IOException("Unexpected partial response for single-stream download")
            }

            validateDashResponse(res)
            val contentLength = res.body.contentLength()
            if (contentLength == -1L) {
                AppLogger.w("Content length is unknown for single-threaded download.")
            } else {
                totalBytesAll.set(contentLength)
            }

            fileChannel.truncate(0L)
            val buffer = ByteArray(Helper.DOWNLOAD_BUFFER_SIZE)
            var bytesCopied = 0L

            copiedBytesChunks[0] = 0L
            totalBytesChunks[0] = contentLength

            res.body.byteStream().use { urlStream ->
                while (true) {
                    throwIfControlRequested()
                    val bytesRead = urlStream.read(buffer)
                    if (bytesRead < 0) {
                        break
                    }
                    if (bytesRead == 0) {
                        continue
                    }
                    writeFully(fileChannel, buffer, bytesRead, bytesCopied)
                    bytesCopied += bytesRead
                    copiedBytesChunks[0] = bytesCopied
                    onProgressUpdate(bytesCopied, totalBytesAll.get())
                }
            }

            throwIfControlRequested()
            if (contentLength >= 0L && bytesCopied != contentLength) {
                throw EOFException(
                    "Single-stream response length mismatch: expected=$contentLength actual=$bytesCopied"
                )
            }
        }
    }

    private fun deliverSuccess() {
        if (!isTerminalCallbackDelivered.compareAndSet(false, true)) return
        AppLogger.d("File download succeeded")
        listener?.onSuccess()
    }

    private fun deliverFailure(e: Throwable) {
        if (!isTerminalCallbackDelivered.compareAndSet(false, true)) return
        AppLogger.e("Download failed error=${e.javaClass.simpleName}")

        // Worker-owned directories must only be cleared after checking their execution token.
        if (!controlsPrepared && e.message == CANCELED_ACTION) {
            val downloadDir = file.parentFile
            if (downloadDir?.exists() == true && downloadDir.isDirectory) {
                downloadDir.deleteRecursively()
            }
        }
        listener?.onFailure(e)
    }

    private fun onProgressUpdate(downloadedBytes: Long, totalBytes: Long) {
        val time = Date().time
        if (time - lastProgressUpdate.get() >= callBackIntervalMin) {
            val control = dashLegacyFile ?: file
            isPaused.set(Helper.isPaused(control))
            isCanceled.set(Helper.isCanceled(control))
            isSaved.set(Helper.isSave(control))

            lastProgressUpdate.set(time)
            listener?.onProgressUpdate(downloadedBytes, totalBytes)
        }
    }

    private fun onChunkProgressUpdate(downloadedBytes: Long, allBytes: Long, chunkIndex: Int) {
        copiedBytesChunks[chunkIndex] = downloadedBytes

        onProgressUpdate(totalCopiedBytes, totalBytesAll.get())

        listener?.onChunkProgressUpdate(downloadedBytes, allBytes, chunkIndex)
    }

    private fun onChunkFailure(e: Throwable, index: Chunk) {
        AppLogger.e("Chunk ${index.chunkIndex} failed error=${DownloadTaskLogger.errorSummary(e)}")
        listener?.onChunkFailure(e, index)
    }

    private fun downloadChunk(range: LongRange, fileChannel: FileChannel, chunkIndex: Int) {
        var attempt = 0
        while (true) {
            try {
                throwIfControlRequested()
                downloadChunkOnce(range, fileChannel, chunkIndex)
                return
            } catch (e: Throwable) {
                if (e is DownloadControlException) throw e
                throwIfControlRequested()
                if (attempt >= MAX_CHUNK_RETRIES || !DownloadRetryPolicy.isTransient(e)) throw e
                attempt += 1
                val baseDelay = 1_000L shl (attempt - 1)
                val jitter = (baseDelay * 0.2).toLong()
                val sleepMs = (baseDelay + Random.nextLong(-jitter, jitter + 1)).coerceAtLeast(0L)
                AppLogger.d(
                    "CHUNK $chunkIndex retry $attempt/$MAX_CHUNK_RETRIES after ${sleepMs}ms error=${e.javaClass.simpleName}"
                )
                Thread.sleep(sleepMs)
                throwIfControlRequested()
            }
        }
    }

    private fun downloadChunkOnce(range: LongRange, fileChannel: FileChannel, chunkIndex: Int) {
        val chunkFile = File(file.parentFile, "chunk_$chunkIndex")
        val isResume = !chunkFile.createNewFile()
        var bytesCopied = 0L
        if (isResume) {
            bytesCopied = chunkFile.inputStream().use { chunkStream ->
                chunkStream.bufferedReader().use {
                    val text = it.readText().trim()
                    text.toLongOrNull() ?: 0L
                }
            }
        }
        AppLogger.d(
            "CHUNK $chunkIndex DOWNLOAD START, bytes copied: $bytesCopied  isResume: $isResume"
        )

        copiedBytesChunks[chunkIndex] = bytesCopied

        val totalChunkBytes = range.last - range.first + 1
        if (bytesCopied !in 0L..totalChunkBytes) {
            throw IOException(
                "Invalid saved chunk progress: chunk=$chunkIndex saved=$bytesCopied total=$totalChunkBytes"
            )
        }
        totalBytesChunks[chunkIndex] = totalChunkBytes

        if (bytesCopied == totalChunkBytes) {
            copiedBytesChunks[chunkIndex] = totalChunkBytes

            return
        }

        val requestedStart = range.first + bytesCopied
        val requestedEnd = range.last
        val expectedResponseBytes = requestedEnd - requestedStart + 1
        val req = getOkRequestRange(requestedStart, requestedEnd)

        execute(req) { res ->
            validateDashResponse(res)
            validateRangeResponse(
                response = res,
                requestedStart = requestedStart,
                requestedEnd = requestedEnd,
                expectedTotalBytes = totalBytesAll.get()
            )

            val responseLength = res.body.contentLength()
            if (responseLength >= 0L && responseLength != expectedResponseBytes) {
                throw IOException(
                    "Range response length mismatch: expected=$expectedResponseBytes actual=$responseLength"
                )
            }

            val buffer = ByteArray(Helper.DOWNLOAD_BUFFER_SIZE)
            var remainingBytes = expectedResponseBytes
            copiedBytesChunks[chunkIndex] = bytesCopied

            RandomAccessFile(chunkFile, "rw").channel.use { chunkChannel ->
                res.body.byteStream().use { urlStream ->
                    while (remainingBytes > 0L) {
                        throwIfControlRequested()
                        val maxRead = minOf(buffer.size.toLong(), remainingBytes).toInt()
                        val bytesRead = urlStream.read(buffer, 0, maxRead)
                        if (bytesRead < 0) {
                            break
                        }
                        if (bytesRead == 0) {
                            continue
                        }

                        writeFully(fileChannel, buffer, bytesRead, range.first + bytesCopied)
                        bytesCopied += bytesRead
                        remainingBytes -= bytesRead
                        writeChunkProgress(chunkChannel, bytesCopied)
                        onChunkProgressUpdate(bytesCopied, totalChunkBytes, chunkIndex)
                    }
                }
            }

            throwIfControlRequested()
            if (remainingBytes != 0L || bytesCopied != totalChunkBytes) {
                throw EOFException(
                    "Range response ended early: chunk=$chunkIndex remaining=$remainingBytes"
                )
            }
        }
    }

    private fun validateRangeResponse(
        response: Response,
        requestedStart: Long,
        requestedEnd: Long,
        expectedTotalBytes: Long
    ) {
        if (response.code != 206) {
            throw DownloadHttpException(
                response.code,
                "Server ignored byte range $requestedStart-$requestedEnd: HTTP ${response.code}"
            )
        }

        val contentRange = parseContentRange(response.header("Content-Range"))
            ?: throw IOException("Missing or invalid Content-Range response header")
        if (contentRange.start != requestedStart || contentRange.end != requestedEnd) {
            throw IOException(
                "Unexpected Content-Range: expected=$requestedStart-$requestedEnd " +
                    "actual=${contentRange.start}-${contentRange.end}"
            )
        }
        if (expectedTotalBytes > 0L && contentRange.total != expectedTotalBytes) {
            throw IOException(
                "Unexpected Content-Range total: expected=$expectedTotalBytes actual=${contentRange.total}"
            )
        }
    }

    private fun parseContentRange(value: String?): ByteContentRange? {
        val match = value?.trim()?.let { CONTENT_RANGE_PATTERN.matchEntire(it) } ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].toLongOrNull() ?: return null
        if (start < 0L || end < start || total <= end) return null
        return ByteContentRange(start, end, total)
    }

    private fun writeFully(
        channel: FileChannel,
        bytes: ByteArray,
        length: Int,
        position: Long
    ) {
        val byteBuffer = ByteBuffer.wrap(bytes, 0, length)
        var writePosition = position
        while (byteBuffer.hasRemaining()) {
            val written = channel.write(byteBuffer, writePosition)
            if (written <= 0) {
                throw IOException("Unable to make progress while writing download data")
            }
            writePosition += written
        }
    }

    private fun writeChunkProgress(channel: FileChannel, bytesCopied: Long) {
        val progressBytes = bytesCopied.toString().toByteArray(Charsets.UTF_8)
        channel.truncate(0L)
        writeFully(channel, progressBytes, progressBytes.size, 0L)
    }

    private fun throwIfControlRequested() {
        val control = dashLegacyFile ?: file
        val saved = Helper.isSave(control)
        val paused = Helper.isPaused(control)
        val canceled = Helper.isCanceled(control)

        isSaved.set(saved)
        isPaused.set(paused)
        isCanceled.set(canceled)

        when {
            isSystemInterrupted.get() -> throw DownloadControlException(SYSTEM_INTERRUPTED_ACTION)
            canceled -> throw DownloadControlException(CANCELED_ACTION)
            saved -> throw DownloadControlException(STOPPED_AND_SAVE_ACTION)
            paused -> throw DownloadControlException(PAUSE_ACTION)
        }
    }

    private fun isUrlSupportingBytesRangeHeader(contentSize: Long): Boolean {
        val req = getOkRequestRange(0, 0)

        try {
            execute(req) { res ->
                if (res.code != 206) return false
                validateDashResponse(res)
                val contentRange = parseContentRange(res.header("Content-Range")) ?: return false
                val responseLength = res.body.contentLength()
                return contentRange.start == 0L &&
                    contentRange.end == 0L &&
                    contentRange.total == contentSize &&
                    (responseLength == -1L || responseLength == 1L)
            }
        } catch (changed: ChangedDashResource) {
            throw changed
        } catch (network: IOException) {
            throwIfControlRequested()
            return false
        }
    }

    private class ChangedDashResource : IOException("DASH resource validator changed during download")

    private fun validateDashResponse(response: Response) {
        if (dashLegacyFile == null) return
        val tag = response.header("ETag")
        val modified = response.header("Last-Modified")
        val initial = activeResourceIdentity
        if ((tag != null && initial.etag != null && initial.etag != tag) ||
            (modified != null && initial.lastModified != null && initial.lastModified != modified)
        ) throw ChangedDashResource()
    }

    private fun getOkRequest(): Request {
        return Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            // Detection may capture the WebView's media sub-request headers. A stale Range
            // header must never turn a full-file inspection or stream download into a partial
            // response that is then published as a complete file.
            .removeHeader("Range")
            .build()
    }

    private fun getOkRequestRange(startByte: Long?, endByte: Long?): Request {
        val end = endByte ?: ""
        val range = "bytes=$startByte-$end"

        return Request.Builder().url(url).headers(headers.toHeaders()).header("Range", range).apply {
            if (::activeResourceIdentity.isInitialized) {
                val identity = activeResourceIdentity
                if (dashLegacyFile == null || DashRangeResume.hasValidator(identity.etag, identity.lastModified)) {
                    identity.validator?.let { header("If-Range", it) }
                } else {
                    removeHeader("If-Range")
                }
            }
        }.build()
    }

    private fun inspectResource(): ResourceIdentity {
        val req = getOkRequest()
        return execute(req) { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to inspect download: HTTP ${response.code}")
            }
            if (response.code == 206) {
                throw IOException("Unexpected partial response while inspecting download")
            }
            ResourceIdentity(
                totalLength = response.body.contentLength(),
                etag = response.header("ETag"),
                lastModified = response.header("Last-Modified")
            )
        }
    }

    /** Called before opening or resizing the new media, so saved offsets cannot validate against
     * a newly preallocated file. Ordinary HTTP downloads keep their existing directory and policy. */
    private fun prepareDashRanges(identity: ResourceIdentity, supportsRange: Boolean) {
        val legacy = dashLegacyFile ?: return
        val destination = requireNotNull(file.parentFile)
        val directory = requireNotNull(legacy.parentFile)
        require(controlsPrepared && destination.parentFile == directory && file.name == legacy.name)
        val validated = DashRangeResume.hasValidator(identity.etag, identity.lastModified)
        val local = readStoredRangeLayout()
        if (validated && local != null && local.matches(url.toString(), identity) &&
            DashRangeResume.offsets(file, local.ranges()) != null
        ) return

        // Only this track's directory may be reset. An incomplete import has no committed layout.
        clearRangeResumeState()
        if (!validated || !supportsRange || !DashRangeResume.singleLegacyTrack(legacy)) return
        val layoutFile = File(directory, RANGE_LAYOUT_FILE_NAME)
        if (layoutFile.canonicalFile != layoutFile) return
        val old = readStoredRangeLayout(directory) ?: return
        if (!old.matches(url.toString(), identity)) return
        val ranges = old.ranges()
        val offsets = DashRangeResume.offsets(legacy, ranges) ?: return
        val timestamp = legacy.lastModified()
        DashRangeResume.copyPrefixes(legacy, file, ranges, offsets, ::throwIfControlRequested)
        if (legacy.lastModified() != timestamp || !DashRangeResume.singleLegacyTrack(legacy) ||
            readStoredRangeLayout(directory) != old
        ) {
            throw IOException("DASH source changed during resume import")
        }
        writeRangeLayout(File(destination, RANGE_LAYOUT_FILE_NAME), old)
    }

    private fun loadOrCreateRangeLayout(
        resourceIdentity: ResourceIdentity,
        fileChannel: FileChannel
    ): List<LongRange> {
        val directory = file.parentFile
            ?: throw IOException("Download output has no parent directory")
        val layoutFile = File(directory, RANGE_LAYOUT_FILE_NAME)
        val stored = readStoredRangeLayout()
        if (stored != null && stored.matches(url.toString(), resourceIdentity)) {
            return stored.ranges()
        }

        clearRangeResumeState()
        fileChannel.truncate(0L)
        val ranges = createRanges(resourceIdentity.totalLength)
        val layout = RangeLayout(
            schemaVersion = RANGE_LAYOUT_SCHEMA_VERSION,
            resourceUrl = url.toString(),
            totalLength = resourceIdentity.totalLength,
            etag = resourceIdentity.etag,
            lastModified = resourceIdentity.lastModified,
            chunks = ranges.mapIndexed { index, range ->
                RangeLayoutChunk(index, range.first, range.last)
            }
        )
        writeRangeLayout(layoutFile, layout)
        return ranges
    }

    private fun readStoredRangeLayout(directory: File? = file.parentFile): RangeLayout? {
        directory ?: return null
        val layoutFile = File(directory, RANGE_LAYOUT_FILE_NAME)
        if (!layoutFile.isFile) return null
        return try {
            val json = JsonParser.parseString(layoutFile.readText(Charsets.UTF_8))
            if (dashLegacyFile != null && (!json.isJsonObject || !DashRangeResume.completeLayout(json.asJsonObject))) {
                return null
            }
            Gson().fromJson(json, RangeLayout::class.java)
        } catch (error: com.google.gson.JsonParseException) {
            AppLogger.w("Invalid range layout error=${error.javaClass.simpleName}")
            null
        }
    }

    private fun createRanges(contentSize: Long): List<LongRange> {
        val chunkCount = minOf(threadCount.toLong(), contentSize).toInt()
        val chunkSize = contentSize / chunkCount
        return (0 until chunkCount).map { index ->
            val start = index * chunkSize
            val end = if (index == chunkCount - 1) {
                contentSize - 1
            } else {
                (index + 1) * chunkSize - 1
            }
            start..end
        }
    }

    private fun writeRangeLayout(layoutFile: File, layout: RangeLayout) {
        val temporary = File(layoutFile.parentFile, "${layoutFile.name}.tmp")
        temporary.writeText(Gson().toJson(layout), Charsets.UTF_8)
        if (layoutFile.exists() && !layoutFile.delete()) {
            temporary.delete()
            throw IOException("Unable to replace range resume layout")
        }
        if (!temporary.renameTo(layoutFile)) {
            temporary.delete()
            throw IOException("Unable to publish range resume layout")
        }
    }

    private fun clearRangeResumeState() {
        val directory = file.parentFile ?: return
        directory.listFiles()?.forEach { candidate ->
            if (candidate.name == RANGE_LAYOUT_FILE_NAME ||
                candidate.name == "$RANGE_LAYOUT_FILE_NAME.tmp" ||
                candidate.name.matches(Regex("chunk_\\d+"))
            ) {
                if (candidate.exists() && !candidate.delete()) {
                    throw IOException("Unable to clear stale range state: ${candidate.name}")
                }
            }
        }
    }

    private inline fun <T> execute(request: Request, block: (Response) -> T): T {
        val originUrl = credentialOriginUrl?.takeIf { it.isNotBlank() }
        if (originUrl != null) {
            val scopedCalls = mutableListOf<Call>()
            return try {
                ScopedHttpRequestExecutor.execute(
                    client = client,
                    targetUrl = request.url.toString(),
                    headers = request.headers.toMap(),
                    credentialOriginUrl = originUrl,
                    onCallCreated = { call ->
                        scopedCalls += call
                        activeCalls += call
                        if (isSystemInterrupted.get()) call.cancel()
                    }
                ).use(block)
            } finally {
                scopedCalls.forEach(activeCalls::remove)
            }
        }
        val call = client.newCall(request)
        activeCalls.add(call)
        if (isSystemInterrupted.get()) call.cancel()
        return try {
            call.execute().use(block)
        } finally {
            activeCalls.remove(call)
        }
    }

    private data class ByteContentRange(val start: Long, val end: Long, val total: Long)

    private data class ResourceIdentity(
        val totalLength: Long,
        val etag: String?,
        val lastModified: String?
    ) {
        val validator: String?
            get() = etag?.takeIf { it.isNotBlank() }
                ?: lastModified?.takeIf { it.isNotBlank() }
    }

    private data class RangeLayout(
        val schemaVersion: Int,
        val resourceUrl: String,
        val totalLength: Long,
        val etag: String?,
        val lastModified: String?,
        val chunks: List<RangeLayoutChunk>
    ) {
        fun ranges(): List<LongRange> = chunks.sortedBy { it.index }.map { it.start..it.end }

        fun matches(expectedUrl: String, identity: ResourceIdentity): Boolean {
            if (schemaVersion != RANGE_LAYOUT_SCHEMA_VERSION ||
                resourceUrl != expectedUrl ||
                totalLength != identity.totalLength ||
                etag != identity.etag ||
                lastModified != identity.lastModified ||
                chunks.isNullOrEmpty() || chunks.filterNotNull().size != chunks.size
            ) return false

            val ordered = chunks.sortedBy { it.index }
            if (ordered.map { it.index } != ordered.indices.toList()) return false
            if (ordered.first().start != 0L || ordered.last().end != totalLength - 1L) return false
            return ordered.zipWithNext().all { (left, right) ->
                left.start >= 0 && left.start <= left.end && left.end < totalLength && left.end + 1L == right.start
            } && ordered.last().start <= ordered.last().end
        }
    }

    private data class RangeLayoutChunk(val index: Int, val start: Long, val end: Long)

    private class DownloadControlException(action: String) : IOException(action)

    data class Chunk(val chunkIndex: Int, val range: LongRange, val chunkSize: Long) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as Chunk

            if (chunkIndex != other.chunkIndex) return false
            if (range != other.range) return false
            if (chunkSize != other.chunkSize) return false

            return true
        }

        override fun hashCode(): Int {
            var result = chunkIndex
            result = 31 * result + range.hashCode()
            result = 31 * result + chunkSize.hashCode()
            return result
        }
    }

    private object Helper {
        const val PAUSE_FILE_NAME = "pause"

        const val CANCEL_FILE_NAME = "cancel"

        const val SAVE_FILE_NAME = "save"

        const val DOWNLOAD_BUFFER_SIZE = 1024

        fun unPause(fileToUnStop: File) {
            File(fileToUnStop.parentFile, PAUSE_FILE_NAME).delete()
        }

        fun unStopAndSave(fileToUnStop: File) {
            File(fileToUnStop.parentFile, SAVE_FILE_NAME).delete()
        }

        fun isPaused(fileToCheck: File): Boolean {
            return File(
                fileToCheck.parentFile, PAUSE_FILE_NAME
            ).exists()
        }

        fun isSave(fileToCheck: File): Boolean {
            return File(
                fileToCheck.parentFile, SAVE_FILE_NAME
            ).exists()
        }

        fun isCanceled(fileToCheck: File): Boolean {
            return !(fileToCheck.parentFile?.exists() ?: false) || File(
                fileToCheck.parentFile, CANCEL_FILE_NAME
            ).exists()
        }
    }
}
