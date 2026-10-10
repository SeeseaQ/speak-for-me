package com.speakforme.app.core

/**
 * 离线题库。
 *
 * 这是整个产品能「断网也跑得动」的物理基础：20 个候选需求 + 23 个问题
 * 全在一个 Kotlin 文件里，没有一次网络调用。云端只负责把结果说得更好听（方言合成）
 * 和兜底（题库没覆盖时问一句）。
 *
 * ★ 概率矩阵的来源必须说清楚，不能含糊：
 *   [Need.prior] 和 [Question.pYes] 都是**按护理常识人工设定的先验**，
 *   不是统计出来的。它们决定的是「先问什么、后问什么」，
 *   而每一次真实的「是 / 不是」都会用贝叶斯把信念修正过来 ——
 *   所以先验填得粗糙，只会让前一两问不够聪明，不会让结果错。
 *   真实使用日志攒够之后，这两张表应当用频率统计替换。
 */
object QuestionBank {

    /** 「别的事」——题库没覆盖到的需求。存在的意义是吸收概率，避免模型硬把所有回答塞进 20 个选项里。 */
    const val UNKNOWN_ID = "N99"

    /**
     * 兜底时要念出口的那一句（收不敛时走 [com.speakforme.app.core.Turn.Fallback]）。
     *
     * 放在题库里而不是写在 Activity 里，是为了让**「运行时会念的句子」只有一个真源** ——
     * 离线语音包按 [speakables] 生成，漏一句那一句就永远只能回退系统 TTS（普通话）。
     */
    const val FALLBACK_SPOKEN = "我可能没问对。我叫个人来看看。"

    /**
     * 破译一声时的问句前缀。
     *
     * ★ 这几个字是关键，不是装饰：不带它，念出来就是「是不是身上疼？」——
     *   病人会以为在问「你现在疼不疼」，而不是「你刚才那一声是什么意思」。
     */
    const val PROBE_PREFIX = "您这一声，是表示"

    val needs: List<Need> = listOf(
        Need("N01", "想喝水", "我想喝水", "生理需求", 0.12, listOf("水", "喝水", "渴", "茶", "汤")),
        Need("N02", "身上疼", "我身上疼", "身体不适", 0.11, listOf("疼", "痛")),
        Need("N03", "躺着难受", "我躺着难受，想换个姿势", "身体不适", 0.10, listOf("难受", "翻身", "硌", "躺")),
        Need("N04", "想上厕所", "我想上厕所", "生理需求", 0.09, listOf("厕所", "尿", "拉", "便", "解手")),
        Need("N05", "觉得冷", "我冷", "身体不适", 0.07, listOf("冷", "凉", "冻")),
        Need("N06", "觉得热", "我热", "身体不适", 0.06, listOf("热", "闷", "出汗")),
        Need("N07", "饿了", "我饿了，想吃饭", "生理需求", 0.06, listOf("饿", "饭", "吃", "粥", "面")),
        Need("N08", "想坐起来", "我想坐起来", "生理需求", 0.05, listOf("坐", "起来", "靠")),
        Need("N09", "喘不上气", "我喘不上气", "身体不适", 0.05, listOf("喘", "气", "憋")),
        Need("N10", "想吐", "我想吐", "身体不适", 0.04, listOf("吐", "恶心", "反胃")),
        Need("N11", "头晕", "我头晕", "身体不适", 0.04, listOf("晕")),
        Need("N12", "想见家里人", "我想见家里人", "社交", 0.04, listOf("人", "家", "娃", "孙子", "老伴", "回来")),
        Need("N13", "想打电话", "我想给儿子打个电话", "社交", 0.03, listOf("电话", "视频")),
        Need("N14", "身上痒", "我身上痒", "身体不适", 0.03, listOf("痒", "挠")),
        Need("N15", "困了", "我困了，想睡一会儿", "生理需求", 0.03, listOf("困", "睡")),
        Need("N16", "嫌吵", "太吵了，我想安静点", "环境", 0.02, listOf("吵", "闹", "静")),
        Need("N17", "想听点什么", "我想听听戏", "环境", 0.02, listOf("戏", "歌", "电视", "广播")),
        Need("N18", "身上脏了", "我身上不舒服，想擦一擦", "生理需求", 0.02, listOf("擦", "洗", "湿", "脏", "换")),
        Need("N19", "心里害怕", "我心里害怕", "情感", 0.01, listOf("怕", "慌")),
        Need("N20", "眼睛不舒服", "我眼睛不舒服", "身体不适", 0.01, listOf("眼", "看", "光", "糊")),
        // 「别的事」= 题库没覆盖到的需求。先验刻意给得小：它是个残余项，不该盖过具体需求。
        Need(UNKNOWN_ID, "别的事", "有别的事要说", "其他", 0.05, emptyList())
    )

    val byId: Map<String, Need> = needs.associateBy { it.id }

    /**
     * 「别的事」不单独给一个应答概率，而是**沿用该问题的背景概率 pYesDefault**。
     *
     * 它代表的是"一个题库没覆盖到的需求，对这个问题会怎么答"—— 那本来就该等于背景分布。
     * ⚠️ 早先这里写的是固定 0.35，结果是：老人答「不是」时，它的似然是 0.65ⁿ，
     *    而具体需求是 0.96ⁿ —— 「别的事」反而被压到所有具体需求后面，语义是反的。
     *    这个 bug 是 tools/validate_engine.py 跑 N99 那条 trace 时暴露出来的。
     */
    fun pYes(q: Question, needId: String): Double {
        return q.pYes[needId] ?: q.pYesDefault
    }

    val questions: List<Question> = listOf(
        // ================= 第一层：大类分诊 =================
        // 之所以单独做一层，不是"脚本"，而是因为这三问的信息增益最高：
        // 每问都能把 20 个候选劈成两半，而具体问题只能验证其中一个。
        Question(
            id = "G1", stage = 1, text = "是不是身上难受？", group = "身体",
            pYesDefault = 0.08,
            pYes = mapOf(
                "N02" to 0.90, "N03" to 0.85, "N05" to 0.65, "N06" to 0.65,
                "N08" to 0.60, "N09" to 0.85, "N10" to 0.80, "N11" to 0.85,
                "N14" to 0.80, "N18" to 0.55, "N19" to 0.45, "N20" to 0.85
            )
        ),
        Question(
            id = "G2", stage = 1, text = "是不是要我帮你做点啥？", group = "要东西",
            pYesDefault = 0.10,
            pYes = mapOf(
                "N01" to 0.90, "N04" to 0.88, "N07" to 0.85, "N08" to 0.80,
                "N03" to 0.45, "N05" to 0.20, "N06" to 0.20, "N12" to 0.30,
                "N13" to 0.30, "N15" to 0.50, "N17" to 0.25, "N18" to 0.60
            )
        ),
        Question(
            id = "G3", stage = 1, text = "是不是想跟人说说话？", group = "想说话",
            pYesDefault = 0.05,
            pYes = mapOf("N12" to 0.90, "N13" to 0.88, "N19" to 0.55, "N17" to 0.40)
        ),

        Question(
            id = "G4", stage = 1, text = "是不是疼，或者躺着难受？", group = "身体",
            pYesDefault = 0.06,
            pYes = mapOf(
                "N02" to 0.85, "N03" to 0.80, "N08" to 0.35, "N14" to 0.20, "N20" to 0.15
            )
        ),
        Question(
            id = "G5", stage = 1, text = "是不是想吃或者想喝？", group = "要东西",
            pYesDefault = 0.05,
            pYes = mapOf("N01" to 0.88, "N07" to 0.85)
        ),

        // ================= 第二层：具体需求 =================
        q2("N01", "是不是想喝水？"),
        q2("N02", "是不是身上疼？"),
        q2("N03", "是不是躺得难受，想翻个身？", p = 0.88, default = 0.05),
        q2("N04", "是不是想上厕所？", p = 0.90, default = 0.03),
        q2("N05", "是不是觉得冷？", p = 0.90),
        q2("N06", "是不是觉得热？", p = 0.90),
        q2("N07", "是不是饿了？", p = 0.90, default = 0.03),
        q2("N08", "是不是想坐起来？", p = 0.85, default = 0.05),
        q2("N09", "是不是喘不上气？", p = 0.90),
        q2("N10", "是不是想吐？", p = 0.88),
        q2("N11", "是不是头晕？", p = 0.88, default = 0.05),
        q2("N12", "是不是想见家里人？", p = 0.88, default = 0.03),
        q2("N13", "是不是想打电话？", p = 0.88, default = 0.03),
        q2("N14", "是不是身上痒？", p = 0.88),
        q2("N15", "是不是困了想睡？", p = 0.88),
        q2("N16", "是不是嫌吵？", p = 0.88),
        q2("N17", "是不是想听点什么？", p = 0.85),
        q2("N18", "是不是身上脏了，想擦一擦？", p = 0.85, default = 0.03),
        q2("N19", "是不是心里有点怕？", p = 0.85, default = 0.05),
        q2("N20", "是不是眼睛不舒服？", p = 0.88)
    )

    /**
     * **运行时会念出来的每一句**，已去重。
     *
     * ★ 这是离线语音包（`tools/build_voice_pack.py` → `assets/voice/`）的生成依据。
     *   之所以抽成一个属性而不是各处自己拼：这份列表只要漏掉一句，那一句在断网时
     *   就会静默回退成系统 TTS 念普通话 —— 又是一次「看不到的失败」。
     *   现在加问句只需改上面那张表，[speakables] 与设置页的预生成会自动跟上。
     */
    val speakables: List<String>
        get() = (questions.map { it.text } + needs.map { it.spoken } + FALLBACK_SPOKEN).distinct()

    /**
     * 破译一声时问的那一句话。例：「您这一声，是表示身上疼吗？」
     *
     * ★ 为什么放在这里、而不是写在界面里：和 [speakables] 同一条原则 ——
     *   **运行时会念出来的句子只能有一个真源**。这 20 句由 [needs] 自动长出来
     *   （加一个需求就多一句），不用手工同步；将来要做离线预生成，
     *   照 [probeSpeakables] 生成就行，不会漏。
     *
     * ⚠️「别的事」([UNKNOWN_ID]) 没有这句话 —— 问「这一声是表示别的事吗」
     *   对病人是句废话，而且会把他往一个没有内容的选项上引。
     *
     * @return 没有对应需求时返回空串（调用方应退回问句本身的文本）。
     */
    fun probeText(needId: String): String {
        val n = byId[needId] ?: return ""
        if (n.id == UNKNOWN_ID) return ""
        return PROBE_PREFIX + n.label + "吗？"
    }

    /**
     * [probeText] 覆盖到的全部句子。
     *
     * ⚠️ 这 20 句**刻意不进 [speakables]**，也就不进离线语音包：
     *   20 句 × 9 套音色 ≈ +5.5 MB，而离线包已经 13 MB。
     *   代价是**第一次**问会走系统 TTS（普通话），几秒后云端合成完毕写进缓存，
     *   第二次起就是离线可用的 —— [com.speakforme.app.audio.Speaker] 本来就是这个行为。
     *   真要预生成，改 `tools/build_voice_pack.py` 时把这份列表一起带上即可。
     */
    val probeSpeakables: List<String>
        get() = needs.mapNotNull { probeText(it.id).ifBlank { null } }

    /**
     * 「他刚说了一句」用：把识别出来的文字去撞关键词表。
     * 命中就把对应需求的先验抬起来，让后续提问直接围着它收敛。
     */
    fun matchBySpeech(text: String): List<Need> {
        if (text.isBlank()) return emptyList()
        return needs.filter { n -> n.keywords.any { it.isNotBlank() && text.contains(it) } }
    }

    // ---------------------------------------------------------------- 内部

    private fun q2(
        needId: String,
        text: String,
        p: Double = 0.90,
        default: Double = 0.04
    ) = Question(
        id = "Q_$needId",
        stage = 2,
        text = text,
        group = groupOf(needId),
        pYes = mapOf(needId to p),
        pYesDefault = default
    )

    private fun groupOf(needId: String): String = when (byId[needId]?.category) {
        "身体不适" -> "身体"
        "生理需求" -> "要东西"
        "社交" -> "想说话"
        "环境" -> "周围"
        "情感" -> "心里"
        else -> "其他"
    }
}
