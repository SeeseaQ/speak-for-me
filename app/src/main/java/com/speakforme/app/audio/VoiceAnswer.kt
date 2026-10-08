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
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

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
        if (!Config.cloudEnabled) return // 没有识别能力，别白开麦克风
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
        if (!r.start(ROUND_MAX_MS, ROUND_SILENCE_MS, ROUND_NO_SPEECH_MS)) return false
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
        // null = 这一轮没人说话。不是错误，是常态 —— 直接换下一轮，不花任何识别费用。
        if (out == null || !out.exists() || out.length() < MIN_WAV_BYTES) return false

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
