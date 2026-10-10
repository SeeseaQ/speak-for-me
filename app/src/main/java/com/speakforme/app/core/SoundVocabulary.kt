package com.speakforme.app.core

import kotlin.math.sqrt

/**
 * 「他自己的一套声音」里的一个词条 —— 一个意思，配几段家属录的样本。
 *
 * ★ 为什么是**家属录**，不是病人录：
 *   开源项目 Parrot.py（"让用户自创声音当控制器"最直接的实现）的文档里写着一句
 *   很实在的话：「录一个短 click 声音花了我 15 分钟，非常累」，每个声音要录够 60~90 秒。
 *   一个脑卒中后、说话都费劲的人，被要求反复发同一个音直到录够样本 ——
 *   这不是"给他玩"，这是又一件他做不好的事。
 *   ⇒ 家属（或护工）拿着手机录；病人只负责平常那样哼一声、
 *     以及在设备问「您这一声，是表示疼吗」时答一句是 / 不是（见 [SoundProbe]）。
 *
 * ★ 为什么意思**不能从声音里猜**，必须问出来：
 *   Kaggle 那份婴儿哭声数据集（4 类）的作者自己写了：`needs` 这一类是**故意合并**的，
 *   因为「这些类别无法仅从短音频可靠区分 —— 有经验的父母靠的是**上下文**，不是声学特征」。
 *   想从一声哼里直接听出「疼 / 渴 / 烦」，是同一条死路。
 *
 *   ⚠️ 但「不能从声音猜」**不等于**「只能由家属指定」—— 那是我们早期的做法，也是错的：
 *      名字是家属打进去的猜名，病人从没确认过。
 *   ⇒ 正确的第三条路是**问本人**：设备只负责「认得出是不是同一类声音」，
 *     意思是 Agent 一句一句问出来的（见 [SoundProbe]）。
 *     语义不来自声学特征，来自**病人的确认** —— 这才是这条线的立足点。
 *
 * ⚠️ 不叫「自定义语音指令」而叫「他的一套声音」：这个词必须是**主语是他的**。
 *    一旦叫"指令"，家属就会开始教他"该怎么哼"，那就又变成他学设备了。
 */
class SoundWord(
    /** 稳定 ID。用来落盘与关联 —— **别用 label 当键**，家属随时会改名。 */
    val id: String,

    /** 家属起的名字，例：「疼」「要翻身」。给家属看，不给病人看。 */
    val label: String,

    /**
     * 家属录下的样本嵌入（每段声音 1024 个数，见 [SoundEmbedder]）。
     *
     * 🔴 存的是**嵌入**不是音频 —— 两个原因：
     *   ① 体积：一段 1 秒的 wav 是 32 KB，嵌入是 4 KB，而且是定长的；
     *   ② 隐私：嵌入是"这段声音在 1024 个维度上像什么"，**没法还原成人声**。
     *      床边录下来的人声留在手机里，本身就是一件要小心的事。
     */
    val samples: List<FloatArray>,

    /**
     * 这一声到底是什么意思。
     *
     * ★ 默认 [SoundMeaning.Unknown] = **还不知道，正在破译**。
     *   这是初始状态，也是唯一诚实的默认值 —— 在 Agent 问出来之前，
     *   这一声是什么意思**谁都不知道**，包括家属。
     *
     * ⚠️ 这个字段以前叫 `answer`、类型是 [Answer]。那是错的：
     *   它回答的是「这一声在系统里扮演什么角色」（算不算一次应答），
     *   而不是「病人在说什么」。角色是系统的内务，意思是病人的事。
     *   混在一起会写出「它说自己是个应答，但没人知道应答的是什么」这种状态。
     */
    val meaning: SoundMeaning = SoundMeaning.Unknown,
) {

    /**
     * 改内容、不改身份。
     *
     * ★ [id] 刻意不出现在参数里 —— 它是这个意思的**身份**，不是它的内容。
     *   家属把「疼」改名成「身上疼」是常事，那是一次改名，不是换了一个意思：
     *   已经录好的样本要跟着走，历史上的记录也要能对上同一个 id。
     *   允许改 id 就等于允许把两个意思的样本混在一起，而那是一团再也理不清的账。
     */
    fun copy(
        label: String = this.label,
        samples: List<FloatArray> = this.samples,
        meaning: SoundMeaning = this.meaning,
    ): SoundWord = SoundWord(id, label, samples, meaning)

    /** 多加一段样本。 */
    fun withSample(embedding: FloatArray): SoundWord = copy(samples = samples + embedding)

    /** 破译出结果（或者结论被推翻）之后，改它的意思。 */
    fun withMeaning(m: SoundMeaning): SoundWord = copy(meaning = m)

    /**
     * 这一声对应题库里的哪一件事。是 [SoundMeaning.Yes] / [No] / [Unknown] 时为 null。
     *
     * ★ 有这个属性之后，「认出一声」和「知道他要干什么」是同一步 ——
     *   匹配到词条就同时拿到了 [Need]（带着 category / keywords），
     *   可以直接记进护理记录、触发待办，不用再查一次表。
     */
    val need: Need?
        get() = (meaning as? SoundMeaning.About)?.let { QuestionBank.byId[it.needId] }

    // ⚠️ 刻意**不**写成 data class：`List<FloatArray>` 的 equals 是引用比较，
    //    一个"看起来对但其实按引用比"的 equals 比没有 equals 更危险 ——
    //    它会在单元测试里静默地给出错误结论。用得着比较的时候，比的是
    //    `SoundVocabulary.cosine` 的分值，不是对象本身。
}

/**
 * 声音词汇表的判定 —— **纯 Kotlin、零 Android 依赖、可单测**。
 *
 * ══════════════════════════════════════════════════════════════════
 * 它是什么：MeowTalk 的第三层
 * ══════════════════════════════════════════════════════════════════
 *
 * MeowTalk（前 Amazon Alexa 工程师做的猫语翻译 App，2000 万下载、2.8 亿次喵叫）
 * 的架构是三层，作者原话是「**猫没有共同语言，每只猫会发展出自己的词汇表**」：
 *
 *   ① YAMNet 判断"这是不是猫叫"        ← 我们已有（[VoicePulseDetector] 判"是不是一次有效发声"）
 *   ② 通用模型给 10–11 个通用意图       ← **我们明确不做**（见下）
 *   ③ **每只猫一个专属模型**（主人贴标签）← ★ 就是这一层
 *
 * ★ 为什么跳过第二层：
 *   想在声音里分出「饿 / 痒 / 想玩」这种通用语义，婴儿哭声那条路已经证否了
 *   （见 [SoundWord] 的注释）。而"这是不是他那一声"这件事，**不需要通用语义**。
 *
 * ★ 为什么能只靠 3~5 个样本就成立（这是有出处的，不是我们拍的）：
 *   莱斯大学等在 ICASSP 2022 做的构音障碍非语言声音检测（Apple + 华盛顿大学 + CMU）：
 *   **五样本个性化能把通用模型失败的场景救回 84.5%**，干扰下误报每小时 0.31 次。
 *   这件事的技术名字叫 **few-shot personalization**。
 *
 * ══════════════════════════════════════════════════════════════════
 * 判定算法：到类质心的余弦距离（NCM）
 * ══════════════════════════════════════════════════════════════════
 *
 *   ① 每个词条：把它的样本逐个 L2 归一化 → 求平均 → 再归一化 = **质心**
 *   ② 拿待判声音的嵌入，和每个词条的质心算余弦相似度
 *   ③ 两条线都过才认：**绝对够像** + **比第二名明显更像**
 *
 * ★ 为什么用质心，而不是"和最近的那个样本比"（1-NN）：
 *   样本只有 3~5 个。1-NN 的结论完全押在单个样本上 ——
 *   家属录第三个样本时手机放偏了 20 厘米，那一整类就跟着偏了。
 *   质心把这种偶然抹平掉。
 *   ⚠️ 已知代价：如果老人表达同一个意思时真的有两种腔调（早上有力、晚上虚弱），
 *      质心会落在两者**中间**，反而两边都不像。
 *      真机上如果观察到这个现象，改法是把词条拆成两个，而不是放宽阈值。
 *
 * ★ 为什么两条线都要（少一条就会闯祸）：
 *   · **只看绝对分数** → 老人第一次发出一个谁都没教过的声音，它最像的那个词条
 *     分数也未必低（YAMNet 对"人发出的声音"这一类给出来的嵌入本来就互相靠近）
 *     ⇒ 设备会信誓旦旦地说他说了"疼"。
 *   · **只看间距** → 只有两个词条、而且两个都不像的时候，
 *     "矮子里拔将军"照样能拔出一个差距明显的冠军。⇒ 还是乱认。
 *
 * 🔴 **拒识优先**：两条线是**宁可不认**的方向。
 *    这一层的错误代价和别的通道不一样 —— 声音是唯一一条**能从空气里捡声音**的通道
 *    （按键要人碰、点头要人动，只有它什么都不用）。
 *    误检的代价是**设备替病人说了句他没说过的话**。
 */

/**
 * 一个词条 + 它算好的质心。
 *
 * ⚠️ 单独一个类型是为了把"算质心"和"比距离"分开：
 *    逐帧判定时（一秒可能十几帧）不该每帧都把质心重算一遍。
 */
class PreparedWord(
    val word: SoundWord,
    /** L2 归一化后的类质心；null = 这个词条的样本不足或全零，**不参与判定**。 */
    val centroid: FloatArray?,
) {
    val usable: Boolean get() = centroid != null
}

object SoundVocabulary {

    /**
     * 判定参数。
     *
     * 🔴 **默认值全部没有真实数据支撑** —— 是按"宁可认不出，也不能认错"的方向
     *    先拧到保守端，等真机上用真实样本量过一遍再改。这一点必须写在这里，
     *    免得以后有人把它当成"调好的参数"。
     *
     *    可用的量法：家里录够样本后，看真实样本两两之间的相似度分布落在哪，
     *    阈值取在"同一类的最低分"之下、"跨类的最高分"之上。
     */
    data class Params(
        /**
         * 和第一名的余弦相似度至少要到这条线。
         *
         * ⚠️ YAMNet 的嵌入是在 AudioSet（日常环境声）上学的，所有"人发出的声音"
         *    本来就会互相靠近，**同一个人同一类声音的分数不会像人脸识别那样冲到 0.99**。
         *    所以 0.72 是个起点，不是标准答案。
         */
        val minScore: Float = 0.72f,

        /** 第一名至少要比第二名高出这么多，才认它是"唯一像的那个"。 */
        val minMargin: Float = 0.05f,

        /**
         * **只有一个词条时**改用这条更严的线。
         *
         * 🔴 这一条是必须的，不是保险：只有一个词条时"比第二名明显更像"这句话
         *    **不成立**（根本没有第二名），就只剩绝对分数一条线在拦。
         *    而家里最常见的状态恰恰是"先只教了一个意思"——
         *    这时如果还用 0.72，等于把设备的门槛降了一半。
         */
        val singleWordMinScore: Float = 0.84f,

        /**
         * 一个词条至少要有几个样本才参与判定。
         *
         * ★ 3 而不是 1：只有一个样本时"质心"就等于那一个样本本身，
         *   任何一个偶发的声音只要离它近就能命中 —— 等于没有把关。
         *   3 是有意义的平均的最小值。
         * ⚠️ 这是**硬门槛**：不够就整个词条不生效。界面要如实告诉家属
         *    "这个意思还差几个样本，现在还不生效"。
         */
        val minSamplesPerWord: Int = 3,

        /** 建议的样本数（界面提示用，不参与判定）。出处：ICASSP 2022 的五样本个性化。 */
        val recommendedSamplesPerWord: Int = 5,

        /**
         * 最多几个意思。
         *
         * ★ 这是一条**设计约束**，不是性能限制。
         *   想让一个人用几个自己发的声音去区分五个意思，是让人做一件做不到的事 ——
         *   分的类越多，每一类的边界就越要靠"他发挥得稳不稳"，
         *   而这恰恰是病人最不稳的地方。
         *   退化的后果不是"认不准"，是**每一声都被认成某一个**。
         */
        val maxWords: Int = 4,

        /**
         * 两个词条的质心像到这个程度，就认为**家属把它们录成同一个声音了**。
         *
         * ⚠️ 不检查这个会很糟：两个词条太像 ⇒ [minMargin] 永远拦得住 ⇒
         *    功能**静默失效**，家属只看到"教了但没反应"，不知道是自己的问题。
         */
        val confusableScore: Float = 0.90f,

        /**
         * 新样本和已有样本像到这个程度，就当它是**同一次**，不再收。
         *
         * ★ 为什么要专门管这件事：老人连着哼同一声、家属连着按五次录，
         *   表里就会多出五个几乎一样的样本。质心其实没变（一堆一样的平均还是它），
         *   白白占地方事小，**界面上显示"已录 5 个"才事大** ——
         *   家属看到 5 个就以为够了，其实只是把同一个录了五遍，
         *   真正缺的是"他今天状态不一样时的那一声"。
         */
        val duplicateScore: Float = 0.99f,
    )

    /** 一个词条的得分。 */
    data class Score(val word: SoundWord, val score: Float)

    /** 判定的结论。 */
    data class Match(
        val word: SoundWord,
        /** 到该词条质心的余弦相似度。**只给开发看，别未经处理地摆给家属。** */
        val score: Float,
        /** 第二名的分数；只有一个可用词条时是 -1。 */
        val runnerUpScore: Float,
    ) {
        /** 第一名比第二名高多少；只有一个词条时是 -1。 */
        val margin: Float get() = if (runnerUpScore < -0.5f) -1f else score - runnerUpScore
    }

    // ──────────────────────────────────────────────────────── 准备

    /**
     * 把词条表算成可判定的形式（算好质心）。
     *
     * ★ 一次算好、多次使用：逐帧判定时不该每帧重算质心。
     *   词条 ≤4、每类样本 ≤5 ⇒ 一次准备只有 20 次归一化，可以忽略。
     */
    fun prepare(words: List<SoundWord>, params: Params = Params()): List<PreparedWord> =
        words.map { w -> PreparedWord(w, centroidOf(w, params)) }

    private fun centroidOf(word: SoundWord, params: Params): FloatArray? {
        // 样本不够 → 整个词条不生效（不是"用现有的凑合着算"）
        if (word.samples.size < params.minSamplesPerWord) return null

        val dim = word.samples.firstOrNull()?.size ?: return null
        if (dim <= 0) return null

        val acc = FloatArray(dim)
        var used = 0
        for (s in word.samples) {
            // ⚠️ 维度对不上说明样本是用另一版模型录的 —— 跳过它，
            //    别让一次模型升级把旧样本变成一串毫无意义的噪声。
            if (s.size != dim) continue
            val u = normalize(s) ?: continue // 全零嵌入（静音录进来）没有方向，跳过
            for (i in 0 until dim) acc[i] += u[i]
            used++
        }
        // ★ 必须**归一化之后再平均**。先平均再归一化会让样本多的词条权重更大，
        //   而这里各词条的样本数本来就不该影响判定。
        if (used == 0) return null
        return normalize(acc)
    }

    // ──────────────────────────────────────────────────────── 判定

    /**
     * 这段声音是哪个词条。
     *
     * @param embedding 待判声音的嵌入（[SoundEmbedder] 的输出）
     * @return 判定通过的词条；**判不出来一律 null**（调用方继续等，不要拿"最像的"顶上）
     */
    fun match(
        embedding: FloatArray,
        prepared: List<PreparedWord>,
        params: Params = Params(),
    ): Match? {
        val scores = scoreAll(embedding, prepared)
        val top = scores.firstOrNull() ?: return null

        // 只有一个可用词条 ⇒ "比第二名明显更像"不成立，改用更严的绝对线
        if (scores.size < 2) {
            return if (top.score >= params.singleWordMinScore) {
                Match(top.word, top.score, -1f)
            } else {
                null
            }
        }

        val runnerUp = scores[1]
        if (top.score < params.minScore) return null
        if (top.score - runnerUp.score < params.minMargin) return null
        return Match(top.word, top.score, runnerUp.score)
    }

    /**
     * 所有可用词条的得分，**从高到低**。
     *
     * ⚠️ 给界面「试试看」用的诊断输出 —— 让家属看出"录的样本到底像不像"。
     *    但**不要把分数直接摆给家属**：那会被读成"准确率"，
     *    而它其实只是两个向量夹角的余弦。界面应当翻成"很像 / 有点像 / 不像"。
     */
    fun scoreAll(embedding: FloatArray, prepared: List<PreparedWord>): List<Score> {
        val out = ArrayList<Score>(prepared.size)
        for (p in prepared) {
            val c = p.centroid ?: continue
            if (c.size != embedding.size) continue
            out.add(Score(p.word, cosine(embedding, c)))
        }
        // 同分时顺序稳定：按词条 id 排，避免每次跑出来的顺序不一样（那样没法测）
        return out.sortedWith(compareByDescending<Score> { it.score }.thenBy { it.word.id })
    }

    // ──────────────────────────────────────────────────────── 给界面用的诊断

    /**
     * 哪些词条还不能用（样本不够），以及各差几个。
     *
     * ★ 界面必须把它显示出来。否则家属录了两个样本、对着老人喊了半天没反应，
     *   只会以为"这东西坏了"。
     */
    fun notEnoughSamples(words: List<SoundWord>, params: Params = Params()): List<Pair<SoundWord, Int>> =
        words.mapNotNull { w ->
            val short = params.minSamplesPerWord - w.samples.size
            if (short > 0) w to short else null
        }

    /**
     * 这一声是不是**重复录的同一次**（见 [Params.duplicateScore]）。
     *
     * 界面据此说一句"这一声刚才录过了，换个时候再录一次"——
     * 而不是默默收下、让家属以为录够了。
     */
    fun isDuplicate(word: SoundWord, embedding: FloatArray, params: Params = Params()): Boolean {
        val u = normalize(embedding) ?: return false
        for (s in word.samples) {
            if (s.size != u.size) continue
            if (cosine(u, s) >= params.duplicateScore) return true
        }
        return false
    }

    /**
     * 哪些词条**被录成了同一个声音**。
     *
     * ★ 为什么值得单独查一次：这种情况的后果不是"偶尔认错"，是**一条都认不出来**
     *   —— [Params.minMargin] 会永远拦下它，而界面上看不出任何异常。
     */
    fun confusablePairs(words: List<SoundWord>, params: Params = Params()): List<Pair<SoundWord, SoundWord>> {
        val ready = prepare(words, params).filter { it.usable }
        val out = ArrayList<Pair<SoundWord, SoundWord>>()
        for (i in ready.indices) {
            for (j in i + 1 until ready.size) {
                val a = ready[i].centroid ?: continue
                val b = ready[j].centroid ?: continue
                if (a.size != b.size) continue
                if (cosine(a, b) >= params.confusableScore) {
                    out.add(ready[i].word to ready[j].word)
                }
            }
        }
        return out
    }

    /**
     * 给家属看的一句话 —— 照实说这是哪一声。
     *
     * 🔴 文案纪律（和 [VoicePulseAnswer.describe] 同一套）：
     *    不许出现「识别 / 匹配 / 模型 / 算法 / 系统 / AI」，
     *    也不许出现「失败 / 错误 / 没能 / 不确定」——
     *    认不出来的时候该做的是**什么都不说**，不是弹一句"识别失败"。
     */
    fun describe(m: Match): String = "他发出了你教过的那声「${m.word.label}」"

    // ──────────────────────────────────────────────────────── 数学

    /** L2 归一化。全零向量（静音）没有方向，返回 null。 */
    fun normalize(v: FloatArray): FloatArray? {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x.toDouble()
        if (sum <= 0.0) return null
        val inv = (1.0 / sqrt(sum)).toFloat()
        return FloatArray(v.size) { v[it] * inv }
    }

    /**
     * 余弦相似度（-1 ~ 1）。
     *
     * ⚠️ 这里按完整定义算，不图省事写成"点积" —— 点积等于余弦的前提是两边都已归一化，
     *    而那个前提一旦在某个调用点被破坏，**结果会静默地错**（分数整体偏大，
     *    于是什么都认得出）。多除两个模长不值几个钱。
     */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return -1f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            na += x * x
            nb += y * y
        }
        if (na <= 0.0 || nb <= 0.0) return -1f
        return (dot / sqrt(na * nb)).toFloat()
    }
}
