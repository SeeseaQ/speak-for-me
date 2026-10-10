package com.speakforme.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.speakforme.app.audio.Speaker
import com.speakforme.app.audio.VoiceAnswer
import com.speakforme.app.core.Answer
import com.speakforme.app.core.Question
import com.speakforme.app.core.SoundMeaning
import com.speakforme.app.core.SoundProbe
import com.speakforme.app.core.SoundProbe.Step
import com.speakforme.app.core.SoundWord
import com.speakforme.app.databinding.ActivitySoundProbeBinding
import com.speakforme.app.sound.SoundDialogStore
import com.speakforme.app.sound.SoundStore
import java.io.File

/**
 * 破译一声 —— Agent 用语音问，病人答是 / 不是。
 *
 * ══════════════════════════════════════════════════════════════════
 * 这一页替掉了什么
 * ══════════════════════════════════════════════════════════════════
 *
 * 原来它是**一个输入框**：家属打上「疼」两个字，就算给这一声定了名。
 * 那条路对床边这个场景是断的：
 *   · 病人说不出话，也可能看不懂字
 *   · 农村家里没有护工，家属（常常是老伴）未必会打中文
 *   · 就算打出来了，那还是**家属猜的**，病人从没确认过
 *
 * ★ 现在改成「问本人」：设备念一句「您这一声，是表示身上疼吗？」，
 *   他用他已经会的方式（嗯一声 / 点头 / 按一下键）答是或不是。
 *   问什么由 [SoundProbe] 决定 —— 那是主流程同一套贝叶斯收敛，
 *   有实测背书（20 个需求全部收敛、平均 6.65 问）；这里只负责把它问出来、听回来。
 *
 * ══════════════════════════════════════════════════════════════════
 * 三条不许违背的纪律
 * ══════════════════════════════════════════════════════════════════
 *
 * ① **先念完，再开听**（见 [say]）。
 *    顺序反了就会把设备自己的播报录进去，而那段音频还要送识别。
 *
 * ② **认不出来时不许说「失败」**（见 [onUnclear]）。
 *    文案里不许出现失败 / 错误 / 没能 / 不确定 ——
 *    这不是他表达的问题，是这一声不在我们认识的范围里。
 *    连「努力了但没有回应」这条路径本身都要避免：它是习得性无助的标准成因。
 *
 * ③ **按键永远可用**。语音只是多开一条路，不是换一条路 ——
 *    手不能动、或者屋里太吵的时候，三个大键还得在，而且随时能按。
 */
class SoundProbeActivity : AppCompatActivity() {

    companion object {
        /** 进来时告诉它「要破译的是哪个词条」。 */
        const val EXTRA_WORD_ID = "wordId"

        /**
         * 刚录下来的那一声放在哪。
         *
         * 🔴 这是和 [SoundActivity] 之间的**约定** —— 两边必须指向同一个文件，
         *    所以只在这里定义一次，那边引用这个常量。
         *    各写各的字面量，迟早会有一边改了另一边没改（就是那种「看不到的失败」）。
         */
        const val TEACH_WAV = "sound_teach.wav"

        /**
         * 听多久没有应答就当「没反应」。
         *
         * ⚠️ 只在**确实开着语音通道**时才计时（见 [startListening]）——
         *    否则家属正等着病人按键，界面先自己跳到下一问，那就荒唐了。
         */
        private const val LISTEN_TIMEOUT_MS = 14_000L
    }

    private lateinit var b: ActivitySoundProbeBinding
    private lateinit var speaker: Speaker
    private lateinit var voice: VoiceAnswer

    private val main = Handler(Looper.getMainLooper())
    private val probe = SoundProbe()

    private val words = ArrayList<SoundWord>()
    private var wordIndex = -1
    private var wordId: String? = null

    /** 正在等的那个问题。作答时要**原样**传回 [SoundProbe.answer]。 */
    private var pending: Question? = null

    /** 这一问实际念出来的原话。落盘记的是它，不是题面 —— 见 [SoundDialogStore.ask]。 */
    private var lastSpoken: String = ""

    /** 是不是第一问 —— 第一问之前要先把他刚发的那一声放回去。 */
    private var firstRound = true

    /** 已经收口（出结果 / 放弃）。收口之后按键不该再触发问答。 */
    private var settled = false

    /** 正在处理一次作答。挡住连点。 */
    private var answering = false

    /** 超时没听到应答。**算「没反应」，不算「不是」** —— 沉默不等于否认。 */
    private val timeout = Runnable {
        voice.cancel()
        submit(Answer.UNKNOWN)
    }

    private val askMic = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            b.tvProgress.text = "没给麦克风权限。用下面三个键答也一样。"
        }
        // 无论给不给，问题都要问出来 —— 不给的话只是少一条通道
        nextRound()
    }

    // ============================================================ 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySoundProbeBinding.inflate(layoutInflater)
        setContentView(b.root)

        speaker = Speaker(this)
        voice = VoiceAnswer(this)

        val id = intent.getStringExtra(EXTRA_WORD_ID)
        words.clear()
        words.addAll(SoundStore.load(this))
        wordIndex = words.indexOfFirst { it.id == id }
        wordId = if (wordIndex >= 0) words[wordIndex].id else null

        b.tvWho.text = "正在听懂${Config.elderName}的这一声"
        b.btnYes.setOnClickListener { submit(Answer.YES) }
        b.btnNo.setOnClickListener { submit(Answer.NO) }
        b.btnRepeat.setOnClickListener { submit(Answer.REPEAT) }
        b.btnStop.setOnClickListener { onStopTapped() }
        b.tvQuestion.text = "等一下下…"

        if (hasMic()) {
            nextRound()
        } else {
            // 先讲用途再要权限，不在启动时无声地弹框
            b.tvProgress.text = "他应一声就行 —— 需要个麦克风权限。"
            askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(timeout)
        voice.cancel()
        speaker.shutdown()
        super.onDestroy()
    }

    // ============================================================ 一轮问答

    private fun nextRound() {
        if (settled) return

        when (val step = probe.next()) {

            is Step.Ask -> {
                pending = step.question
                lastSpoken = step.spoken
                b.tvQuestion.text = step.spoken
                b.tvProgress.text = "第 ${step.index} 句"
                askThenListen(step.spoken)
            }

            is Step.Decoded -> {
                settled = true
                onDecoded(step)
            }

            is Step.Unclear -> {
                settled = true
                onUnclear(step)
            }
        }
    }

    /**
     * 第一问之前，先把他刚发的那一声放回去。
     *
     * ★「您这一声」这四个字得有**指代对象**。失语症患者的听觉工作记忆很短
     *   （这正是 PAS 一次只给一个选项的原因），不给他听一遍，
     *   他不知道自己刚才发的是什么，也就没法判断"我说的是不是疼"。
     *
     * ⚠️ 只在第一问做。后面几问再放，就变成每问都重复一遍同一个声音，
     *    反而盖过了问句本身。
     */
    private fun askThenListen(text: String) {
        val wasFirst = firstRound
        firstRound = false

        val teach = File(cacheDir, TEACH_WAV)
        if (wasFirst && teach.isFile) {
            speaker.play(teach) { say(text) }
        } else {
            say(text)
        }
    }

    /**
     * 念问句，**念完才开听**。
     *
     * 🔴 顺序不能反。反了会把设备自己的播报录进去，而那段音频还要送识别 ——
     *    会识别成「不是」或者一串噪声。主流程里也是这个顺序。
     */
    private fun say(text: String) {
        speaker.speak(text) { startListening() }
    }

    private fun startListening() {
        if (settled) return

        // ⚠️ 不设超时是**必须**的：设了就会在十几秒后自动算「没反应」，
        //    而家属此时可能正等着病人按键 —— 那等于设备替他回答了。
        //    通道没开、或者没权限，就让按键成为唯一的答案来源。
        if (!Config.inputMode.usesVoice) return
        if (!hasMic()) return

        voice.listen { judged ->
            main.removeCallbacks(timeout)
            submit(judged.answer)
        }
        // ★ 超时（没等来任何应答）也走同一条路 —— 它是一条正常路径，不是异常。
        main.postDelayed(timeout, LISTEN_TIMEOUT_MS)
    }

    // ============================================================ 作答

    /**
     * 记一次回答（语音判出来的、按键按的、超时算的，都走这里）。
     *
     * 三条路汇成一条是有意的：**判定规则只该有一套**。
     * 分开写迟早会分叉 —— 按键那支更新信念、语音那支忘了更新，这类 bug 不看代码根本发现不了。
     */
    private fun submit(a: Answer) {
        if (settled || answering) return
        val q = pending ?: return

        answering = true
        main.removeCallbacks(timeout)
        voice.cancel()
        speaker.stop()

        // ★ 记的是**答之前**的信念排名 —— 它才是「当时它是怎么想的」。
        //   答完再取，记录的就成了"被这次回答修正之后"的分布，回看时分不清因果。
        SoundDialogStore.ask(this, wordId, q.id, lastSpoken, a, probe.ranking().take(3))

        probe.answer(q, a)
        nextRound()
        answering = false
    }

    // ============================================================ 收口

    private fun onDecoded(step: Step.Decoded) {
        val i = wordIndex
        if (i >= 0) {
            val w = words[i]
            // ★ label 在这里被**一起换掉**，因为从这一刻起它的含义变了：
            //   不再是家属打进去的猜名，而是病人确认过的意思。
            //   落到文件里就是 meaning = "about:N02"，label 只是它的显示名。
            words[i] = w.withMeaning(SoundMeaning.About(step.need.id)).copy(label = step.need.label)
            SoundStore.save(this, words)
            SoundDialogStore.decoded(
                this, wordId, step.need.id, step.need.label, step.asked, step.confidence
            )
        }

        b.tvQuestion.text = "记住了。\n\n这一声是「${step.need.label}」"
        b.tvProgress.text = "问了 ${step.asked} 句 · 以后他一这样，我就知道了"
        b.btnRow.visibility = View.GONE
        b.btnStop.text = "好了"
    }

    private fun onUnclear(step: Step.Unclear) {
        SoundDialogStore.unclear(this, wordId, step.asked, step.reason)

        // 🔴 这一段文案是这一页最要紧的地方。
        //    不能说「失败」「错误」「没能」「不确定」——
        //    这一声只是不在我们认识的范围里，不是他表达得不对。
        //    也不能让他觉得"白试了一场"：三个键还在，而且一直会在。
        b.tvQuestion.text = "这一声我记下了。\n\n按键、点头都行 —— 那些我一直懂。"
        // ⚠️ 用 transcript 的条数，不用 [Step.Unclear.asked] ——
        //    后者只数**有效的**问答（沉默不算），全是"没反应"时它会显示成「问了 0 句」。
        b.tvProgress.text = "问了他 ${probe.transcript.size} 句"
        b.btnRow.visibility = View.GONE
        b.btnStop.text = "好了"
    }

    private fun onStopTapped() {
        main.removeCallbacks(timeout)
        voice.cancel()
        speaker.stop()
        // 收口之后点「好了」是正常退出，不算中途放弃 —— 别在记忆文件里写成 aborted
        if (!settled) SoundDialogStore.aborted(this, wordId, probe.asked)
        finish()
    }

    // ============================================================ 小工具

    private fun hasMic(): Boolean = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED
}
