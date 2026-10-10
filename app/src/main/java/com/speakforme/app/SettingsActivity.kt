package com.speakforme.app

import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.speakforme.app.audio.AudioCache
import com.speakforme.app.cloud.Bailian
import com.speakforme.app.core.QuestionBank
import com.speakforme.app.databinding.ActivitySettingsBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 设置页。只有 API Key 是真正必须的，其余都有能跑的默认值。
 *
 * 两个长按动作，故意不放在明面上（床边设备不该有太多按钮）：
 *   · 长按「保存」   = 清空离线语音包
 *   · 长按「测试云端」= 预生成离线语音包
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var b: ActivitySettingsBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)

        setupDialectSpinner()
        fill()

        b.sbRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                b.tvRate.text = "当前语速 %.1f".format(rateFrom(progress))
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        b.btnSave.setOnClickListener {
            save()
            toast("已保存")
            b.tvStatus.text = "已保存。\n\n" + diagnostics()
        }
        b.btnSave.setOnLongClickListener {
            // ⚠️ 清空之后**必须立刻把内置语音包铺回来**：内置包也躺在同一个目录里，
            //    一起被删掉了。不铺回来的话这台设备会退化成「只能靠系统 TTS 念普通话」——
            //    而且用户以为自己只是「清了个缓存」，这正是本项目最怕的那种静默降级。
            val n = AudioCache.clear(this)
            val back = AudioCache.releaseBundled(this)
            b.tvStatus.text = "已清空 $n 个文件，并重新铺回内置语音包 $back 句。\n\n" + diagnostics()
            true
        }

        b.btnTest.setOnClickListener {
            save()
            b.tvStatus.text = "测试中…"
            scope.launch {
                val r = withContext(Dispatchers.IO) { Bailian.ping() }
                b.tvStatus.text = r + "\n\n" + diagnostics()
            }
        }
        b.btnTest.setOnLongClickListener {
            pregenerate()
            true
        }

        // 护理记录是**家属侧**的页面。入口放这里而不是主界面：
        // 主界面是病人屏，只放问句（这条设计约束见 MainActivity 文件头）。
        b.btnCare.setOnClickListener {
            startActivity(Intent(this, CareActivity::class.java))
        }

        // 「他自己的声音」同样是家属侧，而且比护理记录更该藏在设置里 ——
        // 它会打开麦克风录下病人本人发出来的声音，误触进去按到录音，
        // 录下的是他自己都不知道在被录的东西（见 AndroidManifest 里的说明）。
        b.btnSound.setOnClickListener {
            startActivity(Intent(this, SoundActivity::class.java))
        }
        b.btnYesNo.setOnClickListener {
            startActivity(Intent(this, YesNoActivity::class.java))
        }
        // 床边 → 照护者：要停掉床边那一套（常驻服务），并把主页面关掉，免得它还在背后问
        b.btnToCaregiver.setOnClickListener {
            Toast.makeText(this, "按住不放才会改，防止手滑", Toast.LENGTH_SHORT).show()
        }
        b.btnToCaregiver.setOnLongClickListener {
            Config.role = Role.CAREGIVER
            Config.roleChosen = true
            Config.save(this)
            stopService(Intent(this, com.speakforme.app.service.BedsideService::class.java))
            startActivity(
                Intent(this, CaregiverActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            finish()
            true
        }

        b.tvStatus.text = diagnostics() +
            "\n\n长按「保存」= 清空离线语音包" +
            "\n长按「测试云端」= 预生成离线语音包"
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ------------------------------------------------------------- 方言下拉

    /**
     * 方言只给下拉，不给输入框 —— 这是被实测逼出来的设计。
     *
     * 🔴 服务端对那句指令的格式严格到离谱（见 EXPERIMENTS.md §7.4）：
     *    只有「请用<方言>表达。」能过，**少一个中文句号就 400**，
     *    换成感叹号、加个空格、重复拼几遍，全都是 400。
     *    老版本让家属手填，而界面提示语写的「例：请用四川话表达」本身就少一个句号 ——
     *    照着填必然被拒，然后 tts() 返 null、静默回退系统 TTS，
     *    用户那边看到的是「没生效，但也没报错」。
     *
     * ⇒ 现在这句话完全由 `Config.dialectInstruction` 拼，界面只负责选名字，
     *   格式出错的入口被彻底关掉了。
     */
    private val dialectLabels: List<String> by lazy {
        listOf("（不讲方言，用普通话）") + Config.VERIFIED_DIALECTS
    }

    /** 下拉第 index 项对应的方言名。第 0 项是「不讲方言」→ 空串。 */
    private fun dialectValueAt(index: Int): String =
        if (index <= 0) "" else Config.VERIFIED_DIALECTS.getOrElse(index - 1) { "" }

    private fun setupDialectSpinner() {
        b.spDialect.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_item, dialectLabels).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
    }

    // ------------------------------------------------------------- 读写

    private fun fill() {
        b.etKey.setText(Config.apiKey)
        b.etBase.setText(Config.baseUrl)
        b.etChat.setText(Config.chatModel)
        b.etAsr.setText(Config.asrModel)
        b.etTts.setText(Config.ttsModel)
        b.etVoice.setText(Config.ttsVoice)
        b.etWait.setText(Config.waitSeconds.toString())
        b.etElder.setText(Config.elderName)
        b.etChild.setText(Config.childName)
        b.swVoice.isChecked = Config.channels.voice
        b.swCare.isChecked = Config.careRemind

        // 存着的方言若不在实测可用列表里（老版本遗留 / 手改过），就落回「不讲方言」，
        // 免得下拉显示的和实际存的不一致。
        val idx = dialectLabels.indexOf(Config.dialect)
        b.spDialect.setSelection(if (idx >= 0) idx else 0)

        val progress = ((Config.speechRate - 0.5f) * 10f).roundToInt().coerceIn(0, 15)
        b.sbRate.progress = progress
        b.tvRate.text = "当前语速 %.1f".format(rateFrom(progress))
    }

    private fun save() {
        Config.apiKey = b.etKey.text.toString().trim()
        Config.baseUrl = b.etBase.text.toString().trim().ifBlank { Config.baseUrl }
        Config.ttsUrl = Config.ttsUrl // 保持默认（DashScope 原生协议，不是兼容模式）
        Config.chatModel = b.etChat.text.toString().trim().ifBlank { Config.chatModel }
        Config.asrModel = b.etAsr.text.toString().trim().ifBlank { Config.asrModel }
        Config.ttsModel = b.etTts.text.toString().trim().ifBlank { Config.ttsModel }
        Config.ttsVoice = b.etVoice.text.toString().trim().ifBlank { Config.ttsVoice }
        Config.dialect = dialectValueAt(b.spDialect.selectedItemPosition)
        // 在设置页里改过也算「明确选过」。不置这一位的话，家属在这里选了**普通话**、
        // 存下去是个空串，下次启动会被当成「没选过」——又弹一遍方言选择页。
        Config.dialectChosen = true
        Config.speechRate = rateFrom(b.sbRate.progress)
        Config.waitSeconds = b.etWait.text.toString().trim().toIntOrNull()?.coerceIn(2, 60)
            ?: Config.waitSeconds
        Config.elderName = b.etElder.text.toString().trim().ifBlank { Config.elderName }
        Config.childName = b.etChild.text.toString().trim().ifBlank { Config.childName }
        // 🔴 必须走 setChannels，不能直接写 inputMode。
        //    两个字段描述同一件事、又都会被写盘，而 load() 里以能力位（K_CH_VOICE）为准。
        //    直接写 inputMode 的话，家属在这里关掉「也听老人应一声」，
        //    只改到了旧布尔（K_VOICE_ANSWER），能力位仍是旧的 true ——
        //    **重启后麦克风又自己开回来了，还会去申请录音权限**。
        //    face 必须原样带过去（copy），否则家属选的摄像头通道会被这一下悄悄抹掉。
        Config.setChannels(Config.channels.copy(voice = b.swVoice.isChecked))
        Config.careRemind = b.swCare.isChecked
        Config.save(this)
    }

    private fun rateFrom(progress: Int): Float = (0.5f + progress / 10f)

    // ------------------------------------------------------------- 诊断 / 预生成

    private fun diagnostics(): String = buildString {
        val bundled = AudioCache.bundledCount(this@SettingsActivity)
        val cached = AudioCache.cachedCount(this@SettingsActivity)
        append("内置语音包 ").append(bundled).append(" 句（随 APK 发布，不联网也能念）").append('\n')
        append("本地缓存   ").append(cached).append(" 句").append('\n')
        append("模式      ")
            .append(if (Config.cloudEnabled) "云端增强已开" else "纯本地（没填 Key，整条流程照样跑）")
            .append('\n')
        append("音色      ").append(Config.ttsVoice).append('\n')
        append("语速      ").append("%.1f".format(Config.speechRate)).append('\n')
        append("方言      ").append(Config.dialect.ifBlank { "（不讲，用普通话）" }).append('\n')
        append("实际指令  ").append(Config.dialectInstruction.ifBlank { "（不发指令）" }).append('\n')

        // 内置包是按固定音色+语速生成的，改了这两项就全部不命中 —— 必须提前说，
        // 否则现象是「明明打包了，怎么又念普通话」，比没打包还难查。
        if (!AudioCache.packMatchesConfig()) {
            append("⚠️ 音色或语速被改过，内置语音包不再命中（它是按 ")
                .append(AudioCache.PACK_VOICE).append(" / ")
                .append("%.1f".format(AudioCache.PACK_RATE)).append(" 生成的）。\n")
            append("    改回默认值即可恢复；或联网长按「测试云端」按新设置重新预生成。\n")
        }
        if (Config.dialectVoiceMismatch) {
            append("⚠️ 音色和方言不搭：方言指令只有 ")
                .append(Config.VOICE_DIALECT_CAPABLE)
                .append(" 吃得下，现在音色填的是 ").append(Config.ttsVoice)
                .append("，请求会被服务端拒。\n")
        }
        // 诊断行必须读**能力位**，不是 inputMode —— 两者一旦脱节，
        // 这行就会变成「显示关了、实际还开着」，把唯一能核对的地方也弄脏。
        val faceBit = if (Config.channels.face) " + 点头 / 眨眼" else ""
        append("回答方式  ").append(
            when {
                !Config.channels.voice -> "只用按键$faceBit（麦克风不启动、不申请录音权限）"
                !Config.cloudEnabled -> "哼一声 + 按键$faceBit（没填 Key，走本地数声数）"
                else -> "应一声 + 按键$faceBit（哪样方便用哪样）"
            }
        ).append('\n')
        append("护理提醒  ").append(
            if (Config.careRemind) "开（白天每 2 小时翻身，夜间不超过 3 小时）" else "已关"
        ).append('\n')
        append("云端模型  ").append(Config.chatModel)
            .append(" / ").append(Config.asrModel)
            .append(" / ").append(Config.ttsModel)
    }

    /**
     * 把题库里所有要播的句子一次性合成好、存成本地 mp3。
     *
     * ⚠️ 正常情况下**不需要跑这个** —— 那 47 句 × 9 套音色已经随 APK 内置了
     *    （见 [AudioCache.releaseBundled]），装完就能离线念方言。
     *    这个动作只在**改了音色或语速**之后才有意义：缓存 key 里带着这两个值，
     *    一改就全部不命中，得按新参数重新生成一遍。
     *
     * 句子清单取自 [QuestionBank.speakables] —— 单一真源，新增问句会自动跟上，
     * 漏一句那一句在断网时就静默退回普通话。
     */
    private fun pregenerate() {
        save()
        if (!Config.cloudEnabled) {
            b.tvStatus.text = "要先填 API Key 才能预生成。"
            return
        }
        // 提前拦一道：音色和方言不搭的话，47 句会一句不剩地全失败。
        // 与其让人等两分钟看一屏失败，不如先说清楚。
        if (Config.dialectVoiceMismatch) {
            b.tvStatus.text = buildString {
                append("先改配置再生成。\n\n")
                append("方言「").append(Config.dialect).append("」配不上音色「")
                append(Config.ttsVoice).append("」。\n")
                append("实测只有 ").append(Config.VOICE_DIALECT_CAPABLE)
                append(" 吃得下方言指令，其余系统音色会被服务端直接拒。\n")
                append("把「合成音色」改成 ").append(Config.VOICE_DIALECT_CAPABLE)
                append("（或把方言改回「不讲方言」）再长按一次。")
            }
            return
        }
        val lines = QuestionBank.speakables

        scope.launch {
            var ok = 0
            var fail = 0
            for ((i, s) in lines.withIndex()) {
                b.tvStatus.text = "预生成中… ${i + 1}/${lines.size}\n$s"
                if (AudioCache.get(this@SettingsActivity, s) != null) {
                    ok++
                    continue
                }
                val bytes = withContext(Dispatchers.IO) { Bailian.tts(s) }
                if (bytes != null && AudioCache.put(this@SettingsActivity, s, bytes) != null) {
                    ok++
                } else {
                    fail++
                }
            }
            b.tvStatus.text = buildString {
                append("按新音色/语速重新生成完毕：成功 ").append(ok).append(" 句，失败 ").append(fail).append(" 句。\n")
                if (fail > 0) {
                    append("先查这两处：① 音色要配 ")
                    append(Config.VOICE_DIALECT_CAPABLE)
                    append("；② 方言和音色搭配。都对了还失败，就看 Key 和余额。\n")
                }
                append("现在拔掉网线，整套流程照样能出声。")
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
