package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FaceExpression] 的判定规则。
 *
 * ★ 为什么这些值得测：
 *   这一层是**唯一一个把"我们看见了什么"照实告诉家属的地方**。
 *   它错了不会有异常，只会让床边的人看到一个**不存在的表情**
 *   （静止的脸上本来就总能挑出"分数最高的三项"）——
 *   属"不报错但结果是错的"那一类，必须靠单测钉住。
 */
class FaceExpressionTest {

    private fun expr(vararg pairs: Pair<String, Float>, pose: HeadPose? = null) =
        FaceExpression.of(pairs.toList(), pose)

    // ------------------------------------------------------------ moving

    @Test
    fun a_face_that_is_not_moving_reports_nothing_rather_than_the_least_quiet_muscle() {
        // 全都在 MOVING 线下 —— 这是静止的脸最常见的样子
        val e = expr("mouthSmileLeft" to 0.29f, "jawOpen" to 0.11f, "eyeWideLeft" to 0.05f)
        assertEquals(emptyList<Pair<String, Float>>(), e.moving())
        assertEquals(FaceExpression.NO_CHANGE, e.describe())
    }

    @Test
    fun the_least_active_of_a_still_face_is_never_offered_as_an_expression() {
        // 就算 52 项全在 0.05~0.29 之间，也不许挑出"最大的三个"来说事
        val pairs = FaceExpression.OFFICIAL_NAMES
            .filter { it != "_neutral" }
            .map { it to 0.2f }
        val e = FaceExpression.of(pairs, null)
        assertTrue(e.moving().isEmpty())
    }

    @Test
    fun the_baseline_score_is_not_an_expression() {
        // _neutral 是整帧的基准偏置，分数再高也不是"哪块肌肉在动"
        val e = expr("_neutral" to 0.99f, "jawOpen" to 0.5f)
        assertEquals(listOf("jawOpen" to 0.5f), e.moving())
    }

    @Test
    fun the_strongest_muscles_come_first() {
        val e = expr("eyeWideLeft" to 0.4f, "jawOpen" to 0.9f, "browInnerUp" to 0.6f)
        assertEquals(
            listOf("jawOpen" to 0.9f, "browInnerUp" to 0.6f, "eyeWideLeft" to 0.4f),
            e.moving(),
        )
    }

    @Test
    fun only_the_requested_number_of_muscles_are_reported() {
        val e = expr("a" to 0.9f, "b" to 0.8f, "c" to 0.7f, "d" to 0.6f, "f" to 0.5f)
        assertEquals(2, e.moving(n = 2).size)
    }

    // ------------------------------------------------------------ describe

    @Test
    fun the_line_for_the_family_says_where_on_the_face_not_how_he_feels() {
        val e = expr("mouthSmileLeft" to 0.8f)
        assertEquals("左嘴角上提", e.describe())
    }

    @Test
    fun the_line_for_the_family_is_readable_without_knowing_english() {
        val e = expr("jawOpen" to 0.7f, "noseSneerRight" to 0.5f)
        assertEquals("张嘴 · 右皱鼻", e.describe())
    }

    @Test
    fun a_name_we_do_not_have_a_translation_for_is_shown_as_is_rather_than_invented() {
        // 官方以后加新系数时：显示英文名难看，但**至少是真的**
        assertEquals("someNewBlendshape", FaceExpression.zhOf("someNewBlendshape"))
    }

    // ------------------------------------------------------------ 名字表覆盖

    @Test
    fun every_official_blendshape_has_a_chinese_name() {
        val missing = FaceExpression.OFFICIAL_NAMES.filter { FaceExpression.zhOf(it) == it }
        assertEquals("这几项还没有中文名：$missing", emptyList<String>(), missing)
    }

    @Test
    fun the_official_list_has_fifty_two_entries() {
        assertEquals(52, FaceExpression.OFFICIAL_NAMES.size)
        assertEquals(52, FaceExpression.knownNameCount)
    }

    // ------------------------------------------------------------ 落盘

    @Test
    fun what_we_saw_survives_a_round_trip_through_the_memory_file() {
        val e = expr("jawOpen" to 0.75f, "browInnerUp" to 0.4f, pose = HeadPose(3.5f, -12.25f, 0f))
        val back = FaceExpression.decode(e.encode())
        assertNotNull(back)
        assertEquals(listOf("jawOpen", "browInnerUp"), back!!.names)
        assertEquals(0.75f, back.scores[0], 0.001f)
        assertEquals(3.5f, back.pose!!.pitch, 0.001f)
        assertEquals(-12.25f, back.pose!!.yaw, 0.001f)
    }

    @Test
    fun the_head_pose_is_kept_even_when_no_muscle_is_above_the_line() {
        // 点头的信息在姿态里，不在系数里 —— 系数全灭也必须保住姿态
        val e = expr("jawOpen" to 0.1f, pose = HeadPose(20f, 1f, 2f))
        val back = FaceExpression.decode(e.encode())
        assertNotNull(back)
        assertEquals(20f, back!!.pose!!.pitch, 0.001f)
        assertTrue(back.names.isEmpty())
    }

    @Test
    fun a_line_with_no_muscle_still_carries_the_separator() {
        // 🔴 回归（2026-10-10 抓到过一次）：曾经写成
        //    `if (body.isEmpty()) head` —— 省掉那个 '|' 看起来无害，
        //    但 decode 是靠「有没有第二个 part」认姿态的，
        //    少了分隔符 → 整行返回 null → 系数全灭那几帧全丢，
        //    而那正是姿态唯一有用的时候。这条单测钉住分隔符不许省。
        val e = expr("jawOpen" to 0.1f, pose = HeadPose(20f, 1f, 2f))
        assertTrue("系数全灭时也必须带 '|'，实际是：${e.encode()}", e.encode().startsWith("|"))
        assertNotNull(FaceExpression.decode(e.encode()))
    }

    @Test
    fun a_truncated_line_is_dropped_rather_than_thrown() {
        // 记忆文件是只追加的，坏行必须能跳过（和 SoundDialogStore 同一条纪律）
        assertNull(FaceExpression.decode(""))
        assertNull(FaceExpression.decode("   "))
        assertNull(FaceExpression.decode("|||"))
    }

    @Test
    fun a_line_with_a_broken_number_keeps_what_it_can_read() {
        val back = FaceExpression.decode("jawOpen:abc,mouthClose:0.500")
        assertNotNull(back)
        assertEquals(listOf("mouthClose"), back!!.names)
    }

    @Test
    fun the_encoded_line_stays_short_enough_to_append_every_time_he_answers() {
        // 52 项全存 ≈ 900 字符/条 —— 一天就大到没法读。只存最明显的三项。
        val pairs = FaceExpression.OFFICIAL_NAMES
            .filter { it != "_neutral" }
            .map { it to 0.9f }
        val e = FaceExpression.of(pairs, HeadPose(1f, 2f, 3f))
        assertTrue("编出来太长：${e.encode()}", e.encode().length < 160)
    }
}
