package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应答判定器的单元测试（纯 JVM，不需要手机、不需要网）。
 *
 * 这里测的**不是**语音识别准不准（那是云端模型的账），
 * 而是「拿到一句识别结果之后，判成哪一种回答」这件事本身对不对。
 * 重点全在中日文里那个经典陷阱：**否定词被肯定词吃掉**。
 */
class AnswerJudgeTest {

    private fun judge(s: String) = AnswerJudge.judge(s)

    // ---------------------------------------------------------- 否定优先（核心）

    @Test
    fun bu_shi_is_no_not_yes() {
        // 「不是」含「是」—— 如果先匹配肯定词，这里会判成 YES。顺序反了就是全盘错。
        assertEquals(Answer.NO, judge("不是").answer)
        assertEquals(Answer.NO, judge("不是的").answer)
    }

    @Test
    fun bu_yong_and_bu_xiang_are_no() {
        // 「不用」含「用」、「不想」含「想」—— 同样的陷阱，换了个字。
        assertEquals(Answer.NO, judge("不用了").answer)
        assertEquals(Answer.NO, judge("不想").answer)
        assertEquals(Answer.NO, judge("我不要").answer)
        assertEquals(Answer.NO, judge("没有").answer)
    }

    @Test
    fun bare_bu_and_mei_are_no() {
        assertEquals(Answer.NO, judge("不").answer)
        assertEquals(Answer.NO, judge("没").answer)
        assertEquals(Answer.NO, judge("别").answer)
    }

    // ---------------------------------------------------------- 肯定

    @Test
    fun clear_yes_is_confident() {
        for (s in listOf("是", "是的", "对", "对的", "好", "要", "想", "可以")) {
            val j = judge(s)
            assertEquals("「$s」应该判成是", Answer.YES, j.answer)
            assertTrue("「$s」应该是明确判定", j.confident)
        }
    }

    @Test
    fun single_filler_is_yes_but_not_confident() {
        // 一声「嗯」既是最常见的肯定，也最可能是噪声误触发 —— 判是，但如实标"没把握"。
        val j = judge("嗯")
        assertEquals(Answer.YES, j.answer)
        assertFalse("单独一声「嗯」不该算有把握", j.confident)
    }

    @Test
    fun double_filler_is_confident() {
        // 连着应两声通常是刻意的肯定，不是随口一声。
        val j = judge("嗯嗯")
        assertEquals(Answer.YES, j.answer)
        assertTrue(j.confident)
    }

    // ---------------------------------------------------------- 请求重说

    @Test
    fun repeat_requests_are_recognised() {
        assertEquals(Answer.REPEAT, judge("再说一遍").answer)
        assertEquals(Answer.REPEAT, judge("没听清").answer)
        assertEquals(Answer.REPEAT, judge("你说啥").answer)
        assertEquals(Answer.REPEAT, judge("什么").answer)
    }

    // ---------------------------------------------------------- 不猜

    @Test
    fun unrelated_speech_is_unknown_not_guessed() {
        // 老人说了一句完整的话，但它不是「是/不是」—— 必须返回 UNKNOWN。
        // 返回 UNKNOWN 时引擎不更新信念，比硬判一个更安全。
        assertEquals(Answer.UNKNOWN, judge("今天天气不错").answer)
        assertEquals(Answer.UNKNOWN, judge("").answer)
        assertEquals(Answer.UNKNOWN, judge("   ").answer)
        assertEquals(Answer.UNKNOWN, judge("啊").answer) // 「啊」太含糊，故意不收进词表
    }

    // ---------------------------------------------------------- 归一化

    @Test
    fun punctuation_and_fullwidth_do_not_block_matching() {
        // 识别结果常带标点，而且是全角的。不归一化的话 contains 会被逗号句号挡掉。
        assertEquals(Answer.YES, judge("嗯，对。").answer)
        assertTrue(judge("嗯，对。").confident)
        assertEquals(Answer.NO, judge("不是！").answer)
        assertEquals(Answer.REPEAT, judge("再说一遍？").answer)
        assertEquals(Answer.YES, judge("好 的").answer)
    }

    @Test
    fun heard_text_is_preserved_for_display() {
        // heard 是要显示给护工看的原文，不能被归一化改掉。
        val j = judge("  不是！  ")
        assertEquals("不是！", j.heard)
    }
}
