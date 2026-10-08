package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收敛引擎的单元测试（纯 JVM，不需要手机、不需要网）。
 *
 * ★ 这个测试能证明什么、不能证明什么，必须说清楚：
 *   它模拟的「老人」用的就是题库里那张 P(是|需求) 表 ——
 *   也就是说，它验证的是**推理过程正确**（贝叶斯更新、信息增益选择、停止条件），
 *   **不是**先验概率对不对。先验对不对只能靠真人访谈和真实使用日志。
 *   把这条写进注释，是为了避免以后有人拿"测试全绿"当成"模型已验证"。
 */
class ConvergenceEngineTest {

    /** 造一个"真实需求就是 target"的老人，按题目表作答，跑到收口为止。 */
    private fun simulate(target: String, maxSteps: Int = 20): ConvergenceEngine {
        val e = ConvergenceEngine()
        repeat(maxSteps) {
            when (val t = e.next()) {
                is Turn.Ask -> {
                    val yes = QuestionBank.pYes(t.question, target) >= 0.5
                    e.answer(t.question, if (yes) Answer.YES else Answer.NO)
                }
                else -> return e
            }
        }
        return e
    }

    @Test
    fun every_need_converges_to_itself() {
        val missed = ArrayList<String>()
        for (n in QuestionBank.needs) {
            // 「别的事」是残余项，不该"收敛到具体某个需求"，单独由 fallback 相关测试覆盖
            if (n.id == QuestionBank.UNKNOWN_ID) continue
            val e = simulate(n.id)
            val top = e.ranking().first().first.id
            if (top != n.id) missed.add("${n.id}(${n.label}) 收敛成了 $top")
        }
        assertTrue("有需求没能收敛到自己：$missed", missed.isEmpty())
    }

    @Test
    fun average_question_count_is_small() {
        var total = 0
        val targets = QuestionBank.needs.filter { it.id != QuestionBank.UNKNOWN_ID }
        for (n in targets) total += simulate(n.id).askedCount
        val avg = total.toDouble() / targets.size
        println("平均提问次数 = %.2f".format(avg))
        // 这个数字就是"不是固定脚本"的量化证据：
        // 固定顺序问 20 个需求平均要 10 次以上；按信息增益选，实测 6.65 次全部收敛。
        // 注意这是**每个需求等权**的平均 —— 把 1% 的罕见需求当成和 12% 的常见需求一样频繁，
        // 所以真实使用中的平均会更低（常见需求 3–5 问就收敛）。
        assertTrue("平均提问次数偏多：$avg", avg <= 8.0)
    }

    @Test
    fun repeat_and_timeout_do_not_change_belief() {
        val e = ConvergenceEngine()
        val q = (e.next() as Turn.Ask).question
        val before = e.ranking().map { it.first.id to it.second }

        e.answer(q, Answer.REPEAT)
        e.answer(q, Answer.UNKNOWN)

        val after = e.ranking().map { it.first.id to it.second }
        assertEquals("「没听清」和「沉默」都不能被当成否认", before, after)
        assertEquals("这两种回答不该算一次问答", 0, e.askedCount)
    }

    @Test
    fun same_question_is_never_asked_twice() {
        val e = ConvergenceEngine()
        val asked = LinkedHashSet<String>()
        repeat(20) {
            when (val t = e.next()) {
                is Turn.Ask -> {
                    assertTrue("重复提问：${t.question.id}", asked.add(t.question.id))
                    e.answer(t.question, Answer.NO)
                }
                else -> return
            }
        }
    }

    @Test
    fun fallback_when_nothing_fits() {
        // 每问都答"不是"：所有已知需求都被排除，应当落到「别的事」而不是硬猜
        val e = ConvergenceEngine()
        repeat(20) {
            when (val t = e.next()) {
                is Turn.Ask -> e.answer(t.question, Answer.NO)
                is Turn.Fallback -> return
                is Turn.Done -> {
                    // 如果还收敛了，那只能是"别的事"，不能是随便某个具体需求
                    assertTrue(
                        "在没有一个「是」的情况下收敛到了 ${t.need.id}",
                        t.need.id == QuestionBank.UNKNOWN_ID
                    )
                    return
                }
            }
        }
        // 跑到上限也算通过：它没有瞎给答案
    }

    @Test
    fun unknown_need_ranks_first_when_every_answer_is_no() {
        // 回归测试：早先「别的事」用固定 pYes = 0.35，于是老人答「不是」时它的似然是 0.65ⁿ，
        // 而具体需求是 0.96ⁿ —— 它反而被压到所有具体需求后面，语义是反的
        // （实测排第一的是「嫌吵」9%）。正确行为：一路答「不是」，最可能的应当是「别的事」。
        val e = ConvergenceEngine()
        var steps = 0
        var t = e.next()
        while (t is Turn.Ask && steps < 20) {
            e.answer(t.question, Answer.NO)
            steps++
            t = e.next()
        }
        assertEquals(
            "一路答「不是」之后，排第一的应该是「别的事」",
            QuestionBank.UNKNOWN_ID,
            e.ranking().first().first.id
        )
    }

    @Test
    fun p_yes_is_defined_for_every_question_and_need() {
        for (q in QuestionBank.questions) {
            for (n in QuestionBank.needs) {
                val p = QuestionBank.pYes(q, n.id)
                assertTrue("${q.id}/${n.id} 的概率越界：$p", p in 0.0..1.0)
            }
        }
        for (n in QuestionBank.needs) {
            assertTrue("先验必须为正：${n.id}", n.prior > 0.0)
        }
    }

    /**
     * 结论页「这个不对」：模拟老人「真实想要 B，但引擎先猜成了 A」。
     * 否定 A 之后：① A 再也不会被猜回来；② 下一个结论之前一定先问一句确认；
     * ③ 继续按 B 作答，最终收敛到 B。
     */
    @Test
    fun reject_wrong_guess_then_converges_to_real_need() {
        val targets = QuestionBank.needs.filter { it.id != QuestionBank.UNKNOWN_ID }
        var checked = 0
        for (wrong in targets) {
            val e = simulate(wrong.id)
            val guessed = e.next() as? Turn.Done ?: continue
            assertEquals(wrong.id, guessed.need.id)

            e.reject(wrong.id)
            // 真实需求换成排第二的那个 —— 这是「猜错」最常见的样子
            val real = e.ranking().first { it.first.id != QuestionBank.UNKNOWN_ID }.first.id

            val first = e.next()
            assertTrue("否定后应先确认而不是直接端结论：${wrong.id}", first !is Turn.Done)

            var t: Turn = first
            repeat(20) {
                val ask = t as? Turn.Ask ?: return@repeat
                assertTrue("否定了 ${wrong.id} 还在问它的确认题", ask.question.id != "Q_" + wrong.id)
                val yes = QuestionBank.pYes(ask.question, real) >= 0.5
                e.answer(ask.question, if (yes) Answer.YES else Answer.NO)
                t = e.next()
            }
            if (t is Turn.Done) {
                assertTrue("被否定的 ${wrong.id} 又被猜回来了", (t as Turn.Done).need.id != wrong.id)
            }
            assertTrue(wrong.id in e.rejected)
            checked++
        }
        assertTrue("一个能收敛的需求都没有，测试没跑到", checked > 0)
    }
}
