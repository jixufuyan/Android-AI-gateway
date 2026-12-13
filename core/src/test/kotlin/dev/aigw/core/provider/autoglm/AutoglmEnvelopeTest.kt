package dev.aigw.core.provider.autoglm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AutoGLM 信封解析回归。
 *
 * <p>真实故障：用户看到「智谱签到成功了，但提示失败 / 业务码 -1」。</p>
 *
 * <p>根因：{@code dataOf} 里 {@code root.get("code") ?: -1L} 把
 * 「响应里压根没有 code 字段」和「code 明确是 -1」混为一谈。
 * 签到接口成功时只回 {@code {"data":{"success":true,...}}}，
 * 没有 code，于是被误判成业务码 -1。</p>
 */
class AutoglmEnvelopeTest {

    @Test
    fun `没有 code 字段时不能判成业务码 -1`() {
        // 签到成功的典型形态：只有 data，没有 code
        val body = """{"data":{"success":true,"reward_points":10}}"""
        val (data, error) = AutoglmErrors.dataOf(body)
        assertNotNull(data, "没有 code 字段应当视为成功，实际报错：$error")
        assertEquals("", error)
        assertTrue(data.get("success").asBoolean)
    }

    @Test
    fun `没有 code 也没有 data 时顶层对象也认`() {
        val body = """{"success":true,"reward_points":5}"""
        val (data, error) = AutoglmErrors.dataOf(body)
        assertNotNull(data, "顶层就是业务对象时也应认：$error")
        assertTrue(data.get("success").asBoolean)
    }

    @Test
    fun `code 为 0 时返回 data`() {
        val body = """{"code":0,"data":{"success":true}}"""
        val (data, error) = AutoglmErrors.dataOf(body)
        assertNotNull(data, error)
        assertTrue(data.get("success").asBoolean)
    }

    @Test
    fun `code 非 0 时如实报业务码`() {
        val body = """{"code":400001,"msg":"参数有误"}"""
        val (data, error) = AutoglmErrors.dataOf(body)
        assertNull(data, "code 非 0 应当判失败")
        assertTrue(error.contains("400001") || error.contains("参数"), error)
    }

    @Test
    fun `非 JSON 响应报解析失败`() {
        val (data, error) = AutoglmErrors.dataOf("<html>502 Bad Gateway</html>")
        assertNull(data)
        assertTrue(error.contains("不是 JSON"), error)
    }
}
