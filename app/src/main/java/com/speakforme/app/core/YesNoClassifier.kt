package com.speakforme.app.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 第 0 层的第二级：**每个病人一个小分类器** —— 从他自己的几道「答案已知」的题里，
 * 学出他怎么表示「是」和「不是」。（2026-10-11 用户拍板，替代 [YesNoLearner] 的手写规则）
 *
 * ★ 为什么换（真机逼出来的）：
 *   开发侧受试用两种「嗯」答题 —— 「是」= 短促、往下落；「不是」= 拖长、先扬后落。
 *   9 道题里「哼的时长」两边**一次都没交叉**（是 ≤ 0.58 秒，不是 ≥ 0.70 秒），
 *   可 [YesNoLearner] 只认「这一边某一项**更大**」，表达不了「是 = 更短」，
 *   于是「是」那一边永远「还没看出来」，整页卡在学的阶段出不来。
 *   规则写得再多也是在猜他会怎么表示；分类器不猜方向，「大 / 小」都从数据里来。
 *
 * ★ 为什么是这么小的模型、不是神经网络：
 *   每个病人只有 6~10 道题。10 个样本从头训神经网络 = 背答案。
 *   大的神经网络已经在上一层了（YAMNet 声音嵌入、MediaPipe 52 项面部系数、音高追踪），
 *   这一层只需要在**他自己**的数据上量「哪几项把两边拉得最开」——
 *   这就是狨猴「谁在叫」那一路的做法（通用表示 + 只认这一个体的小分类器，见 VoiceOwner 文件头）。
 *
 * 做法（对角 LDA / 高斯朴素贝叶斯，挑特征）：
 *   ① 每一项特征算两边的均值和合并标准差，d' = |均值差| / 标准差。
 *      标准差有**下限**（[Params]）—— 三道题碰巧一模一样时，别让 d' 冲到无穷大。
 *   ② 只取 d' 最大的至多 [Params.maxFeatures] 项，且 d' ≥ [Params.minSeparation]。
 *      60 多项读数、6 道题，难免有几项碰巧也分得开 —— 少用几项，巧合就少。
 *   ③ 判一次新反应：每一项按 LDA 算一份对数似然比，加起来过 sigmoid。
 *   ④ 会不会读，不靠「看起来分得开」，靠**留一法**：每次拿掉一道题，用剩下的重新挑特征、
 *      重新训，再读这道题。错的不超过 [Params.maxLooErrors] 道才算学会。
 *      学会之后「认识您」页还会出两道**新题**自测 —— 两道关卡防的是同一件事：巧合。
 *
 * 🔴 三条纪律（沿用 YesNoLearner，各有单测钉住）：
 *   ① 两边都要有至少 [Params.minPerSide] 道题。
 *   ② 他按的键和正确答案对不上，那一题整题作废（他理解的问题和我们问的不是一件事）。
 *   ③ **沉默 ≠ 否认，也 ≠ 承认**：新反应里缺的那一项（比如没哼，就没有音高特征）
 *      **不参与**判断 —— 绝不能把「没哼」读成「哼得短 = 是」。全缺 ⇒ 不判。
 */
class YesNoClassifier(private val params: Params = Params()) {

    data class Params(
        val minPerSide: Int = 3,
        /** 每边只看最近几题 —— 人会换表达方式（10-10 真机：前 6 题出声，后 4 题改点头）。 */
        val recentPerSide: Int = 5,
        val maxFeatures: Int = 3,
        /**
         * d' 至少这么大才拿来用：两边均值差至少三个标准差。
         * ★ 不是 2：每边只有 3 道题时样本 d' 偏大，60 多项读数里纯靠巧合就有一两项过 2 ——
         *   单测（60 项纯噪声）实测：门槛 2 + 留一法允许错 1 道，16% 的噪声被当成「学会了」。
         *   真机那组两种「嗯」的 d' 在 3.7~3.9，门槛 3 留得住。
         */
        val minSeparation: Double = 3.0,
        /**
         * 留一法最多读错几道还算学会。
         * ⚠️ 光靠留一法压不住巧合：每边 3 道题时标签一共只有 C(6,3) = 20 种排法，
         *    怎么严都低不过 5%。真正的防线是**两道关串联** —— 留一法 + 学会后两道新题自测
         *    （YesNoActivity 的验证阶段）。单测按端到端量：纯噪声骗过两道关的比例 ≤ 3%。
         */
        val maxLooErrors: Int = 1,
        /** 把握度到这条线才说出口；两条线之间 = 不猜。 */
        val sayYes: Double = 0.8,
        val sayNo: Double = 0.2,
        /** 一项特征最多贡献这么多对数几率 —— 别让一项碰巧离得很远的读数一锤定音。 */
        val perFeatureCap: Double = 6.0,
    )

    /** 学到的一项特征。 */
    class Feature(
        val name: String,
        val yesMean: Double,
        val noMean: Double,
        val sd: Double,
        val separation: Double,
    ) {
        /** 「是」那一边这一项更大？ */
        val yesHigher: Boolean get() = yesMean > noMean
    }

    class Model(
        /** 空 = 学不出来（样本不够，或者没有哪一项分得开）。 */
        val features: List<Feature>,
        val yesTrials: Int,
        val noTrials: Int,
        /** 留一法：读对几道 / 一共几道。没跑（样本不够）时为 0 / 0。 */
        val looCorrect: Int,
        val looTotal: Int,
        /** 按键与答案不一致、整题作废的题数。 */
        val contradicted: Int,
        /** 什么都没看到也没听到的题数。 */
        val empty: Int,
    )

    /** 学会了没有 —— 样本够、有分得开的特征、留一法过关。 */
    fun canRead(m: Model): Boolean =
        m.features.isNotEmpty() && m.yesTrials >= params.minPerSide && m.noTrials >= params.minPerSide &&
            m.looTotal > 0 && m.looTotal - m.looCorrect <= params.maxLooErrors

    fun usable(t: AnchorTrial): Boolean = t.features.isNotEmpty() && !contradicts(t)

    private fun contradicts(t: AnchorTrial): Boolean = when (t.pressed) {
        Answer.YES -> !t.truth
        Answer.NO -> t.truth
        else -> false
    }

    /** 真正参与训练的题：能用的、每边最近 [Params.recentPerSide] 道。 */
    fun recent(trials: List<AnchorTrial>): List<AnchorTrial> {
        val used = trials.filter(::usable)
        return used.filter { it.truth }.takeLast(params.recentPerSide) +
            used.filter { !it.truth }.takeLast(params.recentPerSide)
    }

    fun train(trials: List<AnchorTrial>): Model {
        val used = recent(trials)
        val yes = used.count { it.truth }
        val no = used.count { !it.truth }
        val feats = if (yes >= params.minPerSide && no >= params.minPerSide) select(used) else emptyList()

        // 留一法：每一折重新挑特征、重新训 —— 挑特征也是「学」的一部分，不能拿全量挑好的去测
        var correct = 0
        var total = 0
        if (feats.isNotEmpty()) {
            for (i in used.indices) {
                val rest = used.filterIndexed { j, _ -> j != i }
                val fs = select(rest)
                total++
                val p = probYes(used[i].features, fs) ?: continue
                if ((p >= 0.5) == used[i].truth) correct++
            }
        }
        return Model(
            features = feats,
            yesTrials = yes,
            noTrials = no,
            looCorrect = correct,
            looTotal = total,
            contradicted = trials.count(::contradicts),
            empty = trials.count { it.features.isEmpty() },
        )
    }

    /** 读一次新的反应。说不准（两条线之间）、或者用到的特征一项都没测到 ⇒ null（不猜）。 */
    fun predict(features: Map<String, Float>, m: Model): Answer? {
        if (!canRead(m)) return null
        val p = probYes(features, m.features) ?: return null
        return when {
            p >= params.sayYes -> Answer.YES
            p <= params.sayNo -> Answer.NO
            else -> null
        }
    }

    /** 「是」的把握度。用到的特征一项都没测到 = null。 */
    fun probYes(features: Map<String, Float>, fs: List<Feature>): Double? {
        if (fs.isEmpty()) return null
        var llr = 0.0
        var seen = 0
        for (f in fs) {
            // 🔴 纪律③：缺的那一项不参与。没哼 ≠ 哼得短。
            val x = features[f.name]?.toDouble() ?: continue
            val mid = (f.yesMean + f.noMean) / 2
            val part = (f.yesMean - f.noMean) / (f.sd * f.sd) * (x - mid)
            llr += part.coerceIn(-params.perFeatureCap, params.perFeatureCap)
            seen++
        }
        if (seen == 0) return null
        return 1.0 / (1.0 + exp(-llr))
    }

    private fun select(used: List<AnchorTrial>): List<Feature> {
        val ys = used.filter { it.truth }
        val ns = used.filter { !it.truth }
        if (ys.size < 2 || ns.size < 2) return emptyList()
        val names = used.flatMap { it.features.keys }.toSortedSet()
        val out = ArrayList<Feature>()
        for (name in names) {
            val a = ys.mapNotNull { it.features[name]?.toDouble() }
            val b = ns.mapNotNull { it.features[name]?.toDouble() }
            // 每边至少两次测到这一项，均值和离散度才有意义
            if (a.size < 2 || b.size < 2) continue
            val ma = a.average()
            val mb = b.average()
            val pooled = sqrt((a.sumOf { (it - ma) * (it - ma) } + b.sumOf { (it - mb) * (it - mb) }) / (a.size + b.size - 2))
            val sd = max(pooled, sdFloor(name))
            val sep = abs(ma - mb) / sd
            if (sep >= params.minSeparation) out.add(Feature(name, ma, mb, sd, sep))
        }
        return out.sortedByDescending { it.separation }.take(params.maxFeatures)
    }

    /**
     * 各类读数的标准差下限 —— 「测量本身就有这么大的抖动」，再小的差别不算数。
     * ⚠️ 起点值，不是标定过的数（真人数据为零）。
     */
    private fun sdFloor(name: String): Double = when {
        name == ResponseFeatures.PITCH_DUR -> 0.05            // 秒：音高 10 毫秒一帧，起止各抖一两帧
        name == ResponseFeatures.PITCH_ONE || name == ResponseFeatures.PITCH_BREAK -> 0.3
        name.startsWith(ResponseFeatures.PITCH) -> 0.8         // 半音
        name == ResponseFeatures.VOICE_LOUD -> 3.0             // 分贝
        name == ResponseFeatures.VOICE_DUR -> 0.15             // 秒：电平 100 毫秒一帧
        name.startsWith(ResponseFeatures.VOICE) -> 0.3         // 0/1
        name.startsWith(ResponseFeatures.HEAD) -> 1.5          // 度
        else -> 0.05                                           // 面部系数（0~1）
    }

    companion object {
        /** 给人看：「哼的时长（是 0.5 秒 / 不是 0.7 秒）」。 */
        fun describe(f: Feature): String {
            val what = ResponseFeatures.zhOf(f.name)
            return "$what（是 ${ResponseFeatures.amount(f.name, f.yesMean.toFloat())}" +
                " / 不是 ${ResponseFeatures.amount(f.name, f.noMean.toFloat())}）"
        }

        /** 念给他听：「您哼得短就是是，哼得长就是不是」。只说最分得开的那一项。 */
        fun howHe(m: Model): String {
            val f = m.features.firstOrNull() ?: return "我还没看出来"
            val (hi, lo) = when (f.name) {
                ResponseFeatures.PITCH_DUR -> "哼得长一点" to "哼得短一点"
                ResponseFeatures.VOICE_DUR -> "出声长一点" to "出声短一点"
                else -> ResponseFeatures.zhOf(f.name).let { "${it}明显" to "${it}不明显" }
            }
            val (y, n) = if (f.yesHigher) hi to lo else lo to hi
            return "您${y}就是「是」，${n}就是「不是」"
        }
    }
}
