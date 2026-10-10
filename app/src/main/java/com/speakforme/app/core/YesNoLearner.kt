package com.speakforme.app.core

import kotlin.math.max
import kotlin.math.min

/**
 * 第 0 层：从他身上学出「他怎么表示是 / 怎么表示不是」。（设计见 docs/DESIGN.md §4 第 0 层）
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么不能再用「点头 = 是」
 * ══════════════════════════════════════════════════════════════════
 *
 * [GestureAnswer] 是**我们宣布**的：点头 / 长闭眼 = 是，摇头 / 连眨 = 不是，
 * 而且头要动 15° 以上才算。卒中后颈部无力的人，点头可能只有 5° —— 设备**永远看不见**；
 * 他也可能根本不用点头，「是」的时候只是抬一下眉。
 * ⇒ 这一层不预设任何动作，只问一个问题：
 *   **「答案为是」的那几次，他脸上有哪一项变化，是「答案为不是」的那几次里从来没有的？**
 *
 * ══════════════════════════════════════════════════════════════════
 * 正确答案从哪来（自举问题的解）
 * ══════════════════════════════════════════════════════════════════
 *
 * 要学「他怎么表示是」，得先有一个**已知答案是「是」**的问题。
 * 这里用的锚是「设备自知」：设备自己刚做过的事，设备当然知道 ——
 * 响了一声再问「刚才是不是响了一声？」，答案就是「是」；没响就是「不是」。
 * **不靠家属、不靠护工、不靠他的任何已有表达。**
 *
 * ⚠️ 这一层**不出判定**，只出「学到了什么、学到什么程度」。
 *    设备拿它去答主流程的题，是之后的事，而且要过红线 13（发出去之前他本人确认）。
 *
 * 🔴 三条纪律（各有单测钉住，见 YesNoLearnerTest）：
 *   ① **两边都要有样本**才谈得上「学会」—— 只问过「是」的题，学到的只是「他听到问题会有反应」
 *   ② **反方向出现过一次就不算** —— 跨问一致性（HANDOFF §6.4 方案 A），宁可不认
 *   ③ **他按的键和正确答案对不上，这一题整题作废** —— 那说明他理解的问题和我们问的不是一件事，
 *      这时他脸上的动作对应的是**他心里的答案**，不是我们记下的答案。拿它学 = 学反。
 */
class YesNoLearner(private val params: Params = Params()) {

    data class Params(
        /**
         * 每一边至少几次，才从「像是」升到「已确认」。
         * ⚠️ 3 是起点，不是标定过的数 —— 真人数据之前没有依据可言。
         */
        val minPerSide: Int = 3,
        /** 面部系数：两边之间至少拉开多少，才算「分得开」。 */
        val shapeMargin: Float = 0.15f,
        /** 面部系数：这一边的变化至少要到多大，才算「他做了个动作」，而不是噪声底里的起伏。 */
        val shapeFloor: Float = 0.20f,
        /** 头动（度）：两边之间至少拉开多少。 */
        val headMargin: Float = 4f,
        /**
         * 头动（度）：至少动多少才算「他动了头」。
         * ★ 刻意远低于 [FaceChannelParams.headMoveMinDeg] 的 15°：
         *   那条线是「我们规定的点头」，这里要认的是**他自己的点头** —— 5° 也是点头。
         */
        val headFloor: Float = 5f,
        /**
         * 每一边只看最近几题。
         * ★ 2026-10-10 真机：前 6 题他用声音答、后 4 题改成点头摇头 ——
         *   「反方向出现一次就永远不算」把后面清清楚楚的点头 / 摇头也一起判死了。
         *   人会换表达方式（康复、累了、换了个姿势），所以只按**最近**的题学；
         *   更早的题留在记忆文件里，不删，只是不再参与。
         *   取 3 = 和 [minPerSide] 一样：一共 6 道题（是、不是各 3）就能学会。
         */
        val recentPerSide: Int = 3,
        /** 出声的响度（比他安静时高多少分贝）。 */
        val loudFloorDb: Float = 10f,
        val loudMarginDb: Float = 6f,
        /** 出声时长（秒）。 */
        val durFloorS: Float = 0.2f,
        val durMarginS: Float = 0.2f,
        /** 音调的升 / 降 / 拐弯（半音）。1.5 个半音 ≈ 普通话里一个声调起伏的下限。 */
        val pitchFloorSt: Float = 1.5f,
        val pitchMarginSt: Float = 1.0f,
        /** 周期性的发声时长（秒）。 */
        val hummedFloorS: Float = 0.15f,
        val hummedMarginS: Float = 0.2f,
    )

    /** 一个特征当前学到了哪一步。 */
    enum class Status {
        /** 方向一致，但还不够 [Params.minPerSide] 次 —— 界面上照实说「像是，还在学」。 */
        CANDIDATE,

        /** 两边都够次数，且从没在相反方向出现过。 */
        CONFIRMED,
    }

    /**
     * 一条线索：「这一项变化出现，就是在说 是 / 不是」。
     *
     * @param threshold 判定线 = 两边的中点。只给 [predict] 用。
     */
    class Cue(
        val feature: String,
        /** true = 这一项是他表示「是」的方式；false = 表示「不是」。 */
        val meansYes: Boolean,
        val status: Status,
        /** 他「这样表示」的那一边，最弱的一次有多大。 */
        val weakestOnSide: Float,
        /** 另一边，最强的一次有多大。 */
        val strongestOffSide: Float,
        val onSideCount: Int,
        val offSideCount: Int,
    ) {
        val threshold: Float get() = (weakestOnSide + strongestOffSide) / 2f
        val gap: Float get() = weakestOnSide - strongestOffSide
    }

    class Result(
        val cues: List<Cue>,
        /**
         * 曾经像是一条线索、后来在相反方向出现过的特征。
         * 照实给家属看：「这个动作之前像是在说是，后来在不是里也出现了」——
         * 这正是「宁可不认」在界面上的样子。
         */
        val refuted: List<String>,
        val yesTrials: Int,
        val noTrials: Int,
        /** 他按的键和正确答案不一致、整题作废的次数。 */
        val contradicted: Int,
        /** 那几秒里没看到脸、学不了的次数。 */
        val faceless: Int,
    ) {
        fun best(meansYes: Boolean): Cue? =
            cues.filter { it.meansYes == meansYes }.maxWithOrNull(
                compareBy<Cue> { it.status == Status.CONFIRMED }.thenBy { it.gap }
            )
    }

    /** 两边都有已确认的线索 —— 只有这时才谈得上「读得懂他的是和不是」。沉默 ≠ 否认（红线 8）。 */
    fun canRead(learned: Result): Boolean =
        learned.best(true)?.status == Status.CONFIRMED && learned.best(false)?.status == Status.CONFIRMED

    /** 这一题能不能用来学。 */
    fun usable(t: AnchorTrial): Boolean = t.features.isNotEmpty() && !contradicts(t)

    private fun contradicts(t: AnchorTrial): Boolean = when (t.pressed) {
        Answer.YES -> !t.truth
        Answer.NO -> t.truth
        else -> false
    }

    fun learn(trials: List<AnchorTrial>): Result {
        val cues = cuesOf(trials)
        val now = cues.map { it.feature to it.meansYes }.toSet()
        // 推翻：在之前某个时刻像是线索，现在不是了。题量是几十量级，逐个前缀重算很便宜。
        val ever = HashSet<Pair<String, Boolean>>()
        for (n in 2 until trials.size) {
            cuesOf(trials.subList(0, n)).forEach { ever.add(it.feature to it.meansYes) }
        }
        val refuted = (ever - now).map { it.first }.distinct().sorted()
        val used = trials.filter(::usable)
        return Result(
            cues = cues.sortedByDescending { it.gap / marginOf(it.feature) },
            refuted = refuted,
            yesTrials = used.count { it.truth },
            noTrials = used.count { !it.truth },
            contradicted = trials.count(::contradicts),
            faceless = trials.count { it.features.isEmpty() },
        )
    }

    /** 真正参与学习的题：能用的、每一边最近 [Params.recentPerSide] 题。 */
    fun recent(trials: List<AnchorTrial>): List<AnchorTrial> {
        val used = trials.filter(::usable)
        return used.filter { it.truth }.takeLast(params.recentPerSide) +
            used.filter { !it.truth }.takeLast(params.recentPerSide)
    }

    private fun cuesOf(trials: List<AnchorTrial>): List<Cue> {
        val used = recent(trials)
        val yes = used.filter { it.truth }
        val no = used.filter { !it.truth }
        // 🔴 纪律①：一边没有样本，就什么都不认。
        if (yes.isEmpty() || no.isEmpty()) return emptyList()

        val names = used.flatMap { it.features.keys }.toSortedSet()
        val out = ArrayList<Cue>()
        for (f in names) {
            // 某一题里缺这一项（比如那一题头部姿态不可信），这一项就不拿那一题算 —— 不补 0。
            val ys = yes.mapNotNull { it.features[f] }
            val ns = no.mapNotNull { it.features[f] }
            if (ys.isEmpty() || ns.isEmpty()) continue
            separate(f, onSide = ys, offSide = ns, meansYes = true)?.let(out::add)
            separate(f, onSide = ns, offSide = ys, meansYes = false)?.let(out::add)
        }
        return out
    }

    private fun separate(f: String, onSide: List<Float>, offSide: List<Float>, meansYes: Boolean): Cue? {
        val weakest = onSide.min()
        val strongest = offSide.max()
        // 🔴 纪律②：「这一边最弱的一次」必须仍然高过「另一边最强的一次」一个 margin。
        //    另一边只要出现过一次同样强的，就不是线索。
        if (weakest < floorOf(f)) return null
        if (weakest - strongest < marginOf(f)) return null
        val enough = onSide.size >= params.minPerSide && offSide.size >= params.minPerSide
        return Cue(
            feature = f,
            meansYes = meansYes,
            status = if (enough) Status.CONFIRMED else Status.CANDIDATE,
            weakestOnSide = weakest,
            strongestOffSide = strongest,
            onSideCount = onSide.size,
            offSideCount = offSide.size,
        )
    }

    /**
     * 拿已确认的线索去读一次新的反应。
     *
     * ★ 只用 [Status.CONFIRMED]。两边的线索同时出现、或者都没出现 ⇒ null（不猜）。
     *   这个函数现在只在「认识您」页里用来**对照已知答案自测**，不在主流程里出判定。
     */
    fun predict(features: Map<String, Float>, learned: Result): Answer? {
        // ★ 每一边只用**最好的那一条**已确认线索。
        //   6 道题、50 多个读数，难免有一两项碰巧也「分得开」；把它们全拿来投票，
        //   巧合的那条一乱跳，整次判断就被搅成「两边都像」。最好的那条最不可能是巧合。
        //   （巧合靠什么兜：「认识您」页学完之后会再出新题自测，见 YesNoActivity 的验证阶段。）
        val yesCue = learned.best(meansYes = true)?.takeIf { it.status == Status.CONFIRMED }
        val noCue = learned.best(meansYes = false)?.takeIf { it.status == Status.CONFIRMED }
        val yes = yesCue != null && (features[yesCue.feature] ?: 0f) >= yesCue.threshold
        val no = noCue != null && (features[noCue.feature] ?: 0f) >= noCue.threshold
        return when {
            yes && !no -> Answer.YES
            no && !yes -> Answer.NO
            else -> null
        }
    }

    private fun marginOf(f: String) = when {
        f == ResponseFeatures.PITCH_DUR -> params.hummedMarginS
        f == ResponseFeatures.PITCH_ONE || f == ResponseFeatures.PITCH_BREAK -> 0.5f // 只有 0 或 1
        f.startsWith(ResponseFeatures.PITCH) -> params.pitchMarginSt
        f.startsWith(ResponseFeatures.HEAD) -> params.headMargin
        f == ResponseFeatures.VOICE_LOUD -> params.loudMarginDb
        f == ResponseFeatures.VOICE_DUR -> params.durMarginS
        f.startsWith(ResponseFeatures.VOICE) -> 0.5f // 「哼一声 / 哼两声」只有 0 或 1
        else -> params.shapeMargin
    }

    private fun floorOf(f: String) = when {
        f == ResponseFeatures.PITCH_DUR -> params.hummedFloorS
        f == ResponseFeatures.PITCH_ONE || f == ResponseFeatures.PITCH_BREAK -> 1f
        f.startsWith(ResponseFeatures.PITCH) -> params.pitchFloorSt
        f.startsWith(ResponseFeatures.HEAD) -> params.headFloor
        f == ResponseFeatures.VOICE_LOUD -> params.loudFloorDb
        f == ResponseFeatures.VOICE_DUR -> params.durFloorS
        f.startsWith(ResponseFeatures.VOICE) -> 1f
        else -> params.shapeFloor
    }
}

/**
 * 一次「答案已知」的问答。
 *
 * @param truth 正确答案（设备自己知道的那个）：true = 是
 * @param anchor 用的哪一种锚，例 "beep"。落盘用，将来加锚时能分开统计
 * @param features 应答那几秒里，每一项相对他静息时的变化（见 [ResponseFeatures]）。
 *                 **空 = 那几秒没看到脸**，这一题不能用来学
 * @param pressed 他在那几秒里按了哪个键；没按是 null
 * @param owner 那段声音是他发的把握度，见下
 */
class AnchorTrial(
    val truth: Boolean,
    val anchor: String,
    val features: Map<String, Float>,
    val pressed: Answer? = null,
    val t: Long = 0L,
    /**
     * 「那段声音是他发的」的把握度（[VoiceOwner]）。没录到声音 / 还没接上时为 null。
     * 只记下来供以后标定 —— 不参与 [YesNoLearner] 的规则。
     */
    val owner: Float? = null,
)

/**
 * 把「应答那几秒的脸」压成一组数：每一项**相对他自己静息时**变了多少。
 *
 * 🔴 一律相对基线，不用绝对值：面瘫病人一侧嘴角本来就是垂的，头本来就偏一边 ——
 *    那是他的「静止」，不是动作。
 */
object ResponseFeatures {

    const val SHAPE = "bs:"
    const val HEAD = "head:"
    const val VOICE = "voice:"
    const val VOICE_LOUD = VOICE + "loud"
    const val VOICE_DUR = VOICE + "dur"
    const val VOICE_ONE = VOICE + "one"
    const val VOICE_MANY = VOICE + "many"

    /** 音调（见 core/Pitch）。只来自**周期性**的声音 —— 游戏里的爆炸、脚步进不来。 */
    const val PITCH = "pitch:"
    const val PITCH_DUR = PITCH + "dur"
    /** 一口气哼完、中间没断。 */
    const val PITCH_ONE = PITCH + "one"
    /** 中间顿了一下（断成两段以上）。 */
    const val PITCH_BREAK = PITCH + "break"
    const val PITCH_RISE = PITCH + "rise"
    const val PITCH_FALL = PITCH + "fall"
    const val PITCH_DIP = PITCH + "dip"
    const val PITCH_PEAK = PITCH + "peak"

    /**
     * 把「他那一声的音调怎么走」压成几个数，和脸、音量放进同一张表一起学。
     *
     * ★ 每一项都是「越大越明显」的非负数 —— [YesNoLearner] 的规则是「这一边最弱的一次
     *   仍高过另一边最强的一次」，它只认单方向。所以「升」和「降」拆成两项，而不是一个带正负号的斜率。
     *
     * @return 这几秒没有像样的哼声 = 空表（没听到不是 0：不能让「没哼」在「升了 0 半音」上和「平着哼」混在一起）
     */
    fun pitch(shape: PitchShape?): Map<String, Float> {
        if (shape == null) return emptyMap()
        return linkedMapOf(
            PITCH_DUR to shape.voicedS,
            PITCH_ONE to if (shape.segments == 1) 1f else 0f,
            PITCH_BREAK to if (shape.segments >= 2) 1f else 0f,
            PITCH_RISE to shape.riseSt,
            PITCH_FALL to shape.fallSt,
            PITCH_DIP to shape.dipSt,
            PITCH_PEAK to shape.peakSt,
        )
    }

    /** 录音层一帧 100 毫秒（同 WavRecorder）。 */
    const val LEVEL_FRAME_MS = 100

    /**
     * 算「出声了」的电平下限。和 `WavRecorder.VOICE_PEAK` 同一个值：
     * 安静的病房里底噪通常几百，这条线以上才可能是人发出的声音。
     */
    const val VOICE_MIN_PEAK = 1600

    /**
     * 把「应答那几秒的声音电平」压成几个数，和脸的特征放进同一张表一起学。
     *
     * ★ 只用电平（每 100 毫秒一个峰值），不用音频内容 —— 纯本地、不联网、不存录音。
     *   「这一声听起来像什么」（音色）是下一步，要接 YAMNet 嵌入。
     *
     * @param basePeaks 他安静时的电平（提问前那 1.5 秒）—— 用来定「这个房间多吵」
     * @param winPeaks  应答那几秒的电平
     * @return 电平帧太少（不到 0.3 秒）时返回空表 —— 「没录到」不是「没出声」
     */
    fun voice(basePeaks: List<Int>, winPeaks: List<Int>): Map<String, Float> {
        if (winPeaks.size < MIN_FRAMES) return emptyMap()
        val noise = (median(basePeaks.map { it.toFloat() }) ?: 300f).coerceAtLeast(100f)
        // 出声线：至少是底噪的 3 倍，且不低于人声下限 —— 吵的房间里线自动抬高
        val line = max(noise * 3f, VOICE_MIN_PEAK.toFloat())
        val voiced = winPeaks.map { it >= line }

        // 数「哼了几声」：连续 ≥ 2 帧（≥ 200 毫秒）有声算一声，中间至少隔一帧静音。
        // ★ 单帧的响动多半是碰到床、清嗓子 —— 和 VoicePulseDetector 的 minPulseMs 同一个理由
        var pulses = 0
        var run = 0
        for (v in voiced + false) {
            if (v) run++ else {
                if (run >= 2) pulses++
                run = 0
            }
        }
        val loud = secondHighest(winPeaks.map { it.toFloat() })
        return linkedMapOf(
            VOICE_LOUD to (20f * kotlin.math.log10(loud.coerceAtLeast(1f) / noise)),
            VOICE_DUR to voiced.count { it } * LEVEL_FRAME_MS / 1000f,
            VOICE_ONE to if (pulses == 1) 1f else 0f,
            VOICE_MANY to if (pulses >= 2) 1f else 0f,
        )
    }

    /** 少于这么多帧有脸，就当这几秒没看到他。10 帧/秒下 = 0.3 秒。 */
    const val MIN_FRAMES = 3

    private const val NEUTRAL = "_neutral"

    /**
     * @param baseline 提问前他安静听着的那一段
     * @param window   问完之后、等他回答的那一段
     * @return 特征表；那几秒看不到脸时返回空表（**不是**全 0 —— 「没看到」和「没动」是两回事）
     */
    fun of(baseline: List<FaceExpression>, window: List<FaceExpression>): Map<String, Float> {
        if (window.size < MIN_FRAMES) return emptyMap()
        val out = LinkedHashMap<String, Float>()

        // —— 面部系数：窗口里的「次高值」减去基线中位数 ——
        // ★ 次高而不是最高：单独一帧的尖峰多半是模型抖动；一个真动作至少持续两帧（10 帧/秒下 ≥ 0.2 秒）。
        val names = window.first().names
        for (i in names.indices) {
            val n = names[i]
            if (n == NEUTRAL) continue
            val inWin = window.mapNotNull { it.scoreOf(n, i) }
            if (inWin.size < MIN_FRAMES) continue
            val base = median(baseline.mapNotNull { it.scoreOf(n, i) }) ?: 0f
            out[SHAPE + n] = secondHighest(inWin) - base
        }

        // —— 头动：窗口里的「来回幅度」（最大减最小）——
        // ★ 用幅度而不是相对基线的偏移：点头是「下去再回来」，偏移在动作结束时又回到 0，
        //   而幅度不管他头本来偏向哪边都成立。
        val poses = window.mapNotNull { it.pose }
        if (poses.size >= MIN_FRAMES) {
            out[HEAD + "pitch"] = range(poses.map { it.pitch })
            out[HEAD + "yaw"] = range(poses.map { it.yaw })
            out[HEAD + "roll"] = range(poses.map { it.roll })
        }
        return out
    }

    /** 给人看的名字：「张嘴」「点头（上下）」。 */
    fun zhOf(feature: String): String = when {
        feature == HEAD + "pitch" -> "上下点头"
        feature == HEAD + "yaw" -> "左右摇头"
        feature == HEAD + "roll" -> "歪头"
        feature == VOICE_LOUD -> "出声"
        feature == VOICE_DUR -> "出声时长"
        feature == VOICE_ONE -> "哼一声"
        feature == VOICE_MANY -> "哼两声以上"
        feature == PITCH_DUR -> "哼的时长"
        feature == PITCH_ONE -> "一口气哼完"
        feature == PITCH_BREAK -> "哼时中间一顿"
        feature == PITCH_RISE -> "音调上扬"
        feature == PITCH_FALL -> "音调下降"
        feature == PITCH_DIP -> "音调先降后升"
        feature == PITCH_PEAK -> "音调先升后降"
        feature.startsWith(SHAPE) -> FaceExpression.zhOf(feature.removePrefix(SHAPE))
        else -> feature
    }

    /** 给人看的幅度：头动带「度」，系数保留两位。 */
    fun amount(feature: String, v: Float): String = when {
        feature.startsWith(HEAD) -> "${v.toInt()}°"
        feature == VOICE_LOUD -> "${v.toInt()} 分贝"
        feature == VOICE_DUR -> String.format(java.util.Locale.US, "%.1f 秒", v)
        feature == VOICE_ONE || feature == VOICE_MANY -> if (v >= 0.5f) "有" else "无"
        feature == PITCH_ONE || feature == PITCH_BREAK -> if (v >= 0.5f) "有" else "无"
        feature == PITCH_DUR -> String.format(java.util.Locale.US, "%.1f 秒", v)
        feature.startsWith(PITCH) -> String.format(java.util.Locale.US, "%.1f 半音", v)
        else -> String.format(java.util.Locale.US, "%.2f", v)
    }

    private fun FaceExpression.scoreOf(name: String, hint: Int): Float? {
        // 同一个模型各帧的顺序是一样的，先按下标拿，对不上再按名字找
        if (hint < names.size && names[hint] == name) return scores.getOrNull(hint)
        val j = names.indexOf(name)
        return if (j >= 0) scores.getOrNull(j) else null
    }

    private fun secondHighest(v: List<Float>): Float {
        val s = v.sortedDescending()
        return if (s.size >= 2) s[1] else s[0]
    }

    private fun range(v: List<Float>): Float {
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (x in v) {
            lo = min(lo, x)
            hi = max(hi, x)
        }
        return hi - lo
    }

    private fun median(v: List<Float>): Float? {
        if (v.isEmpty()) return null
        val s = v.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2f
    }
}
