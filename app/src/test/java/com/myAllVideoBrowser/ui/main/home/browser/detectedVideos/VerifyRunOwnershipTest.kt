package com.myAllVideoBrowser.ui.main.home.browser.detectedVideos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifyRunOwnershipTest {
    private val taskUrl = "https://cdn.hdcdn.store/hls/1268900/index.m3u8"

    @Test
    fun claim_deduplicatesSameUrlSamePageGeneration() {
        val ownership = VerifyRunOwnership()
        val first = ownership.claim(taskUrl, pageGeneration = 1L)
        assertTrue(first is VerifyRunOwnership.ClaimResult.Granted)
        val firstRunId = (first as VerifyRunOwnership.ClaimResult.Granted).runId

        val duplicate = ownership.claim(taskUrl, pageGeneration = 1L)
        assertTrue(duplicate is VerifyRunOwnership.ClaimResult.Duplicate)
        assertEquals(firstRunId, (duplicate as VerifyRunOwnership.ClaimResult.Duplicate).activeRunId)
        assertTrue(ownership.isOwner(taskUrl, 1L, firstRunId))
    }

    @Test
    fun claim_newerPageGeneration_takesOverOldRunAndRejectsLateOldGeneration() {
        val ownership = VerifyRunOwnership()
        val first = ownership.claim(taskUrl, pageGeneration = 1L)
            as VerifyRunOwnership.ClaimResult.Granted

        val takeover = ownership.claim(taskUrl, pageGeneration = 2L)
        assertTrue(takeover is VerifyRunOwnership.ClaimResult.Granted)
        takeover as VerifyRunOwnership.ClaimResult.Granted
        assertEquals(1L, takeover.replacedPageGeneration)
        assertEquals(first.runId, takeover.replacedRunId)

        // 旧任务晚到的 finish/doFinally 不能释放或清理新任务。
        assertFalse(ownership.releaseIfOwner(taskUrl, 1L, first.runId))
        assertFalse(ownership.isOwner(taskUrl, 1L, first.runId))
        assertTrue(ownership.isOwner(taskUrl, 2L, takeover.runId))

        // 旧页面代次的新事件也不能反向接管当前任务。
        val stale = ownership.claim(taskUrl, pageGeneration = 1L)
        assertTrue(stale is VerifyRunOwnership.ClaimResult.Stale)
        assertEquals(2L, (stale as VerifyRunOwnership.ClaimResult.Stale).activePageGeneration)
        assertTrue(ownership.isOwner(taskUrl, 2L, takeover.runId))

        assertTrue(ownership.releaseIfOwner(taskUrl, 2L, takeover.runId))
        assertFalse(ownership.isOwner(taskUrl, 2L, takeover.runId))
    }

    @Test
    fun releaseIfOwner_requiresFullTaskIdentityMatch() {
        val ownership = VerifyRunOwnership()
        val first = ownership.claim(taskUrl, pageGeneration = 3L)
            as VerifyRunOwnership.ClaimResult.Granted

        assertFalse(ownership.releaseIfOwner(taskUrl, 2L, first.runId))
        assertFalse(ownership.releaseIfOwner(taskUrl, 3L, first.runId + 1))
        assertTrue(ownership.isOwner(taskUrl, 3L, first.runId))
        assertTrue(ownership.releaseIfOwner(taskUrl, 3L, first.runId))

        val next = ownership.claim(taskUrl, pageGeneration = 3L)
            as VerifyRunOwnership.ClaimResult.Granted
        assertEquals(first.runId + 1, next.runId)
        assertNull(next.replacedRunId)
    }

    @Test
    fun clear_removesAllOwnershipSoNextClaimIsFresh() {
        val ownership = VerifyRunOwnership()
        val first = ownership.claim(taskUrl, pageGeneration = 1L)
            as VerifyRunOwnership.ClaimResult.Granted
        ownership.clear()

        val next = ownership.claim(taskUrl, pageGeneration = 1L)
            as VerifyRunOwnership.ClaimResult.Granted
        assertFalse(ownership.isOwner(taskUrl, 1L, first.runId))
        assertTrue(ownership.isOwner(taskUrl, 1L, next.runId))
        assertNull(next.replacedRunId)
    }
}
