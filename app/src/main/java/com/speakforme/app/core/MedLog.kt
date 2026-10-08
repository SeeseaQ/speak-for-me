package com.speakforme.app.core

/**
 * 用药记录的读取与汇总。
 *
 * ★ 为什么单独一个文件，不复用 [CareLog]：
 *   [CareLog] 处理的是**一条时间线**（他说了什么、家属做了什么），
 *   这里处理的是**一张矩阵**（几种药 × 几个时段 × 最近几天）。
 *   两者的读取方式不同：时间线只要按时间排，矩阵要按「格 + 天」归并。
 *   混在一起，两边都会长出对方不需要的分支。
 *
 * ⚠️ 和 [CareLog] 一样：**只读不写**。落盘在 care/CareStore.kt，
 *    药单本身在 care/MedStore.kt。
 */
object MedLog {

    /**
     * 今天的打卡状态：格键 → [MedPlan.TAKEN] / [MedPlan.MISSED]。
     *
     * ★ **同一天同一格取最后一条**，不是第一条。理由：
     *   家属点错了要能改。「阿司匹林 · 早」先点成「吃过了」，
     *   发现记错（是另一顿）再点「没吃」—— 如果取第一条，他改不动，
     *   而一个改不动的记录工具，人会直接不记了。
     *
     * 传入的 [events] 顺序不保证，这里自己排一次 —— 依赖调用方的顺序，
     * 迟早会有一处传进来是倒序的。
     */
    fun handledToday(events: List<CareEvent>, now: Long): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        val today = events
            .filter { it.kind == CareEvent.KIND_MED && MedPlan.isDoseRef(it.ref) && CareLog.isToday(it.ts, now) }
            .sortedBy { it.ts }
        for (e in today) m[e.ref] = e.detail.ifBlank { MedPlan.TAKEN }
        return m
    }

    /**
     * 找一格里最后一次记录（不限今天）。
     * [MedPlan.adherence] 自己按天归并，不走这里 —— 这里给别处偶尔要用的时候用。
     */
    fun lastOf(events: List<CareEvent>, key: String): CareEvent? =
        events.filter { it.kind == CareEvent.KIND_MED && it.ref == key }.maxByOrNull { it.ts }

    /**
     * 今天有哪些格子**到点了、但没人记**。
     *
     * ⚠️ 和 [MedPlan.dueDoses] 的区别很重要：
     *   [MedPlan.dueDoses] 是「现在该发通知的」—— 带 30 分钟宽限、3 小时窗口；
     *   这里是「界面上该显示成待办的」—— **不带窗口**，只要今天到点了没记就列出来。
     *   所以早上漏掉的那顿，下午它不会响，但护理页上仍然看得见。
     *   该响的和该显示的，本来就是两件事。
     */
    fun missedToday(
        now: Long,
        plan: MedPlan.Plan,
        handled: Collection<String>,
        baseline: Long
    ): List<MedPlan.DueDose> {
        val out = ArrayList<MedPlan.DueDose>()
        for (med in plan.meds) {
            for (sid in med.slots) {
                val key = MedPlan.doseKey(med.id, sid)
                if (key in handled) continue
                val s = MedPlan.slot(sid) ?: continue
                val at = MedPlan.timeToday(now, MedPlan.minuteOf(plan, sid))
                if (at < baseline) continue
                if (now < at) continue
                val late = ((now - at) / 60_000L).toInt()
                out.add(MedPlan.DueDose(med, s, key, at, late))
            }
        }
        out.sortByDescending { it.lateMinutes }
        return out
    }

    /** 一格在界面上的一行标题：「阿司匹林 · 早」。 */
    fun label(med: MedPlan.Med, slot: MedPlan.Slot): String = med.label + " · " + slot.label

    /**
     * 今日用药那一行字：「今天 3/5 已记　·　2 次吃过了」。
     * 空药单返回空串 —— 界面据此决定显示引导而不是显示 0/0。
     */
    fun todayLine(now: Long, plan: MedPlan.Plan, handled: Map<String, String>): String {
        if (MedPlan.isEmpty(plan)) return ""
        val p = MedPlan.todayProgress(now, plan, handled.keys)
        if (p.total == 0) return "今天的药还没到点。"
        val taken = handled.values.count { MedPlan.isTaken(it) }
        return "今天 " + p.done + "/" + p.total + " 已记" + if (taken > 0) "　·　" + taken + " 次吃过了" else ""
    }

    /**
     * 记录列表里那一行用的话：「08:10　阿司匹林 · 早　已服」。
     *
     * 用药记录和护理记录的 [CareLog.line] 长得一样，只多一个状态后缀 ——
     * 因为「今天」那一栏是把两件事混在一条时间线上排的，
     * 那正是我们想要的：能看见「他 8 点说头晕」和「他早上的药没记」挨在一起。
     */
    fun humanLine(e: CareEvent): String =
        CareLog.line(e) + "　" + MedPlan.humanState(e.detail.ifBlank { MedPlan.TAKEN })
}
