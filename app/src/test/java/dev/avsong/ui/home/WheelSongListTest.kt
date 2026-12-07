package dev.avsong.ui.home

import org.junit.Assert.assertEquals
import org.junit.Test

/** 滚筒列表的循环槽位映射:首尾镜像让弧心上下都能显示歌,槽位号→真实下标必须闭环。 */
class WheelSongListTest {

    @Test
    fun `空列表无槽位`() {
        val slots = LoopSlots(0)
        assertEquals(0, slots.count)
    }

    @Test
    fun `槽位总数等于真实数加两端镜像`() {
        val slots = LoopSlots(10)
        assertEquals(10 + LOOP_MARGIN * 2, slots.count)
        assertEquals(LOOP_MARGIN, slots.startIndex)
    }

    @Test
    fun `真实段下标直接映射`() {
        val slots = LoopSlots(10)
        for (real in 0 until 10) {
            assertEquals(real, slots.realIndexOf(slots.slotOf(real)))
        }
    }

    @Test
    fun `首部镜像映射到榜单末尾`() {
        val slots = LoopSlots(10)
        // slot 0..LOOP_MARGIN-1 是榜单末尾 8 首的镜像
        assertEquals(10 - 1, slots.realIndexOf(LOOP_MARGIN - 1))
        assertEquals(10 - LOOP_MARGIN, slots.realIndexOf(0))
    }

    @Test
    fun `尾部镜像映射到榜单开头且循环回绕`() {
        val slots = LoopSlots(10)
        // slot LOOP_MARGIN+10 是镜像的第 0 首,再往后应回绕到榜单开头
        assertEquals(0, slots.realIndexOf(LOOP_MARGIN + 10))
        assertEquals(1, slots.realIndexOf(LOOP_MARGIN + 11))
        assertEquals(0, slots.realIndexOf(LOOP_MARGIN + 10 + 10))
    }
}
