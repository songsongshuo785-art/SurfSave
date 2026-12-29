package com.myAllVideoBrowser.util.downloaders.custom_downloader

import com.google.gson.JsonObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** The old DASH directory was shared. Never write to it or move either of its streams. */
internal object DashRangeResume {
    const val VIDEO_FILE = "video_stream.mp4"
    const val AUDIO_FILE = "audio_stream.mp4"

    // The v1 root markers carry no track ID. A valid layout can still refer to the other
    // stream's offsets when both engines have run in this directory.
    fun singleLegacyTrack(media: File): Boolean {
        val other = when (media.name) {
            VIDEO_FILE -> AUDIO_FILE
            AUDIO_FILE -> VIDEO_FILE
            else -> return false
        }
        val sibling = File(media.parentFile, other)
        return !sibling.exists() || (sibling.isFile && sibling.length() == 0L)
    }

    /** Gson defaults missing primitive fields to zero, which is a valid first byte/index. */
    fun completeLayout(json: JsonObject): Boolean {
        fun JsonObject.number(name: String): Boolean {
            val value = get(name) ?: return false
            return value.isJsonPrimitive && value.asJsonPrimitive.isNumber &&
                value.asString.toLongOrNull() != null
        }
        val chunks = json.get("chunks") ?: return false
        if (!json.number("schemaVersion") || !json.number("totalLength") || !chunks.isJsonArray) return false
        return chunks.asJsonArray.all { entry ->
            entry.isJsonObject && entry.asJsonObject.run { number("index") && number("start") && number("end") }
        }
    }

    fun hasValidator(etag: String?, modified: String?): Boolean {
        if (!etag.isNullOrBlank()) {
            // Weak tags cannot authorize byte-range reuse through If-Range.
            return etag.length > 2 && etag.first() == '"' && etag.last() == '"' &&
                etag.substring(1, etag.lastIndex).all { it == '!' || it in '#'..'~' || it.code in 128..255 }
        }
        if (modified.isNullOrBlank()) return false
        val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("GMT")
        }
        val at = ParsePosition(0)
        return date.parse(modified, at) != null && at.index == modified.length
    }

    /** Missing chunk markers mean zero bytes. Reject a marker past its actual file or range. */
    fun offsets(media: File, ranges: List<LongRange>): List<Long>? {
        val directory = media.parentFile ?: return null
        if (media.canonicalFile != media || !media.isFile || ranges.isEmpty()) return null
        val size = media.length()
        if (size <= 0 || size > ranges.last().last + 1) return null
        val entries = directory.listFiles() ?: return null
        for (entry in entries) {
            if (entry.name == "range_layout_v1.json.tmp") return null
            if (!entry.name.matches(CHUNK)) continue
            val index = entry.name.removePrefix("chunk_").toIntOrNull() ?: return null
            if (index !in ranges.indices || entry.name != "chunk_$index") return null
        }
        val offsets = ranges.mapIndexed { index, range ->
            val marker = File(directory, "chunk_$index")
            if (!marker.exists()) return@mapIndexed 0L
            if (!marker.isFile || marker.canonicalFile != marker || marker.length() !in 1L..20L) return null
            val count = marker.readText(Charsets.UTF_8).trim().toLongOrNull() ?: return null
            if (count !in 0L..(range.last - range.first + 1)) return null
            if (count > 0L && range.first + count > size) return null
            count
        }
        return offsets.takeIf { it.any { count -> count > 0L } }
    }

    /** Only verified prefixes are copied. The caller publishes the layout last. */
    fun copyPrefixes(
        source: File, target: File, ranges: List<LongRange>, offsets: List<Long>, checkActive: () -> Unit
    ) {
        check(source.canonicalFile == source && target.canonicalFile == target && source != target)
        val buffer = ByteArray(64 * 1024)
        RandomAccessFile(source, "r").use { old ->
            RandomAccessFile(target, "rw").use { current ->
                current.setLength(0)
                ranges.forEachIndexed { index, range ->
                    var remaining = offsets[index]
                    if (remaining == 0L) return@forEachIndexed
                    old.seek(range.first)
                    current.seek(range.first)
                    while (remaining > 0) {
                        checkActive()
                        val n = minOf(buffer.size.toLong(), remaining).toInt()
                        old.readFully(buffer, 0, n)
                        current.write(buffer, 0, n)
                        remaining -= n
                    }
                    File(target.parentFile, "chunk_$index").writeText(offsets[index].toString(), Charsets.UTF_8)
                }
            }
        }
        checkActive()
        if (this.offsets(source, ranges) != offsets) throw IOException("DASH resume markers changed during import")
    }

    private val CHUNK = Regex("chunk_[0-9]+")
}
