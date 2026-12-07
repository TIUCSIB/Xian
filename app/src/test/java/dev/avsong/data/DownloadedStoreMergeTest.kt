package dev.avsong.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** 下载元数据合并:并发完成时新记录按 bvid 覆盖旧记录并置顶,其余不丢。 */
class DownloadedStoreMergeTest {

    private fun track(bvid: String, title: String = "t-$bvid") = DownloadedTrack(
        bvid = bvid,
        title = title,
        artist = "",
        coverUrl = null,
        fileName = "$bvid.m4a",
    )

    @Test
    fun `并发多首下载各自入列不互相覆盖`() {
        val initial = listOf(track("BV1", "old"))
        // 模拟两首歌并发完成:各自基于 initial 合并,最终列表必须同时含两首
        val afterA = mergeDownloadedTracks(initial, listOf(track("BVA")))
        val afterB = mergeDownloadedTracks(afterA, listOf(track("BVB")))
        assertEquals(setOf("BVA", "BVB", "BV1"), afterB.map { it.bvid }.toSet())
        assertEquals(3, afterB.size)
    }

    @Test
    fun `同 bvid 新记录覆盖旧记录并置顶`() {
        val existing = listOf(track("BV1", "old"), track("BV2"))
        val merged = mergeDownloadedTracks(existing, listOf(track("BV1", "new")))
        assertEquals(listOf("BV1", "BV2"), merged.map { it.bvid })
        assertEquals("new", merged[0].title)
        assertEquals(2, merged.size)
    }

    @Test
    fun `空 incoming 保持原列表`() {
        val existing = listOf(track("BV1"), track("BV2"))
        assertEquals(existing, mergeDownloadedTracks(existing, emptyList()))
    }
}
