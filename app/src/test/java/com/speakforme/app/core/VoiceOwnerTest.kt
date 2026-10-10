package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VoiceOwner]「这一声是不是他」。
 *
 * ★ 同 SoundVocabularyTest：**不加载任何模型**，全用人工造的向量。
 *   这里钉的是合成规则和三条纪律，不是 YAMNet 分不分得开他和旁人 —— 后者只有真机数据能答。
 */
class VoiceOwnerTest {

    private val P = VoiceOwner.Params()

    private fun unit(vararg xs: Float): FloatArray = SoundVocabulary.normalize(FloatArray(xs.size) { xs[it] })!!

    /** 他的哼：大体在第一个轴上，每次带一点偏差。 */
    private val hisHums = listOf(unit(1f, 0.10f, 0f), unit(1f, 0f, 0.10f), unit(1f, 0.05f, 0.05f))

    /** 旁人说话：大体在第二个轴上。 */
    private val othersTalk = listOf(unit(0.1f, 1f, 0f), unit(0f, 1f, 0.1f))

    private val hum = Rhythm(pulses = 1, voicedMs = 400)

    private val profile = VoiceProfile(
        his = hisHums.map { VoiceSample(it, hum) },
        others = othersTalk.map { VoiceSample(it, Rhythm(5, 2600)) },
    )

    private fun u(e: FloatArray? = null, r: Rhythm? = null, mouth: Float? = null, inWindow: Boolean = true) =
        Utterance(e, r, mouth, inWindow)

    // ------------------------------------------------------------ 没证据时

    @Test
    fun no_evidence_means_unsure_not_no() {
        // 没开摄像头、也还没有他的样本：既不能当他本人（会被旁人一句话带偏），
        // 也不能当「不是他」（他真答了却被丢掉）—— 落在引擎的中间档：打折算 + 结论前确认
        val v = VoiceOwner.judge(u(unit(1f, 0f, 0f), hum), VoiceProfile())
        assertTrue(v.parts.isEmpty())
        assertTrue("把握度 ${v.reliability}", v.reliability > ConvergenceEngine.DOUBTFUL)
        assertTrue("把握度 ${v.reliability}", v.reliability < ConvergenceEngine.TRUSTED)
    }

    @Test
    fun outside_the_answer_window_starts_lower() {
        val inside = VoiceOwner.judge(u(inWindow = true), VoiceProfile()).reliability
        val outside = VoiceOwner.judge(u(inWindow = false), VoiceProfile()).reliability
        assertTrue(outside < inside)
    }

    // ------------------------------------------------------------ 合起来

    @Test
    fun his_hum_with_his_mouth_moving_is_trusted() {
        val v = VoiceOwner.judge(u(unit(1f, 0.08f, 0.02f), hum, mouth = 0.3f), profile)
        assertTrue(v.describe(), v.reliability >= ConvergenceEngine.TRUSTED)
    }

    @Test
    fun someone_talking_while_his_mouth_is_still_is_doubted() {
        val v = VoiceOwner.judge(u(unit(0.05f, 1f, 0.05f), Rhythm(4, 2200), mouth = 0.01f), profile)
        assertTrue(v.describe(), v.reliability < ConvergenceEngine.DOUBTFUL)
    }

    @Test
    fun no_single_cue_decides_alone() {
        // 每一条线索单独拉满，都不能把一个毫无根据的声音推过「照常算」那条线 ——
        // 只有嘴部动作例外地强，但它也有上限，且要求真的看到他的脸
        val empty = VoiceProfile()
        val timbreOnly = VoiceOwner.judge(u(unit(1f, 0.08f, 0.02f)), profile)
        val oneClass = VoiceOwner.judge(
            u(unit(1f, 0.08f, 0.02f)), VoiceProfile(his = profile.his),
        )
        for (v in listOf(timbreOnly, oneClass)) {
            assertEquals(1, v.parts.size)
            assertTrue(v.describe(), v.parts[0].logOdds <= P.timbreCap)
        }
        assertTrue(oneClass.parts[0].logOdds <= P.oneClassCap)
        val stillOnly = VoiceOwner.judge(u(mouth = 0f), empty)
        // 闭着嘴也能哼：光凭「嘴没动」不能让他被重问一遍（那就是在催他，红线 3）
        assertTrue("嘴没动就要重问：${stillOnly.reliability}", stillOnly.reliability >= ConvergenceEngine.DOUBTFUL)
    }

    // ------------------------------------------------------------ 节奏（抹香鲸）

    @Test
    fun rhythm_counts_only_when_his_rhythm_is_stable() {
        // 他一会儿哼一声、一会儿两声、一会儿三声：节奏不是他的身份特征，不拿来判
        val wobbly = VoiceProfile(his = listOf(1, 2, 3).map { VoiceSample(null, Rhythm(it, 400)) })
        val v = VoiceOwner.judge(u(r = Rhythm(5, 500)), wobbly)
        assertTrue(v.parts.none { it.cue == "rhythm" })

        val steady = VoiceProfile(his = List(3) { VoiceSample(null, hum) })
        assertTrue(VoiceOwner.judge(u(r = hum), steady).parts.single().logOdds > 0)
        assertTrue(VoiceOwner.judge(u(r = Rhythm(2, 500)), steady).parts.single().logOdds < 0)
    }

    @Test
    fun long_speech_is_not_his_even_if_his_rhythm_wobbles() {
        val wobbly = VoiceProfile(his = listOf(1, 2, 3).map { VoiceSample(null, Rhythm(it, 400)) })
        val v = VoiceOwner.judge(u(r = Rhythm(6, 3000)), wobbly)
        assertEquals(-P.speechCue, v.parts.single().logOdds, 1e-9)
    }

    // ------------------------------------------------------------ 自标注（只看摄像头）

    @Test
    fun self_label_needs_his_face() {
        assertNull("没看到脸就不标", VoiceOwner.selfLabel(u(unit(1f, 0f, 0f), hum, mouth = null)))
    }

    @Test
    fun self_label_his_when_mouth_clearly_moves() {
        assertEquals(VoiceOwner.Label.HIS, VoiceOwner.selfLabel(u(r = hum, mouth = 0.4f)))
    }

    @Test
    fun a_short_sound_with_still_mouth_is_never_labelled_not_his() {
        // 🔴 闭着嘴哼的「嗯」：嘴不动，但这可能就是他。标成「旁人」会把他自己的声音学成噪音
        assertNull(VoiceOwner.selfLabel(u(r = hum, mouth = 0f)))
    }

    @Test
    fun long_speech_with_still_mouth_is_labelled_not_his() {
        assertEquals(VoiceOwner.Label.NOT_HIS, VoiceOwner.selfLabel(u(r = Rhythm(5, 2400), mouth = 0.01f)))
    }

    @Test
    fun self_label_ignores_timbre_completely() {
        // 音色再像他，嘴没动、声音又短 —— 也不标。打分器的结论不能回头喂自己
        val e = hisHums[0]
        assertNull(VoiceOwner.selfLabel(u(e, hum, mouth = 0.1f)))
    }

    // ------------------------------------------------------------ 档案

    @Test
    fun profile_keeps_only_the_most_recent_samples() {
        var p = VoiceProfile()
        repeat(VoiceProfile.KEEP + 5) { i ->
            p = p.add(VoiceOwner.Label.HIS, VoiceSample(null, Rhythm(1, i)))
        }
        assertEquals(VoiceProfile.KEEP, p.his.size)
        assertEquals("最早的几条应该被挤掉", 5, p.his.first().rhythm!!.voicedMs)
        assertTrue(p.others.isEmpty())
    }

    @Test
    fun rhythm_of_runs() {
        val r = Rhythm.of(listOf(0 until 1600, 4800 until 8000))!!
        assertEquals(2, r.pulses)
        assertEquals(300, r.voicedMs)
        assertNull(Rhythm.of(emptyList()))
    }
}
