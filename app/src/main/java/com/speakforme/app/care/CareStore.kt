package com.speakforme.app.care

import android.content.Context
import com.speakforme.app.core.CareEvent
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 护理记录的落盘。
 *
 * ★ 三个刻意的选择：
 *   ① **一个 JSON Lines 文本文件，不是数据库。** 记录量很小（一天几十条），
 *      而且这个文件理论上可以被家属导出去、看得懂、能直接发给人。
 *      引入 SQLite 只会让"数据在哪、能不能拿走"变模糊。
 *   ② **追加写，不重写。** 床边设备随时可能被断电（农村常态），
 *      追加写最多丢了最后一行，重写文件可能整份毁掉。
 *   ③ **全部在后台线程。** 落盘绝不能挡住界面 —— 床边那台设备很可能就是台旧手机，
 *      主线程上多几毫秒的磁盘 IO，老人看到的就是"按了没反应"。
 *
 * ⚠️ 只写应用私有目录（filesDir）：不需要任何存储权限。
 *    要权限才能记一条"翻过身了"，是不合理的。
 */
object CareStore {

    private const val FILE_NAME = "care_log.jsonl"
    private const val PREF = "care"
    private const val K_BASELINE = "baseline"

    /** 超过这个行数就瘦身，只留下最近 [KEEP] 行。 */
    private const val PRUNE_AT = 2000
    private const val KEEP = 1500

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "care-store").apply { isDaemon = true }
    }

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    // ------------------------------------------------------------------ 基准时刻

    /**
     * 「这台设备开始值守的时刻」。
     *
     * 🔴 存在的理由：**第一次装上时不能立刻喊"你两小时没翻身了"。**
     *    那时候根本没有任何记录，这句提醒是一句假话 —— 而假警报的代价是
     *    家属从此不再相信这个提醒。所以从设备开始值守起算，间隔到了才提醒。
     */
    fun baseline(ctx: Context): Long {
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val v = sp.getLong(K_BASELINE, 0L)
        if (v > 0L) return v
        val now = System.currentTimeMillis()
        sp.edit().putLong(K_BASELINE, now).apply()
        return now
    }

    /** 重置基准（换病人 / 重新开始一趟照护时用）。 */
    fun resetBaseline(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putLong(K_BASELINE, System.currentTimeMillis()).apply()
    }

    // ------------------------------------------------------------------ 写

    /** 追加一条。**不阻塞调用方** —— 界面和收敛流程都不该等磁盘。 */
    fun append(ctx: Context, e: CareEvent) {
        val app = ctx.applicationContext
        try {
            io.execute { appendBlocking(app, e) }
        } catch (_: Throwable) {
            // 线程池都起不来就同步写一次，总比把这条记录丢了强
            appendBlocking(app, e)
        }
    }

    /** 同步追加。只给单元测试和需要立刻落盘的场景用。 */
    @Synchronized
    fun appendBlocking(ctx: Context, e: CareEvent) {
        try {
            file(ctx).appendText(toJson(e).toString() + "\n", Charsets.UTF_8)
            maybePrune(ctx)
        } catch (_: Throwable) {
            // 记录写不进去不该让产品崩 —— 床边设备正在干活
        }
    }

    private fun toJson(e: CareEvent): JSONObject = JSONObject().apply {
        put("ts", e.ts)
        put("kind", e.kind)
        put("ref", e.ref)
        put("title", e.title)
        put("detail", e.detail)
    }

    private fun maybePrune(ctx: Context) {
        try {
            val f = file(ctx)
            if (f.length() < 64 * 1024) return // 文件不大就别扫了
            val lines = f.readLines(Charsets.UTF_8)
            if (lines.size <= PRUNE_AT) return
            f.writeText(lines.takeLast(KEEP).joinToString("\n") + "\n", Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 读

    /**
     * 读最近 [limit] 条，**按时间倒序**（最新的在最前）。
     *
     * 调用方请在 IO 线程调 —— 这里会读整个文件。
     */
    fun read(ctx: Context, limit: Int = 500): List<CareEvent> {
        val all = readAll(ctx)
        return all.takeLast(limit).asReversed()
    }

    /** 全部记录，按时间正序。跨天统计 [com.speakforme.app.core.CareLog.lastDone] 要用它。 */
    fun readAll(ctx: Context): List<CareEvent> {
        val out = ArrayList<CareEvent>()
        try {
            val f = file(ctx)
            if (!f.exists()) return out
            for (line in f.readLines(Charsets.UTF_8)) {
                if (line.isBlank()) continue
                val e = fromJson(line)
                if (e != null) out.add(e)
            }
        } catch (_: Throwable) {
        }
        out.sortBy { it.ts }
        return out
    }

    /**
     * 解析一行。**坏行直接跳过，不抛异常** ——
     * 一次断电可能让最后一行只剩半句，那不该导致整份记录读不出来。
     */
    private fun fromJson(line: String): CareEvent? = try {
        val o = JSONObject(line)
        CareEvent(
            ts = o.optLong("ts", 0L),
            kind = o.optString("kind", ""),
            ref = o.optString("ref", ""),
            title = o.optString("title", ""),
            detail = o.optString("detail", "")
        ).takeIf { it.ts > 0L && it.kind.isNotBlank() }
    } catch (_: Throwable) {
        null
    }

    /** 清空记录（测试 / 换人用）。 */
    @Synchronized
    fun clear(ctx: Context) {
        try {
            file(ctx).delete()
        } catch (_: Throwable) {
        }
        resetBaseline(ctx)
    }
}
