package com.speakforme.app.sound

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 记忆文件的**文件格式**那一半。
 *
 * 落盘那一半要 Context，在 JVM 单测里跑不了；但序列化这一半没有理由跟着测不了 ——
 * 而且文件格式恰恰是那种「写错了要等老设备升级才暴露」的东西。
 *
 * ⚠️ 测的是 [SoundDialogStore.line] / [SoundDialogStore.parse] 这一对纯函数，
 *    不是真的读写文件。真正的读写由真机验证覆盖。
 */
class SoundDialogStoreTest {

    @Test
    fun a_line_survives_the_round_trip() {
        val raw = SoundDialogStore.line(SoundDialogStore.Kind.ASK, 1_700_000_000_000L) { o ->
            o.put("word", "w1")
            o.put("q", "Q_N02")
            o.put("said", "您这一声，是表示身上疼吗？")
            o.put("a", "YES")
            o.put("top", "N02:0.412,N03:0.220")
        }

        val e = requireNotNull(SoundDialogStore.parse(raw))
        assertEquals(1_700_000_000_000L, e.at)
        assertEquals("ask", e.kind)
        assertEquals("w1", e.word)
        assertEquals("Q_N02", e.questionId)
        assertEquals("您这一声，是表示身上疼吗？", e.said)
        assertEquals("YES", e.answer)
        assertEquals("N02:0.412,N03:0.220", e.top)
        // 没写的字段一律 null —— 不是 0、不是空串
        assertNull(e.needId)
        assertNull(e.asked)
        assertNull(e.confidence)
        assertNull(e.why)
    }

    @Test
    fun the_line_is_one_line() {
        // ★ 这是 JSON Lines 的**全部前提**：一条事件必须压在一行里。
        //   一旦某个字段里混进换行符（比如家属备注里粘了一段多行文本），
        //   整个文件就从"一行一条"退化成"一份坏 JSON 拼盘"，
        //   而且是**静默**退化的 —— 读的时候才会发现少了几条。
        val raw = SoundDialogStore.line(SoundDialogStore.Kind.UNCLEAR, 1L) { o ->
            o.put("why", "line one\nline two\r\nline three")
            o.put("said", "带\"引号\"和\\反斜杠")
        }
        assertEquals("一行里不许有换行符", 1, raw.lines().size)

        val e = requireNotNull(SoundDialogStore.parse(raw))
        assertEquals("换行符要能原样取回来（JSON 会转义成 \\n）", "line one\nline two\r\nline three", e.why)
        assertEquals("带\"引号\"和\\反斜杠", e.said)
    }

    @Test
    fun a_truncated_line_is_dropped_rather_than_thrown() {
        // 床边设备随时可能被拔电 —— 半截的行是**常态**，不是异常。
        assertNull(SoundDialogStore.parse("{\"kind\":\"ask\",\"q\":\"Q_N0"))
        assertNull(SoundDialogStore.parse(""))
        assertNull(SoundDialogStore.parse("不是 JSON"))
        assertNull(SoundDialogStore.parse("["))
    }

    @Test
    fun an_empty_string_field_reads_back_as_missing_not_blank() {
        // 🔴 只允许一种「没有」。"" 和 null 混着用，判断"有没有"的地方
        //    迟早会漏掉一半 —— 而那类 bug 在界面上看不出任何异常。
        val raw = SoundDialogStore.line(SoundDialogStore.Kind.ASK, 1L) { o ->
            o.put("word", "")
            o.put("said", "   ")
        }
        val e = requireNotNull(SoundDialogStore.parse(raw))
        assertNull(e.word)
        assertNull(e.said)
    }

    @Test
    fun a_line_from_a_future_version_does_not_break_the_reader() {
        // 以后加了新字段、或者从没见过的 kind —— 读的时候**不许炸**，
        // 大不了把它当成一条看不懂的记录留着。
        val e = requireNotNull(SoundDialogStore.parse("{\"t\":5,\"kind\":\"whatever\",\"extra\":1}"))
        assertEquals(5L, e.at)
        assertEquals("whatever", e.kind)
        assertNull(e.needId)
        assertNull(e.asked)
        assertNull(e.confidence)
    }

    @Test
    fun a_broken_number_field_does_not_wreck_the_whole_line() {
        // asked 存成了字符串（手改文件、或者别的版本写的）——
        // 该丢的是这个字段，不是这一行：这一行前面那些信息还是有用的。
        val e = requireNotNull(
            SoundDialogStore.parse("{\"t\":9,\"kind\":\"decoded\",\"need\":\"N02\",\"asked\":\"三\"}")
        )
        assertEquals("N02", e.needId)
        assertEquals("坏掉的数字字段应当按 0 读，而不是让整条读不出来", 0, e.asked)
    }
}
