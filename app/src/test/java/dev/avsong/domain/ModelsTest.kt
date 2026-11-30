package dev.avsong.domain

import org.junit.Assert.assertEquals
import org.junit.Test

/** 时长格式化:列表/播放页/通知共用;小时级与负值都踩过坑。 */
class ModelsTest {

    @Test
    fun `formatClock 分钟以内补零`() {
        assertEquals("00:00", 0L.formatClock())
        assertEquals("00:59", 59_000L.formatClock())
        assertEquals("01:00", 60_000L.formatClock())
    }

    @Test
    fun `formatClock 小时级不复零`() {
        assertEquals("1:00:00", 3_600_000L.formatClock())
        assertEquals("65:26:17", 235_577_000L.formatClock())
    }

    @Test
    fun `formatClock 负值按 0 显示`() {
        assertEquals("00:00", (-5_000L).formatClock())
    }
}
