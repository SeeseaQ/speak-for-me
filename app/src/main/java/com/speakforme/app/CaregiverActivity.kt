package com.speakforme.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.speakforme.app.databinding.ActivityCaregiverBinding

/**
 * 照护者首页 —— 家属 / 护工**自己的手机**（2026-10-11 拆模式，见 [Config.role]）。
 *
 * ★ 这一页要回答照护者的第一个问题：「他现在要什么？」
 *   所以最上面是**他发来的消息**；护理记录、用药这些是第二位的。
 *
 * ⚠️ 现在（第一步）消息区是占位：床边 → 照护者手机的云端中转是第三步。
 *    护理记录 / 用药页读的是**这台手机本地**的数据 —— 在照护者手机上暂时是空的，
 *    第三步接通之后由床边那台同步过来。
 */
class CaregiverActivity : AppCompatActivity() {

    private lateinit var b: ActivityCaregiverBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCaregiverBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.tvElder.text = Config.elderName.ifBlank { "家里的老人" }
        b.tvMessages.text = "还没有消息。\n\n" +
            "床边那台手机问出他要什么、他本人确认之后，会发到这里。\n" +
            "（消息通道正在接，接通之前，结论仍在床边那台手机上显示。）"

        b.btnCareLog.setOnClickListener { startActivity(Intent(this, CareActivity::class.java)) }
        b.btnMeds.setOnClickListener { startActivity(Intent(this, MedEditActivity::class.java)) }
        // 长按才改：防手滑把家属的手机变成床边模式（那样会开麦克风、摄像头、常驻服务）
        b.btnSwitchRole.setOnClickListener {
            Toast.makeText(this, "按住不放才会改，防止手滑", Toast.LENGTH_SHORT).show()
        }
        b.btnSwitchRole.setOnLongClickListener {
            Config.role = Role.BEDSIDE
            Config.roleChosen = true
            Config.save(this)
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            true
        }
    }
}
