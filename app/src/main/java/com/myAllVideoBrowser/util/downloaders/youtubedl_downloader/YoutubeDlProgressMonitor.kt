package com.myAllVideoBrowser.util.downloaders.youtubedl_downloader

/** Progress callbacks and the directory sampler run on different threads. */
internal class YoutubeDlProgressMonitor {
    enum class Sample { WAIT, LIVE, STOP }

    private var started = false
    private var hasProgress = false
    private var lastSize = 0L
    private var changes = 0

    @Synchronized
    fun output(line: String, percent: Int) {
        if ("[download] Destination:" in line) started = true
        if (percent > 0 || NORMAL_PROGRESS.containsMatchIn(line)) hasProgress = true
    }

    @Synchronized
    fun sample(size: Long): Sample {
        if (hasProgress) return Sample.STOP
        if (size <= 0 || size == lastSize) return Sample.WAIT
        lastSize = size
        if (!started) return Sample.WAIT
        changes = (changes + 1).coerceAtMost(3)
        return if (changes >= 3) Sample.LIVE else Sample.WAIT
    }

    private companion object {
        val NORMAL_PROGRESS = Regex("""\[download] {3}\d+""")
    }
}
