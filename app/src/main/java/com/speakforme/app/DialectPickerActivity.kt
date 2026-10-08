package com.speakforme.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.speakforme.app.audio.AudioCache
import com.speakforme.app.audio.Speaker
import com.speakforme.app.core.QuestionBank
import com.speakforme.app.databinding.ActivityDialectPickerBinding
import com.speakforme.app.databinding.ItemDialectBinding

/**
 * 「这台设备讲哪种话」—— 方言选择页。
 *
 * ★★ 为什么值得单独做一整页，而不是在设置页放个下拉：
 *
 *   目标用户是**农村老人，文盲率高、且不熟悉智能手机**。
 *   原来的做法（设置页里一个下拉 + 一句「例：请用四川话表达」）等于**没做** ——
 *   他既找不到「设置」，也不会理解「方言指令」是什么。
 *   ⇒ 所以这一页的三条硬约束是：
 *
 *   **① 用耳朵选，不用眼睛选。**
 *     老人不一定认得「四川话」这三个字，但**一听就知道是不是自己平常说的话**。
 *     所以整格可点 = 立刻播一句样本，不需要「先选中、再点播放」这种两步操作。
 *     样本句用 [sampleText]（题库首问）—— 他听到的正是这台设备以后要对他说的话，
 *     等于把功能本身也预览了一遍。
 *
 *   **② 一屏放完，不许滚动。**
 *     一旦要滑动，就有一部分老人根本翻不到下面。九宫格（3×3）是能塞进一屏的最大格数，
 *     所以正好放 9 种话（普通话 + 8 种实测可用的方言）。
 *
 *   **③ 不许有出不去的状态。**
 *     这一页的底线是「不管怎么乱点，都不会把设备锁死」：
 *     返回键照常退出、[onPause] 还会兜底把当前高亮项存下来（见那里的注释）。
 *     老人卡在一个出不去、又看不懂的页面上，比「用了普通话」严重得多。
 *
 * ⚠️ 试听**不联网、不调模型**：9 套音色的全部句子都已经随 APK 打包
 *    （`assets/voice/`，见 AudioCache），试听就是把对应那个 mp3 找出来播。
 */
class DialectPickerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_ONBOARDING = "onboarding"

        /**
         * @param onboarding true = 首次引导（标题更直接、少一个「返回」按钮）；
         *                   false = 从主界面进来改。
         */
        fun intent(ctx: Context, onboarding: Boolean): Intent =
            Intent(ctx, DialectPickerActivity::class.java)
                .putExtra(EXTRA_ONBOARDING, onboarding)
    }

    private lateinit var b: ActivityDialectPickerBinding
    private lateinit var speaker: Speaker

    private var onboarding = false

    /** 当前高亮的方言。空串 = 普通话。初值 = 上次选的那个（首次启动时是空串）。 */
    private var picked: String = ""

    /**
     * 试听用哪句话。
     *
     * 取的是题库第一句 —— 也就是收敛引擎的**首问**「是不是身上难受？」。
     * 这么选不是随手挑的：老人听到的正好是这台设备以后要对他说的第一句话，
     * 于是「试听」和「预览功能」合并成了一件事。
     *
     * ⚠️ 任何一句都能试听（47 句 × 9 套都在包里），换句子不会试听失败。
     */
    private val sampleText: String
        get() = QuestionBank.questions.firstOrNull()?.text ?: QuestionBank.FALLBACK_SPOKEN

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityDialectPickerBinding.inflate(layoutInflater)
        setContentView(b.root)

        onboarding = intent.getBooleanExtra(EXTRA_ONBOARDING, false)
        speaker = Speaker(this)
        picked = Config.dialect

        applyMode()
        buildGrid()

        b.btnConfirm.setOnClickListener { confirm() }
        b.btnBack.setOnClickListener { finish() }

        // 进来先让他听到当前这种话 —— 空白页面会让人以为坏了
        b.root.post { playSample(picked) }
    }

    // ------------------------------------------------------------ 界面

    private fun applyMode() {
        if (onboarding) {
            b.tvTitle.setText(R.string.dialect_picker_title_first)
            b.tvSub.setText(R.string.dialect_picker_sub_first)
            b.btnConfirm.setText(R.string.dialect_picker_confirm_first)
            // 首次引导不给「返回」：这一步是必须做的，但**按返回键仍然能出去**
            // （系统返回 → finish → onPause 里会把普通话存下来）。少一个按钮，
            // 是为了少一个要他做决定的地方；而不是为了把他关在里面。
            b.btnBack.visibility = View.GONE
        } else {
            b.tvTitle.setText(R.string.dialect_picker_title_change)
            b.tvSub.setText(R.string.dialect_picker_sub_change)
            b.btnConfirm.setText(R.string.dialect_picker_confirm_change)
            b.btnBack.visibility = View.VISIBLE
        }
    }

    /**
     * 动态铺九宫格。
     *
     * 行列都是按 [Config.VERIFIED_DIALECTS] 算出来的，所以以后加方言只要改 Config，
     * 不用动布局。行高用 weight 平分 [ActivityDialectPickerBinding.grid] 的剩余空间 ——
     * 这样无论屏幕多高，九宫格都恰好占满，**永远不需要滚动**。
     */
    private fun buildGrid() {
        val names = listOf("") + Config.VERIFIED_DIALECTS   // "" 放第一位 = 普通话
        val cols = 3
        val gap = (resources.displayMetrics.density * 5).toInt()   // 5dp

        b.grid.removeAllViews()
        var i = 0
        while (i < names.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            for (c in 0 until cols) {
                val cell = ItemDialectBinding.inflate(layoutInflater, row, false)
                cell.root.layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
                ).apply { setMargins(gap, gap, gap, gap) }

                if (i < names.size) {
                    val dialect = names[i]
                    cell.root.tag = dialect
                    cell.tvName.text = label(dialect)
                    Config.DIALECT_LOCAL_NAMES[dialect]?.let {
                        cell.tvAlias.text = it
                        cell.tvAlias.visibility = View.VISIBLE
                    }
                    cell.root.setOnClickListener { pick(dialect) }
                    i++
                } else {
                    // 数量不是 3 的倍数时，用空位占住 —— 否则最后一行的格子会被拉宽，
                    // 看起来像「这个格子比较重要」。
                    cell.root.isClickable = false
                    cell.root.isFocusable = false
                    cell.root.background = null
                    cell.tvName.text = ""
                    cell.ivPlay.visibility = View.INVISIBLE
                }
                row.addView(cell.root)
            }
            b.grid.addView(row)
        }
        render()
    }

    /** 画选中态：描边、底色、三角颜色、右上角 ✓ 一起变（`bg_cell_on` 的注释解释了为什么）。 */
    private fun render() {
        for (r in 0 until b.grid.childCount) {
            val row = b.grid.getChildAt(r) as? LinearLayout ?: continue
            for (c in 0 until row.childCount) {
                val cell = row.getChildAt(c)
                val dialect = cell.tag as? String ?: continue
                val on = dialect == picked
                cell.setBackgroundResource(if (on) R.drawable.bg_cell_on else R.drawable.bg_cell)
                (cell.findViewById<android.widget.ImageView>(R.id.ivPlay))
                    .setColorFilter(getColor(if (on) R.color.accent else R.color.text_dim))
                cell.findViewById<View>(R.id.tvCheck).visibility = if (on) View.VISIBLE else View.GONE
            }
        }
        b.tvTip.text = getString(R.string.dialect_selected_fmt, Config.dialectDisplay(label(picked)))
    }

    private fun label(dialect: String): String =
        dialect.ifBlank { getString(R.string.dialect_plain) }

    // ------------------------------------------------------------ 交互

    /** 点格子：选中 + 振一下 + 立刻出声。「选」和「听」是同一个动作。 */
    private fun pick(dialect: String) {
        picked = dialect
        render()
        buzz()
        playSample(dialect)
    }

    /**
     * 播这一格的样本句。
     *
     * 三层兜底，因为「点了没反应」是老人最无法理解、也最容易放弃的一种失败：
     *   ① 按**当前的音色 / 语速**找 —— 首次引导时这俩就是内置包的参数，必然命中；
     *   ② 找不到说明用户在设置里改过音色或语速（那一套没预生成）
     *      → 退回**内置包参数**再找一次，试听至少要能出声；
     *   ③ 还找不到说明内置包被清空过（设置页长按「保存」会清缓存）
     *      → 补铺一次再找。标记文件在的时候 [AudioCache.releaseBundled] 直接返回 0，
     *        所以这一步平常是一次 `readText`，不会卡界面。
     */
    private fun playSample(dialect: String) {
        speaker.stop()

        var f = AudioCache.getFor(this, sampleText, dialect)
        if (f == null) {
            f = AudioCache.getFor(
                this, sampleText, dialect, AudioCache.PACK_VOICE, AudioCache.PACK_RATE
            )
        }
        if (f == null) {
            AudioCache.releaseBundled(this)
            f = AudioCache.getFor(
                this, sampleText, dialect, AudioCache.PACK_VOICE, AudioCache.PACK_RATE
            )
        }
        if (f == null) {
            b.tvTip.text = getString(R.string.dialect_missing)
            return
        }
        speaker.play(f)
    }

    /**
     * 振一下。
     *
     * 不是花哨：选中的边框变化在**余光里看不见**，而老人往往不会盯着屏幕。
     * 这一下振动是「我按上了」最直接的回执 ——（同源做法见 Not Impossible 的
     * M:NI 项目：用触觉替代听觉）。
     */
    private fun buzz() {
        try {
            val v = vibrator() ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(30)
            }
        } catch (_: Throwable) {
            // 没有马达（部分平板、模拟器）不该影响选择
        }
    }

    /**
     * 取振动器。
     *
     * ⚠️ `VIBRATOR_SERVICE` 从 **API 31 起被弃用**，官方要求改走 `VibratorManager`。
     *    老写法在新系统上仍然能用（弃用 ≠ 移除），但会在编译时留下一行警告，
     *    所以按版本分两条路走。
     *    低版本分支里的 `VibratorManager` 类型不会被执行到 —— 类加载是懒的，
     *    只有真的走到那一行才需要这个类，而那一行有 SDK 判断守着。
     */
    private fun vibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    // ------------------------------------------------------------ 落盘

    /** 把当前高亮项写进配置。`dialectChosen = true` 一置上，下次启动就不再弹这一页。 */
    private fun commit() {
        Config.dialect = picked
        Config.dialectChosen = true
        Config.save(this)
    }

    private fun confirm() {
        speaker.stop()
        commit()
        finish()
    }

    override fun onPause() {
        super.onPause()
        // 🔴 兜底：不管他是怎么离开这一页的（返回键 / Home / 被系统回收），
        //    都不能把设备留在「没选过」的状态 —— 那会让下次启动又弹一遍，
        //    家属会以为程序坏了。
        //    「没主动选」本身也是一种选择：用当前高亮的那一个，默认是普通话。
        if (onboarding && !Config.dialectChosen) commit()
    }

    override fun onDestroy() {
        super.onDestroy()
        speaker.shutdown()
    }
}
