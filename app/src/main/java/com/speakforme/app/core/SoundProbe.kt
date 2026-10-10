package com.speakforme.app.core

/**
 * 破译一个声音 —— 它到底是什么意思。
 *
 * ══════════════════════════════════════════════════════════════════
 * 它做的事：把「这一声」当成密文，一句一句试出它的明文
 * ══════════════════════════════════════════════════════════════════
 *
 * 问法是**复用主流程那一套**（[ConvergenceEngine] 的贝叶斯信息增益），
 * 只是起点换了：
 *
 *   | |  主流程 | 破译 |
 *   |---|---|---|
 *   | 起点 | 他有个需求，不知道是啥 | 他发了**一声**，不知道是啥 |
 *   | 候选 | [QuestionBank.needs] 20 个 | **同一池** |
 *   | 怎么选下一问 | 期望熵下降最多 | **同一套** |
 *   | 他怎么答 | 按键 / 点头 / 嗯一声 → [Answer] | **同一通道** |
 *   | 终点 | 收敛到 [Need] → 念给老伴听 | 收敛到 [Need] → **绑给这一声** |
 *
 * ★ 为什么只问第二层（具体需求），不问第一层（大类分诊）：
 *   第一层的问法是「是不是身上难受？」—— 主流程里它成立，
 *   因为那里问的是「你现在怎么了」。而这里问的是「**这一声**是什么意思」，
 *   病人听到「这一声是不是身上难受」只会更糊涂。
 *   ⇒ 破译场景直接问具体的那一件：「您这一声，是表示身上疼吗？」
 *
 * ★ 为什么不让大模型自己决定问什么：
 *   这套问法有实测数据 —— 20 个需求全部收敛、平均 6.65 问；
 *   最强的人工基线（固定顺序·先验降序）只有 11/20（见 [ConvergenceEngine] 的注释）。
 *   大模型能把这句问得更自然，但**它没有这个收敛保证**；
 *   而且它问出病人听不懂的话时，表现是「他不答了」，不是报错 —— 又一个看不见的失败。
 *   ⇒ 分工：**问什么由这里决定（离线、可解释、可复现），
 *     怎么说得更好听交给云端**（[com.speakforme.app.audio.Speaker] 那条路）。
 *
 * ★ 为什么病人答「不是」也照样有信息量：
 *   [QuestionBank.pYes] 那张表里，一个真疼的人对「是不是想喝水」答「是」的概率只有 0.04。
 *   所以每次「不是」都在**成片地**排除候选，而不是只划掉一个 ——
 *   这正是「20 问内收敛」和「一个个问」的区别。
 *
 * ⚠️ 边界（诚实交代）：这一版**不做跨会话续问**。
 *   「不断」体现在一轮内会一直问到收敛或放弃；下次这个声音再出现、
 *   仍未被破译时，是从头再问一遍。要做续问得先解决「怎么认出这是上次那个声音」——
 *   而那又依赖词典已经建好，是个循环。留到真实使用数据够了再说。
 */
class SoundProbe(
    private val bank: QuestionBank = QuestionBank,
) {

    /**
     * ★ 只放行第二层 —— 理由见类注释。
     *   这是这个类**唯一**碰引擎配置的地方，主流程的引擎一行没改。
     */
    private val engine = ConvergenceEngine(bank, allowedStages = setOf(2))

    private val rounds = ArrayList<Round>()

    /** 一次问答。 */
    data class Round(val question: Question, val answer: Answer)

    /** 问过几轮。[Answer.REPEAT] 和 [Answer.UNKNOWN] 不算（它们不更新信念）。 */
    val asked: Int get() = engine.askedCount

    /** 问过的原话，按顺序。落盘和界面回看都用它。 */
    val transcript: List<Round> get() = rounds.toList()

    /**
     * 当前的信念排名，从高到低。
     *
     * ★ 落盘时取前几名：事后回看时能看出「当时它是在哪几个之间犹豫」——
     *   这比只记一句「问过」有用得多。
     */
    fun ranking(): List<Pair<Need, Double>> = engine.ranking()

    /**
     * 下一步。
     *
     * @return [Step.Ask] 还要再问一句；[Step.Decoded] 破译出来了；
     *         [Step.Unclear] 问不出来 —— 这一声**不绑定任何意思**。
     */
    fun next(): Step = when (val t = engine.next()) {
        is Turn.Ask -> Step.Ask(
            question = t.question,
            spoken = spokenOf(t.question),
            index = t.index,
            confidence = t.confidence,
        )

        is Turn.Done -> Step.Decoded(t.need, t.confidence, t.asked)

        is Turn.Fallback -> Step.Unclear(t.asked, t.reason)
    }

    /** 记一次回答。调用方要把 [Step.Ask] 里那个 [Question] **原样**传回来。 */
    fun answer(q: Question, a: Answer) {
        rounds.add(Round(q, a))
        engine.answer(q, a)
    }

    /**
     * 要念出来的那句话。
     *
     * ⚠️ 从 question id 反查需求（题目表里第二层的 id 就是 `"Q_" + needId`）。
     *    查不到就退回问题本身的文本 —— 不发声比这更糟。
     */
    private fun spokenOf(q: Question): String =
        bank.probeText(q.id.removePrefix(PREFIX_Q)).ifBlank { q.text }

    sealed class Step {

        /** 再问一句。 */
        data class Ask(
            val question: Question,
            /** 要念出来的话，例：「您这一声，是表示身上疼吗？」 */
            val spoken: String,
            /** 这是第几问（从 1 开始）。 */
            val index: Int,
            /** 当前最有把握的那个候选的把握度。给界面看进度，不给病人看。 */
            val confidence: Double,
        ) : Step()

        /** 破译出来了：这一声 = [need]。 */
        data class Decoded(
            val need: Need,
            val confidence: Double,
            val asked: Int,
        ) : Step()

        /**
         * 问不出来。**不绑定**，这一声回到 [SoundMeaning.Unknown]。
         *
         * 这不是异常路径 —— 他可能睡着了，也可能这一声确实不对应题库里任何一件事。
         * 界面照实说，**不说「失败」**（见 `SoundActivity` 的文案纪律）。
         */
        data class Unclear(
            val asked: Int,
            /** 给开发看的原因，别原样摆给家属。 */
            val reason: String,
        ) : Step()
    }

    private companion object {
        /** 第二层问题 id 的前缀，见 [QuestionBank] 的 `q2()`。 */
        const val PREFIX_Q = "Q_"
    }
}
