package com.speakforme.app.core

import java.util.Calendar

/**
 * 情绪记录 —— 护理信息线里**唯一一条关于「人」而不是关于「身体」**的线。
 *
 * ★★ 为什么必须做，而且必须由文献来定（三条，都能溯源）：
 *
 *   ① **数字够硬，而且是全项目最强的一条。**
 *      失语后抑郁发生率 **62%–70%**（无失语者约 31%）；失语者抑郁发病率**高出 1.5 倍**；
 *      卒中后抑郁患者**10 年死亡风险增加超 3.4 倍**。
 *      见 DATA_EVIDENCE.md §5.3。
 *
 *   ② 🔴🔴 **BILAT-1 交叉 RCT（Mohr 2017）证明了"抑郁的解药是沟通成功，不是说话流利"。**
 *      ILAT（社交互动中的沟通性语言使用）显著降抑郁，INT（对图练命名）无效。
 *      ⇒ 这是整个项目**最有力的一条证据**，也是回答「你们和语音训练 App
 *        有什么不同」的答案。见 DATA_EVIDENCE.md §5.3b。
 *
 *   ③ ★ **护理学文献自己开的方子里就有这一条。**
 *      卒中居家照护五大原则的「心理照护」一栏原话是：**「抑郁筛查与转介」**，
 *      并且点名「失语患者：教育家属持续对话、使用非语言沟通」。
 *      见 CARE_RESEARCH.md §1.4。
 *      ⇒ 我们不是自己想做，是**照着方子做**。
 *
 * ⚠️⚠️⚠️ **四条红线，任何改动都不许破 —— 这条线比用药那条更容易出事：**
 *
 *   ① 🔴 **不做诊断。** 这个产品没有资格说任何一个人「抑郁」。
 *      达到阈值时给出的原话只能是**「该带他找医生看看」**，
 *      永远不说「他可能抑郁了」—— 后一句是诊断。
 *
 *   ② 🔴 **不给病人打分。** 记录的是**家属观察到的样子**，不是"病人有多严重"。
 *      所以档位是描述性的（「比平时好 / 和平时差不多 / 比平时差」），
 *      而不是「1 分 / 3 分 / 5 分」。
 *      数据的主体是家属的观察 —— 这个区别决定了它是不是在评判一个人。
 *
 *   ③ 🔴 **不催。** 情绪记录和吃药打卡性质完全不同：
 *      药漏记了要催（那是二级预防，漏了真会复发）；
 *      情绪「今天没记」什么都不代表，**不因为没记就发提醒**。
 *      一条"你还没记录他的情绪"的通知，只会让家属觉得又多了一份工。
 *
 *   ④ 🔴 **绝不自动判定情绪。** 哪怕设备"听见"他今天说了很多丧气话，
 *      也不许自动填一条「情绪差」—— 家属没点就是没记。
 *      设备只负责**把家属的观察存下来并算趋势**。
 *
 * ⚠️ 和 [MedPlan] 一样：**情绪页永远不出现在病人屏上。**
 *    让病人看到家人在给他记录"情绪好不好"，是在伤害他。
 */
object MoodPlan {

    // ================================================================ 档位

    /**
     * 一天的情绪档位。
     *
     * ★ 为什么是**三档**而不是五档或量表：
     *   五档（很不好/不好/一般/好/很好）会让家属在中间三档之间反复犹豫 ——
     *   而"犹豫的那两秒"就是他不记了的原因。
     *   三档是「比平时好 / 差不多 / 比平时差」，**以"他平时"为参照**，
     *   家属心里本来就有这个参照，不需要换算成绝对刻度。
     *
     * 🔴 注意措辞：全部是**描述他看起来的样子**，没有一个词是在给他定性。
     *    「情绪差」= 评判；「比平时差」= 观察。这个区别不能含糊。
     */
    const val BETTER = "better"
    const val USUAL = "usual"
    const val WORSE = "worse"

    data class Level(
        val id: String,
        /** 按钮上的字。家属一天最多看两眼，要短。 */
        val label: String,
        /** 展开的一句人话。写"观察到了什么"，不写"这说明什么"。 */
        val desc: String
    )

    val levels: List<Level> = listOf(
        Level(BETTER, "比平时好", "今天话多些、有笑、愿意搭理人"),
        Level(USUAL, "和平时一样", "跟这段时间差不多"),
        Level(WORSE, "比平时差", "今天不怎么理人、没什么反应、叹气多")
    )

    fun level(id: String): Level? = levels.firstOrNull { it.id == id }

    // ================================================================ 记录

    /**
     * 一条情绪记录。
     *
     * ⚠️ 为什么 `ref` 用固定值而不是日期 —— 与用药的 `medId:slotId` 同一个理由：
     *   一天只该有一条，改主意就覆盖（以当天最后一条为准，见 [stateOf]）。
     *   借用同一个常量做 key，[CareLog.dayStart] 负责把"哪一天"分开。
     */
    const val REF = "mood"

    fun isMoodRef(ref: String): Boolean = ref == REF

    fun event(ts: Long, levelId: String, note: String = ""): CareEvent {
        val lv = level(levelId) ?: return CareEvent(ts, CareEvent.KIND_MOOD, REF, "", "")
        return CareEvent(
            ts = ts,
            kind = CareEvent.KIND_MOOD,
            ref = REF,
            title = lv.label,
            // detail 存档位 id，title 给人看 —— 与用药那套一致（稳定 id 做统计，title 给人读）
            detail = levelId,
        )
    }

    /** 某一天记的是哪一档。没记过返回 null（**不代表"一般"，就是没记**）。 */
    fun stateOf(events: List<CareEvent>, dayStart: Long): String? {
        var last: String? = null
        for (e in events.sortedBy { it.ts }) {
            if (e.kind != CareEvent.KIND_MOOD) continue
            if (!isMoodRef(e.ref)) continue
            if (CareLog.dayStart(e.ts) != dayStart) continue
            last = e.detail.ifBlank { USUAL }
        }
        return last
    }

    // ================================================================ 趋势

    /**
     * 最近 [days] 天的情绪分布。
     *
     * ★ 这里**故意不报"平均分"**：把"比平时差"和"比平时好"平均成一个中间值，
     *   等于把最要紧的信息抹掉 —— 忽好忽坏比一直平稳更需要被看见。
     *   ⇒ 报三个数（好 / 一样 / 差各几天）+ 一句走向判断。
     */
    data class Trend(
        val days: Int,
        /** 记了几天。 */
        val logged: Int,
        val better: Int,
        val usual: Int,
        val worse: Int
    ) {
        /** 最近一次记录的档位（含"是哪一天"）。null = 这段时间完全没记过。 */
        var latestLevel: String? = null

        /** 最近一次记录距今天几天。null = 没记过。 */
        var latestDaysAgo: Int? = null

        /** 记了几天的比例。 */
        val coverage: Float get() = if (days == 0) 0f else logged.toFloat() / days

        /**
         * 有没有足够数据说话。
         *
         * ★ 与 [MedPlan.Adherence.meaningful] 同一条纪律：样本太小就别报结论 ——
         *   三天里有两天心情不好，什么都说明不了。**那是制造错觉。**
         */
        val meaningful: Boolean get() = logged >= MIN_DAYS_FOR_SIGNAL
    }

    /**
     * 最近 [days] 天（含今天）的情绪记录。
     *
     * ⚠️ `baseline` 之后才开始算 —— 设备装上前那段日子没法记，不该算成"没记"。
     *    与 [MedPlan.adherence] 同一个处理（首装 baseline 起算）。
     */
    fun trend(
        events: List<CareEvent>,
        now: Long,
        baseline: Long,
        days: Int = 14
    ): Trend {
        var better = 0
        var usual = 0
        var worse = 0
        var logged = 0

        val todayStart = CareLog.dayStart(now)
        var latestTs: Long? = null
        var latestLevel: String? = null

        for (d in 0 until days) {
            val dayStart = todayStart - d * 86_400_000L
            if (dayStart + 86_400_000L <= baseline) continue // 设备还没开始值守
            val v = stateOf(events, dayStart) ?: continue
            logged++
            when (v) {
                BETTER -> better++
                WORSE -> worse++
                else -> usual++
            }
            // 找最近一次（d 是从 0 递增的，第一个命中的就是最近的）
            if (latestTs == null) {
                latestLevel = v
                latestTs = dayStart
            }
        }

        return Trend(days = days, logged = logged, better = better, usual = usual, worse = worse)
            .also {
                it.latestLevel = latestLevel
                it.latestDaysAgo = latestTs?.let { t -> ((todayStart - t) / 86_400_000L).toInt() }
            }
    }

    // ================================================================ 触发提示

    /**
     * 是不是该提示家属「找医生看看」。
     *
     * ★★ 这是这一层**唯一会主动说话**的地方，所以判据必须保守到近乎迟钝。
     *    误报的代价：让一个本来就精疲力尽的家属白跑一趟医院，或者更糟 ——
     *    让他觉得"设备在说我家老人有病"，然后**把这条线整个关掉**。
     *    而一旦关掉，真正需要的那次提示也就没了。
     *
     * 判据（三条必须**同时**成立）：
     *   ① 窗口内至少记过 [MIN_DAYS_FOR_SIGNAL] 天 —— 样本够
     *   ② 「比平时差」的天数达到 [WORSE_DAYS_TO_FLAG] 天 —— 不是偶然一天
     *   ③ 最近的记录**就是**「比平时差」—— 不是"上周差、现在好了"
     *
     * 🔴 措辞红线：这条提示**永远不说"他抑郁了"**，只说两件事 ——
     *    ① 你观察到的情况我记下来了 ② **该带他找医生看看**。
     *    转介是护理规范明确要求的动作（见 CARE_RESEARCH.md §1.4），
     *    而这个产品能做的**只有转介**，没有别的。
     */
    fun shouldSuggestConsult(t: Trend): Boolean {
        if (!t.meaningful) return false
        if (t.worse < WORSE_DAYS_TO_FLAG) return false
        return t.latestLevel == WORSE
    }

    /**
     * 给家属看的那句话。
     *
     * ⚠️ 不说"抑郁"，不说"病情"，不加感叹号。
     *    这条提示出现的时刻，家属多半已经在担心了 —— 我们要做的是**给一个可执行的下一步**，
     *    不是再加重他的情绪。所以句子的落点永远是"做什么"，不是"有多严重"。
     */
    fun humanSuggest(t: Trend): String =
        "最近 ${t.days} 天里有 ${t.worse} 天，他看起来比平时差。\n" +
            "这不一定说明什么，但值得让医生看一眼 —— 带上这段时间的记录去。"

    /** 「最近 14 天：记了 9 天，其中 2 天比平时好、5 天一样、2 天差。」 */
    fun humanTrend(t: Trend): String {
        if (t.logged == 0) return "最近 ${t.days} 天还没有记过。"
        return "最近 ${t.days} 天记了 ${t.logged} 天：" +
            "比平时好 ${t.better} 天、一样 ${t.usual} 天、比平时差 ${t.worse} 天。"
    }

    /**
     * 今天记了没（家属页上那个「今天记了吗」的提示）。
     *
     * ⚠️ 注意这只是**给界面显示**用的，**不许拿它发通知** —— 见类注释红线 ③。
     */
    fun loggedToday(events: List<CareEvent>, now: Long): Boolean =
        stateOf(events, CareLog.dayStart(now)) != null

    /** 今天这一档的按钮标签，没记返回 null。 */
    fun todayLabel(events: List<CareEvent>, now: Long): String? =
        stateOf(events, CareLog.dayStart(now))?.let { level(it)?.label }

    // ---------------------------------------------------------------- 判据常量

    /**
     * 少于这么多天就不出任何结论。
     *
     * ★ 为什么是 4：一周里有 4 天观察，才勉强能说"最近他不太一样"。
     *   3 天太容易被一次感冒、一次探亲搅乱。
     */
    const val MIN_DAYS_FOR_SIGNAL = 4

    /**
     * 「比平时差」累计到几天才值得提示。
     *
     * ★ 为什么是 3 且必须配合"最近一次也是差"：
     *   连续两次差可能是偶然（那天疼、那天没睡好）。
     *   三次且现在还在差，才值得让家属跑一趟。
     */
    const val WORSE_DAYS_TO_FLAG = 3

    /** 默认观察窗口。14 天 ≈ 两个随访周期，够看出走向又不至于记太久。 */
    const val DEFAULT_WINDOW_DAYS = 14

    // ================================================================ 时段

    /**
     * 建议的记录时刻（傍晚）。
     *
     * ★ 为什么是傍晚而不是早上：
     *   早上人还没过完这一天，家属答不出来"今天怎么样"。
     *   傍晚复盘一整天是自然的 —— 而且这也是护理规范里做日间小结的时候。
     *   ⚠️ 但**只是"建议时刻"，不发通知** —— 见红线 ③。
     */
    const val SUGGEST_MINUTE_OF_DAY = 20 * 60

    fun suggestClock(): String = "晚上 8 点左右"

    /** 今天该记的那一格的时间戳（用来在界面上显示"今日待记"）。 */
    fun timeToday(now: Long, minuteOfDay: Int = SUGGEST_MINUTE_OF_DAY): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = now
        c.set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
        c.set(Calendar.MINUTE, minuteOfDay % 60)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }
}
