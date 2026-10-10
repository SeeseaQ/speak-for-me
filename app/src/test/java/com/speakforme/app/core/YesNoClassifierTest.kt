package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [YesNoClassifier] —— 每个病人一个小分类器。
 *
 * ★ 最后那组是 **2026-10-11 真机数据**（开发侧受试，不是病人）：
 *   「是」= 短促下落的「嗯」，「不是」= 拖长、先扬后落的「嗯」，舍友在旁边打游戏。
 *   旧规则（YesNoLearner）在这组数据上学不出「是」；新分类器必须学得出、读得对。
 */
class YesNoClassifierTest {

    private val c = YesNoClassifier()

    private fun t(truth: Boolean, vararg f: Pair<String, Float>, pressed: Answer? = null) =
        AnchorTrial(truth, "beep", mapOf(*f), pressed)

    private val DUR = ResponseFeatures.PITCH_DUR

    // ------------------------------------------------------------ 纪律

    @Test
    fun needs_both_sides() {
        val m = c.train(List(5) { t(true, DUR to 0.5f) })
        assertFalse(c.canRead(m))
        assertNull(c.predict(mapOf(DUR to 0.5f), m))
    }

    @Test
    fun contradicted_trials_are_dropped() {
        // 答案是「是」、他却按了「不是」—— 那一题他脸上 / 声音里的是**他心里的答案**，拿来学 = 学反
        val trials = listOf(
            t(true, DUR to 0.5f), t(true, DUR to 0.52f), t(true, DUR to 0.55f),
            t(false, DUR to 0.75f), t(false, DUR to 0.72f), t(false, DUR to 0.78f),
            t(true, DUR to 0.80f, pressed = Answer.NO),
        )
        val m = c.train(trials)
        assertEquals(1, m.contradicted)
        assertEquals(3, m.yesTrials)
        assertTrue(c.canRead(m))
    }

    @Test
    fun learns_smaller_on_the_yes_side() {
        // 旧规则做不到的那件事：「是」= 这一项**更小**
        val trials = listOf(0.50f, 0.55f, 0.52f).map { t(true, DUR to it) } +
            listOf(0.72f, 0.75f, 0.70f).map { t(false, DUR to it) }
        val m = c.train(trials)
        assertTrue(c.canRead(m))
        assertFalse(m.features.first().yesHigher)
        assertEquals(Answer.YES, c.predict(mapOf(DUR to 0.5f), m))
        assertEquals(Answer.NO, c.predict(mapOf(DUR to 0.75f), m))
        assertNull("正好在中间：不猜", c.predict(mapOf(DUR to 0.61f), m))
        assertEquals("您哼得短一点就是「是」，哼得长一点就是「不是」", YesNoClassifier.howHe(m))
    }

    @Test
    fun silence_is_neither_yes_nor_no() {
        // 🔴 「是 = 哼得短」学会以后，他**没哼**（音高特征整个缺失）绝不能被读成「短 = 是」
        val trials = listOf(0.50f, 0.55f, 0.52f).map { t(true, DUR to it, "bs:jawOpen" to 0f) } +
            listOf(0.72f, 0.75f, 0.70f).map { t(false, DUR to it, "bs:jawOpen" to 0f) }
        val m = c.train(trials)
        assertTrue(c.canRead(m))
        assertNull(c.predict(mapOf("bs:jawOpen" to 0f), m))
        assertNull(c.predict(emptyMap(), m))
    }

    @Test
    fun a_coincidence_does_not_get_through_both_gates() {
        // 两边其实没区别，只是 60 多项读数里难免有几项碰巧排得像分得开 —— 真机上就是这么多项。
        // 防线是两道关串联：① 留一法；② 学会后出两道**新题**，都得读对（YesNoActivity 的验证阶段）。
        // 纯噪声骗过两道关的比例必须很低。
        val r = java.util.Random(3)
        fun noise(truth: Boolean) =
            AnchorTrial(truth, "beep", (0 until 60).associate { k -> "bs:f$k" to (r.nextGaussian() * 0.2 + 0.5).toFloat() })
        val rates = ArrayList<String>()
        for (n in listOf(3, 4, 5)) {
            var gate1 = 0
            var both = 0
            repeat(200) {
                val m = c.train(List(2 * n) { i -> noise(i < n) })
                if (!c.canRead(m)) return@repeat
                gate1++
                val a = noise(true)
                val b = noise(false)
                if (c.predict(a.features, m) == Answer.YES && c.predict(b.features, m) == Answer.NO) both++
            }
            println("每边 $n 道、60 项纯噪声 200 组：过留一法 $gate1 组，再骗过两道新题 $both 组")
            rates.add("$n:$both")
        }
        assertTrue("纯噪声骗过两道关：$rates", rates.all { it.substringAfter(':').toInt() <= 6 })
    }

    @Test
    fun noisy_measurements_are_floored() {
        // 三道题碰巧一模一样：标准差是 0，d' 不能因此变成无穷大
        val trials = List(3) { t(true, DUR to 0.60f) } + List(3) { t(false, DUR to 0.62f) }
        val m = c.train(trials)
        assertFalse("差 0.02 秒，在测量抖动以内，不算分得开", c.canRead(m))
    }

    @Test
    fun uses_only_recent_trials() {
        // 他换了表达方式：早期「是」哼得长，后来改成哼得短 —— 只按最近的学
        val old = List(5) { t(true, DUR to 0.9f) }
        val now = listOf(0.50f, 0.55f, 0.52f, 0.5f, 0.53f).map { t(true, DUR to it) } +
            listOf(0.72f, 0.75f, 0.70f).map { t(false, DUR to it) }
        val m = c.train(old + now)
        assertTrue(c.canRead(m))
        assertEquals(Answer.YES, c.predict(mapOf(DUR to 0.5f), m))
    }

    // ------------------------------------------------------------ 真机数据（2026-10-11）

    /** 9 道题里拿来学的几项（原始文件：_backup/device_20261011/yesno_trials_v4.jsonl）。 */
    private val device = listOf(
        t(false, DUR to 0.69f, "pitch:peak" to 5.608f, "pitch:fall" to 1.654f, "voice:dur" to 2.3f, "bs:mouthPressLeft" to 0.451f, "bs:eyeBlinkLeft" to 0.155f, "head:pitch" to 4.167f),
        t(true, DUR to 0.48f, "pitch:peak" to 0.983f, "pitch:fall" to 6.682f, "voice:dur" to 1.6f, "bs:mouthPressLeft" to 0.368f, "bs:eyeBlinkLeft" to 0.035f, "head:pitch" to 5.064f),
        t(true, DUR to 0.58f, "pitch:peak" to 6.59f, "pitch:fall" to 5.843f, "voice:dur" to 1.8f, "bs:mouthPressLeft" to 0.32f, "bs:eyeBlinkLeft" to 0.109f, "head:pitch" to 2.574f),
        t(false, DUR to 0.66f, "pitch:peak" to 6.317f, "pitch:fall" to 7.847f, "voice:dur" to 2.2f, "bs:mouthPressLeft" to 0.079f, "bs:eyeBlinkLeft" to 0.132f, "head:pitch" to 2.311f),
        t(true, DUR to 0.51f, "pitch:peak" to 0.04f, "pitch:fall" to 4.381f, "voice:dur" to 1.7f, "bs:mouthPressLeft" to 0.061f, "bs:eyeBlinkLeft" to 0.57f, "head:pitch" to 0.61f),
        t(false, DUR to 0.74f, "pitch:peak" to 4.56f, "pitch:fall" to 2.289f, "voice:dur" to 2.3f, "bs:mouthPressLeft" to 0.218f, "bs:eyeBlinkLeft" to 0.243f, "head:pitch" to 4.718f),
        t(false, DUR to 0.70f, "pitch:peak" to 3.835f, "pitch:fall" to 4.253f, "voice:dur" to 2.5f, "bs:mouthPressLeft" to 0.381f, "bs:eyeBlinkLeft" to -0.112f, "head:pitch" to 2.649f),
        t(true, DUR to 0.56f, "pitch:peak" to 2.633f, "pitch:fall" to 5.699f, "voice:dur" to 1.9f, "bs:mouthPressLeft" to 0.402f, "bs:eyeBlinkLeft" to 0.626f, "head:pitch" to 4.023f),
        t(false, DUR to 0.78f, "pitch:peak" to 5.944f, "pitch:fall" to 6.726f, "voice:dur" to 2.4f, "bs:mouthPressLeft" to 0.143f, "bs:eyeBlinkLeft" to 0.142f, "head:pitch" to 5.874f),
    )

    @Test
    fun device_data_old_rule_could_not_read_yes() {
        // 回归前提：旧规则确实学不出「是」—— 这条要是哪天不成立了，下面那条的意义也要重新看
        val r = YesNoLearner().learn(device)
        assertFalse(YesNoLearner().canRead(r))
    }

    @Test
    fun device_data_classifier_reads_both() {
        val m = c.train(device)
        println("学到：" + m.features.joinToString { YesNoClassifier.describe(it) } +
            " · 留一法 ${m.looCorrect}/${m.looTotal}")
        assertTrue("真机这组应当学得会：留一法 ${m.looCorrect}/${m.looTotal}", c.canRead(m))
        val names = m.features.map { it.name }
        assertTrue("应当靠声音分开，而不是碰巧的面部读数：$names",
            names.first() == DUR || names.first() == ResponseFeatures.VOICE_DUR)
        // 每一道都读对（训练集上）—— 读不准的宁可说不准，但不能读反
        for (tr in device) {
            val a = c.predict(tr.features, m)
            assertTrue("读反了：答案 ${tr.truth}，读成 $a", a == null || (a == Answer.YES) == tr.truth)
        }
    }

    @Test
    fun device_data_late_trials_read_from_early_ones() {
        // 更像真用的样子：拿前 6 道学，读后 3 道（没见过的）
        val m = c.train(device.take(6))
        assertTrue(c.canRead(m))
        for (tr in device.drop(6)) {
            assertEquals("答案 ${tr.truth}", if (tr.truth) Answer.YES else Answer.NO, c.predict(tr.features, m))
        }
    }
}
