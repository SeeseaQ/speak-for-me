package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [YesNoLearner] —— 第 0 层「他怎么表示是 / 不是」。
 *
 * ★ 为什么这些值得测：这一层错了**不会报错**，只会让设备「学会」一个他从没表达过的意思 ——
 *   而之后的一切（破译他的声音、替他把话递出去）都建在这一层上。
 */
class YesNoLearnerTest {

    private val learner = YesNoLearner()

    private fun yes(vararg f: Pair<String, Float>, pressed: Answer? = null) =
        AnchorTrial(truth = true, anchor = "beep", features = f.toMap(), pressed = pressed)

    private fun no(vararg f: Pair<String, Float>, pressed: Answer? = null) =
        AnchorTrial(truth = false, anchor = "beep", features = f.toMap(), pressed = pressed)

    private val brow = "bs:browInnerUp"
    private val blink = "bs:eyeBlinkLeft"
    private val nod = "head:pitch"

    // ------------------------------------------------------------ 学会

    @Test
    fun a_small_nod_is_learned_as_his_yes_even_though_it_is_far_below_the_15_degree_preset() {
        // 他的点头只有 7° —— 写死的 FaceGestureDetector 永远看不见它
        val trials = listOf(
            yes(nod to 7f), no(nod to 1f), yes(nod to 8f), no(nod to 1.5f), yes(nod to 6.5f), no(nod to 0.5f),
        )
        val r = learner.learn(trials)
        val cue = r.best(meansYes = true)!!
        assertEquals(nod, cue.feature)
        assertEquals(YesNoLearner.Status.CONFIRMED, cue.status)
        assertEquals(Answer.YES, learner.predict(mapOf(nod to 7f), r))
        assertNull(learner.predict(mapOf(nod to 1f), r))
    }

    @Test
    fun a_cue_for_no_is_learned_independently_of_the_cue_for_yes() {
        val trials = (1..3).flatMap {
            listOf(yes(nod to 8f, brow to 0.0f), no(nod to 1f, brow to 0.5f))
        }
        val r = learner.learn(trials)
        assertEquals(nod, r.best(meansYes = true)!!.feature)
        assertEquals(brow, r.best(meansYes = false)!!.feature)
        assertEquals(Answer.NO, learner.predict(mapOf(nod to 1f, brow to 0.5f), r))
    }

    // ------------------------------------------------------------ 纪律①：两边都要有

    @Test
    fun with_only_yes_questions_nothing_is_learned_at_all() {
        // 只问过「是」的题，学到的只是「他听到问题会有反应」—— 不是「他怎么说是」
        val r = learner.learn(List(6) { yes(nod to 9f) })
        assertTrue(r.cues.isEmpty())
    }

    @Test
    fun too_few_samples_stay_a_candidate_and_are_never_used_to_answer() {
        val r = learner.learn(listOf(yes(nod to 8f), no(nod to 1f)))
        assertEquals(YesNoLearner.Status.CANDIDATE, r.best(meansYes = true)!!.status)
        assertNull(learner.predict(mapOf(nod to 8f), r))
    }

    // ------------------------------------------------------------ 纪律②：反方向出现一次就不算

    @Test
    fun a_movement_that_shows_up_once_on_the_other_side_is_not_a_cue_and_is_reported_as_refuted() {
        val trials = listOf(
            yes(blink to 0.6f), no(blink to 0.05f), yes(blink to 0.7f), no(blink to 0.1f),
            yes(blink to 0.6f), no(blink to 0.65f), // 第三次「不是」里也眨了 —— 这是自然眨眼，不是他的「是」
        )
        val r = learner.learn(trials)
        assertTrue(r.cues.none { it.feature == blink })
        assertTrue(blink in r.refuted)
    }

    @Test
    fun noise_below_the_floor_is_not_a_cue_even_when_it_happens_to_separate() {
        // 0.12 vs 0.0 「分得开」，但 0.12 还在模型噪声底里 —— 不是动作
        val trials = (1..3).flatMap { listOf(yes(brow to 0.12f), no(brow to -0.05f)) }
        assertTrue(learner.learn(trials).cues.isEmpty())
    }

    // ------------------------------------------------------------ 纪律③：他按的和正确答案不一致

    @Test
    fun a_trial_where_his_key_press_contradicts_the_known_answer_is_thrown_out() {
        // 正确答案是「是」，他按了「不是」—— 他理解的问题和我们问的不是一件事，
        // 那几秒他的脸对应的是**他心里的「不是」**。拿它当「是」学 = 学反。
        val trials = listOf(
            yes(brow to 0.6f, pressed = Answer.NO),
            yes(nod to 8f), no(nod to 1f), yes(nod to 7f), no(nod to 1f), yes(nod to 9f), no(nod to 0f),
        )
        val r = learner.learn(trials)
        assertEquals(1, r.contradicted)
        assertEquals(3, r.yesTrials)
        assertTrue(r.cues.none { it.feature == brow })
    }

    @Test
    fun a_trial_where_his_face_was_not_seen_is_not_counted_as_him_staying_still() {
        // 「没看到脸」≠「没动」：要是当成全 0，他所有转出画面的「是」都会变成反例
        val trials = listOf(
            yes(nod to 8f), no(nod to 1f), yes(nod to 7f), no(nod to 1f), yes(nod to 9f), no(nod to 0f),
            yes(), // 这一次没看到脸
        )
        val r = learner.learn(trials)
        assertEquals(1, r.faceless)
        assertEquals(3, r.yesTrials)
        assertEquals(YesNoLearner.Status.CONFIRMED, r.best(meansYes = true)!!.status)
    }

    // ------------------------------------------------------------ 特征抽取

    private fun frame(vararg s: Pair<String, Float>, pose: HeadPose? = HeadPose(0f, 0f, 0f)) =
        FaceExpression.of(listOf("_neutral" to 0.5f) + s.toList(), pose)

    @Test
    fun features_are_relative_to_his_own_resting_face() {
        // 面瘫：静息时一侧嘴角下拉就是 0.5。应答时还是 0.5 —— 那不是动作
        val rest = List(5) { frame("mouthFrownLeft" to 0.5f) }
        val win = List(5) { frame("mouthFrownLeft" to 0.5f) }
        val f = ResponseFeatures.of(rest, win)
        assertEquals(0f, f["bs:mouthFrownLeft"]!!, 1e-4f)
        assertTrue("基准分不是表情", "bs:_neutral" !in f)
    }

    @Test
    fun a_single_frame_spike_does_not_count_as_a_movement() {
        val rest = List(5) { frame("jawOpen" to 0f) }
        val win = List(5) { frame("jawOpen" to 0f) } + frame("jawOpen" to 0.9f)
        assertEquals(0f, ResponseFeatures.of(rest, win)["bs:jawOpen"]!!, 1e-4f)
    }

    @Test
    fun head_movement_is_measured_as_its_swing_regardless_of_where_his_head_rests() {
        // 他的头本来就偏 20°，点了一下 6°
        val win = listOf(20f, 23f, 26f, 23f, 20f).map { frame(pose = HeadPose(it, -15f, 3f)) }
        val f = ResponseFeatures.of(emptyList(), win)
        assertEquals(6f, f["head:pitch"]!!, 1e-4f)
        assertEquals(0f, f["head:yaw"]!!, 1e-4f)
    }

    @Test
    fun too_few_frames_means_we_did_not_see_him_not_that_he_did_not_move() {
        assertTrue(ResponseFeatures.of(emptyList(), listOf(frame(), frame())).isEmpty())
    }

    // ------------------------------------------------------------ 只按最近的题学（2026-10-10 真机）

    @Test
    fun when_he_switches_from_sound_to_nodding_the_old_trials_no_longer_block_the_new_way() {
        // 真机上真实发生的：前几题他靠出声答（脸上乱动），后来改成点头 / 摇头
        val early = listOf(no(nod to 7f, "head:yaw" to 7f), yes(nod to 4f), no(nod to 3f), yes(nod to 3f))
        val late = (1..3).flatMap { listOf(yes(nod to 12f, "head:yaw" to 2f), no(nod to 2f, "head:yaw" to 26f)) }
        val r = learner.learn(early + late)
        assertEquals(nod, r.best(meansYes = true)!!.feature)
        assertEquals("head:yaw", r.best(meansYes = false)!!.feature)
        assertTrue(learner.canRead(r))
    }

    @Test
    fun six_questions_three_each_side_are_enough_to_read_him() {
        val r = learner.learn((1..3).flatMap { listOf(yes(nod to 9f, "head:yaw" to 1f), no(nod to 1f, "head:yaw" to 20f)) })
        assertTrue(learner.canRead(r))
    }

    @Test
    fun only_one_side_learned_is_not_enough_to_read_him_because_silence_is_not_a_no() {
        // 「是」会点头，「不是」什么都不做 —— 不能把「没点头」当成「不是」（红线 8）
        val r = learner.learn((1..3).flatMap { listOf(yes(nod to 9f), no(nod to 1f)) })
        assertEquals(YesNoLearner.Status.CONFIRMED, r.best(meansYes = true)!!.status)
        assertNull(r.best(meansYes = false))
        assertTrue(!learner.canRead(r))
        assertNull(learner.predict(mapOf(nod to 1f), r))
    }

    // ------------------------------------------------------------ 声音

    @Test
    fun one_hum_for_yes_and_two_hums_for_no_is_learned_from_sound_alone() {
        val quiet = List(15) { 300 }
        val oneHum = List(5) { 300 } + List(4) { 6000 } + List(10) { 300 }
        val twoHums = List(5) { 300 } + List(3) { 6000 } + List(3) { 300 } + List(3) { 6000 } + List(5) { 300 }
        val trials = (1..3).flatMap {
            listOf(
                AnchorTrial(true, "beep", ResponseFeatures.voice(quiet, oneHum)),
                AnchorTrial(false, "beep", ResponseFeatures.voice(quiet, twoHums)),
            )
        }
        val r = learner.learn(trials)
        assertEquals(ResponseFeatures.VOICE_ONE, r.best(meansYes = true)!!.feature)
        assertEquals(ResponseFeatures.VOICE_MANY, r.best(meansYes = false)!!.feature)
        assertEquals(Answer.NO, learner.predict(ResponseFeatures.voice(quiet, twoHums), r))
    }

    @Test
    fun a_quiet_room_is_not_a_sound_and_a_single_knock_is_not_a_hum() {
        val quiet = List(15) { 300 }
        val f = ResponseFeatures.voice(quiet, quiet)
        assertEquals(0f, f[ResponseFeatures.VOICE_DUR]!!, 1e-4f)
        assertEquals(0f, f[ResponseFeatures.VOICE_ONE]!!, 1e-4f)
        // 一帧（100 毫秒）的响动：碰到床、清嗓子 —— 不算一声
        val knock = List(7) { 300 } + 8000 + List(7) { 300 }
        val k = ResponseFeatures.voice(quiet, knock)
        assertEquals(0f, k[ResponseFeatures.VOICE_ONE]!!, 1e-4f)
        assertEquals(0f, k[ResponseFeatures.VOICE_MANY]!!, 1e-4f)
    }

    @Test
    fun in_a_noisy_room_the_voice_line_rises_with_the_noise() {
        // 电视开着，底噪 2500 —— 2500 的「声音」只是电视，不是他
        val noisy = List(15) { 2500 }
        val f = ResponseFeatures.voice(noisy, List(15) { 2600 })
        assertEquals(0f, f[ResponseFeatures.VOICE_DUR]!!, 1e-4f)
    }
}
