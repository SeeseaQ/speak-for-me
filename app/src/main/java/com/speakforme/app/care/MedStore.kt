package com.speakforme.app.care

import android.content.Context
import com.speakforme.app.core.MedPlan
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 药单的落盘。
 *
 * ★ 和 [CareStore]（护理记录）刻意分成两个文件，因为**写的方式根本不同**：
 *
 *   · `care_log.jsonl` 是**只追加**的流水 —— 床边随时可能断电，
 *     追加写最多丢最后一行，重写可能整份毁掉。所以那边永远是 appendText。
 *   · `med_plan.json` 是**覆写**的配置 —— 家属改一次药单要整体替换。
 *     这里没有"追加"这回事，所以改用**先写临时文件再改名**：
 *     rename 之前旧文件一直完好，断电最多丢掉这次修改，不会丢掉整张药单。
 *
 *   把两种写法的文件混在一起，迟早有人会对着流水做覆写。
 *
 * ⚠️ 同样只写应用私有目录（filesDir），不需要任何存储权限 ——
 *    「记一下今天吃没吃药」要用户授权存储，是不合理的。
 * ⚠️ 同样**全在调用方的 IO 线程**上跑，这里不做异步包装：
 *    药单页面一年打开不了几次，为它再养一个线程池不划算。
 */
object MedStore {

    private const val FILE_NAME = "med_plan.json"
    private const val VERSION = 1

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    // ------------------------------------------------------------------ 读

    /**
     * 读药单。**任何异常、任何坏字段都退回空药单，不抛异常。**
     *
     * 理由：这是床边设备。药单读不出来，产品应该降级成"没填药单"
     * （界面上显示引导），而不是崩在启动路径上 —— 那会让家属连
     * "问老人今天想干什么"这个最基本的功能都用不了。
     */
    fun load(ctx: Context): MedPlan.Plan {
        try {
            val f = file(ctx)
            if (!f.exists()) return MedPlan.EMPTY
            val o = JSONObject(f.readText(Charsets.UTF_8))

            val meds = ArrayList<MedPlan.Med>()
            val arr = o.optJSONArray("meds")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val id = m.optString("id", "")
                    if (id.isBlank()) continue

                    val slotArr = m.optJSONArray("slots")
                    val sids = ArrayList<String>(slotArr?.length() ?: 0)
                    if (slotArr != null) {
                        for (j in 0 until slotArr.length()) {
                            val sid = slotArr.optString(j, "")
                            // 认不出的时段直接丢掉：宁可少排一格，
                            // 也不要拿一个不存在的时段去算时刻
                            if (MedPlan.slot(sid) != null) sids.add(sid)
                        }
                    }

                    val kindRaw = m.optString("kind", MedPlan.OTHER)
                    meds.add(
                        MedPlan.Med(
                            id = id,
                            name = m.optString("name", ""),
                            kindId = if (MedPlan.kind(kindRaw) != null) kindRaw else MedPlan.OTHER,
                            slots = sids
                        )
                    )
                }
            }

            val minutes = HashMap<String, Int>()
            val mo = o.optJSONObject("minutes")
            if (mo != null) {
                for (s in MedPlan.slots) {
                    if (!mo.has(s.id)) continue
                    val v = mo.optInt(s.id, s.defaultMinuteOfDay)
                    if (v in 0 until 24 * 60) minutes[s.id] = v
                }
            }

            return MedPlan.Plan(meds = meds, minutes = minutes)
        } catch (_: Throwable) {
            return MedPlan.EMPTY
        }
    }

    // ------------------------------------------------------------------ 写

    /**
     * 存药单。**覆写，但走临时文件 + 改名。**
     *
     * 返回 true 表示落地成功 —— 调用方据此决定要不要提示"已保存"。
     * 返回 false 而不是抛异常：保存失败时界面该说人话（"没存上，再试一次"），
     * 而不是白屏。
     */
    fun save(ctx: Context, plan: MedPlan.Plan): Boolean {
        val text = try {
            encode(plan).toString()
        } catch (_: Throwable) {
            return false
        }
        return try {
            val dst = file(ctx)
            val tmp = File(ctx.filesDir, FILE_NAME + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)

            // 目标文件存在时必须先删 —— 某些文件系统上 renameTo 覆盖不了已有文件。
            // 删失败就直接写目标文件（丢了临时文件的好处，但保住数据）。
            if (dst.exists() && !dst.delete()) {
                dst.writeText(text, Charsets.UTF_8)
                tmp.delete()
                return true
            }
            if (tmp.renameTo(dst)) {
                true
            } else {
                dst.writeText(text, Charsets.UTF_8)
                tmp.delete()
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun encode(plan: MedPlan.Plan): JSONObject {
        val o = JSONObject()
        o.put("version", VERSION)

        // 四个时段的时刻**总是全部写下**，即使家属没改过。
        // 只存"改过的"看起来省事，但那样一旦以后改了默认值，
        // 老设备的实际服药时刻会跟着默认值悄悄漂移。
        val mo = JSONObject()
        for (s in MedPlan.slots) {
            mo.put(s.id, plan.minutes[s.id] ?: s.defaultMinuteOfDay)
        }
        o.put("minutes", mo)

        val arr = JSONArray()
        for (m in plan.meds) {
            val j = JSONObject()
            j.put("id", m.id)
            j.put("name", m.name)
            j.put("kind", m.kindId)
            j.put("slots", JSONArray(m.slots))
            arr.put(j)
        }
        o.put("meds", arr)
        return o
    }

    /** 清掉药单（换人 / 重新开始）。**不动护理记录** —— 那是另一个文件。 */
    fun clear(ctx: Context) {
        try {
            file(ctx).delete()
            File(ctx.filesDir, FILE_NAME + ".tmp").delete()
        } catch (_: Throwable) {
        }
    }

    /**
     * 单线程串行写。
     *
     * ★ 为什么药单是「改一下就存」而不是「点保存才存」：
     *   录入页上没有「保存」这个动作 —— 家属改一格就落一次盘。
     *   因为「改了但忘了保存，退出后全没了」是这个页面上最容易发生、
     *   也最难被发现的错（页面看起来完全正常）。取消保存按钮，这个错就不可能发生。
     *
     * ⚠️ 必须是**单线程**：连续点几下格子会连发几次写，
     *    多线程下后一次的写盘可能先落地，结果存下来的是中间那个状态。
     *    这个 bug 只在"点得快"的时候出现，平时测不出来。
     */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "med-store").apply { isDaemon = true }
    }

    fun saveAsync(ctx: Context, plan: MedPlan.Plan) {
        val app = ctx.applicationContext
        try {
            io.execute { save(app, plan) }
        } catch (_: Throwable) {
            save(app, plan)
        }
    }

    /**
     * 给新加的药一个不重复的 id：`m` + 现有最大编号 + 1。
     *
     * ⚠️ **不能用时间戳当 id。** 家属连点两次"加一种药"可能落在同一毫秒里，
     *    两个 id 撞了之后，两格的打卡会互相覆盖 —— 而界面上看起来完全正常。
     */
    fun nextId(plan: MedPlan.Plan): String {
        var max = 0
        for (m in plan.meds) {
            val n = m.id.removePrefix("m").toIntOrNull() ?: continue
            if (n > max) max = n
        }
        return "m" + (max + 1)
    }
}
