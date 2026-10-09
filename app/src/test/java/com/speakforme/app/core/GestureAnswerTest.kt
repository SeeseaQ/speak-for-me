package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 面部动作 → 应答 映射的单元测试（纯 JVM）。
 *
 * ★ 为什么这层值得单独测：
 *   它是"摄像头"和"产品语义"之间的那个接缝。接缝错了，症状是
 *   **「是」和「不是」颠倒** —— 比通道完全打不开还危险：
 *   设备会理直气壮地替病人说出相反的意思，而床边的人看不出哪里错了。
 *
 * ⚠️ 一半用例在测**「它不该输出什么」**：
 *   动作通道永远只该给出"是"或"不是"。一旦它输出"再说一遍"或"没反应"，
 *   就意味着把"没做动作"混进了"做了动作"里 —— 那正是误报的来源。
 */
class GestureAnswerTest {

    // ------------------------------------------------------------ 该输出什么

    @Test
    fun nod_and_long_blink_mean_yes() {
        assertEquals(Answer.YES, GestureAnswer.of(FaceGesture.NOD))
        assertEquals(Answer.YES, GestureAnswer.of(FaceGesture.BLINK))
    }

    @Test
    fun shake_and_double_blink_mean_no() {
        assertEquals(Answer.NO, GestureAnswer.of(FaceGesture.SHAKE))
        assertEquals(Answer.NO, GestureAnswer.of(FaceGesture.DOUBLE_BLINK))
    }

    /**
     * ★ 核心不变式：**凡是能做出动作的病人，两对动作必须都在**。
     *
     *   为什么这条要单独钉：卒中后中枢性面瘫常见，单侧眼睑无力的人点不了头、
     *   但能眨眼；颈部控制差的人眨不了眼、但能点头。
     *   如果哪天有人为了省事把「眨眼」改成表示别的意思（比如"再说一遍"），
     *   就会出现「只能用眨眼的人说不了『不是』」—— 一条通道等于半条。
     *   这个测试会先红。
     */
    @Test
    fun both_yes_and_no_are_reachable_by_pure_head_and_pure_eye() {
        // 只会动头的人
        assertEquals(Answer.YES, GestureAnswer.of(FaceGesture.NOD))
        assertEquals(Answer.NO, GestureAnswer.of(FaceGesture.SHAKE))
        // 只会动眼的人
        assertEquals(Answer.YES, GestureAnswer.of(FaceGesture.BLINK))
        assertEquals(Answer.NO, GestureAnswer.of(FaceGesture.DOUBLE_BLINK))
    }

    // ------------------------------------------------------------ 不该输出什么

    /**
     * 🔴 动作**永远只给确定答案**。
     *
     *   · [Answer.REPEAT]（"再说一遍"）—— 那是"没听清"，是耳朵那边的事。
     *     动作通道没有"没看清"这个中间态：判定层看不到就是 null，根本不会走到这里。
     *   · [Answer.UNKNOWN]（"没反应"）—— 那由主流程超时判定，不是某个动作的意思。
     *
     *   ⚠️ 如果哪天这里返回了 UNKNOWN，就等于**把一个动作当成了"沉默"**，
     *      而沉默不等于否认（这条已经写在 [Answer] 的注释里）。
     */
    @Test
    fun gesture_never_produces_repeat_or_unknown() {
        for (g in FaceGesture.values()) {
            val a = GestureAnswer.of(g)
            assertNotEquals("$g 不该映射成「再说一遍」", Answer.REPEAT, a)
            assertNotEquals("$g 不该映射成「没反应」", Answer.UNKNOWN, a)
        }
    }

    /**
     * 每个动作都必须有明确归属 —— 防止以后加了第五种动作却忘了在这里给意思。
     *
     *   遍历而不是手写四行，是为了**新动作加进来时这条测试自动覆盖到它**。
     */
    @Test
    fun every_gesture_is_mapped() {
        for (g in FaceGesture.values()) {
            val a = GestureAnswer.of(g)
            assertFalse("$g 没有映射到任何答案", a == Answer.REPEAT || a == Answer.UNKNOWN)
            assertEquals("$g 只该映射成 是 / 不是", true, a == Answer.YES || a == Answer.NO)
        }
    }

    // ------------------------------------------------------------ 说给家属听的那句话

    @Test
    fun describe_exists_for_every_gesture_and_is_not_blank() {
        for (g in FaceGesture.values()) {
            val s = GestureAnswer.describe(g)
            assertFalse("$g 没有描述文案", s.isBlank())
        }
    }

    /**
     * 🔴 描述文案里**不许出现技术词**。
     *
     *   这句话是给床边的家属看的（照 `AnswerJudge.Judgement.heard` 的设计：
     *   照实显示他做了什么，家属一眼能看出是不是设备看错了）。
     *   写"摄像头检测到面部动作"对家属没有任何用 —— 复核线索必须是
     *   **他自己能看见的那个动作**。
     */
    @Test
    fun describe_uses_plain_words_not_technical_terms() {
        val forbidden = listOf("摄像头", "相机", "识别", "传感器", "模型", "AI", "系统", "检测")
        for (g in FaceGesture.values()) {
            val s = GestureAnswer.describe(g)
            for (w in forbidden) {
                assertFalse("描述文案里不该出现「$w」：$s", s.contains(w))
            }
        }
    }

    /**
     * 🔴 描述文案里不许有"判定失败""未识别"这类字样。
     *
     *   走到 describe 的一定是他**确实做出了一个动作**。
     *   把成功识别说成"未识别"会让家属以为设备坏了 —— 而它其实刚判对了一次。
     */
    @Test
    fun describe_never_sounds_like_a_failure() {
        val forbidden = listOf("失败", "错误", "无法", "未能", "不清楚", "未知")
        for (g in FaceGesture.values()) {
            val s = GestureAnswer.describe(g)
            for (w in forbidden) {
                assertFalse("描述文案里不该出现「$w」：$s", s.contains(w))
            }
        }
    }

    /**
     * 四种动作的描述必须**两两不同** —— 否则家属看到两句一样的话，
     * 就分不清他到底是点了头还是眨了眨眼，复核也就无从谈起。
     */
    @Test
    fun descriptions_are_all_distinct() {
        val all = FaceGesture.values().map { GestureAnswer.describe(it) }
        assertEquals("四种动作的描述文案有重复：$all", all.size, all.toSet().size)
    }
}
