package com.speakforme.app

import android.app.TimePickerDialog
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.speakforme.app.care.MedStore
import com.speakforme.app.core.MedPlan
import com.speakforme.app.databinding.ActivityMedEditBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 药单录入页 —— **家属侧，填一次，之后很少再动。**
 *
 * ★ 这一页里每一个交互决定，都对应一条"目标用户做不到"的现实：
 *
 *   · **药名全部点选，打字只是兜底。**
 *     填这张表的多半是老人子女，而「阿托伐他汀」「氯吡格雷」这种字，
 *     一个不常接触医疗的人打不出来 —— 打不出来就不会填，不会填这个功能就等于没有。
 *     所以主路径是：点药类 → 点药名。打字藏在「其他」里。
 *
 *   · **没有「保存」按钮。** 改一下自动落盘（[MedStore.saveAsync]）。
 *     「改了但忘了保存、退出后全没了」是这类页面上最容易发生、也最难发现的错 ——
 *     页面看起来完全正常，人要到第二天才发现药没了。取消保存这个动作，它就不可能发生。
 *
 *   · **时段用点选，改错了再点一下就回来。** 依据是老年人 eHealth 研究里那条：
 *     低技术素养者最大的障碍是"怕按错"（CARE_RESEARCH.md §七）。
 *     所以每个动作都必须可撤销、且撤销的代价是零。
 *
 * ⚠️ 三条红线在这一页体现为：**不写剂量、不碰药名以外的任何处方信息、
 *    页面上不出现任何"该吃多少 / 该不该吃"的字样。** 见 [MedPlan]。
 */
class MedEditActivity : AppCompatActivity() {

    private lateinit var b: ActivityMedEditBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 编辑中的药单。每次改动都整体替换 → 立即异步落盘。 */
    private var plan: MedPlan.Plan = MedPlan.EMPTY

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMedEditBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnAddMed.setOnClickListener { showAddMedDialog() }
        b.btnSave.setOnClickListener { finish() }
        b.btnClear.setOnClickListener { confirmClear() }

        scope.launch {
            plan = withContext(Dispatchers.IO) { MedStore.load(applicationContext) }
            renderAll()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ================================================================= 落盘

    /**
     * 改一下就存一次。
     *
     * ⚠️ 用 [MedStore.saveAsync]（单线程串行），不是直接 save —— 连续点格子会连发几次写，
     *    并发写盘可能让先发的后落地，存下来的是中间那个状态。
     */
    private fun persist() {
        MedStore.saveAsync(applicationContext, plan)
    }

    // ================================================================= 渲染

    private fun renderAll() {
        renderMeds()
        renderTimes()
    }

    private fun renderMeds() {
        val host = b.listMeds
        host.removeAllViews()

        // 空药单要有一句人话，不能是一片空白 —— 空白会让人以为页面坏了
        b.tvEmpty.visibility = if (plan.meds.isEmpty()) View.VISIBLE else View.GONE

        for (med in plan.meds) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            // ---- 第一行：药名 + 删掉
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(
                TextView(this).apply {
                    text = med.label
                    setTextColor(color(R.color.text))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                    setTypeface(null, Typeface.BOLD)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            head.addView(
                TextView(this).apply {
                    text = "删掉"
                    gravity = Gravity.CENTER
                    setTextColor(color(R.color.text_faint))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    isClickable = true
                    isFocusable = true
                    setPadding(dp(14), 0, 0, 0)
                    setOnClickListener { removeMed(med) }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(40)
                )
            )
            card.addView(head)

            // ---- 第二行：药类 + 一句"吃它是为了什么"
            MedPlan.kind(med.kindId)?.let { k ->
                card.addView(
                    TextView(this).apply {
                        text = k.label + "　" + k.why
                        setTextColor(color(R.color.text_dim))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(4) }
                    }
                )
            }

            // ---- 第三行：四个时段格子
            val last = MedPlan.slots.lastIndex
            val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            MedPlan.slots.forEachIndexed { i, s ->
                chips.addView(
                    buildSlotChip(med, s),
                    LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                        if (i != last) marginEnd = dp(6)
                    }
                )
            }
            card.addView(
                chips,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            )

            // 一种药一格时段都没选 = 它不会被提醒。明确说出来，
            // 免得家属以为填了就会响。
            if (med.slots.isEmpty()) {
                card.addView(
                    TextView(this).apply {
                        text = "↑ 还没选它吃哪几顿，这样不会提醒"
                        setTextColor(color(R.color.accent))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(8) }
                    }
                )
            }

            host.addView(card)
        }
    }

    /** 一个时段格子。选中态用 [R.drawable.bg_cell_on]（和方言格子同一套视觉）。 */
    private fun buildSlotChip(med: MedPlan.Med, s: MedPlan.Slot): TextView {
        val on = med.slots.contains(s.id)
        return TextView(this).apply {
            text = s.label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(color(if (on) R.color.accent else R.color.text_dim))
            setBackgroundResource(if (on) R.drawable.bg_cell_on else R.drawable.bg_cell)
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleSlot(med.id, s.id) }
        }
    }

    private fun renderTimes() {
        val host = b.listTimes
        host.removeAllViews()

        for (s in MedPlan.slots) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                isClickable = true
                isFocusable = true
                setOnClickListener { pickTime(s) }
            }
            row.addView(
                TextView(this).apply {
                    text = s.label
                    setTextColor(color(R.color.text))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(
                TextView(this).apply {
                    text = MedPlan.humanMinute(MedPlan.minuteOf(plan, s.id)) + "　改"
                    setTextColor(color(R.color.accent))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                }
            )
            host.addView(row)
        }
    }

    // ================================================================= 编辑动作

    private fun toggleSlot(medId: String, slotId: String) {
        plan = plan.copy(
            meds = plan.meds.map { m ->
                when {
                    m.id != medId -> m
                    m.slots.contains(slotId) -> m.copy(slots = m.slots.filterNot { it == slotId })
                    else -> m.copy(slots = m.slots + slotId)
                }
            }
        )
        persist()
        renderMeds()
    }

    private fun addMed(name: String, kindId: String) {
        val med = MedPlan.Med(
            id = MedStore.nextId(plan),
            name = name,
            kindId = kindId,
            slots = emptyList()
        )
        plan = plan.copy(meds = plan.meds + med)
        persist()
        renderMeds()
        toast("加上了 —— 再点一下它吃哪几顿")
    }

    private fun removeMed(med: MedPlan.Med) {
        plan = plan.copy(meds = plan.meds.filterNot { it.id == med.id })
        persist()
        renderMeds()
        // 不加确认框：加回来只要两下，而确认框对不熟悉弹窗的人是纯障碍。
        // 但要说清楚删了哪个 —— 不说的话他不知道自己误删了什么。
        toast("删掉了：" + med.label)
    }

    private fun pickTime(s: MedPlan.Slot) {
        val cur = MedPlan.minuteOf(plan, s.id)
        TimePickerDialog(
            this,
            { _, h, m ->
                plan = plan.copy(minutes = plan.minutes + (s.id to (h * 60 + m)))
                persist()
                renderTimes()
            },
            cur / 60,
            cur % 60,
            true
        ).show()
    }

    // ================================================================= 加药对话框

    /**
     * 药类 → 药名 的两级点选。
     *
     * ⚠️ 用**一个**可滚动的对话框装下全部药类，不是两级弹窗。
     *    两级弹窗在这里是错的：家属要退回去才能换个类，
     *    而他要找的那个药名，往往正是"我记不清它算哪一类"的那一个。
     */
    private fun showAddMedDialog() {
        var dlg: AlertDialog? = null

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(8))
        }

        for (k in MedPlan.kinds) {
            box.addView(
                TextView(this).apply {
                    text = k.label + "　" + k.why
                    setTextColor(color(R.color.accent))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setPadding(0, dp(14), 0, 0)
                }
            )

            if (k.names.isEmpty()) {
                // 「其他」：这里才允许打字
                box.addView(
                    TextView(this).apply {
                        text = "自己写一个…"
                        gravity = Gravity.CENTER
                        setBackgroundResource(R.drawable.bg_ghost)
                        setTextColor(color(R.color.text_dim))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        isClickable = true
                        isFocusable = true
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(46)
                        ).apply { topMargin = dp(8) }
                        setOnClickListener {
                            dlg?.dismiss()
                            askCustomName(k.id)
                        }
                    }
                )
            } else {
                addNameChips(box, k.names) { name ->
                    dlg?.dismiss()
                    addMed(name, k.id)
                }
            }
        }

        val scroll = ScrollView(this).apply { addView(box) }
        dlg = AlertDialog.Builder(this)
            .setTitle("加一种药")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
    }

    /** 每行三个的药名按钮。 */
    private fun addNameChips(host: LinearLayout, names: List<String>, onPick: (String) -> Unit) {
        var row: LinearLayout? = null
        names.forEachIndexed { i, name ->
            if (i % 3 == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                host.addView(
                    row,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                )
            }
            row?.addView(
                TextView(this).apply {
                    text = name
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_cell)
                    setTextColor(color(R.color.text))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onPick(name) }
                },
                LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) }
            )
        }
    }

    private fun askCustomName(kindId: String) {
        val et = EditText(this).apply {
            hint = "按处方上写的填"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(20), dp(4), dp(20), dp(4))
            addView(
                et,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        AlertDialog.Builder(this)
            .setTitle("药名")
            .setView(wrap)
            .setNegativeButton("取消", null)
            .setPositiveButton("加上") { _, _ ->
                val n = et.text.toString().trim()
                // 名字空着就不加 —— 一条没有名字的药，家属第二天认不出它是哪个
                if (n.isBlank()) toast("没写名字，先不加了") else addMed(n, kindId)
            }
            .show()
    }

    // ================================================================= 清空

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空药单？")
            .setMessage("会删掉整张药单。已经记过的服药打卡不会删 —— 那在护理记录里。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                plan = MedPlan.EMPTY
                MedStore.clear(this)
                renderAll()
                toast("药单已清空")
            }
            .show()
    }

    // ================================================================= 小工具

    private fun color(id: Int): Int = ContextCompat.getColor(this, id)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
