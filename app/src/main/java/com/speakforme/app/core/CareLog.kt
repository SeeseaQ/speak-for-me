package com.speakforme.app.core

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 一条本地记录。
 *
 * ★ 为什么叫"记录"而不叫"日志"：**官方护理规范本来就要求家属做这件事。**
 *   《中国医药报》/ 北京市卫健委明确要求记录"翻身时间、饮食量、伤口变化"。
 *   现在家属靠脑子记、靠纸记 —— 而设备本来就在记录"几点几分、他说了什么"。
 *   我们只是把已经存在的数据顺手排成护理记录，没有新增任何负担。
 *
 * ⚠️ **全在设备本地，不联网、不上传、不要账号。**
 *    这不是省事，是必须：农村断网要能用；而且"我家里老人的健康数据在谁的服务器上"
 *    这个问题，在家里比在云上更安全。
 */
data class CareEvent(
    /** 毫秒时间戳。 */
    val ts: Long,
    /** 见 [KIND_NEED] / [KIND_DONE] / [KIND_ALERT]。 */
    val kind: String,
    /**
     * 稳定 ID，用来做统计和关联 —— **不要用 title 当键**。
     * [KIND_DONE] 时是护理任务 id（turn / skin / …）；[KIND_NEED] 时是需求 id（N01 / …）。
     */
    val ref: String,
    /** 给人看的一行标题。 */
    val title: String,
    /** 补充说明。可以空。 */
    val detail: String = ""
) {
    companion object {
        /** 病人说出来的一件事。 */
        const val KIND_NEED = "need"

        /** 家属完成的护理动作。 */
        const val KIND_DONE = "done"

        /** 系统发出的提醒。 */
        const val KIND_ALERT = "alert"

        /**
         * 一格用药打卡（见 [MedPlan]）。
         *
         * ★ 为什么用药**另立一种类型**，而不是复用 [KIND_DONE]：
         *   两者在统计上的读法根本不同 ——
         *   护理动作看「最近一次是什么时候」（翻身、查皮肤要算间隔），
         *   用药看「今天这一格记了没」（一天一格，跨天要归零重来）。
         *   共用一个类型，两张报表里至少有一张是错的。
         *
         * ⚠️ 但**落进同一个文件**（care_log.jsonl），这是刻意的：
         *   家属导出的那一条时间线里，「他 8 点说头晕」和「他早上的药没记」
         *   挨在一起才有意义。分两个文件，这个关联就没了。
         */
        const val KIND_MED = "med"

        /**
         * 一格情绪记录（见 [MoodPlan]）。
         *
         * ★ 为什么也另立一种类型，不复用 [KIND_MOOD] 之外的任何一种：
         *   读法完全不同 —— 护理动作看"最近一次是什么时候"，
         *   用药看"今天这一格记了没"，**情绪看的是"这十几天里哪几天不一样"**。
         *   三种时间尺度，共用一个类型一定有一张报表是错的。
         *
         * 🔴 而它最特殊的一点：**这是唯一一条记录"人"而不是记录"身体"的数据。**
         *    前两种记的是"做了什么事"，这一种记的是"他看起来怎么样"——
         *    所以它的措辞纪律比其它两个都严（见 MoodPlan 的四条红线）。
         *
         * ⚠️ 同样落进同一个文件（care_log.jsonl）：家属导出的那条时间线上，
         *    「他 8 点说头晕」和「这几天他都不太理人」挨在一起才有意义。
         */
        const val KIND_MOOD = "mood"
    }
}

/** 记录的读取与汇总。纯 Kotlin，不碰文件系统 —— 落盘在 care/CareStore.kt。 */
object CareLog {

    private val dayFmt = SimpleDateFormat("MM-dd", Locale.CHINA)
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.CHINA)

    fun dayStart(now: Long): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = now
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    fun isToday(ts: Long, now: Long): Boolean =
        ts >= dayStart(now) && ts < dayStart(now) + 24L * 3600_000L

    fun today(events: List<CareEvent>, now: Long): List<CareEvent> =
        events.filter { isToday(it.ts, now) }.sortedByDescending { it.ts }

    /** 每条任务最近一次完成的时间。传给它的是**全部**记录，不只是今天的 —— 跨天也要算。 */
    fun lastDone(events: List<CareEvent>): Map<String, Long> {
        val m = HashMap<String, Long>()
        for (e in events) {
            if (e.kind != CareEvent.KIND_DONE) continue
            val cur = m[e.ref]
            if (cur == null || e.ts > cur) m[e.ref] = e.ts
        }
        return m
    }

    fun kindCount(events: List<CareEvent>, kind: String): Int =
        events.count { it.kind == kind }

    /** 按 ref 聚合计数，返回"从多到少"的（标题, 次数）。 */
    fun tally(events: List<CareEvent>, kind: String): List<Pair<String, Int>> {
        val byRef = LinkedHashMap<String, Pair<String, Int>>()
        for (e in events) {
            if (e.kind != kind) continue
            val cur = byRef[e.ref]
            byRef[e.ref] = if (cur == null) e.title to 1 else cur.first to cur.second + 1
        }
        return byRef.values.sortedByDescending { it.second }
    }

    /**
     * 今日概览。**这是产品"看见了什么"的证据** ——
     * 复诊时家属能说出"这周他说了三次疼"，而不是"好像说过"。
     *
     * [extraLine] 是外面拼好递进来的一行（现在是用药统计，见 [MedLog.todayLine]）。
     * 用药单独走这个口子，而不是在 [tally] 里加一族 ——
     * 因为用药的读法是"几格记了/共几格"，跟"某件事发生了几次"不是一个形状。
     */
    fun summary(
        events: List<CareEvent>,
        now: Long,
        elderName: String,
        extraLine: String? = null
    ): String {
        val td = today(events, now)
        if (td.isEmpty() && extraLine.isNullOrBlank()) return "今天还没有记录。"

        val sb = StringBuilder()
        sb.append("今日（").append(dayFmt.format(Date(now))).append("）")

        val done = tally(td, CareEvent.KIND_DONE)
        if (done.isNotEmpty()) {
            sb.append("\n护理　").append(
                done.joinToString(" · ") { "${it.first} ${it.second} 次" }
            )
        }

        val need = tally(td, CareEvent.KIND_NEED)
        if (need.isNotEmpty()) {
            sb.append("\n").append(elderName.ifBlank { "他" }).append("说过　").append(
                need.joinToString(" · ") { "${it.first} ${it.second} 次" }
            )
        }

        val alert = kindCount(td, CareEvent.KIND_ALERT)
        if (alert > 0) sb.append("\n提醒　发出 $alert 次")

        if (!extraLine.isNullOrBlank()) sb.append("\n").append(extraLine)

        return sb.toString()
    }

    /** 记录列表里的一行：「14:32  翻身」+ 右侧的补充说明。 */
    fun line(e: CareEvent): String = timeFmt.format(Date(e.ts)) + "　" + e.title

    /**
     * 导出成一段可以发出去的纯文本（本地生成，不联网）。
     *
     * [extraLine] 见 [summary]；[lineOf] 是时间线每一行的渲染方式 ——
     * 默认就是 [line]。用药记录要多带一个「已服 / 没吃」后缀（[MedLog.humanLine]），
     * 但那个后缀的定义在 MedPlan 里，让 [CareLog] 去认识它会把 core 包绕成环，
     * 所以改成由调用方把渲染方式递进来。
     */
    fun exportText(
        events: List<CareEvent>,
        now: Long,
        elderName: String,
        limit: Int = 60,
        extraLine: String? = null,
        lineOf: (CareEvent) -> String = { line(it) }
    ): String {
        val sb = StringBuilder()
        sb.append(elderName.ifBlank { "老人" }).append(" 的护理记录\n")
        sb.append(summary(events, now, elderName, extraLine)).append("\n\n")
        val list = today(events, now).take(limit)
        if (list.isEmpty()) return sb.toString()
        sb.append("时间线\n")
        for (e in list) {
            sb.append(lineOf(e))
            if (e.detail.isNotBlank() && e.kind != CareEvent.KIND_MED) {
                sb.append("　").append(e.detail)
            }
            sb.append('\n')
        }
        return sb.toString()
    }
}
