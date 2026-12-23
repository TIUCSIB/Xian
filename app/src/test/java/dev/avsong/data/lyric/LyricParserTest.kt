package dev.avsong.data.lyric

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** LRC 解析 + 双语合并:歌词是最容易悄悄坏掉的数据层,靠这组测试守住。 */
class LyricParserTest {

    @Test
    fun `parseLrc 解析时间轴并排序`() {
        val raw = """
            [00:12.34]第二句
            [00:05.00]第一句
            [00:12.34]重复时间戳保留第一句
            [00:20.5]第三句
        """.trimIndent()
        val lines = parseLrc(raw)
        assertEquals(3, lines.size)
        assertEquals(5_000L, lines[0].timeMs)
        assertEquals("第一句", lines[0].text)
        assertEquals(12_340L, lines[1].timeMs)
        assertEquals("第二句", lines[1].text)
        assertEquals(20_500L, lines[2].timeMs)
    }

    @Test
    fun `parseLrc 支持一行多标签`() {
        val lines = parseLrc("[00:01.00][00:03.00]副歌")
        assertEquals(listOf(1_000L, 3_000L), lines.map { it.timeMs })
        assertEquals(listOf("副歌", "副歌"), lines.map { it.text })
    }

    @Test
    fun `parseLrc 跳过元信息与空文本`() {
        val raw = """
            [ar:歌手]
            [ti:歌名]
            [offset:500]
            [00:01.00]
            [00:02.00]有词
        """.trimIndent()
        val lines = parseLrc(raw)
        assertEquals(1, lines.size)
        assertEquals("有词", lines[0].text)
    }

    @Test
    fun `parseLrc 处理毫秒位数`() {
        assertEquals(1_500L, parseLrc("[00:01.5]A")[0].timeMs)
        assertEquals(1_050L, parseLrc("[00:01.05]A")[0].timeMs)
        assertEquals(1_005L, parseLrc("[00:01.005]A")[0].timeMs)
    }

    @Test
    fun `mergeTranslation 按时间就近合并`() {
        val main = listOf(
            LyricLine(0, "line0"),
            LyricLine(5_000, "line1"),
            LyricLine(10_000, "line2"),
        )
        val trans = listOf(
            LyricLine(1_000, "sub0"),
            LyricLine(6_000, "sub1"),
            LyricLine(-5_000, "too-early"),
        )
        val merged = mergeTranslation(main, trans)
        assertEquals("sub0", merged[0].sub)
        assertEquals("sub1", merged[1].sub)
        // 早于首行容差的翻译丢弃,不硬塞
        assertNull(merged[2].sub)
        // 原文不动
        assertEquals(main.map { it.text }, merged.map { it.text })
    }

    @Test
    fun `mergeTranslation 空翻译原样返回`() {
        val main = listOf(LyricLine(0, "line0", sub = "已有"))
        assertEquals(main, mergeTranslation(main, emptyList()))
    }

    @Test
    fun `unescapeHtmlEntities 还原数字与命名实体`() {
        assertEquals("a\nb", unescapeHtmlEntities("a&#10;b"))
        assertEquals("it's", unescapeHtmlEntities("it&apos;s"))
        assertEquals("x & y", unescapeHtmlEntities("x &amp; y"))
        assertEquals("A", unescapeHtmlEntities("&#x41;"))
    }

    @Test
    fun `parseQqLrc 过滤翻译占位行并反转义`() {
        val raw = "[ti:歌名]\n[00:01.00]第一句&#10;[00:02.00]//\n[00:03.00]Tom&apos;s line"
        val lines = parseQqLrc(raw)
        assertEquals(2, lines.size)
        assertEquals("第一句", lines[0].text)
        assertEquals(3_000L, lines[1].timeMs)
        assertEquals("Tom's line", lines[1].text)
    }
}
