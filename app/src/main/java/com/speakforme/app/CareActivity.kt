package com.speakforme.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.speakforme.app.care.CareNotifier
import com.speakforme.app.care.CareStore
import com.speakforme.app.care.MedStore
import com.speakforme.app.core.CareEvent
import com.speakforme.app.core.CareLog
import com.speakforme.app.core.CarePlan
import com.speakforme.app.core.MedLog
import com.speakforme.app.core.MedPlan
import com.speakforme.app.core.MoodPlan
import com.speakforme.app.databinding.ActivityCareBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 护理记录页 —— **只给家属 / 护工看，老人屏上永远没有这一页。**
 *
 * ★ 这一页解决的是哪件事：
 *   产品原来只有半个闭环 —— 老人说出一句话，发出去，然后**就没了**。
 *   而护理侧真正的问题从来不是"不知道要翻身"，是**没有人按时记得**。
 *   官方护理规范要求家属记录"翻身时间、饮食量、伤口变化"，但家属没有工具，
 *   只能靠脑子记 —— 而脑子的可靠性，在连续熬夜的第 40 天开始崩。
 *
 * ★ 这一页和表达线的关系（护城河就在这里）：
 *   单纯一个定时提醒没有壁垒，手机自带闹钟就能做。
 *   但「**他说身上疼 ⇒ 提示去查皮肤**」不是闹钟能做的 ——
 *   这句话把"病人主动表达"和"护理动作"连起来了，
 *   而它成立的依据是临床常识：卧床者说疼，第一嫌疑是压疮。
 *
 * ⚠️ 三条纪律：
 *   ① **不做诊断。** 这一页只说"该做什么动作"，不说"是什么病"。
 *   ② **不催。** 逾期只如实写"超时 X 小时"，不闪、不响个没完（和病人屏同一条纪律）。
 *   ③ **不联网。** 记录只写在本机 filesDir，不需要任何存储权限。
 */
class CareActivity : AppCompatActivity() {

    private lateinit var b: ActivityCareBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var events: List<CareEvent> = emptyList()
    private var dueList: List<CarePlan.DueTask> = emptyList()
    private var nowIndex = 0

    /** 家属填的药单。和 [events] 一起在 [reload] 里读，都在 IO 线程上。 */
    private var medPlan: MedPlan.Plan = MedPlan.EMPTY

    /** 缓存下来，避免在渲染时去读 SharedPreferences（那是磁盘 IO，不该在主线程）。 */
    private var baselineTs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCareBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnDone.setOnClickListener { markDone() }
        b.btnSkip.setOnClickListener {
            if (dueList.isNotEmpty()) {
                nowIndex = (nowIndex + 1) % dueList.size
                renderNow()
            }
        }
        b.btnEditMeds.setOnClickListener { openMedEditor() }
        b.btnCopy.setOnClickListener { copyRecord() }
        b.btnReset.setOnClickListener { confirmReset() }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ================================================================= 数据

    private fun reload() {
        scope.launch {
            val all = withContext(Dispatchers.IO) { CareStore.readAll(applicationContext) }
            val baseline = withContext(Dispatchers.IO) { CareStore.baseline(applicationContext) }
            val plan = withContext(Dispatchers.IO) { MedStore.load(applicationContext) }
            events = all
            baselineTs = baseline
            medPlan = plan
            val now = System.currentTimeMillis()
            val lastDone = CareLog.lastDone(all)
            dueList = CarePlan.dueTasks(now, lastDone, baseline).filter { it.isOverdue }
            if (nowIndex >= dueList.size) nowIndex = 0
            renderNow()
            renderMeds(now)
            renderMood(now)
            renderPending()
            renderTasks(lastDone)
            renderToday(now)
        }
    }

    private fun openMedEditor() {
        try {
            startActivity(Intent(this, MedEditActivity::class.java))
        } catch (_: Throwable) {
            toast("打不开药单页")
        }
    }

    // ================================================================= 一、现在该做

    private fun renderNow() {
        val now = System.currentTimeMillis()
        val lastDone = CareLog.lastDone(events)

        if (dueList.isEmpty()) {
            // 没有逾期的 —— 告诉他下一条什么时候到，而不是空着。
            // 空着一块大卡片，人会以为功能坏了。
            val all = CarePlan.dueTasks(now, lastDone, baselineTs)
            val next = all.maxByOrNull { it.overdueMinutes }
            if (next == null) {
                b.tvNowTitle.text = "暂无定时任务"
                b.tvNowMeta.text = ""
                b.tvNowDetail.text = "任务表里其余几项都是按需的。"
            } else {
                val wait = -next.overdueMinutes
                b.tvNowTitle.text = "眼下不用做什么"
                b.tvNowMeta.text = "下一次「${next.task.title}」还有 ${CarePlan.humanOverdue(wait)}"
                b.tvNowDetail.text = next.task.detail
            }
            b.btnDone.visibility = View.GONE
            b.btnSkip.visibility = View.GONE
            b.cardNow.visibility = View.VISIBLE
            return
        }

        val d = dueList[nowIndex.coerceIn(0, dueList.size - 1)]
        b.tvNowTitle.text = d.task.title
        b.tvNowMeta.text = buildString {
            append("超时 ").append(CarePlan.humanOverdue(d.overdueMinutes))
            append("　·　")
            append(CarePlan.humanInterval(CarePlan.intervalMinutes(d.task, CarePlan.isNight(now))))
            if (dueList.size > 1) append("　·　第 ${nowIndex + 1}/${dueList.size} 项")
        }
        b.tvNowDetail.text = d.task.detail
        b.btnDone.visibility = View.VISIBLE
        b.btnSkip.visibility = if (dueList.size > 1) View.VISIBLE else View.GONE
    }

    private fun markDone() {
        val d = dueList.getOrNull(nowIndex) ?: return
        CareStore.append(
            this,
            CareEvent(
                ts = System.currentTimeMillis(),
                kind = CareEvent.KIND_DONE,
                ref = d.task.id,
                title = d.task.title,
                detail = ""
            )
        )
        CareNotifier.cancelDue(this)
        toast("记下了：${d.task.title}")
        nowIndex = 0
        reload()
    }

    // ================================================================= 二、今天的药

    /**
     * 药单区块。
     *
     * ★ 和别的区块有一个刻意的不同：**今天已经记过的格子照样列出来**，
     *   而且两个按钮一直在。理由见 [addMedRow]。
     *
     * ★ 只列「今天已经到点」的格子。一早把一整天的格子铺出来，
     *   家属会看到一个永远清不完的清单 —— 而清单一旦清不完，人就不看了。
     */
    private fun renderMeds(now: Long) {
        val plan = medPlan

        if (MedPlan.isEmpty(plan)) {
            b.tvMedLine.visibility = View.GONE
            b.listMeds.removeAllViews()
            b.tvMedHint.visibility = View.VISIBLE
            b.tvMedHint.text = "还没填药单。\n" +
                "照处方填一次就行 —— 点药类、点吃哪几个时段，不用打字。" +
                "填好之后到点会自动提醒，点一下就是记录。"
            b.btnEditMeds.text = "填药单"
            return
        }

        val handled = MedLog.handledToday(events, now)
        b.tvMedHint.visibility = View.GONE
        b.tvMedLine.visibility = View.VISIBLE
        b.tvMedLine.text = MedLog.todayLine(now, plan, handled)
        b.btnEditMeds.text = "改药单"

        val host = b.listMeds
        host.removeAllViews()

        val cells = ArrayList<Pair<MedPlan.DueDose, String?>>()
        for (med in plan.meds) {
            for (sid in med.slots) {
                val s = MedPlan.slot(sid) ?: continue
                val at = MedPlan.timeToday(now, MedPlan.minuteOf(plan, sid))
                // 基准时刻之前的那顿不管 —— 设备那时还不在这儿（和定时提醒同一个理由）
                if (at < baselineTs || at > now) continue
                val key = MedPlan.doseKey(med.id, sid)
                val d = MedPlan.DueDose(med, s, key, at, ((now - at) / 60_000L).toInt())
                cells.add(d to handled[key])
            }
        }
        cells.sortBy { it.first.at }

        if (cells.isEmpty()) {
            host.addView(hintRow("到点了就会出现在这里 —— 点一下就是记录。"))
            CareNotifier.cancelMed(this)
            return
        }

        for ((d, state) in cells) addMedRow(host, d, state)

        // 全部记完就把通知撤掉 —— 提醒比状态晚一步消失，人就会开始忽略它
        if (cells.none { it.second == null }) CareNotifier.cancelMed(this)
    }

    /**
     * 一格药。
     *
     * ★ 为什么是**两个明确的按钮**（「吃过了」/「没吃」），而不是一个勾选框或一个「打卡」：
     *   老年人 eHealth 研究里，低技术素养者最大的障碍是「**怕按错**」
     *   （见 CARE_RESEARCH.md §五）。一个勾选框的问题是「再点一下会发生什么」
     *   是藏起来的 —— 这两个按钮把两种状态都摆在明面上：点哪个就是哪个，
     *   点错了再点另一个。这不是审美选择，是可用性要求。
     *   同理这里**没有「保存」这一步**，点一下就已经落盘。
     *
     * ★ 已记的那一格**不隐藏**，因为要能改。它只是把按钮的选中态显示出来。
     */
    private fun addMedRow(host: LinearLayout, d: MedPlan.DueDose, state: String?) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        card.addView(
            TextView(this).apply {
                text = MedLog.label(d.med, d.slot)
                setTextColor(ContextCompat.getColor(this@CareActivity, R.color.text))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            }
        )

        card.addView(
            TextView(this).apply {
                text = buildString {
                    append("该 ").append(MedPlan.humanClock(d.at))
                    when {
                        state != null ->
                            append("　·　已记：").append(MedPlan.humanState(state))
                        d.lateMinutes > 0 ->
                            append("　·　超时 ").append(CarePlan.humanOverdue(d.lateMinutes))
                        else -> append("　·　刚到点")
                    }
                }
                setTextColor(ContextCompat.getColor(this@CareActivity, R.color.text_dim))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
        )

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val mk: (String, Boolean, String, Boolean) -> TextView =
            { label, selected, code, gap ->
                TextView(this).apply {
                    text = if (selected) "✓ $label" else label
                    gravity = android.view.Gravity.CENTER
                    setBackgroundResource(
                        if (selected) R.drawable.bg_cell_on else R.drawable.bg_cell
                    )
                    setTextColor(
                        ContextCompat.getColor(
                            this@CareActivity,
                            if (selected) R.color.accent else R.color.text_dim
                        )
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                        if (gap) marginEnd = dp(6)
                    }
                    setOnClickListener { markMed(d, code) }
                }
            }

        row.addView(mk("吃过了", state != null && MedPlan.isTaken(state), MedPlan.TAKEN, true))
        row.addView(mk("没吃", state != null && !MedPlan.isTaken(state), MedPlan.MISSED, false))
        card.addView(row)

        host.addView(card)
    }

    /**
     * 记一格药。
     *
     * ★ 「吃过了」和「没吃」**都写一条记录**，这一点是刻意的：
     *   只记「吃了」的话，「没记」就同时代表「没吃」和「忘了记」——
     *   而实际情况里后者多得多。把「没吃」也变成一次明确的动作，
     *   日报里的分母才不是猜出来的（见 [MedPlan.Adherence] 的「依从率下界」）。
     *
     * ⚠️ 同一格同一天可以重复记，取最后一条 —— 家属点错了要能改（[MedLog.handledToday]）。
     */
    private fun markMed(d: MedPlan.DueDose, code: String) {
        CareStore.append(
            this,
            CareEvent(
                ts = System.currentTimeMillis(),
                kind = CareEvent.KIND_MED,
                ref = d.key,
                title = MedLog.label(d.med, d.slot),
                detail = code
            )
        )
        toast("记下了：" + MedLog.label(d.med, d.slot) + "　" + MedPlan.humanState(code))
        reload()
    }

    // ================================================================= 二·五、他今天怎么样

    /**
     * 情绪区块。
     *
     * ★ 它和这一页其它所有区块有一个根本区别：
     *   别处记的是**身体**（翻身、皮肤、吃药），这里记的是**人**。
     *   所以它的措辞纪律严得多 —— 四条红线写在 [MoodPlan] 的类注释里，
     *   并且每一条都有对应的单测钉着。
     *
     * ★ 为什么在护理页，而不是另开一页：
     *   家属会来这一页（因为药和翻身在这儿），把情绪放这儿等于
     *   **让他顺手记一笔**；另开一页等于要求他专门去记 ——
     *   而"专门去做一件没有即时回报的事"，是绝大多数家属不会做的。
     *
     * ★ 为什么是「和前几天比」而不是「今天心情几分」：
     *   单点自评对失语者家属没有意义（今天差可能是昨晚没睡好）；
     *   要看的是**一段时间里的偏移**。所以三个档位全部是相对表述。
     */
    private fun renderMood(now: Long) {
        val dayStart = CareLog.dayStart(now)
        val todayState = MoodPlan.stateOf(events, dayStart)

        // 顶行：今天记的是哪一档。没记就明说没记 ——
        // 🔴 不能说成「和平时一样」，那是在替家属填一个他没给的答案（红线 ④）
        b.tvMoodLine.text = buildString {
            append("今天：")
            append(MoodPlan.todayLabel(events, now) ?: "还没记")
        }

        val host = b.listMood
        host.removeAllViews()

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for ((i, lv) in MoodPlan.levels.withIndex()) {
            val selected = todayState == lv.id
            val cell = TextView(this).apply {
                text = if (selected) "✓ ${lv.label}" else lv.label
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(
                    if (selected) R.drawable.bg_cell_on else R.drawable.bg_cell
                )
                setTextColor(
                    ContextCompat.getColor(
                        this@CareActivity,
                        if (selected) R.color.accent else R.color.text_dim
                    )
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                    if (i < MoodPlan.levels.size - 1) marginEnd = dp(6)
                }
                setOnClickListener { markMood(lv.id) }
            }
            row.addView(cell)
        }
        host.addView(row)

        // 把三个档位的意思摊开写 —— 家属点之前得知道「比平时差」指的是什么，
        // 否则他会自己编一套标准，那这段时间的记录就没法互相比较了
        host.addView(
            TextView(this).apply {
                text = MoodPlan.levels.joinToString("\n") { "· ${it.label}：${it.desc}" }
                setTextColor(ContextCompat.getColor(this@CareActivity, R.color.text_faint))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setLineSpacing(dp(4).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
        )

        val t = MoodPlan.trend(events, now, baselineTs)
        b.tvMoodTrend.text = MoodPlan.humanTrend(t)

        if (MoodPlan.shouldSuggestConsult(t)) {
            b.tvMoodSuggest.visibility = View.VISIBLE
            b.tvMoodSuggest.text = MoodPlan.humanSuggest(t)
        } else {
            b.tvMoodSuggest.visibility = View.GONE
        }
    }

    /**
     * 记今天的情绪。
     *
     * ⚠️ 一天可以重复记，取最后一条（[MoodPlan.stateOf]）—— 家属早上记了「和平时一样」，
     *    晚上发现他不对劲，要能改成「比平时差」。
     *
     * 🔴 和别的区块刻意不同的一点：**这里不产生任何通知、不排任何定时任务。**
     *    药漏记要催（漏了真会复发），情绪没记什么都不代表。
     *    这一条有单测守着（MoodPlanTest.no_scheduled_task_is_created_for_mood）。
     */
    private fun markMood(levelId: String) {
        val lv = MoodPlan.level(levelId) ?: return
        CareStore.append(this, MoodPlan.event(System.currentTimeMillis(), levelId))
        toast("记下了：${lv.label}")
        reload()
    }

    // ================================================================= 三、他说过的

    private fun renderPending() {
        val host = b.listPending
        host.removeAllViews()
        val now = System.currentTimeMillis()
        val needs = CareLog.today(events, now).filter { it.kind == CareEvent.KIND_NEED }

        if (needs.isEmpty()) {
            host.addView(hintRow("今天还没有问出过什么。老人在主界面说出一件事之后，这里就会出现。"))
            return
        }

        for (e in needs) {
            val link = CarePlan.linkFor(e.ref)
            val body = buildString {
                append(e.detail.ifBlank { "（没有额外说明）" })
                if (link != null && link.taskIds.isNotEmpty()) {
                    append("\n→ 顺手做：")
                    append(link.taskIds.mapNotNull { CarePlan.task(it)?.title }.joinToString("、"))
                }
            }
            val ids = link?.taskIds.orEmpty()
            addRow(
                host,
                title = CareLog.line(e) + if (link?.urgent == true) "　⚠️" else "",
                body = body,
                action = if (ids.isEmpty()) null else "照做了，记一笔",
                urgent = link?.urgent == true
            ) {
                for (id in ids) {
                    val t = CarePlan.task(id) ?: continue
                    CareStore.append(
                        this,
                        CareEvent(
                            ts = System.currentTimeMillis(),
                            kind = CareEvent.KIND_DONE,
                            ref = t.id,
                            title = t.title,
                            detail = "由他说「${e.title}」带出"
                        )
                    )
                }
                toast("记下了")
                reload()
            }
        }
    }

    // ================================================================= 四、护理任务表

    private fun renderTasks(lastDone: Map<String, Long>) {
        val host = b.listTasks
        host.removeAllViews()
        val now = System.currentTimeMillis()

        for (t in CarePlan.tasks) {
            val iv = CarePlan.intervalMinutes(t, CarePlan.isNight(now))
            val last = lastDone[t.id]
            val head = buildString {
                append(t.title).append("　·　")
                append(if (t.scheduled) CarePlan.humanInterval(iv) else "按需")
                if (last != null) {
                    append("　·　上次 ")
                    append(CareLog.line(CareEvent(last, CareEvent.KIND_DONE, t.id, t.title)))
                }
            }
            addRow(host, title = head, body = t.detail, action = "记一笔") {
                CareStore.append(
                    this,
                    CareEvent(
                        ts = System.currentTimeMillis(),
                        kind = CareEvent.KIND_DONE,
                        ref = t.id,
                        title = t.title,
                        detail = ""
                    )
                )
                toast("记下了：${t.title}")
                reload()
            }
        }
    }

    // ================================================================= 五、今天

    private fun renderToday(now: Long) {
        val handled = MedLog.handledToday(events, now)
        val medLine = MedLog.todayLine(now, medPlan, handled).ifBlank { null }
        b.tvSummary.text = CareLog.summary(events, now, Config.elderName, medLine)

        val host = b.listToday
        host.removeAllViews()
        val today = CareLog.today(events, now)
        if (today.isEmpty()) {
            host.addView(hintRow("还没有记录。"))
            return
        }
        for (e in today) {
            // 用药那条的 detail 存的是英文短码（taken / missed），
            // 给人看的说法由 MedPlan 翻 —— 别让短码漏到界面上
            if (e.kind == CareEvent.KIND_MED) {
                host.addView(hintRow(MedLog.humanLine(e) + "　用药"))
                continue
            }
            val mark = when (e.kind) {
                CareEvent.KIND_NEED -> "他说"
                CareEvent.KIND_DONE -> "已做"
                else -> "提醒"
            }
            val title = CareLog.line(e) + "　$mark"
            if (e.detail.isBlank()) {
                host.addView(hintRow(title))
            } else {
                addRow(host, title = title, body = e.detail, action = null, onAction = null)
            }
        }
    }

    // ================================================================= 六、底部

    private fun copyRecord() {
        val now = System.currentTimeMillis()
        val handled = MedLog.handledToday(events, now)
        val text = CareLog.exportText(
            events = events,
            now = now,
            elderName = Config.elderName,
            extraLine = MedLog.todayLine(now, medPlan, handled).ifBlank { null },
            lineOf = {
                if (it.kind == CareEvent.KIND_MED) MedLog.humanLine(it) else CareLog.line(it)
            }
        )
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("护理记录", text))
            toast("记录已复制，粘到微信里就能发")
        } catch (_: Throwable) {
            toast("复制失败")
        }
    }

    /**
     * 换人 / 清空。
     *
     * ⚠️ **药单也要一起清掉**，这一点容易漏：药单是"这个人吃哪几种药"，
     *    是跟着人走的。只清记录不清药单的话，换了人之后新病人会继承
     *    上一位的药单，然后到点提醒一条**别人的**药 —— 而界面上看起来一切正常。
     */
    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle("换人 / 清空记录？")
            .setMessage(
                "会删掉这台设备上全部护理记录和药单，并把计时基准重置到现在。" +
                    "只影响本机，不会动设置里的其他参数。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        CareStore.clear(applicationContext)
                        MedStore.clear(applicationContext)
                    }
                    nowIndex = 0
                    toast("已清空")
                    reload()
                }
            }
            .show()
    }

    // ================================================================= 行渲染

    /**
     * 造一行。
     *
     * 刻意**不用 RecyclerView**：这一页最多几十行，而且全是静态内容。
     * 为它引入 adapter + ViewHolder 的代价（多两个文件、多一层异步状态）
     * 换不来任何东西 —— 这一页一年也不会滚动超过一屏半。
     */
    private fun addRow(
        host: LinearLayout,
        title: String,
        body: String,
        action: String?,
        urgent: Boolean = false,
        onAction: (() -> Unit)?
    ) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        card.addView(
            TextView(this).apply {
                text = title
                setTextColor(
                    ContextCompat.getColor(
                        this@CareActivity,
                        if (urgent) R.color.accent else R.color.text
                    )
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            }
        )

        if (body.isNotBlank()) {
            card.addView(
                TextView(this).apply {
                    text = body
                    setTextColor(ContextCompat.getColor(this@CareActivity, R.color.text_dim))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setLineSpacing(dp(4).toFloat(), 1f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                }
            )
        }

        if (action != null && onAction != null) {
            card.addView(
                TextView(this).apply {
                    text = action
                    gravity = android.view.Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_ghost)
                    setTextColor(ContextCompat.getColor(this@CareActivity, R.color.text_dim))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(44)
                    ).apply { topMargin = dp(10) }
                    setOnClickListener { onAction() }
                }
            )
        }

        host.addView(card)
    }

    private fun hintRow(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@CareActivity, R.color.text_faint))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setLineSpacing(dp(4).toFloat(), 1f)
        setBackgroundResource(R.drawable.bg_card)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
