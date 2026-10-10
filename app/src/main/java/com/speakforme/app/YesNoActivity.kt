package com.speakforme.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.speakforme.app.audio.AudioCache
import com.speakforme.app.audio.LevelMeter
import com.speakforme.app.audio.Speaker
import com.speakforme.app.core.AnchorTrial
import com.speakforme.app.core.Answer
import com.speakforme.app.core.FaceExpression
import com.speakforme.app.core.ResponseFeatures
import com.speakforme.app.core.VoiceText
import com.speakforme.app.core.YesNoLearner
import com.speakforme.app.databinding.ActivityYesNoBinding
import com.speakforme.app.face.FaceChannel
import com.speakforme.app.sound.YesNoStore

/**
 * 「认识您」—— 第 0 层：Agent 自己出题，学他怎么表示「是」和「不是」。
 * （设计见 docs/DESIGN.md §4 第 0 层；判定逻辑在 [YesNoLearner]，这里只负责问、看、听、记）
 *
 * ══════════════════════════════════════════════════════════════════
 * 两个阶段（2026-10-10 用户拍板）
 * ══════════════════════════════════════════════════════════════════
 *
 *   【学】是、不是各 3 道（共 6 道）。三次反应一致 ⇒ 认为找到了规律。
 *   【自己验证】再出 2 道新题（一道是、一道不是），这次 Agent **先说出它读到的答案**
 *     （「我看到了，您是说是」），再揭晓。两道都对 ⇒ 学会了；对不上 ⇒ 回去再学几道。
 *
 *   ★ 为什么非要验证这一步：6 道题、脸上 50 多个读数加声音，难免有一项**碰巧**也分得开。
 *     用没见过的新题去试，是把巧合筛掉最直接的办法 —— 而且这一步是 Agent 自己做的，不需要任何人。
 *
 * ══════════════════════════════════════════════════════════════════
 * 一道题怎么走
 * ══════════════════════════════════════════════════════════════════
 *
 *   ① 「请听好。」→ 安静 1.5 秒，记下他**静息时**的脸和房间的底噪（基线）
 *   ② 设备**自己决定**响一声或不响 —— 所以设备知道正确答案
 *   ③ 「刚才是不是响了一声？」—— 念完才开始看、开始听（否则会把设备自己的声音录进去）
 *   ④ 看他、听他几秒：脸上每一项、头动、出声，相对基线变了多少 + 他按没按键
 *   ⑤ 把「正确答案 + 他的反应」记进 yesno_trials.jsonl，重新学一遍
 *   ⑥ 照实告诉他答案（「刚才确实响了一声」）—— 不说「对 / 错」，只说事实
 *
 * 🔴 纪律：
 *   · **按键永远可用**（红线 1）。按键也是一条锚：他按的和正确答案不一致，那一题作废
 *   · **界面和播报都不出现「错 / 失败 / 没看懂 / 不确定」**（红线 12）
 *   · **只存数，不存录音、不存画面**
 *   · 诊断栏照实显示设备看见、听见了什么 —— 荣耀等机型会滤掉 App 日志，这是唯一能核对的地方
 */
class YesNoActivity : AppCompatActivity() {

    companion object {
        /** 一次坐下来「学」最多几题。卒中后的人容易累 —— 宁可少问，下次接着学（记忆文件是累计的）。 */
        private const val MAX_LEARN = 12
        /** 自己验证要连着对几道。 */
        private const val VERIFY_NEEDED = 2

        private const val BASELINE_MS = 1500L
        private const val BEEP_MS = 600
        private const val AFTER_CUE_MS = 700L
        private const val DIAG_MS = 500L

        private const val ANCHOR = "beep"
        private const val PREFS = "yesno"
        private const val K_VERIFIED = "verifiedAt"

        private const val SAY_INTRO =
            "我们来认识一下。我会先响一声，或者不响，再问您刚才响没响。您用您自己的方式回答就行，点头、眨眼、出声、按键都可以。"
        private const val SAY_READY = "请听好。"
        private const val SAY_ASK = "刚才是不是响了一声？"
        private const val SAY_WAS = "刚才确实响了一声。"
        private const val SAY_WAS_NOT = "刚才是没有响的。"
        private const val SAY_READ_YES = "我看到了，您是说「是」。"
        private const val SAY_READ_NO = "我看到了，您是说「不是」。"
        private const val SAY_READ_NONE = "这一下我再多看看。"
        private const val SAY_MORE = "我再多学几道。"
        private const val SAY_DONE = "今天先到这儿。谢谢您，我记住了。"
        private const val SAY_RECHECK = "我们上次认识过了。我再问两道，看我还认不认得。"
    }

    private enum class Phase { IDLE, INTRO, BASELINE, CUE, ASKING, WINDOW, FEEDBACK, DONE }

    /** 现在是在学、在自己验证，还是已经学会了。 */
    private enum class Mode { LEARN, VERIFY, LEARNED }

    private lateinit var b: ActivityYesNoBinding
    private lateinit var speaker: Speaker
    private var face: FaceChannel? = null
    private val mic = LevelMeter()
    private var tone: ToneGenerator? = null
    private val main = Handler(Looper.getMainLooper())

    private val learner = YesNoLearner()
    private val trials = ArrayList<AnchorTrial>()
    private var learned: YesNoLearner.Result = learner.learn(emptyList())

    private var phase = Phase.IDLE
    private var mode = Mode.LEARN
    /** 每次换阶段 +1，让在途的延时回调失效（同 MainActivity 的 epoch）。 */
    private var epoch = 0
    private var started = false
    private var learnedThisSession = 0
    private var verifyStreak = 0
    /** 验证阶段第一道的答案 —— 第二道出相反的，保证「是」和「不是」都验到。 */
    private var verifyFirst: Boolean? = null

    private var truth = false
    private var pressed: Answer? = null
    private val baseline = ArrayList<FaceExpression>()
    private val answerFrames = ArrayList<FaceExpression>()
    private val basePeaks = ArrayList<Int>()
    private val answerPeaks = ArrayList<Int>()

    // —— 诊断栏用的读数 ——
    private var faceState: String = "等待启动"
    private var micState: String = "等待启动"
    private var lastFrame: FaceExpression? = null
    private var lastPeak = 0
    private var facesSeen = 0L
    private var lastFacesSeen = 0L
    private var lastFramesSent = 0L
    private var lastDiagAt = 0L

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        startSensors()
    }

    // ================================================================= 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityYesNoBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        speaker = Speaker(this)
        tone = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 90)
        } catch (_: Throwable) {
            null
        }
        face = FaceChannel(
            context = this,
            lifecycleOwner = this,
            onGesture = { },
            onAvailabilityChanged = { ok, reason ->
                main.post { faceState = if (ok) "已开" else "用不了：${reason ?: "原因不明"}" }
            },
            // 相机线程 → 主线程。所有列表只在主线程碰，不加锁
            onExpression = { e -> main.post { onFrame(e) } },
        )
        // 这几句先在后台合成成方言缓存好；第一次没缓存时系统引擎顶上
        listOf(
            SAY_INTRO, SAY_READY, SAY_ASK, SAY_WAS, SAY_WAS_NOT, SAY_READ_YES, SAY_READ_NO,
            SAY_READ_NONE, SAY_MORE, SAY_DONE, SAY_RECHECK,
        ).forEach { AudioCache.prefetchInBackground(this, VoiceText.flatten(it)) }

        trials.addAll(YesNoStore.load(this))
        learned = learner.learn(trials)
        // 上次已经学会并验证过：这次直接进「自己验证」，两道题确认还认得 —— 人会变
        val verifiedBefore = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(K_VERIFIED, 0L) > 0
        mode = if (verifiedBefore && learner.canRead(learned)) Mode.VERIFY else Mode.LEARN
        render(null)
        bindKeys()
    }

    override fun onResume() {
        super.onResume()
        val need = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) startSensors() else askPerms.launch(need.toTypedArray())
        main.post(diagTick)
        when {
            !started -> begin()
            phase != Phase.DONE -> startTrial()
        }
    }

    override fun onPause() {
        super.onPause()
        // 不可见就别看、别听、别说 —— 回来时这一题从头问，半截的题不记
        epoch++
        if (phase != Phase.DONE) phase = Phase.IDLE
        main.removeCallbacksAndMessages(null)
        speaker.stop()
        face?.stopListening()
        mic.stop()
        micState = "已关"
    }

    override fun onDestroy() {
        super.onDestroy()
        speaker.shutdown()
        face?.release()
        mic.stop()
        tone?.release()
    }

    private fun startSensors() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            if (face?.startListening() == true) faceState = "已开"
        } else {
            faceState = "没有权限 —— 只能用声音和按键"
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            micState = if (mic.start { p -> main.post { onLevel(p) } }) "已开" else "打不开，可能被别的应用占着"
        } else {
            micState = "没有权限 —— 只能用脸和按键"
        }
    }

    // ================================================================= 流程

    private fun begin() {
        started = true
        val e = ++epoch
        phase = Phase.INTRO
        if (mode == Mode.VERIFY) {
            b.tvQuestion.text = "我们认识过了"
            b.tvHint.text = "再问两道，看我还认不认得"
            speaker.speak(SAY_RECHECK) { if (e == epoch) startTrial() }
        } else {
            b.tvQuestion.text = "我们来认识一下"
            b.tvHint.text = "我响一声或者不响，再问您响没响"
            speaker.speak(SAY_INTRO) { if (e == epoch) startTrial() }
        }
    }

    private fun startTrial() {
        if (mode == Mode.LEARNED) return
        if (mode == Mode.LEARN && learnedThisSession >= MAX_LEARN) {
            finishSession(SAY_DONE, "今天先到这儿")
            return
        }
        val e = ++epoch
        phase = Phase.BASELINE
        truth = nextTruth()
        pressed = null
        b.tvQuestion.text = "请听好"
        b.tvHint.text = ""
        speaker.speak(SAY_READY) {
            if (e != epoch) return@speak
            baseline.clear()
            basePeaks.clear()
            main.postDelayed({ if (e == epoch) cue(e) }, BASELINE_MS)
        }
    }

    /**
     * 下一题答案是「是」还是「不是」。
     * ★ 学：哪边样本少就出哪边 —— 只问一边的题，学到的只是「他听到问题会有反应」。
     *   两边一样多时随机，免得他摸出「一题响一题不响」的规律、不听就答。
     * ★ 验证：第一道随机，第二道出相反的 —— 「是」和「不是」都要验到。
     */
    private fun nextTruth(): Boolean {
        if (mode == Mode.VERIFY) {
            val first = verifyFirst
            return if (first == null) Math.random() < 0.5 else !first
        }
        val recent = learner.recent(trials)
        val y = recent.count { it.truth }
        val n = recent.count { !it.truth }
        return when {
            y < n -> true
            n < y -> false
            else -> Math.random() < 0.5
        }
    }

    private fun cue(e: Int) {
        phase = Phase.CUE
        if (truth) {
            try {
                tone?.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_MS)
            } catch (_: Throwable) {
            }
        }
        main.postDelayed({ if (e == epoch) ask() }, BEEP_MS + AFTER_CUE_MS)
    }

    private fun ask() {
        val e = ++epoch
        phase = Phase.ASKING
        b.tvQuestion.text = SAY_ASK
        b.tvHint.text = ""
        speaker.speak(SAY_ASK) {
            if (e != epoch) return@speak
            openWindow(e)
        }
    }

    private fun openWindow(e: Int) {
        phase = Phase.WINDOW
        answerFrames.clear()
        answerPeaks.clear()
        b.tvHint.text = "用您自己的方式回答就行"
        val ms = (Config.waitSeconds.coerceAtLeast(6) * 1000).toLong()
        main.postDelayed({ if (e == epoch) closeWindow() }, ms)
    }

    private fun bindKeys() {
        b.btnYes.setOnClickListener { onKey(Answer.YES) }
        b.btnNo.setOnClickListener { onKey(Answer.NO) }
        b.btnRepeat.setOnClickListener {
            if (phase == Phase.ASKING || phase == Phase.WINDOW) ask()
        }
        b.btnStop.setOnClickListener { finish() }
        b.btnStop.setOnLongClickListener {
            YesNoStore.clear(this)
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(K_VERIFIED).apply()
            trials.clear()
            learned = learner.learn(trials)
            mode = Mode.LEARN
            verifyStreak = 0
            verifyFirst = null
            learnedThisSession = 0
            render(null)
            Toast.makeText(this, "已清空，从头认识", Toast.LENGTH_SHORT).show()
            if (phase == Phase.DONE) begin()
            true
        }
    }

    /** 按键 = 他这一题的回答。只在等他回答的那几秒里收；其余时候按了也不出错，只是不记。 */
    private fun onKey(a: Answer) {
        if (phase != Phase.WINDOW) return
        pressed = a
        closeWindow()
    }

    private fun closeWindow() {
        val e = ++epoch
        phase = Phase.FEEDBACK
        val feats = LinkedHashMap<String, Float>().apply {
            putAll(ResponseFeatures.of(baseline.toList(), answerFrames.toList()))
            putAll(ResponseFeatures.voice(basePeaks.toList(), answerPeaks.toList()))
        }
        // ★ 读他的答案用「加这一题之前」学到的东西 —— 用这一题学完再猜这一题，等于自己给自己出答案
        val canReadBefore = learner.canRead(learned)
        val guess = if (canReadBefore) learner.predict(feats, learned) else null
        val trial = AnchorTrial(truth, ANCHOR, feats, pressed, System.currentTimeMillis())
        trials.add(trial)
        YesNoStore.append(this, trial)
        learned = learner.learn(trials)

        val fact = if (truth) SAY_WAS else SAY_WAS_NOT
        var say = fact
        when (mode) {
            Mode.LEARN -> {
                learnedThisSession++
                if (learner.canRead(learned)) {
                    // 学出规律了 ⇒ 告诉他看出了什么，然后自己验证
                    mode = Mode.VERIFY
                    verifyStreak = 0
                    verifyFirst = null
                    say = "$fact 我好像看出来了：${howHe()}。我再问两道，看我认得对不对。"
                }
            }
            Mode.VERIFY -> {
                val read = when (guess) {
                    Answer.YES -> SAY_READ_YES
                    Answer.NO -> SAY_READ_NO
                    else -> SAY_READ_NONE
                }
                val right = guess != null && (guess == Answer.YES) == truth
                if (verifyFirst == null) verifyFirst = truth
                if (right) verifyStreak++ else {
                    // 对不上就回去学 —— 不说「错」，只说「再多学几道」
                    mode = Mode.LEARN
                    verifyStreak = 0
                    verifyFirst = null
                }
                say = "$read$fact"
                if (!right) say += SAY_MORE
                if (verifyStreak >= VERIFY_NEEDED) {
                    mode = Mode.LEARNED
                    getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putLong(K_VERIFIED, System.currentTimeMillis()).apply()
                    say = "$read$fact 我学会了：${howHe()}。以后我就这样听您的。"
                }
            }
            Mode.LEARNED -> Unit
        }
        render(Triple(trial, guess, feats))

        b.tvQuestion.text = if (mode == Mode.LEARNED) "我学会了" else fact
        b.tvHint.text = if (mode == Mode.LEARNED) howHe() else ""
        speaker.speak(say) {
            if (e != epoch) return@speak
            if (mode == Mode.LEARNED) {
                phase = Phase.DONE
            } else {
                main.postDelayed({ if (e == epoch) startTrial() }, 1200)
            }
        }
    }

    /** 「您上下点头就是「是」，左右摇头就是「不是」」—— 念给他听、写给家属看。 */
    private fun howHe(): String {
        val y = learned.best(true)?.let { ResponseFeatures.zhOf(it.feature) } ?: "…"
        val n = learned.best(false)?.let { ResponseFeatures.zhOf(it.feature) } ?: "…"
        return "您${y}就是「是」，${n}就是「不是」"
    }

    private fun finishSession(say: String, title: String) {
        ++epoch
        phase = Phase.DONE
        b.tvQuestion.text = title
        b.tvHint.text = "谢谢您"
        speaker.speak(say)
    }

    // ================================================================= 看、听

    private fun onFrame(e: FaceExpression) {
        facesSeen++
        lastFrame = e
        when (phase) {
            Phase.BASELINE -> baseline.add(e)
            Phase.WINDOW -> answerFrames.add(e)
            else -> Unit
        }
    }

    private fun onLevel(peak: Int) {
        lastPeak = peak
        when (phase) {
            Phase.BASELINE -> basePeaks.add(peak)
            Phase.WINDOW -> answerPeaks.add(peak)
            else -> Unit
        }
    }

    // ================================================================= 显示

    private fun render(last: Triple<AnchorTrial, Answer?, Map<String, Float>>?) {
        val r = learned
        val recent = learner.recent(trials)
        val sb = StringBuilder()
        sb.append(
            when (mode) {
                Mode.LEARN -> "【正在学】最近的题：答案是 ${recent.count { it.truth }}/3 · 答案不是 ${recent.count { !it.truth }}/3"
                Mode.VERIFY -> "【自己验证】已连着读对 $verifyStreak/$VERIFY_NEEDED 道"
                Mode.LEARNED -> "【✔ 学会了】${howHe()}"
            }
        ).append('\n')
        sb.append("「是」　").append(cueText(r.best(meansYes = true))).append('\n')
        sb.append("「不是」").append(cueText(r.best(meansYes = false))).append('\n')
        sb.append("记忆里共 ${trials.size} 题")
        if (r.faceless > 0) sb.append(" · 没看到也没听到 ${r.faceless} 题")
        if (r.contradicted > 0) sb.append(" · 按键与答案不一致、不算 ${r.contradicted} 题")
        if (r.refuted.isNotEmpty()) {
            sb.append("\n后来在另一边也出现过、不再算：")
                .append(r.refuted.take(6).joinToString("、") { ResponseFeatures.zhOf(it) })
        }
        b.tvLearned.text = sb.toString()

        if (last == null) {
            b.tvLast.text = ""
            return
        }
        val (t, guess, feats) = last
        val top = feats.entries
            .filter { (k, v) -> !(k.startsWith(ResponseFeatures.VOICE) && v <= 0f) }
            .sortedByDescending { (k, v) -> salience(k, v) }
            .take(5)
            .joinToString("、") { (k, v) -> "${ResponseFeatures.zhOf(k)} ${ResponseFeatures.amount(k, v)}" }
        b.tvLast.text = buildString {
            append("第 ${trials.size} 题：答案「${if (t.truth) "是" else "不是"}」")
            append(" · 按键：").append(
                when (t.pressed) {
                    Answer.YES -> "是"
                    Answer.NO -> "不是"
                    else -> "没按"
                }
            )
            append('\n').append(if (feats.isEmpty()) "那几秒没看到也没听到" else "那几秒变化最大：$top")
            guess?.let { append("\nAgent 读到的：「${if (it == Answer.YES) "是" else "不是"}」") }
        }
    }

    /** 不同单位的读数排个大致的先后：头动按 10° ≈ 系数 1.0，出声按 20 分贝 ≈ 1.0。 */
    private fun salience(k: String, v: Float): Float = when {
        k.startsWith(ResponseFeatures.HEAD) -> v / 10f
        k == ResponseFeatures.VOICE_LOUD -> v / 20f
        k.startsWith(ResponseFeatures.VOICE) -> v
        else -> v
    }

    private fun cueText(c: YesNoLearner.Cue?): String {
        if (c == null) return "还没看出来"
        val what = ResponseFeatures.zhOf(c.feature)
        val on = ResponseFeatures.amount(c.feature, c.weakestOnSide)
        val off = ResponseFeatures.amount(c.feature, c.strongestOffSide)
        val state = if (c.status == YesNoLearner.Status.CONFIRMED) "✔" else "像是，还在学"
        return "$what（每次至少 $on，另一边最多 $off · ${c.onSideCount}/${c.offSideCount} 次）$state"
    }

    private val diagTick = object : Runnable {
        override fun run() {
            renderDiag()
            main.postDelayed(this, DIAG_MS)
        }
    }

    private fun renderDiag() {
        val f = face ?: return
        val now = SystemClock.uptimeMillis()
        val dt = (now - lastDiagAt).coerceAtLeast(1)
        val sent = f.framesSent - lastFramesSent
        val seen = facesSeen - lastFacesSeen
        lastDiagAt = now
        lastFramesSent = f.framesSent
        lastFacesSeen = facesSeen

        val info = f.lastFrameInfo
        b.tvDiag.text = buildString {
            append("【设备看见、听见了什么】\n")
            append("摄像头：").append(faceState)
            append(" · 送模型 ${"%.1f".format(sent * 1000f / dt)} 帧/秒 · 认出脸 ${"%.1f".format(seen * 1000f / dt)} 帧/秒\n")
            if (info != null) {
                append("画面：${info.width}×${info.height} · 旋转 ${info.rotation}° · 行宽 ${info.rowStride}")
                append(if (info.rowStride == info.width * 4) "（整齐）" else "（有填充）").append('\n')
            }
            f.lastError?.let { append("模型报错：").append(it).append('\n') }
            append("麦克风：").append(micState).append(" · 现在 ").append(lastPeak)
            append("  ").append(bar(lastPeak)).append('\n')
            val e = lastFrame
            if (e == null) {
                append("脸：一次都还没认出来\n")
            } else {
                val p = e.pose
                append(if (p == null) "头：角度不可信\n" else "头：上下 ${p.pitch.toInt()}° 左右 ${p.yaw.toInt()}° 歪 ${p.roll.toInt()}°\n")
                val top = e.names.indices
                    .filter { e.names[it] != "_neutral" }
                    .sortedByDescending { e.scores[it] }
                    .take(4)
                    .joinToString("  ") { "${FaceExpression.zhOf(e.names[it])} ${"%.2f".format(e.scores[it])}" }
                append("脸上最大的四项：").append(top)
            }
        }
    }

    /** 电平条：一格 ≈ 6 分贝，人声下限（1600）大约在第 4 格。 */
    private fun bar(peak: Int): String {
        val cells = if (peak <= 100) 0 else (20 * kotlin.math.log10(peak / 100f) / 6f).toInt().coerceIn(0, 10)
        return "▮".repeat(cells) + "▯".repeat(10 - cells)
    }
}
