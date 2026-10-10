package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 破译一声 —— 问答这一层。
 *
 * ★ 模拟作答用的是 [QuestionBank.pYes] 那张表本身：
 *   「一个真的想说 N02 的人，对这个问题会不会答是」= `pYes >= 0.5`。
 *   这是**确定性**的模拟（不做概率采样），所以测试可复现。
 *
 * ⚠️ 它测的是「给定一套前后一致的应答，引擎能不能收敛到正确的那一个」，
 *    不是「真人在床上会不会这样答」。后者只能真机测 —— 这一点别混。
 */
class SoundProbeTest {

    /**
     * 一路答到出结果。
     *
     * @param truthfulAbout 「他这一声真正想说的是哪个需求」。
     *        [QuestionBank.UNKNOWN_ID]（N99）表示"这件事故题库里没有"——
     *        那种情况下他对每个问题都会答不是。
     * @return 问过的每一句 + 最终的 Step。
     */
    private fun askUntilSettled(
        truthfulAbout: String,
        maxRounds: Int = 30,
    ): Pair<List<Question>, SoundProbe.Step> {
        val probe = SoundProbe()
        val asked = ArrayList<Question>()
        var step = probe.next()
        var n = 0
        while (step is SoundProbe.Step.Ask && n < maxRounds) {
            val q = step.question
            asked.add(q)
            probe.answer(q, if (QuestionBank.pYes(q, truthfulAbout) >= 0.5) Answer.YES else Answer.NO)
            step = probe.next()
            n++
        }
        return asked to step
    }

    // ------------------------------------------------------------ 收敛

    @Test
    fun a_pain_sound_gets_decoded_as_pain() {
        val (asked, step) = askUntilSettled("N02")
        assertTrue("应该破译出来，实际是 $step（问了 ${asked.size} 句）", step is SoundProbe.Step.Decoded)
        assertEquals("N02", (step as SoundProbe.Step.Decoded).need.id)
    }

    @Test
    fun the_common_needs_all_converge() {
        // 挑的是最常出现、也最要紧的几件。全跑 20 个太慢，
        // 而且 tools/validate_engine.py 已经对整套题库跑过覆盖度了。
        for (id in listOf("N01", "N02", "N04", "N07", "N12")) {
            val (asked, step) = askUntilSettled(id)
            assertTrue("$id 没收敛（问了 ${asked.size} 句）：$step", step is SoundProbe.Step.Decoded)
            assertEquals(id, (step as SoundProbe.Step.Decoded).need.id)
        }
    }

    @Test
    fun the_answer_matches_what_the_belief_ranking_says_at_the_end() {
        val (_, step) = askUntilSettled("N02")
        val need = (step as SoundProbe.Step.Decoded).need
        assertEquals(QuestionBank.byId["N02"]?.label, need.label)
    }

    // ------------------------------------------------------------ 收不了口

    @Test
    fun every_no_ends_without_binding_anything() {
        // 「别的事」对每个问题都答不是 —— 这时候**不许硬猜**，
        // 宁可什么都不绑（回到 Unknown），也不能替病人说一句他没说过的话。
        val (asked, step) = askUntilSettled(QuestionBank.UNKNOWN_ID)
        assertTrue("全答不是应该收不了口，实际是 $step", step is SoundProbe.Step.Unclear)
        assertTrue("总得问过几句才放弃，实际问了 ${asked.size} 句", asked.isNotEmpty())
    }

    @Test
    fun a_silent_elder_does_not_get_an_answer_invented_for_him() {
        // 连着两轮没反应（UNKNOWN）就该收手 —— 沉默不等于否认
        val probe = SoundProbe()
        var step = probe.next()
        var n = 0
        while (step is SoundProbe.Step.Ask && n < 10) {
            probe.answer(step.question, Answer.UNKNOWN)
            step = probe.next()
            n++
        }
        assertTrue("连答两次没反应就该收口，实际是 $step", step is SoundProbe.Step.Unclear)

        // ⚠️ 这里**刻意**是 0，不是 2：[ConvergenceEngine.askedCount] 数的是
        //    **有效的**问答（进过 askedIds 的），而 UNKNOWN 不更新信念、也不进 askedIds ——
        //    「沉默不算一次问答」是主流程就定下的规矩。
        //    ⇒ 界面**不能**拿 [SoundProbe.Step.Unclear.asked] 当"问了几句"显示
        //      （会显示成「问了 0 句」）；要显示过程，用 [SoundProbe.transcript]。
        assertEquals(0, (step as SoundProbe.Step.Unclear).asked)
        assertEquals("沉默的两轮仍然在 transcript 里", 2, probe.transcript.size)
    }

    // ------------------------------------------------------------ 只问第二层

    @Test
    fun it_never_asks_the_triage_layer() {
        val probe = SoundProbe()
        var step = probe.next()
        var n = 0
        while (step is SoundProbe.Step.Ask && n < 30) {
            assertEquals(
                "破译不该问第一层的大类分诊：${step.question.text}",
                2,
                step.question.stage,
            )
            probe.answer(step.question, Answer.NO)
            step = probe.next()
            n++
        }
    }

    @Test
    fun the_main_flow_still_asks_the_triage_layer_first() {
        // 哨兵：默认引擎（主流程）第一问仍然应该是第一层。
        // 这条挂了 = allowedStages 的默认值被改坏了 —— 而那是**主流程**，
        // 改坏它不会报任何错，只会让每一问都变慢。
        val engine = ConvergenceEngine()
        val t = engine.next()
        assertTrue("默认引擎第一问应该是 Ask", t is Turn.Ask)
        assertEquals(1, (t as Turn.Ask).question.stage)
    }

    // ------------------------------------------------------------ 问出来的那句话

    @Test
    fun the_spoken_line_points_at_the_sound_itself() {
        val probe = SoundProbe()
        val step = probe.next() as SoundProbe.Step.Ask
        // 🔴 前缀不能省：不带它念出来就是「是不是身上疼？」——
        //    病人会以为在问「你现在疼不疼」，而不是「你刚才那一声是什么意思」
        assertTrue(
            "问句要以「${QuestionBank.PROBE_PREFIX}」开头，实际是：${step.spoken}",
            step.spoken.startsWith(QuestionBank.PROBE_PREFIX),
        )
        assertTrue(step.spoken.endsWith("吗？"))
    }

    @Test
    fun every_need_has_its_own_question_except_something_else() {
        // 每个需求都要能问出它来。少一个 = 那件事永远破译不出来。
        assertEquals(QuestionBank.needs.size - 1, QuestionBank.probeSpeakables.size)
    }

    @Test
    fun there_is_no_such_thing_as_asking_about_something_else() {
        assertEquals("", QuestionBank.probeText(QuestionBank.UNKNOWN_ID))
        assertEquals("", QuestionBank.probeText("N99_nonexistent"))
    }

    @Test
    fun the_probe_questions_are_not_in_the_offline_voice_pack() {
        // 有意为之：20 句 × 9 套音色 ≈ +5.5 MB，而离线包已经 13 MB。
        // 这一条钉住这个决定，免得以后有人"顺手"把它们并进 speakables。
        for (line in QuestionBank.probeSpeakables) {
            assertTrue("破译问句不该进离线包：$line", line !in QuestionBank.speakables)
        }
    }
}
