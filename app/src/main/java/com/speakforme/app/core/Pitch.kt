package com.speakforme.app.core

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 一小帧（10 毫秒一步）的音高读数。
 *
 * @param f0 基频（Hz）。这一帧不是周期性的声音（静音、噪声、敲击）= null
 * @param clarity 周期性有多强（0~1）。人哼出来的声音是一遍遍重复的波形，接近 1；
 *                游戏里的爆炸、脚步、翻身摩擦是乱的，接近 0
 * @param rms 响度（[-1, 1] 域的均方根）
 */
class PitchFrame(val tMs: Long, val f0: Float?, val clarity: Float, val rms: Float)

/**
 * 音高追踪 —— YIN（de Cheveigné & Kawahara 2002）。**纯数学、不用模型、不联网。**
 *
 * ★ 为什么要它（2026-10-11 真机逼出来的）：
 *   开发侧受试用两种「嗯」答题 —— 简单点一下的「嗯」= 是，带一个顿挫的「嗯」= 不是。
 *   而「认识您」页原来只量**音量**（每 0.1 秒一个峰值），两种「嗯」在数据里一模一样；
 *   舍友在旁边打游戏，三道题都被记成「响了 2.5–3.6 秒、好几声」。
 *   两种「嗯」差在**音调怎么走、中间有没有顿** —— 和普通话的声调是同一回事，只看音量看不出来。
 *
 * ★ 顺带的好处：「是不是人在哼」改由**周期性**判，不只靠音量。
 *   ⚠️ 挡得住爆炸、脚步、敲击；挡不住游戏背景音乐和旁人说话（它们也是周期性的）——
 *      那是 [VoiceOwner] 的事。
 *
 * 用法：录音线程上把每次读到的 PCM 喂给 [feed]，它按 10 毫秒一步吐出 [PitchFrame]。
 * 不留音频：内部只留不到一帧的尾巴，用来接上下一次读到的数据。
 */
class PitchTracker(
    private val sampleRate: Int = SoundFrames.SAMPLE_RATE,
    /** 最低能认的音高。老年男性哼声可以低到 80 Hz 上下，留一点余量。 */
    minHz: Float = 70f,
    /** 最高。老年女性的哼声很少过 400 Hz。 */
    maxHz: Float = 500f,
    hopMs: Int = 10,
    winMs: Int = 25,
    /** YIN 的阈值：累积均值归一化差函数低于它才算「找到周期」。论文推荐 0.10~0.15。 */
    private val threshold: Float = 0.15f,
) {
    private val hop = sampleRate * hopMs / 1000
    private val win = sampleRate * winMs / 1000
    private val tauMin = (sampleRate / maxHz).toInt()
    private val tauMax = (sampleRate / minHz).toInt()
    private val need = win + tauMax

    private var buf = FloatArray(0)
    private var consumed = 0L // 已经滑过去的采样数 —— 只用来给帧打时间戳

    private val d = FloatArray(tauMax + 1)

    /** 喂一段 16 bit PCM。返回这段新凑齐的帧（可能为空）。 */
    fun feed(pcm: ShortArray, n: Int = pcm.size): List<PitchFrame> {
        if (n <= 0) return emptyList()
        val merged = FloatArray(buf.size + n)
        System.arraycopy(buf, 0, merged, 0, buf.size)
        for (i in 0 until n) merged[buf.size + i] = pcm[i] / 32768f

        val out = ArrayList<PitchFrame>()
        var off = 0
        while (off + need <= merged.size) {
            out.add(frameAt(merged, off, (consumed + off) * 1000 / sampleRate))
            off += hop
        }
        consumed += off
        buf = merged.copyOfRange(off, merged.size)
        return out
    }

    fun reset() {
        buf = FloatArray(0)
        consumed = 0L
    }

    private fun frameAt(x: FloatArray, off: Int, tMs: Long): PitchFrame {
        var e = 0.0
        for (j in 0 until win) e += x[off + j] * x[off + j]
        val rms = sqrt(e / win).toFloat()
        if (rms < 1e-4f) return PitchFrame(tMs, null, 0f, rms)

        // ① 差函数 d(τ) = Σ (x_j − x_{j+τ})²
        for (tau in 1..tauMax) {
            var s = 0f
            for (j in 0 until win) {
                val diff = x[off + j] - x[off + j + tau]
                s += diff * diff
            }
            d[tau] = s
        }
        // ② 累积均值归一化：d'(τ) = d(τ) · τ / Σ_{1..τ} d —— 消掉「τ 越小越像」的偏差
        var run = 0f
        d[0] = 1f
        for (tau in 1..tauMax) {
            run += d[tau]
            d[tau] = if (run > 0f) d[tau] * tau / run else 1f
        }
        // ③ 第一个低于阈值的谷底；没有就取全局最小（但那时周期性弱，clarity 会如实偏低）
        var best = -1
        var tau = tauMin
        while (tau <= tauMax) {
            if (d[tau] < threshold) {
                while (tau + 1 <= tauMax && d[tau + 1] < d[tau]) tau++
                best = tau
                break
            }
            tau++
        }
        if (best < 0) {
            best = tauMin
            for (t in tauMin..tauMax) if (d[t] < d[best]) best = t
        }
        val clarity = (1f - d[best]).coerceIn(0f, 1f)
        // ④ 抛物线插值，让音高不被整数 τ 卡成台阶（150 Hz 附近一格 ≈ 1.4 Hz）
        val refined = if (best in (tauMin + 1) until tauMax) {
            val a = d[best - 1]
            val b = d[best]
            val c = d[best + 1]
            val den = a - 2 * b + c
            if (den != 0f) best + 0.5f * (a - c) / den else best.toFloat()
        } else {
            best.toFloat()
        }
        val f0 = if (d[best] < threshold * 2) sampleRate / refined else null
        return PitchFrame(tMs, f0, clarity, rms)
    }
}

/**
 * 一次回答里，他那一声（或几声）的**音调走向**。全部用半音（对数）算 —— 男声女声、
 * 高嗓低嗓同样升了「三个半音」听起来是一样的升法，用 Hz 就不是。
 */
class PitchShape(
    /** 有周期性的声音总共多长（秒）。 */
    val voicedS: Float,
    /** 几段（中间断开超过 [PitchContour.Params.gapMs] 算两段）。 */
    val segments: Int,
    val startHz: Float,
    val endHz: Float,
    /** 结尾比开头高多少半音（≥ 0）。 */
    val riseSt: Float,
    /** 结尾比开头低多少半音（≥ 0）。 */
    val fallSt: Float,
    /** 先降后升：中间比两头都低多少半音（取两头里较小的那个差）。 */
    val dipSt: Float,
    /** 先升后降：中间比两头都高多少半音。 */
    val peakSt: Float,
    /** 音高轨迹，每 [PitchContour.Params.traceStepMs] 一个点，只给诊断栏画图用。 */
    val trace: List<Float>,
    /** 哼声从哪一刻到哪一刻（[PitchFrame.tMs] 的时间轴）—— 用来从录音里切出这一声交给 YAMNet。 */
    val fromMs: Long = 0L,
    val toMs: Long = 0L,
    /** 窗口里另外还有几团成调的声音（没算进来）—— 多半是旁人、电视、游戏。 */
    val otherGroups: Int = 0,
) {
    fun describe(): String = buildString {
        append(String.format(java.util.Locale.US, "%.1f 秒", voicedS))
        append(" · ").append(segments).append(" 段")
        append(" · ").append(startHz.toInt()).append("→").append(endHz.toInt()).append(" Hz")
        val turn = when {
            dipSt >= 1f && dipSt >= peakSt -> String.format(java.util.Locale.US, "先降后升 %.1f 半音", dipSt)
            peakSt >= 1f -> String.format(java.util.Locale.US, "先升后降 %.1f 半音", peakSt)
            riseSt >= 1f -> String.format(java.util.Locale.US, "上扬 %.1f 半音", riseSt)
            fallSt >= 1f -> String.format(java.util.Locale.US, "下降 %.1f 半音", fallSt)
            else -> "平"
        }
        append(" · ").append(turn)
        if (otherGroups > 0) append(" · 另有 ").append(otherGroups).append(" 团别的声音没算")
    }
}

object PitchContour {

    data class Params(
        /** 周期性至少这么强才算「人在哼」。 */
        val clarityMin: Float = 0.75f,
        /** 响度至少是安静时的这么多倍 —— 周期性的底噪（电流声、风扇）也被挡掉。 */
        val rmsOverNoise: Float = 2.5f,
        /** 绝对下限，安静房间里别把耳语级的东西当成哼。 */
        val rmsFloor: Float = 0.01f,
        /** 中间断开超过这么久算「顿了一下」。 */
        val gapMs: Int = 60,
        /** 断开超过这么久就不是「顿」，是另一声 / 另一件事（分团）。 */
        val groupGapMs: Int = 350,
        /** 一段至少这么长才算 —— 单独一两帧的周期性多半是巧合。 */
        val minSegMs: Int = 60,
        /** 相邻两帧音高跳超过这么多半音，当成追踪错误（八度跳）丢掉。 */
        val jumpSt: Float = 7f,
        /** 两头各取多长来定「起点 / 终点」音高（取中位数，抗抖）。 */
        val endMs: Int = 60,
        val traceStepMs: Int = 40,
    )

    /**
     * @param baseline 他安静时那 1.5 秒的帧 —— 定「这个房间多吵」
     * @return 这几秒里没有像样的哼声 = null（**没听到，不是 0**）
     */
    fun of(baseline: List<PitchFrame>, window: List<PitchFrame>, p: Params = Params()): PitchShape? {
        if (window.isEmpty()) return null
        val noise = median(baseline.map { it.rms }) ?: 0f
        val rmsLine = max(p.rmsFloor, noise * p.rmsOverNoise)
        val step = if (window.size >= 2) (window[1].tMs - window[0].tMs).coerceAtLeast(1) else 10L

        // ① 哪些帧算「他在哼」
        val voiced = window.map { it.f0 != null && it.clarity >= p.clarityMin && it.rms >= rmsLine }

        // ② 切段：断开超过 gapMs 才算分段；太短的段丢掉
        val segs = ArrayList<IntRange>()
        var start = -1
        var lastOn = -1
        for (i in window.indices) {
            if (!voiced[i]) continue
            if (start < 0) start = i
            else if ((i - lastOn - 1) * step > p.gapMs) {
                segs.add(start..lastOn)
                start = i
            }
            lastOn = i
        }
        if (start >= 0) segs.add(start..lastOn)
        val pieces = segs.filter { (it.last - it.first + 1) * step >= p.minSegMs }
        if (pieces.isEmpty()) return null

        // ③ 分「团」，只要最响的那一团。
        // 🔴 2026-10-11 真机：舍友在旁边打游戏，游戏里成调的声音（配乐、角色语音）也是周期性的。
        //    原来把窗口里所有成调的段串成一条 —— 5 道题全被判成「中间一顿」、一声「嗯」长达 1–3 秒，
        //    他的两种「嗯」被淹在里面分不开。
        //    ⇒ 隔开超过 groupGapMs 的算另一团（另一件事）；他离手机最近，他的那一声能量最大。
        //    「中间一顿」只在这一团**里面**数 —— 顿是 0.1 秒级的，不是隔了半秒的另一声。
        val groups = ArrayList<MutableList<IntRange>>()
        for (r in pieces) {
            val g = groups.lastOrNull()
            if (g != null && (r.first - g.last().last - 1) * step <= p.groupGapMs) g.add(r) else groups.add(mutableListOf(r))
        }
        val kept = groups.maxByOrNull { g -> g.sumOf { r -> r.sumOf { i -> (window[i].rms * window[i].rms).toDouble() } } }!!

        // ③ 段里的音高（半音），去掉八度跳
        val st = ArrayList<Float>()
        val ts = ArrayList<Long>()
        for (r in kept) for (i in r) {
            if (!voiced[i]) continue
            val s = semitones(window[i].f0!!)
            if (st.isNotEmpty() && kotlin.math.abs(s - st.last()) > p.jumpSt) continue
            st.add(s)
            ts.add(window[i].tMs)
        }
        if (st.size < 3) return null
        val smooth = median3(st)

        val endN = (p.endMs / step).toInt().coerceIn(1, smooth.size / 2)
        val a = median(smooth.take(endN))!!
        val z = median(smooth.takeLast(endN))!!
        val lo = smooth.min()
        val hi = smooth.max()

        val trace = ArrayList<Float>()
        var next = ts.first()
        for (i in smooth.indices) {
            if (ts[i] >= next) {
                trace.add(hz(smooth[i]))
                next = ts[i] + p.traceStepMs
            }
        }

        return PitchShape(
            voicedS = kept.sumOf { it.last - it.first + 1 } * step / 1000f,
            segments = kept.size,
            startHz = hz(a),
            endHz = hz(z),
            riseSt = max(0f, z - a),
            fallSt = max(0f, a - z),
            dipSt = max(0f, min(a, z) - lo),
            peakSt = max(0f, hi - max(a, z)),
            trace = trace,
            fromMs = window[kept.first().first].tMs,
            toMs = window[kept.last().last].tMs + step,
            otherGroups = groups.size - 1,
        )
    }

    /** 把音高轨迹画成一行小柱子，诊断栏里一眼看出是升、是降、还是拐了个弯。 */
    fun sparkline(trace: List<Float>, width: Int = 16): String {
        if (trace.isEmpty()) return ""
        // 压到一行：真机上 2 秒的哼声有 50 个点，折成三行反而看不出走向
        val pts = if (trace.size <= width) trace else List(width) { trace[it * trace.size / width] }
        val s = pts.map { semitones(it) }
        val lo = s.min()
        val span = (s.max() - lo).coerceAtLeast(2f) // 不到 2 个半音的起伏画成平的，别放大抖动
        val bars = "▁▂▃▄▅▆▇█"
        return s.joinToString("") { bars[((it - lo) / span * (bars.length - 1)).toInt().coerceIn(0, bars.length - 1)].toString() }
    }

    /** 以 55 Hz（A1）为 0 的半音数。 */
    fun semitones(hz: Float): Float = (12.0 * ln(hz / 55.0) / ln(2.0)).toFloat()

    fun hz(st: Float): Float = (55.0 * Math.pow(2.0, st / 12.0)).toFloat()

    private fun median3(v: List<Float>): List<Float> = v.indices.map { i ->
        if (i == 0 || i == v.size - 1) v[i] else listOf(v[i - 1], v[i], v[i + 1]).sorted()[1]
    }

    private fun median(v: List<Float>): Float? {
        if (v.isEmpty()) return null
        val s = v.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2f
    }
}
