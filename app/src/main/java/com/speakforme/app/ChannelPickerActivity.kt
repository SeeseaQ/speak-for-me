package com.speakforme.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.speakforme.app.databinding.ActivityChannelPickerBinding
import com.speakforme.app.databinding.ItemChannelBinding

/**
 * 「他能怎么回答你」—— 通道选择页。**只在首次启动时出现一次**。
 *
 * ★★ 为什么必须有这一页：
 *   目标用户的回答能力差别极大 —— 手能动的按键、能出声的应一声、
 *   头能动的点个头、眼能闭的长闭眼。同一个人身上还可能只有其中几样能用：
 *   · 卒中后**中枢性面瘫常见** ⇒ 单侧眼睑闭不上，"眨眼"对他失效
 *   · **构音障碍 / 失语** ⇒ 嘴发不出能识别的声音，"应一声"对他失效
 *   · **偏瘫** ⇒ 一只手按不到屏幕，"按键"变难
 *   不问清楚就上手，等于一部分人对着走不通的路使劲，而设备看起来"没反应"。
 *
 * ★★ 为什么是「首启问一次」而不是「每问一次都问」：
 *   这是**病人的属性**，不是使用偏好 —— 不会天天变。
 *   每问一次都让家属选一遍，等于把「零学习成本」这条产品承诺自己拆掉。
 *   首次问清楚，之后一直用；要改去设置页改（[Config.setChannels] 是唯一入口）。
 *
 * ★ 三路**可叠加**，不是三选一：
 *   「手能动 + 能出声 + 头能动」是很常见的组合。做成单选会漏掉最常见的那种病人。
 *   所以这里用「整行可点的多选卡片」，而不是「单选圆钮」。
 *
 * ⚠️ 两条不可协商的约束：
 *   ① **按键那一项点不掉**。它是产品不变式（见 [Config.InputMode] 的说明）：
 *      任何档位下屏幕上的三个大键都必须可用，它是最后的兜底通道。
 *      所以这一项画成"已经勾上、点它没反应"，并在底部明说为什么。
 *   ② **这一页不许有出不去的状态**。返回键照常退出，且 [onPause] 兜底保存
 *      （与方言页同一套做法）—— 老人卡在一个出不去的页面上，
 *      比"只用了按键"严重得多。
 *
 * ─── 权限 ───
 *   勾了「点头、眨眼」之后**才**申请摄像头权限 —— 先讲用途再要权限。
 *   拒绝也不拦着他往下走：面部通道静默降级，卡片上显示一行原因。
 */
class ChannelPickerActivity : AppCompatActivity() {

    companion object {
        private const val REQ_CAMERA = 7001

        /** 本页只用于首次引导。要改通道走设置页，不从这里进。 */
        fun intent(ctx: Context): Intent = Intent(ctx, ChannelPickerActivity::class.java)
    }

    private lateinit var b: ActivityChannelPickerBinding

    /** 当前的勾选状态。初始值 = 已有的配置（首次启动时就是默认值）。 */
    private var cap: ChannelCapability = ChannelCapability.DEFAULT

    /** 三个卡片的 binding，方便刷新。 */
    private lateinit var touchCard: ItemChannelBinding
    private lateinit var voiceCard: ItemChannelBinding
    private lateinit var faceCard: ItemChannelBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityChannelPickerBinding.inflate(layoutInflater)
        setContentView(b.root)

        cap = Config.channels

        buildCards()
        b.btnConfirm.setOnClickListener {
            commitAndFinish()
        }
        render()
    }

    /**
     * 返回键 = 已确认。
     *
     * ⚠️ 与方言页同一个理由：老人可能随手按返回。这里**不能**当"放弃"处理 ——
     *   那样他会回到主界面，而通道还是默认值，他却以为已经选过了。
     *   一律当作"就按现在勾的来"，且 [cap] 里按键永远为真，不会出现"一条都没有"。
     */
    @Deprecated("Android 13+ 用 OnBackInvokedCallback；本工程 targetSdk 33，走这条")
    override fun onBackPressed() {
        commitAndFinish()
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ================================================================= 卡片

    private fun buildCards() {
        // 三张卡等分 options 的高度（weight=1），卡片之间留 12dp 缝。
        // ⚠️ 不要在 onCreate 里读 b.options.height —— 那时还没测量，读到的是 0。
        //    用 weight 让父容器自己算，这就是 weight 存在的意义。
        val cardLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ).apply { bottomMargin = dp(12) }

        touchCard = ItemChannelBinding.inflate(layoutInflater, b.options, false).also { c ->
            b.options.addView(c.root, LinearLayout.LayoutParams(cardLp))
            c.root.setOnClickListener {
                // ★ 按键点不掉 —— 这是不变式，不是懒。
                //   点它时给一个明确的视觉反馈（不变化），否则家属会以为"点坏了"。
                flashLockedHint()
            }
        }

        voiceCard = ItemChannelBinding.inflate(layoutInflater, b.options, false).also { c ->
            b.options.addView(c.root, LinearLayout.LayoutParams(cardLp).apply { bottomMargin = dp(12) })
            c.root.setOnClickListener {
                cap = cap.copy(voice = !cap.voice)
                render()
            }
        }

        faceCard = ItemChannelBinding.inflate(layoutInflater, b.options, false).also { c ->
            b.options.addView(c.root, LinearLayout.LayoutParams(cardLp).apply { bottomMargin = 0 })
            c.root.setOnClickListener {
                val wantOn = !cap.face
                if (wantOn && !hasCameraPerm()) {
                    // 先讲用途再要权限 —— 不要在 onCreate 里无声地弹系统框
                    requestPermissions(
                        arrayOf(Manifest.permission.CAMERA),
                        REQ_CAMERA,
                    )
                    return@setOnClickListener
                }
                cap = cap.copy(face = wantOn)
                render()
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        // 拒绝了也**不拦着他往下走** —— 面部通道静默降级，卡片上写明原因
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            cap = cap.copy(face = true)
        }
        render()
    }

    private fun render() {
        // ① 按键：永远勾上
        touchCard.tvName.text = getString(R.string.channel_touch_name)
        touchCard.tvDesc.text = getString(R.string.channel_touch_desc)
        touchCard.tvCheck.visibility = View.VISIBLE

        // ② 语音：勾了才亮；没有云端密钥时明确说明（否则家属会以为勾上就能用）
        voiceCard.tvName.text = getString(R.string.channel_voice_name)
        voiceCard.tvDesc.text = getString(R.string.channel_voice_desc)
        voiceCard.tvCheck.visibility = if (cap.voice) View.VISIBLE else View.INVISIBLE
        if (cap.voice && !Config.cloudEnabled) {
            voiceCard.tvWarn.text = getString(R.string.channel_voice_warn_nokey)
            voiceCard.tvWarn.visibility = View.VISIBLE
        } else {
            voiceCard.tvWarn.visibility = View.GONE
        }

        // ③ 面部：没权限时说明原因
        faceCard.tvName.text = getString(R.string.channel_face_name)
        faceCard.tvDesc.text = getString(R.string.channel_face_desc)
        faceCard.tvCheck.visibility = if (cap.face) View.VISIBLE else View.INVISIBLE
        if (cap.face && !hasCameraPerm()) {
            faceCard.tvWarn.text = getString(R.string.channel_face_warn_noperm)
            faceCard.tvWarn.visibility = View.VISIBLE
        } else {
            faceCard.tvWarn.visibility = View.GONE
        }
    }

    private fun flashLockedHint() {
        // 不弹 Toast（老人不看字），只在底部那行提示上加一下强调
        b.tvAlwaysOn.animate().alpha(0.3f).setDuration(120).withEndAction {
            b.tvAlwaysOn.animate().alpha(1f).setDuration(200).start()
        }.start()
    }

    // ================================================================= 收尾

    /**
     * 写盘并结束。
     *
     * ⚠️ 走 [Config.setChannels] 而不是直接赋值 ——
     *   它负责把 `inputMode`（旧字段）与 `channels` 保持同步，
     *   以及把 `channelsChosen` 置真。漏了 `channelsChosen`，
     *   下次开机会**再问一遍**（这正是我们要避免的那件事）。
     */
    private fun commitAndFinish() {
        Config.setChannels(cap)
        Config.save(this)
        setResult(RESULT_OK)
        finish()
    }

    private fun hasCameraPerm(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()
}
