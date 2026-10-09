package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 哼声判定器的单元测试（纯 JVM，不需要手机、不需要麦克风）。
 *
 * ★ 这一层为什么必须测：
 *   它是全项目**唯一一条"能凭空替病人说出一句话"**的通道 ——
 *   声音是从空气里捡来的，而按钮和面部动作至少要求他主动做了点什么。
 *   一次误判的后果不是"识别率低"，是**设备理直气壮地替他说了句他没说的话**。
 *
 * ⚠️ 所以用例的分布是刻意偏的：**"不该认出来"的用例比"该认出来"的多**。
 *   尤其是 [silence_is_never_an_answer] 和
 *   [talking_too_long_is_given_up_entirely] 这两条 ——
 *   它们守的是"沉默不等于否认"和"不替他说话"两条红线。
 */
class VoicePulseDetectorTest {

    /**
     * 把一段"时间轴上的动作"变成电平序列。
     *
     * 帧长固定 100 毫秒 —— 跟 `audio/WavRecorder` 里
     * `ShortArray(SAMPLE_RATE / 10)` 的实际帧长一致。
     * ★ 用**真实毫秒**而不是帧序号来推进时间，是为了让判定器里那些
     *   `xxxMs` 参数在测试里含义直观（写 `voice(300)` 就是"响了 300 毫秒"）。
     */
    private class Timeline {
        private var t = 0L
        private val frames = ArrayList<Pair<Long, Int>>()

        /** 安静 [durMs] 毫秒。 */
        fun quiet(durMs: Long): Timeline {
            var left = durMs
            while (left > 0) {
                frames.add(t to 0)
                t += FRAME_MS
                left -= FRAME_MS
            }
            return this
        }

        /** 发声 [durMs] 毫秒。 */
        fun voice(durMs: Long, peak: Int = LOUD): Timeline {
            var left = durMs
            while (left > 0) {
                frames.add(t to peak)
                t += FRAME_MS
                left -= FRAME_MS
            }
            return this
        }

        fun frames(): List<Pair<Long, Int>> = frames

        companion object {
            const val FRAME_MS = 100L

            /** 够响，稳定越过门槛。 */
            const val LOUD = 6000

            /** 比门槛低 —— 翻身的摩擦声、远处的说话声。 */
            const val FAINT = 900
        }
    }

    /**
     * 把整条时间轴喂完，收集**所有**输出。
     *
     * ★ 收集成 List 而不是"最后一个值"，是因为"输出几次"和"输出什么"一样重要：
     *   一次哼如果被判出两次应答，等于把老人一句话听成了两句。
     */
    private fun detectAll(
        timeline: Timeline,
        params: VoicePulseParams = VoicePulseParams(),
    ): List<VoicePulse> {
        val d = VoicePulseDetector(params)
        val out = ArrayList<VoicePulse>()
        for ((t, peak) in timeline.frames()) {
            d.onLevel(t, peak)?.let { out.add(it) }
        }
        return out
    }

    // ============================================================ 该认出来的

    @Test
    fun one_short_hm_means_yes() {
        val t = Timeline().quiet(200).voice(300).quiet(1500)
        assertEquals(listOf(VoicePulse.ONE), detectAll(t))
    }

    @Test
    fun two_short_hm_mean_no() {
        val t = Timeline().quiet(200).voice(300).quiet(300).voice(300).quiet(1500)
        assertEquals(listOf(VoicePulse.TWO), detectAll(t))
    }

    /**
     * ★ 一声只输出**一次**。
     *
     *   这条看着像废话，其实是这个状态机最容易写错的地方：
     *   "哼了一声"和"哼了一声之后没有第二声"是两个不同的时刻，
     *   先判了后者、又把前者也判一次，就会一问收到两个"是"。
     */
    @Test
    fun one_hm_is_reported_exactly_once() {
        val t = Timeline().quiet(200).voice(300).quiet(4000)
        assertEquals(listOf(VoicePulse.ONE), detectAll(t))
    }

    /**
     * 两声之间隔太久 → 不算"连着"，是两次独立的"是"。
     *
     * ⚠️ 期望是 `[ONE, ONE]` 而不是 `[]`：
     *    他确实哼了两次，只是中间隔得远 —— 那不是"不是"，
     *    是"他在两个不同时刻各答了一次是"。
     */
    @Test
    fun far_apart_hm_are_two_separate_yes() {
        val t = Timeline()
            .quiet(200).voice(300).quiet(1500)
            .voice(300).quiet(1500)
        assertEquals(listOf(VoicePulse.ONE, VoicePulse.ONE), detectAll(t))
    }

    // ============================================================ 不许认出来的

    /**
     * 🔴🔴 安静的屋子里，这一层必须**一句话都不说**。
     *
     *   这是整个文件最重要的一条。它守的是写在 [Answer] 注释里的那条纪律：
     *   **沉默不等于否认**。设备听不到声音时能做的唯一事情，是继续等。
     *   如果哪天有人为了"提高响应率"让它猜一个默认值，这条会先红。
     */
    @Test
    fun silence_is_never_an_answer() {
        assertEquals(emptyList<VoicePulse>(), detectAll(Timeline().quiet(8000)))
    }

    /** 一直很轻的环境噪声（远处说话、风扇）—— 同样一个字都不该说。 */
    @Test
    fun faint_noise_is_never_an_answer() {
        val t = Timeline().quiet(200).voice(600, peak = Timeline.FAINT).quiet(4000)
        assertEquals(emptyList<VoicePulse>(), detectAll(t))
    }

    /**
     * 🔴 太短的一响不算"哼"。
     *
     *   一帧 100 毫秒 —— 门槛必须**大于一帧**，否则"只要有一帧响过"就算数，
     *   门槛等于不存在。静音测试里的目标就是这个：气流声、被角摩擦、
     *   床板吱一声，全都是这个量级。
     */
    @Test
    fun single_frame_blip_is_not_a_hm() {
        val t = Timeline().quiet(200).voice(100).quiet(4000)
        assertEquals(emptyList<VoicePulse>(), detectAll(t))
    }

    /**
     * 🔴 拉长的一段声音是"他在说话"，不是"哼了一声"。
     *
     *   ⚠️ 注意它必须**什么都不返回**，而不是返回"是"：
     *      这一层认不出一句话，就该把发言权让给识别层（[AnswerJudge]）。
     *      在这里硬认一个"是"，等于把"老人说了句话"压缩成一个猜测。
     */
    @Test
    fun a_long_sound_is_speech_not_a_hm() {
        val t = Timeline().quiet(200).voice(900).quiet(4000)
        assertEquals(emptyList<VoicePulse>(), detectAll(t))
    }

    /**
     * 🔴🔴 整轮累计发声太长 → **彻底放弃**，一个结果都不给。
     *
     *   这条挡的是最坏的一种错：说话是有停顿的，「我不要」三个字之间
     *   各停两百毫秒，在包络上就是三个短脉冲 —— 从中随便挑两个挨着的，
     *   就凑出一个像模像样的「两声」，也就是**替他说了一句"不是"**。
     */
    @Test
    fun talking_too_long_is_given_up_entirely() {
        val t = Timeline()
            .quiet(200).voice(700).quiet(200).voice(700)
            .quiet(2000)
        assertEquals(emptyList<VoicePulse>(), detectAll(t))
    }

    /**
     * ⚠️ **已知局限，不是 bug** —— 写成测试是为了"哪天改好了它会红，提醒去更新文档"。
     *
     *   从**音量包络**上，"连着说两个短字"和"刻意哼两声"分不开：
     *   两者在数据上都是「两个几百毫秒的短段 + 中间一点停顿」。
     *   要真分开得上频谱（语音有共振峰，喉音没有），那是另一层的事。
     *
     *   ⇒ 这就是为什么这条通道**只在没有识别能力时才启用**（见 `VoiceAnswer`）：
     *      有网时走识别，靠"说了什么词"判断，根本不经过这里。
     *      这一层是给那台**没联网、没 Key 的旧手机**留的兜底，
     *      它宁可少认，也不能在没人说话的时候替人开口。
     */
    @Test
    fun known_limit_two_short_syllables_look_like_two_pulses() {
        val t = Timeline().quiet(200).voice(300).quiet(200).voice(300).quiet(1500)
        assertEquals(listOf(VoicePulse.TWO), detectAll(t))
    }

    // ============================================================ 状态与重置

    /**
     * 🔴 不 [VoicePulseDetector.reset] 就换到下一问，上一问的时间戳会算进这一问。
     *
     *   典型症状：**刚问完就立刻收到一个应答**，而老人根本没出声 ——
     *   因为上一轮那个 `lastPulseEndedAtMs` 还挂着，静音一"够久"就结算成 ONE。
     */
    @Test
    fun without_reset_the_previous_round_leaks_into_this_one() {
        val d = VoicePulseDetector()
        // 上一问：已经哼完、也安静下来了，但**还没等到 settle 就换问了** —— 结论悬在那里
        for ((t, peak) in Timeline().quiet(200).voice(300).quiet(100).frames()) {
            d.onLevel(t, peak)
        }

        // 这一问一开头就是安静 —— 上一轮那一声会被结算，凭空多出一个「是」
        val leaked = Timeline().quiet(2000).frames()
            .mapNotNull { (t, peak) -> d.onLevel(t + 10_000L, peak) }
        assertEquals(listOf(VoicePulse.ONE), leaked)
    }

    @Test
    fun reset_clears_everything() {
        val d = VoicePulseDetector()
        for ((t, peak) in Timeline().quiet(200).voice(300).quiet(100).frames()) {
            d.onLevel(t, peak)
        }
        d.reset()

        val after = Timeline().quiet(3000).frames()
            .mapNotNull { (t, peak) -> d.onLevel(t + 10_000L, peak) }
        assertEquals(emptyList<VoicePulse>(), after)
    }

    /** 冷却期里开始的哼不该被整个丢掉 —— 它只是不能**触发**上一次的结算。 */
    @Test
    fun a_hm_starting_during_cooldown_is_not_lost_forever() {
        val t = Timeline()
            .quiet(200).voice(300).quiet(1500) // 第一声：t≈1100 判出 ONE，冷却到 t≈2300
            .voice(300).quiet(1500) // 第二声正好落在冷却期里
        val out = detectAll(t)
        assertTrue("第二声不该被吞掉：$out", out.size >= 1)
        assertEquals(VoicePulse.ONE, out.first())
    }

    // ============================================================ 阈值纪律

    /**
     * 🔴 门槛不许被"优化"到松。
     *
     *   这个文件里每个数字下调一点，响应率都会好看一点 —— 而代价是
     *   老人被替说的次数变多。所以把底线钉在这里。
     */
    @Test
    fun thresholds_stay_conservative() {
        val p = VoicePulseParams()
        assertTrue("脉冲门槛必须大于录音层的一帧(100ms)", p.minPulseMs > 100L)
        assertTrue("音量门槛不该低于 WavRecorder 的人声线", p.minPeak >= 1600)
        assertTrue("settle 必须留够，否则一声会被判两次", p.settleMs >= 400L)
        assertTrue("整轮累计发声的上限必须小到能挡住一句话", p.maxVoicedTotalMs <= 1500L)
    }
}

/**
 * [VoicePulse] → 应答 的映射与说法的单元测试。
 */
class VoicePulseAnswerTest {

    @Test
    fun one_means_yes_two_means_no() {
        assertEquals(Answer.YES, VoicePulseAnswer.of(VoicePulse.ONE))
        assertEquals(Answer.NO, VoicePulseAnswer.of(VoicePulse.TWO))
    }

    /**
     * 🔴 一声**不算有把握**，两声**算**。
     *
     *   理由和 [AnswerJudge.Judgement.confident] 那条一模一样：
     *   单单一响和一次清嗓子、一声咳嗽在包络上很难分；
     *   而**刻意重复一次**几乎不可能偶然发生。
     *   ⇒ 界面要按这个把"这次偏猜"如实告诉护工。
     */
    @Test
    fun one_is_not_confident_but_two_is() {
        assertFalse(VoicePulseAnswer.confident(VoicePulse.ONE))
        assertTrue(VoicePulseAnswer.confident(VoicePulse.TWO))
    }

    @Test
    fun describe_is_never_blank() {
        for (p in VoicePulse.values()) {
            assertTrue(VoicePulseAnswer.describe(p).isNotBlank())
        }
    }

    /** 描述里不许出现技术词 —— 这句话是给床边的家属看的。 */
    @Test
    fun describe_uses_plain_words() {
        val forbidden = listOf("脉冲", "音频", "麦克风", "识别", "算法", "检测", "模型", "信号")
        for (p in VoicePulse.values()) {
            val s = VoicePulseAnswer.describe(p)
            for (w in forbidden) {
                assertFalse("描述里不该出现「$w」：$s", s.contains(w))
            }
        }
    }

    /** 一声的描述必须短到能塞进「听到一声「___」，按「是」来」这句话里。 */
    @Test
    fun one_describe_fits_the_uncertain_template() {
        val s = VoicePulseAnswer.describe(VoicePulse.ONE)
        assertTrue("一声的描述太长了：$s", s.length <= 4)
        // 模板里已经有「一声」两个字，文案再写一遍会变成「听到一声「哼了一声」，按「是」来」
        assertFalse("一声的文案里不该重复模板里的说法", s.contains("一声"))
        assertFalse("一声的文案里不该出现「哼」", s.contains("哼"))
    }
}
