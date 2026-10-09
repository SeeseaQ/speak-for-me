package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SoundVocabulary] 的判定规则。
 *
 * ★ 这里**不加载任何模型**，全部用人工造的向量 —— 这不是偷懒，是刻意的：
 *   模型负责"把声音变成一串数字"，判定负责"这串数字属于谁"。
 *   两者混在一起测，就分不清一个失败到底是模型差还是规则错。
 *   真机上的模型只能验"跑不跑得起来"（见 EXPERIMENTS）。
 *
 * ★ 测试的写法：**先断言前提，再断言行为**。
 *   比如"这个声音不够像"这条，先断言"它和所有词条的分数确实都在门槛下"，
 *   再断言 match 返回 null。这样万一以后参数改了、前提不成立了，
 *   失败的是前提那一条 —— 而不是变成一条"碰巧还过"的假测试。
 */
class SoundVocabularyTest {

    private val P = SoundVocabulary.Params()

    // ────────────────────────────────────────────── 造数据

    /** 一个方向向量 = 测试里的"一段声音"。 */
    private fun unit(vararg xs: Float): FloatArray =
        SoundVocabulary.normalize(FloatArray(xs.size) { xs[it] })!!

    private fun word(id: String, label: String, vararg samples: FloatArray) =
        SoundWord(id, label, samples.toList())

    /**
     * 「疼」这一声：方向大体在第一个轴上，三个样本各带一点偏差
     * （模拟三次录音之间手机位置、嗓子的细微不同）。
     */
    private val wordAche = word(
        "a", "疼",
        unit(1f, 0.05f, 0.02f),
        unit(1f, -0.04f, 0.03f),
        unit(0.98f, 0.06f, -0.01f),
    )

    /** 「要翻身」这一声：方向和「疼」几乎正交 —— 两个意思本来就该差得远。 */
    private val wordTurn = word(
        "b", "要翻身",
        unit(0.05f, 1f, 0.02f),
        unit(-0.04f, 1f, 0.03f),
        unit(0.06f, 0.98f, -0.01f),
    )

    private val preparedByAcheAndTurn = SoundVocabulary.prepare(listOf(wordAche, wordTurn))
    private val preparedAcheOnly = SoundVocabulary.prepare(listOf(wordAche))

    // ────────────────────────────────────────────── 数学

    @Test
    fun normalize_returns_a_unit_vector() {
        val v = SoundVocabulary.normalize(floatArrayOf(3f, 4f, 0f))!!
        // 3-4-5 直角三角形：模长应当正好是 1
        assertEquals(1.0f, SoundVocabulary.cosine(v, v), 1e-5f)
        assertEquals(0.6f, v[0], 1e-5f)
        assertEquals(0.8f, v[1], 1e-5f)
    }

    @Test
    fun normalize_of_silence_is_null() {
        // 全零嵌入 = 录进来一段没声音的音频。它没有方向，不能拿来做比较。
        assertNull(SoundVocabulary.normalize(FloatArray(8)))
    }

    @Test
    fun cosine_of_same_direction_is_one() {
        val a = unit(1f, 2f, 3f)
        val b = unit(2f, 4f, 6f) // 同方向、不同长度
        assertEquals(1.0f, SoundVocabulary.cosine(a, b), 1e-5f)
    }

    @Test
    fun cosine_of_perpendicular_is_zero() {
        assertEquals(0.0f, SoundVocabulary.cosine(unit(1f, 0f), unit(0f, 1f)), 1e-5f)
    }

    @Test
    fun cosine_of_opposite_is_minus_one() {
        assertEquals(-1.0f, SoundVocabulary.cosine(unit(1f, 0f), unit(-1f, 0f)), 1e-5f)
    }

    @Test
    fun cosine_of_mismatched_sizes_is_minus_one_not_a_crash() {
        // 维度对不上说明样本是另一版模型录的。宁可当作"最不像"，也不能抛异常 ——
        // 那会把整条声音通道一起带走。
        assertEquals(-1.0f, SoundVocabulary.cosine(unit(1f, 0f), unit(1f, 0f, 0f)), 1e-5f)
    }

    // ────────────────────────────────────────────── 准备

    @Test
    fun a_word_with_too_few_samples_does_not_take_effect() {
        // 🔴 硬门槛：只有一个样本时"质心"就是那个样本本身，等于没有把关。
        val thin = word("c", "喝水", unit(0f, 0f, 1f), unit(0f, 0f, 1f))
        val prepared = SoundVocabulary.prepare(listOf(thin))
        assertEquals(1, prepared.size)
        assertFalse(prepared[0].usable)
        assertNull(prepared[0].centroid)
    }

    @Test
    fun a_word_with_enough_samples_takes_effect() {
        assertTrue(preparedAcheOnly.all { it.usable })
    }

    @Test
    fun the_required_sample_count_is_configurable() {
        // 门槛本身是参数：放宽到 1 个，那个词条就该生效
        val thin = word("c", "喝水", unit(0f, 0f, 1f))
        assertFalse(SoundVocabulary.prepare(listOf(thin), P)[0].usable)
        assertTrue(SoundVocabulary.prepare(listOf(thin), P.copy(minSamplesPerWord = 1))[0].usable)
    }

    @Test
    fun samples_from_another_model_version_are_skipped() {
        // 三个样本里有一个是 2 维的（旧模型留下的）。
        // 它不能参与 —— 硬塞进去会让质心变成一串无意义的数。
        val mixed = word(
            "d", "头晕",
            unit(1f, 0f, 0f),
            unit(1f, 0.02f, 0f),
            floatArrayOf(0.5f, 0.5f),
        )
        val prepared = SoundVocabulary.prepare(listOf(mixed))
        assertTrue("剩下两个同维度的样本够不够？", prepared[0].usable)
        // 质心应当仍然是 3 维的
        assertEquals(3, prepared[0].centroid!!.size)
    }

    @Test
    fun a_silent_sample_does_not_drag_the_centroid() {
        // 家属手滑录进一段静音 —— 全零嵌入没有方向，必须被丢掉，
        // 否则它会在平均里把质心往原点拽，把整个词条带偏。
        val withSilence = word(
            "e", "冷",
            unit(1f, 0f),
            unit(1f, 0.03f),
            unit(0.99f, -0.02f),
            FloatArray(2), // 静音
        )
        val clean = word("e", "冷", unit(1f, 0f), unit(1f, 0.03f), unit(0.99f, -0.02f))
        val a = SoundVocabulary.prepare(listOf(withSilence))[0].centroid!!
        val b = SoundVocabulary.prepare(listOf(clean))[0].centroid!!
        assertEquals(1.0f, SoundVocabulary.cosine(a, b), 1e-5f)
    }

    @Test
    fun the_centroid_is_normalized() {
        val c = preparedAcheOnly[0].centroid!!
        assertEquals(1.0f, SoundVocabulary.cosine(c, c), 1e-5f)
    }

    @Test
    fun sample_order_does_not_change_the_centroid() {
        // 质心是平均，顺序不该有影响。防止有人以后改成"按时间加权"却忘了改文档。
        val reversed = word("a", "疼", *listOf(
            unit(0.98f, 0.06f, -0.01f),
            unit(1f, -0.04f, 0.03f),
            unit(1f, 0.05f, 0.02f),
        ).toTypedArray())
        val a = SoundVocabulary.prepare(listOf(wordAche))[0].centroid!!
        val b = SoundVocabulary.prepare(listOf(reversed))[0].centroid!!
        assertEquals(1.0f, SoundVocabulary.cosine(a, b), 1e-5f)
    }

    // ────────────────────────────────────────────── 该认的，认

    @Test
    fun a_sound_that_matches_a_taught_word_is_recognized() {
        // 又一个「疼」的样本（和录的时候同方向，带一点新偏差）
        val m = SoundVocabulary.match(unit(1f, 0.03f, 0.01f), preparedByAcheAndTurn)
        assertNotNull(m)
        assertEquals("a", m!!.word.id)
        assertEquals("疼", m.word.label)
    }

    @Test
    fun recognition_does_not_depend_on_the_order_words_were_added() {
        val flipped = SoundVocabulary.prepare(listOf(wordTurn, wordAche))
        val m = SoundVocabulary.match(unit(0f, 1f, 0.02f), flipped)
        assertNotNull(m)
        assertEquals("b", m!!.word.id)
    }

    // ────────────────────────────────────────────── 该拒的，拒

    @Test
    fun a_sound_that_resembles_nothing_is_rejected() {
        // 第三个轴上的声音 —— 谁都不像
        val probe = unit(0f, 0f, 1f)
        val scores = SoundVocabulary.scoreAll(probe, preparedByAcheAndTurn)

        // 前提：它确实哪个都没够着门槛（这一句先挂，说明是我的构造有问题，不是逻辑错）
        assertEquals(2, scores.size)
        assertTrue("前提不成立：这个声音其实够像某个词条", scores.all { it.score < P.minScore })

        assertNull(SoundVocabulary.match(probe, preparedByAcheAndTurn))
    }

    @Test
    fun a_sound_between_two_words_is_rejected_even_though_it_passes_the_score_line() {
        // 卡在「疼」和「要翻身」正中间的那一声。
        // 🔴 这是"只看绝对分数"会闯的祸：它两边都够近，随便挑一个当答案就是替病人下定论。
        val probe = unit(1f, 1f, 0f)
        val scores = SoundVocabulary.scoreAll(probe, preparedByAcheAndTurn)

        // 前提：分数确实过了线（所以拦下它的必须是"间距"那条，不是分数那条）
        assertTrue("前提不成立：这个声音连分数门槛都没过", scores.first().score >= P.minScore)
        assertTrue("前提不成立：两边并没有一样近", scores[0].score - scores[1].score < P.minMargin)

        assertNull(SoundVocabulary.match(probe, preparedByAcheAndTurn))
    }

    @Test
    fun a_lone_word_is_judged_by_a_stricter_line() {
        // 🔴 这一条钉的是一个很容易被漏掉的设计：
        //    只有一个词条时，"比第二名明显更像"这句话**不成立**（没有第二名），
        //    就只剩绝对分数一条线。如果还用同一个门槛，等于把设备的把关降了一半 ——
        //    而家里最常见的状态恰恰是"先只教了一个意思"。
        val probe = unit(1f, 0.5f, 0.5f)
        val only = SoundVocabulary.scoreAll(probe, preparedAcheOnly).first().score

        // 前提：这个分数落在"两词条门槛"和"单例门槛"之间
        assertTrue("前提不成立：分数低于两词条门槛", only > P.minScore)
        assertTrue("前提不成立：分数已经高于单例门槛", only < P.singleWordMinScore)

        // 于是：有第二个词条时它会被认下来，只剩一个词条时反而不认。
        assertNotNull(SoundVocabulary.match(probe, preparedByAcheAndTurn))
        assertNull(SoundVocabulary.match(probe, preparedAcheOnly))
    }

    @Test
    fun an_empty_vocabulary_says_nothing_at_all() {
        assertNull(SoundVocabulary.match(unit(1f, 0f, 0f), emptyList()))
        assertNull(SoundVocabulary.match(unit(1f, 0f, 0f), SoundVocabulary.prepare(emptyList())))
    }

    @Test
    fun a_word_that_is_not_ready_yet_does_not_vote() {
        // 「喝水」只录了两个样本 —— 它不该参与判定。
        // 如果它参与了，一个本该认成「疼」的声音可能被它抢走。
        val thin = word("c", "喝水", unit(1f, 1.4f, 0.2f), unit(1f, 1.5f, 0.1f))
        val prepared = SoundVocabulary.prepare(listOf(wordAche, thin))
        assertEquals(1, prepared.count { it.usable })

        val m = SoundVocabulary.match(unit(1f, 0.03f, 0.01f), prepared)
        assertNotNull(m)
        assertEquals("a", m!!.word.id)
    }

    @Test
    fun a_probe_with_no_direction_is_rejected() {
        // 一段静音送进来（理论上录音层会拦，但这一层不该依赖上游的自觉）
        assertNull(SoundVocabulary.match(FloatArray(3), preparedByAcheAndTurn))
    }

    @Test
    fun a_probe_of_the_wrong_dimension_is_rejected_not_a_crash() {
        assertNull(SoundVocabulary.match(unit(1f, 0f), preparedByAcheAndTurn))
        assertTrue(SoundVocabulary.scoreAll(unit(1f, 0f), preparedByAcheAndTurn).isEmpty())
    }

    // ────────────────────────────────────────────── 给界面用的诊断

    @Test
    fun it_reports_how_many_samples_are_still_missing() {
        val thin = word("c", "喝水", unit(0f, 0f, 1f))
        val short = SoundVocabulary.notEnoughSamples(listOf(wordAche, thin))
        assertEquals(1, short.size)
        assertEquals("c", short[0].first.id)
        assertEquals(2, short[0].second) // 3 个要求 - 1 个已有 = 还差 2 个
    }

    @Test
    fun a_ready_word_is_not_reported_as_missing_samples() {
        assertTrue(SoundVocabulary.notEnoughSamples(listOf(wordAche, wordTurn)).isEmpty())
    }

    @Test
    fun two_words_recorded_as_the_same_sound_are_flagged() {
        // 🔴 家属把「疼」和「头晕」录成了几乎一样的声音。
        //    后果不是"偶尔认错"，是 minMargin 永远拦得住 ⇒ 一条都认不出来，
        //    而界面上看不出任何异常。所以必须能查出来。
        val twin = word(
            "f", "头晕",
            unit(1f, 0.04f, 0.02f),
            unit(0.99f, -0.03f, 0.03f),
            unit(1f, 0.05f, -0.01f),
        )
        val pairs = SoundVocabulary.confusablePairs(listOf(wordAche, twin))
        assertEquals(1, pairs.size)
        assertEquals(setOf("a", "f"), setOf(pairs[0].first.id, pairs[0].second.id))
    }

    @Test
    fun two_words_that_really_differ_are_not_flagged() {
        assertTrue(SoundVocabulary.confusablePairs(listOf(wordAche, wordTurn)).isEmpty())
    }

    @Test
    fun words_that_are_not_ready_yet_are_not_compared() {
        // 样本不够的词条连质心都没有，不该被拿去比相似度
        val thin = word("c", "喝水", unit(1f, 0.02f, 0.01f))
        assertTrue(SoundVocabulary.confusablePairs(listOf(wordAche, thin)).isEmpty())
    }

    @Test
    fun a_repeated_sample_is_recognized_as_being_the_same_one() {
        // 🔴 场景是**必然发生**的：老人连着哼同一声、家属连着按五次录。
        //    不拦的话，表里会多出五个几乎一样的样本，界面上显示"已录 5 遍"，
        //    家属以为够了 —— 真正缺的是「他状态不一样时的那一声」。
        assertTrue(SoundVocabulary.isDuplicate(wordAche, unit(1f, 0.05f, 0.02f)))
    }

    @Test
    fun a_genuinely_different_sample_is_not_flagged_as_a_duplicate() {
        // ⚠️ 反过来这条更重要：不能把"他今天状态不一样的哼法"当成重复丢掉 ——
        //    那恰恰是最该收进来的那一条。
        assertFalse(SoundVocabulary.isDuplicate(wordAche, unit(1f, 0.02f, 0.9f)))
    }

    @Test
    fun a_silent_sample_is_never_a_duplicate() {
        // 静音没有方向，谈不上"和哪一声重复"
        assertFalse(SoundVocabulary.isDuplicate(wordAche, FloatArray(3)))
    }

    // ────────────────────────────────────────────── 说法

    @Test
    fun it_says_which_taught_sound_he_made() {
        val m = SoundVocabulary.match(unit(1f, 0.03f, 0.01f), preparedByAcheAndTurn)!!
        assertEquals("他发出了你教过的那声「疼」", SoundVocabulary.describe(m))
    }

    @Test
    fun different_words_get_different_sentences() {
        val a = SoundVocabulary.describe(
            SoundVocabulary.match(unit(1f, 0.03f, 0.01f), preparedByAcheAndTurn)!!
        )
        val b = SoundVocabulary.describe(
            SoundVocabulary.match(unit(0f, 1f, 0.02f), preparedByAcheAndTurn)!!
        )
        assertFalse(a == b)
    }

    @Test
    fun the_sentence_never_mentions_machinery() {
        // 和 GestureAnswer / VoicePulseAnswer 同一套文案纪律：
        // 家属看到的那句话里不该出现"我们在用什么技术"。
        val s = SoundVocabulary.describe(
            SoundVocabulary.match(unit(1f, 0.03f, 0.01f), preparedByAcheAndTurn)!!
        )
        for (w in listOf("识别", "匹配", "模型", "算法", "系统", "AI", "检测", "置信")) {
            assertFalse("描述里不该出现「$w」：$s", s.contains(w))
        }
    }

    @Test
    fun the_sentence_never_says_it_failed() {
        // 认不出来的时候该做的是**什么都不说**，不是弹一句"没听懂"。
        // 病人看到"我连哼一声都哼不明白"，就是习得性无助的教科书入口。
        val s = SoundVocabulary.describe(
            SoundVocabulary.match(unit(1f, 0.03f, 0.01f), preparedByAcheAndTurn)!!
        )
        for (w in listOf("失败", "错误", "没能", "无法", "不确定", "未知", "不清楚")) {
            assertFalse("描述里不该出现「$w」：$s", s.contains(w))
        }
    }

    // ────────────────────────────────────────────── 稳定性

    @Test
    fun scores_come_back_in_a_stable_order_when_tied() {
        // 同分时按词条 id 排 —— 否则每次跑出来的顺序都可能不一样，测试就没法断言了。
        val twin = word(
            "g", "头晕",
            unit(1f, 0.05f, 0.02f),
            unit(1f, -0.04f, 0.03f),
            unit(0.98f, 0.06f, -0.01f),
        )
        val prepared = SoundVocabulary.prepare(listOf(twin, wordAche)) // 故意倒着放
        val scores = SoundVocabulary.scoreAll(unit(1f, 0.02f, 0f), prepared)
        assertEquals(2, scores.size)
        // 两者样本几乎一样 ⇒ 分数几乎相同 ⇒ 顺序只能由 id 决定："a" 在 "g" 前
        assertEquals(1.0f, scores[0].score, 1e-4f)
        assertEquals("a", scores[0].word.id)
    }

    @Test
    fun max_words_is_a_design_limit_not_an_accident() {
        // 🔴 这条不是"性能限制"，是设计约束：
        // 让一个人用自己发的声音去区分五个意思，是让人做一件做不到的事 ——
        // 退化的后果不是"认不准"，是**每一声都被认成某一个**。
        assertEquals(4, P.maxWords)
        assertTrue("样本数门槛必须大于 1，否则质心等于单样本", P.minSamplesPerWord >= 3)
        assertTrue(
            "单例门槛必须比双词条门槛严",
            P.singleWordMinScore > P.minScore
        )
    }
}
