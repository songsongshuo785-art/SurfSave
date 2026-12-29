package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifyRunOwnershipTest {
    private val taskUrl = "https://cdn.hdcdn.store/hls/1268900/index.m3u8"

    @Test
    fun claim_deduplicatesInFlightTask() {
        val ownership = VerifyRunOwnership()
        val first = ownership.claim(taskUrl)

        assertNotNull(first)
        assertNull(ownership.claim(taskUrl))
        assertTrue(ownership.isOwner(taskUrl, first!!))
    }

    @Test
    fun staleRunFinish_neverReleasesOrClearsNewerRunOwnership() {
        val ownership = VerifyRunOwnership()
        val first = requireNotNull(ownership.claim(taskUrl))

        // 页面切换/取消会先清空旧所有权，随后同一 URL 启动新任务。
        ownership.clear()
        val second = requireNotNull(ownership.claim(taskUrl))

        // 旧任务的 doFinally 晚到：不得释放或清掉新任务。
        assertFalse(ownership.releaseIfOwner(taskUrl, first))
        assertTrue(ownership.isOwner(taskUrl, second))

        assertTrue(ownership.releaseIfOwner(taskUrl, second))
        assertFalse(ownership.isOwner(taskUrl, second))
    }

    @Test
    fun releaseIfOwner_onlyReleasesMatchingRun() {
        val ownership = VerifyRunOwnership()
        val first = requireNotNull(ownership.claim(taskUrl))
        assertFalse(ownership.releaseIfOwner(taskUrl, first + 1))

        assertTrue(ownership.releaseIfOwner(taskUrl, first))
        val next = requireNotNull(ownership.claim(taskUrl))
        assertEquals(first + 1, next)
    }
}
