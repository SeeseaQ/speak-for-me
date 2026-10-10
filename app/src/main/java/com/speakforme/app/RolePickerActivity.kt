package com.speakforme.app

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.speakforme.app.databinding.ActivityRolePickerBinding

/**
 * 首次打开：这台手机给谁用 —— 病人床边，还是家属 / 护工自己的手机。
 * （2026-10-11 用户拍板拆成两个模式，见 [Config.role]）
 *
 * ⚠️ 按返回键退出也算「选过了」，按默认的床边处理 —— 不许出现「出不去」的状态（C7），
 *    也不能让它下次启动又弹一遍。选错了，照护者首页 / 床边设置页都能改回来。
 */
class RolePickerActivity : AppCompatActivity() {

    private lateinit var b: ActivityRolePickerBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityRolePickerBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.btnBedside.setOnClickListener { choose(Role.BEDSIDE) }
        b.btnCaregiver.setOnClickListener { choose(Role.CAREGIVER) }
    }

    private fun choose(r: Role) {
        Config.role = r
        Config.roleChosen = true
        Config.save(this)
        setResult(RESULT_OK)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        choose(Role.BEDSIDE)
    }
}
