package com.speakforme.app.core

import java.util.Calendar

/**
 * 药单 —— 护理信息线里**证据最硬**的一块，也是唯一能把效果算成数字的一块。
 *
 * ★ 为什么它比翻身、方言更值得做（三条，都能溯源）：
 *
 *   ① **数字最硬。** CNSR II（中国国家卒中登记）实测：卒中患者出院 3 个月后
 *      他汀持续率只有 **37.85%** —— 近三分之二的人在 3 个月内就停了。
 *      而坚持服药 vs 不坚持：**全因死亡 HR 0.32、复发 HR 0.57**。
 *      见 DATA_EVIDENCE.md §5.8。对照足够硬，「我们做了什么」才说得清楚。
 *
 *   ② **护理学文献自己开出的方子就是这三条** —— 「药盒填充检查表 + 服药日历打卡 +
 *      微信可视化」。他们让家属手工做，我们把它放进床边设备。
 *      见 CARE_RESEARCH.md §四（含 Cochrane：纯教育无效、行为干预才可能有效）。
 *
 *   ③ ★ **别的功能效果难量化，这个能算出「最近 7 天该记 35 次、记了 28 次」**，
 *      而且能用**同一把尺子**去对照中国那个 37.85%。
 *      答辩时这一击最硬 —— 不是「我觉得有用」，是「能测」。
 *
 * ⚠️⚠️ **三条红线，任何改动都不许破：**
 *
 *   ① **只记「吃没吃」，绝不建议加药 / 减药 / 换药 / 停药。** 那是医嘱。
 *      这个产品从头到尾没有资格碰处方 —— 所以它给不出一条「该加量了」的提示。
 *   ② **不写剂量。** 剂量属于处方的一部分。界面上出现的任何数字，
 *      家属都会当成建议读 —— 所以药单里一个数字都不存。
 *   ③ **不断言他吃了没。** 设备能知道的只有「家属记了没」。
 *      所以措辞永远是「还没记一笔」，不是「还没吃药」——
 *      这个区别决定了这条通知会不会在第二天就被关掉。
 *
 * ⚠️ 和 [CarePlan] 一样一条硬约束：**药单永远不出现在病人屏上。**
 *    它是家属侧的东西，病人屏只放问句（见 MainActivity 文件头）。
 */
object MedPlan {

    // ================================================================ 时段

    /**
     * 一天里的一个服药时段。
     *
     * ★ 为什么是「时段 × 药」的矩阵，而不是像 [CarePlan] 那样加一条固定任务：
     *   卒中二级预防通常同时吃 3–5 种药（抗血小板 + 他汀 + 降压 + 降糖…），
     *   而且**不是每种都吃三次** —— 「阿司匹林早上一片」和「他汀睡前一片」
     *   是两件事。压成一条「服药」任务，记了也是错的。
     */
    data class Slot(
        val id: String,
        val label: String,
        /** 默认时刻，从 0 点起的分钟数。家属可以在药单页按自家饭点改。 */
        val defaultMinuteOfDay: Int
    )

    const val MORNING = "morning"
    const val NOON = "noon"
    const val EVENING = "evening"
    const val BEDTIME = "bedtime"

    val slots: List<Slot> = listOf(
        Slot(MORNING, "早", 8 * 60),
        Slot(NOON, "中", 12 * 60),
        Slot(EVENING, "晚", 18 * 60 + 30),
        Slot(BEDTIME, "睡前", 21 * 60 + 30)
    )

    fun slot(id: String): Slot? = slots.firstOrNull { it.id == id }

    // ================================================================ 药类

    /**
     * 一类药。
     *
     * ★ 为什么是「点选药类 → 点选药名」，而不是让家属手打药名：
     *   真正填这张表的人多半是老人子女，很多人**不认识那几个药名怎么写**
     *   （阿托伐他汀、氯吡格雷）。让他打一遍，他要么放弃，要么打错。
     *   点选零门槛，而且不会错。
     *
     * ⚠️ [names] 是**常见药名清单，不是用药建议**。界面上必须带「按医嘱」三个字 ——
     *    我们列出药名，只是因为它们写在处方上，不因为我们推荐它们。
     */
    data class MedKind(
        val id: String,
        val label: String,
        /** 一句话说清「吃它是为了什么」。界面要短，所以不写统计数字。 */
        val why: String,
        /** 这一类里最常见的几种，点选即可。 */
        val names: List<String>
    )

    const val OTHER = "other"

    val kinds: List<MedKind> = listOf(
        MedKind(
            "antiplatelet", "抗血小板", "防血栓、防复发",
            listOf("阿司匹林", "氯吡格雷", "替格瑞洛", "双嘧达莫")
        ),
        MedKind(
            "statin", "降脂（他汀）", "稳住血管里的斑块",
            listOf("阿托伐他汀", "瑞舒伐他汀", "辛伐他汀", "普伐他汀")
        ),
        MedKind(
            "bp", "降压药", "把血压降下来",
            listOf("氨氯地平", "缬沙坦", "厄贝沙坦", "美托洛尔", "硝苯地平", "培哚普利")
        ),
        MedKind(
            "sugar", "降糖药", "控血糖",
            listOf("二甲双胍", "格列美脲", "阿卡波糖", "达格列净")
        ),
        MedKind(
            "anticoag", "抗凝药", "房颤引起的卒中吃这个",
            listOf("华法林", "达比加群", "利伐沙班")
        ),
        MedKind(
            OTHER, "其他", "按医生开的填",
            emptyList()
        )
    )

    fun kind(id: String): MedKind? = kinds.firstOrNull { it.id == id }

    // ================================================================ 药单

    /** 一种药，以及它吃在哪些时段。 */
    data class Med(
        val id: String,
        val name: String,
        val kindId: String,
        /** 吃哪些时段。**空 = 还没排，不纳入提醒**（填一半就催，比不催更糟）。 */
        val slots: List<String> = emptyList()
    ) {
        /** 显示名。家属没写具体药名时退回药类名，避免界面上出现空白行。 */
        val label: String
            get() = name.ifBlank { MedPlan.kind(kindId)?.label ?: "药" }
    }

    /** 整张药单。[minutes] 只在家属改过时刻之后才有内容。 */
    data class Plan(
        val meds: List<Med> = emptyList(),
        val minutes: Map<String, Int> = emptyMap()
    )

    val EMPTY = Plan()

    /** 这个时段的时刻（分钟）。家属没改就用默认。 */
    fun minuteOf(plan: Plan, slotId: String): Int =
        plan.minutes[slotId] ?: slot(slotId)?.defaultMinuteOfDay ?: 0

    /** 一张空药单 = 还没人填过。界面据此显示引导，而不是显示一张空表。 */
    fun isEmpty(plan: Plan): Boolean = plan.meds.none { it.slots.isNotEmpty() }

    /** 药单里一共有多少个「格子」（药 × 时段）。 */
    fun doseCount(plan: Plan): Int = plan.meds.sumOf { it.slots.size }

    // ================================================================ 打卡

    /**
     * 打卡的两种状态。
     *
     * ⚠️ 存**英文短码**而不是中文：这个值会落进 care_log.jsonl，
     *    而那份文件家属可能会导出去看。中文在编码上更脆（老设备、被别的软件
     *    转存一次就可能变乱码），短码不会。给人看的中文由 [humanState] 翻。
     */
    const val TAKEN = "taken"
    const val MISSED = "missed"

    /**
     * 一格打卡的稳定键：`药 id : 时段 id`。
     *
     * ⚠️ 它会被写进 [CareEvent.ref]。护理任务的 id（turn / skin / …）里没有冒号，
     *    所以这个键和护理任务**不会撞**，两类记录可以共存在同一个文件里。
     *    这也是刻意选冒号的原因。
     */
    fun doseKey(medId: String, slotId: String): String = medId + ":" + slotId

    fun parseDoseKey(ref: String): Pair<String, String>? {
        val i = ref.indexOf(':')
        if (i <= 0 || i >= ref.length - 1) return null
        return ref.substring(0, i) to ref.substring(i + 1)
    }

    /** 这条记录是不是一格用药打卡。 */
    fun isDoseRef(ref: String): Boolean = parseDoseKey(ref) != null

    fun isTaken(code: String): Boolean = code == TAKEN

    fun humanState(code: String): String = if (isTaken(code)) "已服" else "没吃"

    // ================================================================ 排程

    /** 到点之后先宽限这么久再提醒。 */
    const val GRACE_MINUTES = 30

    /**
     * 超过这么久就不再提醒了。
     *
     * ★ 为什么要有这道「窗口」，而不是一直催到打卡为止：
     *   早上那次药到下午四点还没记，多半是两件事之一 ——
     *   家属早就处理了只是没记，或者这件事已经过去了。
     *   这两种情况下"早上该吃的药"在下午再响一次，得到的都不是行动，是厌烦。
     *   超窗口之后仍然**留在界面上**（护理页会显示「早上的还没记」），
     *   只是不再响 —— 提醒的额度要留给还来得及做的事。
     */
    const val WINDOW_MINUTES = 180

    /** 一个已经到点、还没记的服药格。 */
    data class DueDose(
        val med: Med,
        val slot: Slot,
        val key: String,
        /** 这个时段今天的时刻。 */
        val at: Long,
        /** 已经过点多少分钟。 */
        val lateMinutes: Int
    )

    /**
     * 现在该记哪几格药。
     *
     * [handled] 是**已经记过的格键**（不论记的是「吃过了」还是「没吃」）。
     * 记过就不再催 —— 这个产品里最贵的东西是"被信任"，重复催会一次性花光它。
     *
     * [baseline] 是设备开始值守的时刻。**早于它的时段一律不管**：
     * 设备中午才装上，不该在下午追问"早上那顿吃了吗"—— 那时候它还不在这儿。
     */
    fun dueDoses(
        now: Long,
        plan: Plan,
        handled: Collection<String>,
        baseline: Long
    ): List<DueDose> {
        val out = ArrayList<DueDose>(4)
        for (med in plan.meds) {
            for (sid in med.slots) {
                val key = doseKey(med.id, sid)
                if (key in handled) continue
                val s = slot(sid) ?: continue
                val at = timeToday(now, minuteOf(plan, sid))
                if (at < baseline) continue            // 设备那时还没开始值守
                if (now < at) continue                 // 还没到点
                val late = ((now - at) / 60_000L).toInt()
                if (late < GRACE_MINUTES) continue     // 宽限期内：可能正在喂
                if (late > WINDOW_MINUTES) continue    // 早过了，不在通知里催
                out.add(DueDose(med, s, key, at, late))
            }
        }
        // 拖得最久的排最前：它最接近"已经出问题了"那一端
        out.sortByDescending { it.lateMinutes }
        return out
    }

    /**
     * 今天的服药格子里，已经到点的有几个、记过的有几个。
     * 界面上就是那句「3/5 已记」。**还没到点的格子不计入**，否则一早就显示 0/5。
     */
    data class TodayProgress(val done: Int, val total: Int)

    fun todayProgress(now: Long, plan: Plan, handled: Collection<String>): TodayProgress {
        var done = 0
        var total = 0
        for (med in plan.meds) {
            for (sid in med.slots) {
                if (timeToday(now, minuteOf(plan, sid)) > now) continue
                total++
                if (doseKey(med.id, sid) in handled) done++
            }
        }
        return TodayProgress(done, total)
    }

    // ================================================================ 依从性

    /**
     * 一段时间里的服药记录。
     *
     * ⚠️ **三个数缺一不可，这是刻意的：**
     *   · [expected] 该记多少次（已到点、且在值守期内）
     *   · [logged]   实际记了多少次
     *   · [taken]    记了「吃过了」多少次
     *
     *   只报「记了的里面有多少是按时吃的」会**虚高** ——
     *   一个只记过 3 次、3 次都吃的人，看起来是满分，实际上欠了 32 次记录。
     *   所以 [rate] 用 [expected] 当分母：它是依从率的**下界**，不是估计值。
     */
    data class Adherence(
        val expected: Int,
        val logged: Int,
        val taken: Int
    ) {
        /** 记了但写的「没吃」。 */
        val missed: Int get() = logged - taken

        /** 到点了却没记的格数。**不等于"没吃"** —— 只是没人记。 */
        val notLogged: Int get() = expected - logged

        /** 依从率下界 = 吃过的 / 该记的。null = 这段时间还没有到过任何一个服药时刻。 */
        val rate: Float? get() = if (expected == 0) null else taken.toFloat() / expected

        /** 有没有足够数据说话。样本太小的时候不要报率 —— 那是在制造错觉。 */
        val meaningful: Boolean get() = expected >= 5
    }

    /**
     * 算最近 [days] 天（含今天）的服药记录。
     *
     * 同一格一天之内可以改（先点「吃过了」又改成「没吃」），**以当天最后一条为准**。
     */
    fun adherence(
        events: List<CareEvent>,
        now: Long,
        plan: Plan,
        baseline: Long,
        days: Int = 7
    ): Adherence {
        // 先把用药记录按「格 @ 当天零点」归并，取每天最后一条
        val state = HashMap<String, String>()
        for (e in events.sortedBy { it.ts }) {
            if (e.kind != CareEvent.KIND_MED) continue
            if (!isDoseRef(e.ref)) continue
            state[e.ref + "@" + CareLog.dayStart(e.ts)] = e.detail.ifBlank { TAKEN }
        }

        var expected = 0
        var logged = 0
        var taken = 0
        val todayStart = CareLog.dayStart(now)

        for (d in 0 until days) {
            val dayStart = todayStart - d * 86_400_000L
            for (med in plan.meds) {
                for (sid in med.slots) {
                    val at = dayStart + minuteOf(plan, sid).toLong() * 60_000L
                    if (at < baseline) continue   // 设备那时还没开始值守
                    if (at > now) continue        // 还没到点
                    expected++
                    val v = state[doseKey(med.id, sid) + "@" + dayStart]
                    if (v != null) {
                        logged++
                        if (isTaken(v)) taken++
                    }
                }
            }
        }
        return Adherence(expected, logged, taken)
    }

    /** 「最近 7 天：该记 35 次，记了 28 次，其中 26 次吃过了。」—— 一句话给它家属看。 */
    fun humanAdherence(a: Adherence, days: Int): String = when {
        a.expected == 0 -> "最近 $days 天还没有需要记的药。"
        else -> buildString {
            append("最近 ").append(days).append(" 天：该记 ").append(a.expected).append(" 次")
            append("，记了 ").append(a.logged).append(" 次")
            append("，其中 ").append(a.taken).append(" 次吃过了。")
            if (a.notLogged > 0) {
                append("\n有 ").append(a.notLogged).append(" 次到点了没人记 —— ")
                append("这不等于是没吃，但没法确认。")
            }
        }
    }

    // ================================================================ 时间

    /**
     * 今天 [minuteOfDay] 对应的时刻。
     *
     * 单独抽出来是因为它是排程里唯一和"今天"耦合的地方 ——
     * 把它钉住，[dueDoses] 的其余逻辑就全是纯计算，可以被单测钉死。
     */
    fun timeToday(now: Long, minuteOfDay: Int): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = now
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis + minuteOfDay.toLong() * 60_000L
    }

    /** 24 小时制的「08:00」，给界面上显示时刻用。 */
    fun humanMinute(minuteOfDay: Int): String {
        val h = (minuteOfDay / 60) % 24
        val m = minuteOfDay % 60
        return (if (h < 10) "0" else "") + h + ":" + (if (m < 10) "0" else "") + m
    }

    /**
     * 把一个时刻渲染成「08:00」。
     *
     * 单独写一个而不是让调用方去 `SimpleDateFormat` —— 通知、界面、导出三处都要这个格式，
     * 各写一遍迟早会出现两个不一样的（比如一个补零一个不补）。
     */
    fun humanClock(at: Long): String {
        val c = Calendar.getInstance()
        c.timeInMillis = at
        return humanMinute(c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE))
    }
}
