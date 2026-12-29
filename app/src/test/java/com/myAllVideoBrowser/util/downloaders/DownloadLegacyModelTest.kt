package com.myAllVideoBrowser.util.downloaders

import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.Video
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskItem
import com.myAllVideoBrowser.util.downloaders.generic_downloader.models.VideoTaskState
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadLegacyModelTest {
    @Test fun persistedStatesAndMediaTypesKeepTheirOriginalNumbers() {
        assertEquals((-1..12).toList(), listOf(
            VideoTaskState.PENDING, VideoTaskState.DEFAULT, VideoTaskState.PREPARE,
            VideoTaskState.START, VideoTaskState.DOWNLOADING, VideoTaskState.PROXYREADY,
            VideoTaskState.SUCCESS, VideoTaskState.ERROR, VideoTaskState.PAUSE,
            VideoTaskState.ENOSPC, VideoTaskState.CANCELED, VideoTaskState.PAUSING,
            VideoTaskState.CANCELING, VideoTaskState.FINALIZING
        ))
        assertEquals((0..7).toList(), listOf(
            Video.Type.DEFAULT, Video.Type.HLS_TYPE, Video.Type.HLS_LIVE_TYPE,
            Video.Type.MP4_TYPE, Video.Type.WEBM_TYPE, Video.Type.QUICKTIME_TYPE,
            Video.Type.GP3_TYPE, Video.Type.MKV_TYPE
        ))
    }

    @Test fun progressCallbacksCanCopyAllLegacyScalarsWithoutSharingMutableState() {
        val item = VideoTaskItem("source")
        val fields = VideoTaskItem::class.java.declaredFields.filterNot {
            Modifier.isStatic(it.modifiers) || it.isSynthetic
        }
        assertTrue(fields.isNotEmpty())
        fields.forEachIndexed { index, field ->
            field.isAccessible = true
            val n = index + 10
            val sample: Any = when (field.type) {
                String::class.java -> field.name
                Int::class.javaPrimitiveType -> n
                Long::class.javaPrimitiveType, Long::class.javaObjectType -> n.toLong()
                Float::class.javaPrimitiveType -> n.toFloat()
                Boolean::class.javaPrimitiveType -> true
                else -> error("Review copy semantics for ${field.name}")
            }
            field.set(item, sample)
        }
        val copy = item.clone()
        assertNotSame(item, copy)
        fields.forEach { assertEquals(it.name, it.get(item), it.get(copy)) }
        copy.taskState = VideoTaskState.PREPARE
        copy.lineInfo = "separate progress"
        copy.downloadSize = 0L
        assertTrue(item.taskState != copy.taskState)
        assertTrue(item.lineInfo != copy.lineInfo)
        assertTrue(item.downloadSize != copy.downloadSize)
    }
}
