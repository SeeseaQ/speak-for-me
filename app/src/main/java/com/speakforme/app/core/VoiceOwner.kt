package com.speakforme.app.core

import kotlin.math.exp
import kotlin.math.ln

/**
 * 「这一声是不是他发的」—— 床边不止他一个人出声，这一层给出一个把握度 r（0~1），
 * 交给 [ConvergenceEngine.answer] 当 reliability 用。
 *
 * ★ 为什么不直接上一个声纹模型了事（2026-10-11 回原文核过的三条依据）：
 *   ① 现成声纹模型是拿**说话**训的，他只会哼。arXiv 2606.21215 的原话是
 *      「current SV systems generalize poorly to NVVs」—— 用说话注册、拿非语言发声去比，
 *      基线等错误率 **38.93%**，接近瞎猜。⇒ 注册样本只能是**他自己的哼声**，不能是说话。
 *   ② 狨猴「谁在叫」：没有词、只有叫声，照样认得出是哪一只 ——
 *      J. R. Soc. Interface 2023（PMC10581777）18 只狨猴、按叫声类型 87.21%–94.42%；
 *      arXiv 2305.14035：在人类语音上预训练的自监督表示，**不微调**就带着个体信息。
 *      ⇒ 路子是「通用嵌入 + 只认这一个人的小分类器」—— 正是 [SoundEmbedder] + 本文件。
 *   ③ 抹香鲸（Gero 等 2016，R. Soc. Open Sci. 3:150372）：身份信息在**节奏**里，
 *      但**只在某些 coda 类型里有**（「5R1」个体间有差异，「1+1+3」没有）。
 *      ⇒ 节奏只在**他自己的节奏稳定时**才算证据，见 [Params.rhythmStableShare]。
 *      他们给每段 coda 标「是哪头鲸」，靠的是照片识别 + 声学体长 —— **声音以外的通道**。
 *      ⇒ 我们的自标注也只靠摄像头（嘴有没有在动），见 [selfLabel]。
 *
 * ★ 合成方式：每条线索给一个对数几率，加起来过 sigmoid。
 *   **每条都有上限**（[Params] 里的 cap）—— 没有哪一条能单独一锤定音，
 *   和「判定留在本地、不信任何单一通道」是同一条纪律。
 *   缺的线索（没开摄像头、样本还不够）贡献 0，不是负分：**没看到 ≠ 不是他**（红线 8 的同类）。
 *
 * ⚠️ 下面所有数字都是**起点，不是标定过的数**。真人数据仍然是零。
 *    标定要等真机上攒出「他的」和「旁人的」两堆样本（见 [VoiceProfile]）。
 */
object VoiceOwner {

    data class Params(
        /** 提问后的应答窗口里出声：先验 60% 是他（窗口外 30%）。 */
        val priorInWindow: Double = 0.6,
        val priorOutOfWindow: Double = 0.3,

        /** 他的样本至少这么多条，音色 / 节奏才开始算数。 */
        val minHis: Int = 3,
        /** 旁人的样本至少这么多条，才用两类比较；不够时退回单类（只和他自己比）。 */
        val minOthers: Int = 2,
        /** 和最像的几条比（而不是和平均比）：他可能有好几种哼法，平均会把它们糊成一团。 */
        val topK: Int = 3,

        /** 音色：余弦差 × gain = 对数几率。两类时余弦差 0.1 ≈ 1.5。 */
        val timbreGain: Double = 15.0,
        val timbreCap: Double = 1.2,
        /** 单类只有一半的上限 —— 不知道旁人离他多近，「像他」的含金量低。 */
        val oneClassCap: Double = 0.6,
        /** 单类：比他自己几条样本之间的典型相似度低这么多以内，仍算「像他」。 */
        val oneClassMargin: Double = 0.05,

        /** 节奏：他最常见的声数要占到这个比例，才认为「节奏是他的一部分」（抹香鲸 5R1 vs 1+1+3）。 */
        val rhythmStableShare: Double = 0.6,
        val rhythmCue: Double = 0.7,
        /** 发声总时长超过他自己最长那次的这么多倍：这是在说话，而他只会哼。 */
        val speechRatio: Double = 2.0,
        val speechCue: Double = 1.5,

        /** 嘴部动作（相对基线的变化，0~1 的面部系数）。 */
        val mouthMoving: Float = 0.15f,
        val mouthStill: Float = 0.05f,
        val mouthCue: Double = 2.0,
        /** 嘴不动的扣分比嘴动的加分轻：闭着嘴也能哼（「嗯」本来就是闭口音）。真机必须核。 */
        val stillCue: Double = 0.5,

        /** 自标注要比打分严得多：只在毫无歧义时才标，宁可不标。 */
        val labelMoving: Float = 0.25f,
        val labelStill: Float = 0.03f,
        /** 标「不是他」还要求这段声音够长 —— 长到不可能是一声哼，只能是有人在说话。 */
        val labelSpeechMs: Int = 1500,
    )

    /** 一条线索的贡献。[note] 原样显示在诊断栏里 —— 护工 / 开发能一眼看出是哪条在起作用。 */
    data class Part(val cue: String, val logOdds: Double, val note: String)

    data class Verdict(val reliability: Double, val parts: List<Part>) {
        fun describe(): String = buildString {
            append("是他的把握 ").append((reliability * 100).toInt()).append('%')
            for (p in parts) {
                append(" · ").append(p.note)
                append(String.format(java.util.Locale.US, "(%+.1f)", p.logOdds))
            }
        }
    }

    enum class Label { HIS, NOT_HIS }

    /**
     * 算「嘴在不在动」看哪几项。
     *
     * 🔴 不能只看张嘴（jawOpen）—— 2026-10-11 真机：开发侧受试闭着嘴哼「嗯」，
     *    jawOpen 是 **0.00**，动的是抿嘴（mouthPress 0.14 / 0.20）和下唇上推（mouthShrugLower 0.31）。
     *    「嗯」本来就是闭口音；只看张嘴，他哼的每一声都会被判成「嘴没动」。
     */
    val MOUTH_SHAPES = listOf(
        "jawOpen", "mouthClose", "mouthFunnel", "mouthPucker",
        "mouthPressLeft", "mouthPressRight", "mouthRollLower", "mouthRollUpper",
        "mouthShrugLower", "mouthShrugUpper", "cheekPuff",
    )

    /**
     * 从「认识您」页那一题的特征表（[ResponseFeatures.of]，已经是相对静息的变化）里取嘴部动作。
     * 一项嘴部系数都没有（没看到脸）= null。
     */
    fun mouthOf(features: Map<String, Float>): Float? =
        MOUTH_SHAPES.mapNotNull { features[ResponseFeatures.SHAPE + it] }.maxOrNull()

    fun judge(u: Utterance, profile: VoiceProfile, p: Params = Params()): Verdict {
        val parts = ArrayList<Part>()
        val prior = if (u.inAnswerWindow) p.priorInWindow else p.priorOutOfWindow
        var lo = logit(prior)

        timbre(u, profile, p)?.let { parts.add(it) }
        rhythm(u, profile, p)?.let { parts.add(it) }
        mouth(u, p)?.let { parts.add(it) }

        for (part in parts) lo += part.logOdds
        return Verdict(sigmoid(lo), parts)
    }

    /**
     * 设备自己标：这一段声音能不能当成「他的」/「不是他的」样本存下来。
     *
     * 🔴 **只看摄像头，绝不看音色 / 节奏** —— 拿打分器自己的结论去喂打分器，
     *    一开始认错的会越认越错（自我确认的回路）。
     *    这也是红线 14：标签的依据只能来自他本人（他的嘴在不在动），不来自任何人的猜测。
     *
     * @return null = 不够确定，不标。**这是最常见的返回值，也是对的。**
     */
    fun selfLabel(u: Utterance, p: Params = Params()): Label? {
        val m = u.mouth ?: return null // 没看到脸：什么都不标
        if (m >= p.labelMoving) return Label.HIS
        val voiced = u.rhythm?.voicedMs ?: return null
        // 嘴纹丝不动、而声音长到只能是一句话 —— 是旁人在说话。
        // 短的声音不标：他闭着嘴哼一声，嘴也可能不动。
        if (m <= p.labelStill && voiced >= p.labelSpeechMs) return Label.NOT_HIS
        return null
    }

    // ------------------------------------------------------------ 三条线索

    private fun timbre(u: Utterance, profile: VoiceProfile, p: Params): Part? {
        val e = u.embedding ?: return null
        val his = profile.his.mapNotNull { it.embedding }
        if (his.size < p.minHis) return null
        val sHis = topMean(e, his, p.topK)

        val others = profile.others.mapNotNull { it.embedding }
        if (others.size >= p.minOthers) {
            val sOth = topMean(e, others, p.topK)
            val lo = (p.timbreGain * (sHis - sOth)).coerceIn(-p.timbreCap, p.timbreCap)
            return Part("timbre", lo, if (lo >= 0) "音色更像他" else "音色更像旁人")
        }
        // 单类：没有旁人的样本可比，只能看「和他自己平常的样子差多远」
        val typical = his.indices.map { i ->
            topMean(his[i], his.filterIndexed { j, _ -> j != i }, p.topK)
        }.average()
        val lo = (p.timbreGain * (sHis - (typical - p.oneClassMargin))).coerceIn(-p.oneClassCap, p.oneClassCap)
        return Part("timbre", lo, if (lo >= 0) "音色像他平常" else "音色不像他平常")
    }

    private fun rhythm(u: Utterance, profile: VoiceProfile, p: Params): Part? {
        val r = u.rhythm ?: return null
        val his = profile.his.mapNotNull { it.rhythm }
        if (his.size < p.minHis) return null

        // 先看是不是在说话：他最长的那一声都没这么长 —— 这条不依赖他的节奏稳不稳
        val longest = his.maxOf { it.voicedMs }
        if (longest > 0 && r.voicedMs > longest * p.speechRatio) {
            return Part("rhythm", -p.speechCue, "长得像在说话")
        }

        val byCount = his.groupingBy { it.pulses }.eachCount()
        val (mode, n) = byCount.maxByOrNull { it.value } ?: return null
        // 他自己的声数都不固定 ⇒ 节奏不是他的身份特征（1+1+3 那一类），不拿来判
        if (n.toDouble() / his.size < p.rhythmStableShare) return null
        return if (r.pulses == mode) Part("rhythm", p.rhythmCue, "声数和他平常一样")
        else Part("rhythm", -p.rhythmCue, "声数和他平常不一样")
    }

    private fun mouth(u: Utterance, p: Params): Part? {
        val m = u.mouth ?: return null
        return when {
            m >= p.mouthMoving -> Part("mouth", p.mouthCue, "出声时他的嘴在动")
            m <= p.mouthStill -> Part("mouth", -p.stillCue, "出声时他的嘴没动")
            else -> null
        }
    }

    // ------------------------------------------------------------ 数学

    private fun topMean(e: FloatArray, pool: List<FloatArray>, k: Int): Double {
        if (pool.isEmpty()) return 0.0
        return pool.map { SoundVocabulary.cosine(e, it).toDouble() }
            .sortedDescending().take(k).average()
    }

    private fun logit(p: Double): Double {
        val q = p.coerceIn(1e-6, 1 - 1e-6)
        return ln(q / (1 - q))
    }

    private fun sigmoid(x: Double): Double = 1.0 / (1.0 + exp(-x))
}

/**
 * 一声的节奏 —— 抹香鲸 coda 的那套描述：几声、总共响了多久。
 *
 * ⚠️ 不记绝对音量：手机离他近一点远一点就变，跟是谁发的无关。
 */
class Rhythm(
    /** 几声（连续发声段的个数）。 */
    val pulses: Int,
    /** 发声的总时长（毫秒），不含中间的停顿。 */
    val voicedMs: Int,
) {
    companion object {
        /** 从 [SoundFrames.voiceRuns] 的结果算。没有发声返回 null —— 没声音就没有节奏可言。 */
        fun of(runs: List<IntRange>, sampleRate: Int = SoundFrames.SAMPLE_RATE): Rhythm? {
            if (runs.isEmpty()) return null
            val voiced = runs.sumOf { it.count() }
            return Rhythm(runs.size, (voiced * 1000L / sampleRate).toInt())
        }
    }
}

/** 一段声音的全部观测。拿不到的那一项就是 null（不是 0）。 */
class Utterance(
    /** YAMNet 嵌入（[SoundEmbedder]）。 */
    val embedding: FloatArray?,
    val rhythm: Rhythm?,
    /**
     * 出声那段时间里，嘴部系数相对静息基线的最大变化（0~1）。
     * 摄像头没开 / 没看到脸 = null。
     */
    val mouth: Float?,
    /** 是不是在提问之后的应答窗口里出的声。 */
    val inAnswerWindow: Boolean,
)

/** 一条存下来的样本。只存嵌入和节奏 —— **不存音频**（同 [SoundWord.samples] 的理由）。 */
class VoiceSample(val embedding: FloatArray?, val rhythm: Rhythm?)

/**
 * 他的声音档案：设备自己标出来的「他的」和「旁人的」（见 [VoiceOwner.selfLabel]）。
 *
 * ★ 两边都只留**最近**的 [keep] 条 —— YesNoLearner 被真机推翻过一次的教训：
 *   人会换表达方式（康复、累了、换姿势），三周前的哼法不该一直压着今天的。
 */
class VoiceProfile(
    val his: List<VoiceSample> = emptyList(),
    val others: List<VoiceSample> = emptyList(),
) {
    fun add(label: VoiceOwner.Label, s: VoiceSample, keep: Int = KEEP): VoiceProfile = when (label) {
        VoiceOwner.Label.HIS -> VoiceProfile((his + s).takeLast(keep), others)
        VoiceOwner.Label.NOT_HIS -> VoiceProfile(his, (others + s).takeLast(keep))
    }

    companion object {
        const val KEEP = 30
    }
}
