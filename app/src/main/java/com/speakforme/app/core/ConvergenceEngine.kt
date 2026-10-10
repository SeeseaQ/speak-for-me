package com.speakforme.app.core

import kotlin.math.ln

/** 一次回答被引擎怎么用了（见 [ConvergenceEngine.answer]）。 */
enum class Heard {
    /** 当成他本人的回答，照常算进信念。 */
    ACCEPTED,

    /** 不太确定是他答的：按把握度打了折算进去，结论前会向他确认。 */
    WEIGHTED,

    /** 太不确定是他答的：这次不算。界面应当把这一题再问一遍。 */
    RECHECK,

    /** 再说一遍 / 没反应 —— 本来就不更新信念。 */
    IGNORED,
}

/** 一轮决策的结果。 */
sealed class Turn {
    /** 继续问下一个问题。 */
    data class Ask(
        val question: Question,
        /** 这是第几问（从 1 开始）。 */
        val index: Int,
        /** 当前最有把握的那个候选的把握度。 */
        val confidence: Double,
        /** 已经排除掉多少种可能 —— 界面上给照护者一个"在收敛"的信号。 */
        val ruledOut: Int
    ) : Turn()

    /** 收敛了。 */
    data class Done(
        val need: Need,
        val confidence: Double,
        val asked: Int
    ) : Turn()

    /** 问不出来 —— 题库没覆盖，或者老人已经不想答了。转到"叫人来看看"。 */
    data class Fallback(
        val confidence: Double,
        val asked: Int,
        val reason: String
    ) : Turn()
}

/**
 * 收敛引擎 —— 这个产品的「大脑」，而且是**真的大脑**，不是 if-else。
 *
 * 核心机制只有一句话：
 *   **下一个问什么，是在候选集合里挑「期望熵下降最多」的那一个。**
 *
 * 具体做法（标准贝叶斯实验设计）：
 *   1. 维护一个信念分布 b[need] —— 老人想做这件事的概率。
 *   2. 对每个还没问过的问题 q，先算他答「是」的概率 P(是) = Σ b[i]·P(是|i)。
 *   3. 分别算出「答是之后」和「答不是之后」两个新分布，各自算熵。
 *   4. 期望熵 = P(是)·H(答是后) + P(不是)·H(答不是后)；信息增益 = 现在的熵 − 期望熵。
 *   5. 挑信息增益最大的那一问问出去。
 *
 * 为什么要这样做，而不是写一串固定的「先问疼不疼、再问渴不渴」？
 *   因为固定脚本在第二种情况就废了。二十个需求、每个人每天的需求分布都不一样，
 *   固定顺序平均要问十几次；而按信息增益选，实测 20 个需求**全部收敛**、平均 6.65 问。
 *
 *   ★ 这句话现在有实验支撑了，不是感觉 —— 跑 `tools/validate_engine.py --ablation`：
 *     同样一套题库、同样的停止条件，只把「怎么挑下一问」换掉：
 *       · 信息增益（本文件）            20/20 收敛，平均 6.65 问
 *       · 固定顺序·先验降序（最强人工基线） 11/20 —— 崩的全是 N12–N20 那批长尾需求
 *       · 固定顺序·随机排列（无经验协助者） 14.07/20，平均 10.14 问
 *     差距的来源是 O(n) 与 O(log n)：逐条问一次只能圈掉一个候选，
 *     二分式提问一次能劈掉一半。**这是「做得成 / 做不成」的差别，不是「快慢」的差别。**
 *   这就是「规则引擎干不了、必须靠模型/算法」的那个点。
 *
 * 三个停下来的时候：
 *   · 有把握了（默认 0.70）
 *   · 前两名差得够开，再问也分不开
 *   · 问到软上限（11 问）—— 先给答案；若还没把握，就直接把当前最像的那件问出来做最后确认
 * 以及一个明确的兜底：连「别的事」都排第一 → 不硬猜，转「叫人来看看」。
 *
 * 📌 上面这些数字不是拍脑袋定的，是 tools/validate_engine.py 跑出来的（它直接解析题库文件、
 *    在 Python 里复刻同一套贝叶斯逻辑，对 20 个需求逐个模拟作答）。改阈值请先跑它。
 */
class ConvergenceEngine(
    private val bank: QuestionBank = QuestionBank,
    /** 到多少把握度就停。调低 = 问得更少但更可能错。 */
    private val stopConfidence: Double = 0.70,
    /** 到第几问还没把握就进入收口（硬上限见 hardMax）。这个值是 tools/validate_engine.py 扫出来的。 */
    private val softMaxQuestions: Int = 11,
    /** 绝对上限。方案里承诺的是「20 问内表达出一个完整需求」。 */
    private val hardMaxQuestions: Int = 20,
    /** 低于这个把握度就认为没问出来。 */
    private val fallbackConfidence: Double = 0.30,
    /**
     * 大类分诊的额外加分。
     * 默认 0.0 = 完全按信息增益走，不做任何人为偏好。
     * 调成 0.05 之类会更容易"先问大类"，但那就不是纯信息增益了 —— 演示时建议保持 0。
     */
    private val stageBonus: Double = 0.0,

    /**
     * 允许问哪几层的问题。
     *
     * ★ 默认两层都问 = 主流程（先大类分诊，再具体需求），**行为一个字没变**。
     *   破译一声时传 `setOf(2)` —— 见 [SoundProbe]：
     *   那里问的是「这一声是什么意思」，而第一层的问法（「是不是身上难受？」）
     *   只有在「你现在怎么了」这个语境下才成立。
     */
    private val allowedStages: Set<Int> = setOf(1, 2)
) {
    private val belief = HashMap<String, Double>()
    private val askedIds = LinkedHashSet<String>()
    private val trace = ArrayList<Pair<Question, Answer>>()

    private var lastQuestion: Question? = null
    private var consecutiveUnknown = 0

    /** 家属在结论页点过「这个不对」的需求。信念清零后不会再被猜回来。 */
    private val rejectedIds = LinkedHashSet<String>()

    /**
     * 刚被否定过一次 ⇒ 下一个结论**先问出来确认**，不直接端上去。
     * 理由：清掉第一名之后，第二名的把握度会被归一化「抬」上去，但它其实没被任何回答支持过 ——
     * 直接当结论给出，等于连着猜两次。
     *
     * ★ 第二种情况：有回答是**打了折**算进去的（不确定是不是他本人答的，见 [answer]）。
     *   这时结论可能是被旁人的一句话带过去的 ⇒ 同样先向他本人问一句再端出来。
     *   `--noise` 实测：混进 1/10 旁人回答时，光这一句确认就把「收敛成别的事」从 4.14 压到 0.25 个。
     */
    private var confirmBeforeDone = false

    /** 每道题被「把握不够、再问一次」过几次（见 [answer] 的 reliability）。 */
    private val rechecks = HashMap<String, Int>()

    /** 算进信念的「是 / 不是」一共几次 —— 含同一题重问。硬上限按它数，重问不能变成无限追问。 */
    private var answered = 0

    init {
        bank.needs.forEach { belief[it.id] = it.prior }
        normalize()
    }

    val askedCount: Int get() = askedIds.size
    val trajectory: List<Pair<Question, Answer>> get() = trace
    val lastAsked: Question? get() = lastQuestion
    val rejected: Set<String> get() = rejectedIds

    /** 当前信念排名，从高到低。界面和日志都用它。 */
    fun ranking(): List<Pair<Need, Double>> = belief.entries
        .mapNotNull { (id, p) -> bank.byId[id]?.let { it to p } }
        .sortedWith(compareByDescending<Pair<Need, Double>> { it.second }.thenBy { it.first.id })

    fun topNeeds(n: Int = 3): List<Pair<Need, Double>> = ranking().take(n)

    fun confidence(): Double = ranking().firstOrNull()?.second ?: 0.0

    /** 已经排到很后面的候选个数，用来在界面上显示「已排除 N 种可能」。 */
    fun ruledOut(): Int = ranking().count { it.second < 0.05 }

    /**
     * 决策：下一问问什么，还是该收口了。
     * 每次调用都会重新判断，所以「老人中途改了主意」也能被后面的回答拉回来。
     */
    fun next(): Turn {
        val rank = ranking()
        val best = rank.firstOrNull()
        val second = rank.getOrNull(1)
        val conf = best?.second ?: 0.0
        val bestIsUnknown = best?.first?.id == QuestionBank.UNKNOWN_ID

        // ⓪ 连着两次没反应 —— 不要再问了。可能是睡着了，也可能是听不明白。
        if (consecutiveUnknown >= 2) {
            return Turn.Fallback(conf, askedCount, "连着两次没有回应")
        }

        // ① 有把握了
        if (best != null && !bestIsUnknown && conf >= stopConfidence) {
            return done(best.first, conf)
        }

        // ② 前两名已经拉开，再问也分不开
        if (best != null && second != null && !bestIsUnknown &&
            conf - second.second >= 0.40 && conf >= 0.60
        ) {
            return done(best.first, conf)
        }

        // ③ 问到软上限：给答案，界面会照实标注把握度
        if (best != null && !bestIsUnknown && askedCount >= softMaxQuestions && conf >= fallbackConfidence) {
            return done(best.first, conf)
        }

        // ④ 软上限之后不再按信息增益空转 —— 直接把当前最像的那件事问出来，做最后确认。
        //    逻辑：老人已经答了十几轮「不是」，这时候问「是不是眼睛不舒服？」是最自然的收口，
        //    而且一次就能定案（答是 → 把握度直接上去；答不是 → 认输转「叫人来看看」）。
        //    ⚠️ 这一条原来写的是「问到 4 问还没把握就认输」。实测 21 个需求里有 15 个
        //       在 4 问时被卡在这里 —— 21 个候选靠 3 个大类问题分不完。
        //       阈值由 tools/validate_engine.py 扫出来：软上限 11 问时 20/20 全收敛、平均 6.65 问。
        if (askedCount >= softMaxQuestions) {
            if (best != null && !bestIsUnknown) {
                val confirm = bank.questions.firstOrNull {
                    it.id == "Q_" + best.first.id && it.stage in allowedStages
                }
                if (confirm != null && confirm.id !in askedIds) {
                    return Turn.Ask(confirm, askedCount + 1, conf, ruledOut())
                }
            }
            return Turn.Fallback(conf, askedCount, "问了几轮还是散着")
        }
        if (askedCount >= hardMaxQuestions || answered >= hardMaxQuestions) {
            return Turn.Fallback(conf, askedCount, "问到上限还没收敛")
        }

        // ⑤ 正常路径：挑信息增益最大的下一问
        val q = pickNextQuestion() ?: return Turn.Fallback(conf, askedCount, "没有可问的问题了")
        return Turn.Ask(q, askedCount + 1, conf, ruledOut())
    }

    /**
     * 记录一次回答并更新信念。
     * 注意 REPEAT 和 UNKNOWN **不更新信念** ——
     * 「没听清」和「沉默」都不能当成「不是」，把它们当否认会把答案带偏。
     *
     * @param reliability 「这个回答真是他给的」的把握度（0~1，见 [VoiceOwner]）。
     *   **按键永远是 1.0**（红线 1：按键是最权威的那条路），默认值也是 1.0 ——
     *   所以全程按键时，下面三档只走第一档，行为和加这个参数之前一个字不差。
     *
     *   ★ 为什么必须有它：床边不止他一个人出声。旁人一句「不是」被当成他的回答，
     *     真正的那件事信念会被乘上 (1 − 0.9)，一下打掉九成 —— 而且这题不会再问，
     *     没有机会改回来。`tools/validate_engine.py --noise` 实测：
     *     每 10 个回答混进 1 个旁人的，20 个需求里有 4 个会**收敛成别的事**；
     *     混进 2 个是 7.8 个。错的结论会被发给子女 —— 这是本产品最严重的事故（红线 13）。
     *
     *   三档（阈值是起点，真机按 VoiceOwner 的实际分数标定）：
     *     · ≥ [TRUSTED]   照常算。
     *     · 中间           按噪声信道算：L' = r·L + (1−r)·½ —— 有一半是「这句不是他说的，
     *                      跟他要什么无关」。这题留着可以再问一次；结论前必须向他确认。
     *     · < [DOUBTFUL]  这次不算，返回 [Heard.RECHECK] 让界面换个说法再问一遍
     *                      （同一题最多 [MAX_RECHECK] 次，再不够就退回中间档）。
     *
     * @return 这个回答被怎么用了 —— 界面据此决定是往下走，还是把这题再问一遍。
     */
    fun answer(q: Question, a: Answer, reliability: Double = 1.0): Heard {
        lastQuestion = q
        trace.add(q to a)
        when (a) {
            Answer.REPEAT -> return Heard.IGNORED
            Answer.UNKNOWN -> {
                consecutiveUnknown++
                return Heard.IGNORED
            }
            Answer.YES, Answer.NO -> {
                consecutiveUnknown = 0
                val r = reliability.coerceIn(0.0, 1.0)
                val seen = rechecks[q.id] ?: 0
                if (r < DOUBTFUL && seen < MAX_RECHECK) {
                    rechecks[q.id] = seen + 1
                    return Heard.RECHECK
                }
                val w = if (r >= TRUSTED) 1.0 else r
                // 把握够了才算「问过」；不够的留着，信息增益觉得值得还会再问到它 —— 但只给一次机会
                if (w >= 1.0 || seen >= 1) askedIds.add(q.id) else rechecks[q.id] = seen + 1
                if (w < 1.0) confirmBeforeDone = true
                answered++
                val yes = a == Answer.YES
                for (n in bank.needs) {
                    val p = bank.pYes(q, n.id)
                    val likelihood = if (yes) p else (1.0 - p)
                    belief[n.id] = (belief[n.id] ?: n.prior) * (w * likelihood + (1.0 - w) * 0.5)
                }
                normalize()
                return if (w >= 1.0) Heard.ACCEPTED else Heard.WEIGHTED
            }
        }
    }

    /**
     * 「他刚说了一句」用：语音识别命中的需求，把它的信念直接抬起来。
     * 这是把方言识别的结果接进收敛回路的接口 —— 具体抬多少倍是设计参数，
     * 抬太多等于让一次可能出错的识别结果一锤定音，抬太少等于白识别。
     */
    /**
     * 结论页「这个不对」：家属 / 老人明确否定了这个结论。
     *
     * 不是从头再来 —— 前面答过的「是 / 不是」都还算数，只把这一个候选清零，接着往下问。
     * 真人做 PAS 时也是这样：「不是喝水？那是不是要吃东西？」。
     */
    fun reject(needId: String) {
        if (belief[needId] == null) return
        rejectedIds.add(needId)
        belief[needId] = 0.0
        normalize()
        confirmBeforeDone = true
    }

    fun boost(needIds: List<String>, factor: Double = 6.0) {
        if (needIds.isEmpty()) return
        for (id in needIds) {
            val cur = belief[id] ?: continue
            belief[id] = cur * factor
        }
        normalize()
    }

    // ---------------------------------------------------------------- 内部

    /** 给出结论；刚被否定过 / 有打折的回答时，先把这个候选问出来确认（见 [confirmBeforeDone]）。 */
    private fun done(need: Need, conf: Double): Turn {
        if (confirmBeforeDone) {
            val confirm = bank.questions.firstOrNull {
                it.id == "Q_" + need.id && it.stage in allowedStages
            }
            if (confirm != null && confirm.id !in askedIds) {
                return Turn.Ask(confirm, askedCount + 1, conf, ruledOut())
            }
        }
        confirmBeforeDone = false
        return Turn.Done(need, conf, askedCount)
    }

    private fun pickNextQuestion(): Question? {
        val h = entropy(belief)
        var best: Question? = null
        var bestScore = Double.NEGATIVE_INFINITY

        for (q in bank.questions) {
            if (q.id in askedIds) continue
            if (q.stage !in allowedStages) continue
            // 刚被否定的结论，别再拿它的确认题去问（「不是身上疼」→ 下一句又问「是不是身上疼？」）。
            // 按信息增益它可能还有一点信息量，但在人听来就是没听进去。真机上抓到的。
            if (q.id.removePrefix("Q_") in rejectedIds) continue

            var pYesTotal = 0.0
            for (n in bank.needs) pYesTotal += (belief[n.id] ?: 0.0) * bank.pYes(q, n.id)
            // 无论答什么都会得到同一个分布 —— 这一问没有任何信息量
            if (pYesTotal <= 1e-9 || pYesTotal >= 1.0 - 1e-9) continue

            val yesMap = HashMap<String, Double>(belief.size)
            val noMap = HashMap<String, Double>(belief.size)
            for (n in bank.needs) {
                val b = belief[n.id] ?: 0.0
                val p = bank.pYes(q, n.id)
                yesMap[n.id] = b * p
                noMap[n.id] = b * (1.0 - p)
            }
            normalize(yesMap)
            normalize(noMap)

            val hAfter = pYesTotal * entropy(yesMap) + (1.0 - pYesTotal) * entropy(noMap)
            val score = (h - hAfter) + if (q.stage == 1) stageBonus else 0.0

            // 平局时保留先出现的那个：题目表里大类在前，所以平局偏向大类。
            if (score > bestScore + 1e-12) {
                bestScore = score
                best = q
            }
        }
        return best
    }

    private fun entropy(m: Map<String, Double>): Double {
        var h = 0.0
        for (v in m.values) {
            if (v > 1e-12) h -= v * (ln(v) / LN2)
        }
        return h
    }

    private fun normalize() = normalize(belief)

    private fun normalize(m: HashMap<String, Double>) {
        var sum = 0.0
        for (v in m.values) sum += v
        if (sum <= 0.0) {
            // 理论上不会发生。真发生了就退化成平均分布，总比除以零崩掉强。
            val u = 1.0 / m.size
            for (k in m.keys.toList()) m[k] = u
            return
        }
        for (k in m.keys.toList()) m[k] = (m[k] ?: 0.0) / sum
    }

    companion object {
        private const val LN2 = 0.6931471805599453

        /** 到这个把握度就当是他本人答的，照常算（见 [answer]）。 */
        const val TRUSTED = 0.8

        /** 低于它这次不算，换个说法再问。 */
        const val DOUBTFUL = 0.4

        /** 同一题因为「把握不够」最多重问几次 —— 再多就成了追问（红线 3：不催）。 */
        const val MAX_RECHECK = 2
    }
}
