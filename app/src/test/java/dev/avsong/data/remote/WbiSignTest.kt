package dev.avsong.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WBI 签名的纯算法部分。mixin key 用可读的 A/B 串校验置换表,
 * 避免把线上 nav 返回的真实 key 写进测试。
 */
class WbiSignTest {

    @Test
    fun `getMixinKey 按表置换并截断 32 位`() {
        val expected = "BBAABAABABAABABBABABBABAAAABABBA"
        assertEquals(expected, WbiSign.getMixinKey("A".repeat(32), "B".repeat(32)))
    }

    @Test
    fun `getMixinKey 输入不足时按实际长度截取`() {
        // 表里索引超出原串的直接跳过,结果长度可能不足 32
        val key = WbiSign.getMixinKey("A".repeat(10), "B".repeat(10))
        assertTrue(key.length <= 32)
        assertTrue(key.isNotEmpty())
    }

    @Test
    fun `encWbi 过滤特殊字符并产出 32 位 rid`() {
        val signed = WbiSign.encWbi(
            mapOf(
                "bvid" to "BV1xx411c7mD",
                "keyword" to "a!b'c(d)e*f",
            ),
            "A".repeat(32),
        )
        assertEquals("abcdef", signed["keyword"])
        assertNotNull(signed["wts"])
        val rid = signed["w_rid"]
        assertNotNull(rid)
        assertEquals(32, rid!!.length)
        assertTrue(rid.matches(Regex("[0-9a-f]{32}")))
    }
}
