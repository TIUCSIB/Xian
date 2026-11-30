package dev.avsong.data

import dev.avsong.data.remote.AudioStream
import dev.avsong.ui.settings.SettingsStore
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** 直达解析:从粘贴文本里抠 BV/av/b23 链接。 */
class BiliParseTest {

    @Test
    fun `findBvid 支持带链接和中文文案`() {
        assertEquals("BV1xx411c7mD", findBvid("https://www.bilibili.com/video/BV1xx411c7mD?p=1"))
        assertEquals("BV1xx411c7mD", findBvid("分享视频 BV1xx411c7mD 来自哔哩哔哩"))
        assertNull(findBvid("没有视频号"))
        // BV 前缀区分大小写(官方 id 固定大写)
        assertNull(findBvid("bv1xx411c7mD"))
    }

    @Test
    fun `findAvNumber 忽略大小写`() {
        assertEquals(170001L, findAvNumber("av170001"))
        assertEquals(170001L, findAvNumber("AV170001"))
        assertEquals(170001L, findAvNumber("https://b23.tv/av170001"))
        assertNull(findAvNumber("BV1xx411c7mD"))
    }

    @Test
    fun `findB23Link 抠短链`() {
        assertEquals("https://b23.tv/AbCdEf", findB23Link("看这个 https://b23.tv/AbCdEf 好听"))
        assertNull(findB23Link("https://www.bilibili.com/video/BV1xx411c7mD"))
    }

    @Test
    fun `parseDuration 支持分秒与时分秒`() {
        assertEquals(226L, parseDuration("3:46"))
        assertEquals(3_723L, parseDuration("1:02:03"))
        assertEquals(0L, parseDuration("abc"))
        assertEquals(0L, parseDuration(""))
    }

    @Test
    fun `pickAudioStream 无损优先 flac 再 dolby`() {
        val flac = audio(0, 999_999, "flac")
        val dolby = audio(30_000, 500_000, "dolby")
        val regular = listOf(audio(30280, 320_000, "regular"))
        assertEquals(flac, pickAudioStream(flac, dolby, regular, SettingsStore.Quality.LOSSLESS))
        assertEquals(dolby, pickAudioStream(null, dolby, regular, SettingsStore.Quality.LOSSLESS))
        assertEquals(regular[0], pickAudioStream(null, null, regular, SettingsStore.Quality.LOSSLESS))
    }

    @Test
    fun `pickAudioStream 指定档位精确命中`() {
        val regular = listOf(
            audio(30216, 64_000),
            audio(30232, 132_000),
            audio(30280, 320_000),
        )
        assertEquals(30216, pickAudioStream(null, null, regular, SettingsStore.Quality.LOW).id)
        assertEquals(30232, pickAudioStream(null, null, regular, SettingsStore.Quality.MEDIUM).id)
        assertEquals(30280, pickAudioStream(null, null, regular, SettingsStore.Quality.HIGH).id)
    }

    @Test
    fun `pickAudioStream 目标缺失取不高于目标的最高档`() {
        val regular = listOf(audio(30216, 64_000), audio(30280, 320_000))
        // 目标 30232 不可用:应取 30216,而不是带宽最高的 30280
        assertEquals(30216, pickAudioStream(null, null, regular, SettingsStore.Quality.MEDIUM).id)
        // 目标 30216 以下没有档位:兜底最高档
        val higherOnly = listOf(audio(30280, 320_000))
        assertEquals(30280, pickAudioStream(null, null, higherOnly, SettingsStore.Quality.LOW).id)
    }

    @Test
    fun `pickAudioStream 无流抛异常`() {
        assertThrows(IOException::class.java) {
            pickAudioStream(null, null, emptyList(), SettingsStore.Quality.HIGH)
        }
        assertThrows(IOException::class.java) {
            pickAudioStream(null, null, listOf(audio(30280, 1, baseUrl = "")), SettingsStore.Quality.HIGH)
        }
    }

    private fun audio(id: Int, bandwidth: Long, codecs: String = "mp4a", baseUrl: String = "https://x/$id") =
        AudioStream(id = id, baseUrl = baseUrl, bandwidth = bandwidth, codecs = codecs)
}
