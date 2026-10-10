package com.speakforme.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.speakforme.app.audio.Speaker
import com.speakforme.app.audio.VoiceAnswer
import com.speakforme.app.core.Answer
import com.speakforme.app.core.FaceExpression
import com.speakforme.app.core.FaceGesture
import com.speakforme.app.core.Question
import com.speakforme.app.core.SoundMeaning
import com.speakforme.app.core.SoundProbe
import com.speakforme.app.core.SoundProbe.Step
import com.speakforme.app.core.SoundWord
import com.speakforme.app.databinding.ActivitySoundProbeBinding
import com.speakforme.app.face.FaceChannel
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
 *
 * ④ **他答的时候，脸要一起记下来**（见 [onFaceFrame] / [submit]）。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么这一页要同时看着他的脸（2026-10-10）
 * ══════════════════════════════════════════════════════════════════
 *
 * ★ 目标变了：不是「让他回答」，是**摸清他到底怎么表示是 / 表示不是**。
 *   现在的「是 / 不是」有四套映射，**四套全是我们替他规定的**：
 *     三个大键（左绿右红）、`AnswerJudge` 的词表、四种面部动作、数声数。
 *   而他可能一样都不用 —— 也许他一疼就皱鼻子，也许他答"是"只是抬一下左眉。
 *   这些**我们预设不到**。
 *
 * ⚠️ 所以这一页不只收答案，还收**答案旁边的证据**：
 *   他答的时候，脸上哪块肌肉在动、头是什么角度 —— 和"是/不是"配对存下来。
 *   这是**唯一**能认出「他是怎么表示是/否」的办法：
 *     单个"皱眉"说明不了什么，而「他**每次**答是都皱眉、答不是从不皱眉」
 *     才能推出"皱眉 = 是"。这个统计只能从配对记录里做，别无他法。
 *   ⇒ 落盘见 [SoundDialogStore.ask] 的 `face` 与 `src` 两个参数。
 *
 * 🔴 但**不许从脸上下结论**：这一页只记录「哪块肌肉动了多少」，
 *    绝不说「他疼」「他难受」。四条红线之一是**绝不自动判定**。
 *    （技术理由同样硬：中枢性面瘫让一侧脸动不了，任何"看脸判情绪"的模型
 *      都会把面瘫脸判成悲伤 —— 错的，而且有伤害。见 FaceExpression 的类注释。）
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

        /**
         * 脸部读数多久刷一次界面。
         *
         * ★ 相机是 10fps（见 [FaceChannel] 的限流），照原样刷会让那行字一直跳 ——
         *   快得人根本看不清，看着像是坏了。按住它，让它只报"稳住了的样子"。
         */
        private const val FACE_PAINT_MS = 330L
    }

    private lateinit var b: ActivitySoundProbeBinding
    private lateinit var speaker: Speaker
    private lateinit var voice: VoiceAnswer

    /**
     * 面部通道。**只在配置允许 + 有摄像头权限时才建**。
     *
     * ⚠️ 它起不来（没权限 / 相机被占 / 模型加载失败）不影响另外两条路 ——
     *    这一页从设计上就不许因为某一条通道哑了而停住。
     */
    private var faceChannel: FaceChannel? = null

    private val main = Handler(Looper.getMainLooper())
    private val probe = SoundProbe()

    private val words = ArrayList<SoundWord>()
    private var wordIndex = -1
    private var wordId: String? = null

    /** 正在等的那个问题。作答时要**原样**传回 [SoundProbe.answer]。 */
    private var pending: Question? = null

    /** 这一问实际念出来的原话。落盘记的是它，不是题面 —— 见 [SoundDialogStore.ask]。 */
    private var lastSpoken: String = ""

    /**
     * **最近一帧**看见的脸（哪块肌肉在动、头是什么角度）。
     *
     * ★ 为什么不存全部帧、只留最近一帧：
     *   记忆文件要的是「他作答的**那一刻**」的脸，不是整个过程。
     *   相机每 100ms 一帧，全存会把文件撑到没法读
     *   （只看体积就见 [FaceExpression.encode] 的说明）。
     *
     * 🔴 **必须 @Volatile**：这一条由**相机线程**写（[onFaceFrame]）、
     *    主线程读（[submit]）。不加的话主线程可能一直读到旧引用 ——
     *    症状是记忆文件里**配错脸**，而且看不出错
     *    （又一个「不报错、但结果是错的」）。
     *
     * ⚠️ 它是**观察**，不是结论：只可能是"哪块肌肉动了多少"，
     *    绝不出现"他疼 / 他难受"。见类注释最后一节。
     */
    @Volatile
    private var latestFace: FaceExpression? = null

    /** 上一次把脸部读数刷到界面上的时间 —— 限流用，见 [FACE_PAINT_MS]。 */
    private var lastFacePaintAt = 0L

    /** 是不是第一问 —— 第一问之前要先把他刚发的那一声放回去。 */
    private var firstRound = true

    /** 已经收口（出结果 / 放弃）。收口之后按键不该再触发问答。 */
    private var settled = false

    /** 正在处理一次作答。挡住连点。 */
    private var answering = false

    /** 超时没听到应答。**算「没反应」，不算「不是」** —— 沉默不等于否认。 */
    private val timeout = Runnable {
        voice.cancel()
        // ★ 超时也要标清来源：它和"他答了但我们没懂"（UNKNOWN 无来源）
        //   在统计上完全不同 —— 一个是没反应，一个是反应了没听懂。
        submit(Answer.UNKNOWN, SoundDialogStore.Source.TIMEOUT)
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

    /**
     * 摄像头权限。
     *
     * ⚠️ 只有家属在首启时勾过「头能动 / 能眨眼」（[Config.faceUsable]）才会走到这里 ——
     *    默认是关的，所以**多数设备根本不会被问这个**。
     *    摄像头是隐私敏感项，「技术上能做」不等于「可以默认替他打开」。
     */
    private val askCam = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            beginFace()
        } else {
            // 不说道歉、不说失败 —— 少一条通道而已，另外两条还在
            b.tvFace.text = "没用摄像头 —— 声音和按键一直都在。"
        }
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
        // ★ 按键也要标上「来源」：记忆文件要能看出他这次是**靠哪条通道**答的。
        //   不标的话，以后翻记录只知道"他答了是"，不知道"他是按键答的还是应声答的"——
        //   而"他到底用不用手"正是要摸清的事之一（手不能动的病人占相当一部分）。
        b.btnYes.setOnClickListener { submit(Answer.YES, SoundDialogStore.Source.KEY_YES) }
        b.btnNo.setOnClickListener { submit(Answer.NO, SoundDialogStore.Source.KEY_NO) }
        b.btnRepeat.setOnClickListener { submit(Answer.REPEAT, SoundDialogStore.Source.KEY_REPEAT) }
        b.btnStop.setOnClickListener { onStopTapped() }
        b.tvQuestion.text = "等一下下…"

        // 面部（能动头 / 能眨眼）—— 家属勾过才申请。
        // ⚠️ 它和问答**并行**、不阻塞：权限给不给都接着问，少一条通道而已。
        if (Config.faceUsable) {
            if (hasCam()) beginFace() else askCam.launch(Manifest.permission.CAMERA)
        }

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
        // ⚠️ 面部通道持有 MediaPipe 的原生资源，**必须**释放 ——
        //    不释放的话这台设备上再次打开摄像头会报 "already initialized"，
        //    而且症状出现在**下一次**运行，跟这次看不出关系。
        faceChannel?.release()
        faceChannel = null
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
            submit(judged.answer, SoundDialogStore.Source.VOICE)
        }
        // ★ 超时（没等来任何应答）也走同一条路 —— 它是一条正常路径，不是异常。
        main.postDelayed(timeout, LISTEN_TIMEOUT_MS)
    }

    // ============================================================ 作答

    /**
     * 记一次回答（语音判出来的、按键按的、脸上做出来的、超时算的，都走这里）。
     *
     * 四条路汇成一条是有意的：**判定规则只该有一套**。
     * 分开写迟早会分叉 —— 按键那支更新信念、语音那支忘了更新，这类 bug 不看代码根本发现不了。
     *
     * @param src 这一答是**从哪条通道**来的（[SoundDialogStore.Source]）。
     *            ★ 它和 [latestFace] 一起存进记忆文件，构成**唯一一条**
     *            「他做了什么」↔「他怎么答的」配对记录 ——
     *            要认出"他是怎么表示是 / 不是的"，只能从这种配对里统计，别无他法。
     */
    private fun submit(a: Answer, src: String? = null) {
        if (settled || answering) return
        val q = pending ?: return

        answering = true
        main.removeCallbacks(timeout)
        voice.cancel()
        speaker.stop()

        // ★ 记的是**答之前**的信念排名 —— 它才是「当时它是怎么想的」。
        //   答完再取，记录的就成了"被这次回答修正之后"的分布，回看时分不清因果。
        //
        // ⚠️ face 取的是**最近一帧**，可能比他的动作晚 100ms 左右（相机是 10fps）。
        //    这个误差可以接受：我们要的是"作答前后那一眼"，不是逐帧对齐。
        //    真要对齐得让每帧回调都带上时间戳 —— 那是后话。
        SoundDialogStore.ask(
            this, wordId, q.id, lastSpoken, a, probe.ranking().take(3),
            src = src,
            face = latestFace?.encode(),
        )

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

    // ============================================================ 面部

    /**
     * 开面部通道。
     *
     * ★ **整页开一次**，不每问开关：
     *   这一页整页就是「等他应答的窗口」（[FaceChannel] 的约定是只在等待窗口里开、
     *   不全天候开）。而相机的绑定是**异步**的、要几百毫秒 ——
     *   每问重新绑一次，只会在一句几秒的问句上多出一堆来不及的失败点。
     */
    private fun beginFace() {
        val ch = ensureFaceChannel() ?: return
        // ⚠️ 起不来不用在这儿写提示 —— FaceChannel 会走 onAvailabilityChanged
        //    （见 [onFaceAvailability]）。两处都写迟早会打架。
        ch.startListening()
    }

    private fun ensureFaceChannel(): FaceChannel? {
        if (!Config.faceUsable) return null
        faceChannel?.let { return it }
        if (!hasCam()) return null

        return FaceChannel(
            context = this,
            lifecycleOwner = this,
            // ⚠️ onGesture 与 onExpression 都在**相机线程**回调 ——
            //    碰界面一律先 post 回主线程（FaceChannel 的注释里写明了这一点）。
            onGesture = { g -> main.post { onFaceGesture(g) } },
            onAvailabilityChanged = { ok, why -> main.post { onFaceAvailability(ok, why) } },
            onExpression = ::onFaceFrame,
        ).also { faceChannel = it }
    }

    /**
     * 相机线程：又看见一帧脸。
     *
     * ★ 两件事，分得很清：
     *   ① 把「最近一帧」更新掉（[latestFace]，作答时要用）—— 这一件**不许限流**，
     *      一漏就可能把最关键的那一下（他答"是"时的表情）丢掉；
     *   ② 把它刷到界面上 —— 这一件**必须限流**，
     *      10fps 原样刷会让那行字一直在跳，看着像是坏了。
     */
    private fun onFaceFrame(e: FaceExpression) {
        latestFace = e

        val now = SystemClock.uptimeMillis()
        if (now - lastFacePaintAt < FACE_PAINT_MS) return
        lastFacePaintAt = now

        main.post {
            if (!isFinishing && !isDestroyed) b.tvFace.text = "我看见：${e.describe()}"
        }
    }

    /**
     * 他做了一个**我们预设的**面部动作（点头 / 摇头 / 长闭眼 / 连眨两下）。
     *
     * 🔴 这四种动作是**我们替他规定的**，不是他自己的。所以：
     *    · 答案照收 —— 它们是已经接进主流程的通道，不在这儿重造一遍；
     *    · 但 [SoundDialogStore.Source] 里**记清是哪一种**，
     *      这样以后翻记忆文件才能看出「他到底用没用这四个动作」。
     *      真机数据若显示他从不用，那就是这四个动作选错了 ——
     *      而这件事只能靠记录发现，坐在这儿想是想不出来的。
     */
    private fun onFaceGesture(g: FaceGesture) {
        val a = when (g) {
            FaceGesture.NOD, FaceGesture.BLINK -> Answer.YES
            FaceGesture.SHAKE, FaceGesture.DOUBLE_BLINK -> Answer.NO
        }
        submit(a, SoundDialogStore.Source.FACE_PREFIX + g.name.lowercase())
    }

    /** 通道可用性变了（相机被别的应用抢走、模型加载失败……）。 */
    private fun onFaceAvailability(available: Boolean, reason: String?) {
        if (available) return
        b.tvFace.text = reason ?: "摄像头没能用上"
    }

    // ============================================================ 小工具

    private fun hasMic(): Boolean = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    private fun hasCam(): Boolean = ContextCompat.checkSelfPermission(
        this, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED
}
