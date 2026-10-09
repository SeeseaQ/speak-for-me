package com.speakforme.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.speakforme.app.Config
import com.speakforme.app.cloud.Bailian
import com.speakforme.app.core.Answer
import com.speakforme.app.core.AnswerJudge
import com.speakforme.app.core.VoicePulse
import com.speakforme.app.core.VoicePulseAnswer
import com.speakforme.app.core.VoicePulseDetector
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 在提问的等待窗口里听老人应一声。
 *
 * ★ 它补的是产品承诺里最大的一个洞：
 *   方案写「老人只要点头或应一声」，但界面上的「是 / 不是」在此之前**只能用手指按**。
 *   那就是把手机当遥控器用 —— 手不能动的病人根本用不了。
 *   这一层让「应一声」真的成立。
 *
 * 工作方式：**一轮一轮地听**，而不是一直开着麦克风。
 *   · 每轮用 [WavRecorder] 录一小段，说完 0.9 秒静音就收工
 *   · 一轮里**从头到尾没人出声** → WavRecorder 直接返回 null → **不调识别、不花一分钱**
 *   · 判出来了就停；判不出来（老人说了别的）就再开一轮
 *   所以真正花钱的只有"老人确实开口了"的那几轮。
 *
 * ⚠️ 三条它**不做**的事：
 *   ① 没配 API Key 时完全不启动 —— 方言识别本来就得靠云端，本地没有这个能力。
 *      此时按钮照旧可用，只是少了一条通道。
 *   ② 不抢按钮的判断。手指点的优先级永远最高（调用方在作答时取消监听即可）。
 *   ③ 不猜。识别出来不在「是 / 不是 / 再说一遍」里就丢掉，接着听。
 *
 * 运行时行为（阈值是否合适）必须在真机上调 —— 这里给的值是按"老人应答很短"设的保守起点。
 */
class VoiceAnswer(context: Context) {

    private companion object {
        /** 开始听之前先等一下，别把上一句播报的尾音录进去。 */
        const val ECHO_GUARD_MS = 350L

        /** 单轮最长录多久。老人应一声「嗯」通常不到 1 秒，6 秒足够宽松。 */
        const val ROUND_MAX_MS = 6000L

        /** 说过话之后静音多久算说完。应答很短，不留 2.2 秒那么长。 */
        const val ROUND_SILENCE_MS = 900L

        /** 一轮里一直没人出声，等这么久就换下一轮（换轮不花钱）。 */
        const val ROUND_NO_SPEECH_MS = 4000L

        /** 两轮之间的间隔。 */
        const val ROUND_GAP_MS = 200L

        const val MIN_WAV_BYTES = 1024L
    }

    private val appCtx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    /** 代次。每次 listen / cancel 都 +1，旧线程的回调一律作废。 */
    private val gen = AtomicInteger(0)

    @Volatile
    private var stopRequested = false

    @Volatile
    private var rec: WavRecorder? = null

    @Volatile
    private var worker: Thread? = null

    /**
     * 开始听。判出结果时 [onJudged] 会在**主线程**被调用一次，然后自动停下。
     * 没判出来就一直听，直到 [cancel] 或 [shutdown]。
     */
    fun listen(onJudged: (AnswerJudge.Judgement) -> Unit) {
        if (!Config.inputMode.usesVoice) return // 这台设备配成了「只用按键」
        // ★ 2026-10-10 去掉了一条 `if (!Config.cloudEnabled) return`。
        //   原来没有识别能力就整条声音通道都不开 —— 等于把农村那台没联网、
        //   没填 Key 的旧手机上「不用手也能答」这件事整个否掉了。
        //   现在录的时候顺手把电平喂给 [VoicePulseDetector]，"哼一声 / 哼两声"
        //   完全在本地就能认出来（只看音量包络，不认识内容）。
        if (!hasMic()) return // 没权限就别起轮次 —— 每轮都起不来会变成空转到天荒地老

        cancel()
        val myGen = gen.incrementAndGet()
        stopRequested = false

        val ctx = appCtx
        worker = Thread({
            if (pause(ECHO_GUARD_MS)) return@Thread
            while (!stopRequested && gen.get() == myGen) {
                if (round(ctx, myGen, onJudged)) return@Thread
                if (stopRequested || gen.get() != myGen) return@Thread
                if (pause(ROUND_GAP_MS)) return@Thread
            }
        }, "voice-answer").also { it.start() }
    }

    /** 停止收听（作答、切页、退出时都要调）。异步收口，不会卡住界面。 */
    fun cancel() {
        stopRequested = true
        gen.incrementAndGet()
        rec = null
        worker?.interrupt()
        worker = null
    }

    // ------------------------------------------------------------ 一轮

    /** @return true = 已经判出结果，可以收工了 */
    private fun round(ctx: Context, myGen: Int, onJudged: (AnswerJudge.Judgement) -> Unit): Boolean {
        val file = File(ctx.cacheDir, "voice_answer.wav")
        val r = WavRecorder(file)

        // ★ 哼声这条子路：录的同时把每帧电平喂给判定器。
        //   它数的是"哼了几声"，不是"说了什么" —— 所以**不需要识别能力**。
        //   ⚠️ 只在没有识别能力时才启用：有网时识别给的信息更细
        //      （"嗯"和"嗯嗯"都在 AnswerJudge 的词表里），不该退化成"靠数声数猜" ——
        //      那种退化会把「嗯嗯」（是）听成「两声」（不是），方向正好相反。
        val wantPulse = !Config.cloudEnabled
        val detector = VoicePulseDetector()
        val pulse = AtomicReference<VoicePulse?>(null)

        val started = r.start(
            maxMillis = ROUND_MAX_MS,
            silenceStopMillis = ROUND_SILENCE_MS,
            noSpeechMillis = ROUND_NO_SPEECH_MS,
            onLevel = { now, peak ->
                if (wantPulse && pulse.get() == null) {
                    detector.onLevel(now, peak)?.let { pulse.set(it) }
                }
            },
        )
        if (!started) return false
        rec = r

        // 等它自己停：说完静音就停，一直没人说话也会在 ROUND_NO_SPEECH_MS 之后停
        var waited = 0L
        while (r.isRecording && !stopRequested && gen.get() == myGen && waited < ROUND_MAX_MS + 2000) {
            if (pause(80)) break
            waited += 80
        }

        val out = try {
            r.stop()
        } catch (_: Throwable) {
            null
        }
        if (rec === r) rec = null
        if (stopRequested || gen.get() != myGen) return false

        // ★ 先看哼声这条子路判出来没有 —— 判出来了就**省下这一笔识别**。
        //   哼一声本来就没有词，识别也认不出任何文本；能认的是"数了几声"，
        //   而那件事在本地已经做完了。
        pulse.get()?.let { p ->
            val judged = AnswerJudge.Judgement(
                answer = VoicePulseAnswer.of(p),
                heard = VoicePulseAnswer.describe(p),
                confident = VoicePulseAnswer.confident(p),
            )
            main.post {
                if (!stopRequested && gen.get() == myGen) onJudged(judged)
            }
            return true
        }

        // null = 这一轮没人说话。不是错误，是常态 —— 直接换下一轮，不花任何识别费用。
        if (out == null || !out.exists() || out.length() < MIN_WAV_BYTES) return false

        // 走到这里说明要真的送识别了。没有识别能力就到此为止 ——
        // 这一轮的结论只能是"没听出来"，交给下一轮重新等（不猜、不默认）。
        if (!Config.cloudEnabled) return false

        val text = try {
            Bailian.asr(out.readBytes())
        } catch (_: Throwable) {
            null
        } ?: return false
        if (stopRequested || gen.get() != myGen) return false

        val judged = AnswerJudge.judge(text)
        // 说了别的话（不在「是 / 不是 / 再说一遍」里）：丢掉，接着听。
        if (judged.answer == Answer.UNKNOWN) return false

        main.post {
            if (!stopRequested && gen.get() == myGen) onJudged(judged)
        }
        return true
    }

    private fun hasMic(): Boolean = ContextCompat.checkSelfPermission(
        appCtx, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    /** 可被中断的等待。@return true = 被中断（说明该退出了） */
    private fun pause(ms: Long): Boolean = try {
        Thread.sleep(ms)
        false
    } catch (_: InterruptedException) {
        true
    }
}
