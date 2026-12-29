package com.myAllVideoBrowser.util.downloaders.youtubedl_downloader

import com.myAllVideoBrowser.util.downloaders.youtubedl_downloader.YoutubeDlProgressMonitor.Sample
import org.junit.Assert.assertEquals
import org.junit.Test

class YoutubeDlProgressMonitorTest {
    @Test
    fun onlyChangingSizesAfterDestinationCountTowardLive() {
        val monitor = YoutubeDlProgressMonitor()
        assertEquals(Sample.WAIT, monitor.sample(5))
        monitor.output("[download] Destination: local", 0)
        assertEquals(Sample.WAIT, monitor.sample(5))
        assertEquals(Sample.WAIT, monitor.sample(6))
        assertEquals(Sample.WAIT, monitor.sample(0))
        assertEquals(Sample.WAIT, monitor.sample(7))
        assertEquals(Sample.LIVE, monitor.sample(8))
        assertEquals(Sample.WAIT, monitor.sample(8))
        assertEquals(Sample.LIVE, monitor.sample(9))
        monitor.output("regular progress", 1)
        assertEquals(Sample.STOP, monitor.sample(10))
    }

    @Test
    fun regularOutputStopsTheSamplerEvenIfLaterProgressIsRoundedToZero() {
        val monitor = YoutubeDlProgressMonitor()
        monitor.output("[download]   0.5% of 2 MiB", 0)
        monitor.output("[download] Destination: local", 0)
        repeat(5) { assertEquals(Sample.STOP, monitor.sample(it.toLong())) }
    }
}
