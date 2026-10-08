package com.speakforme.app.core

/**
 * 把「老人应了一声」判成 是 / 不是 / 再说一遍 / 没听清。
 *
 * ★ 为什么必须有这一层：
 *   方案从头到尾讲「老人侧零输入、只要点头或应一声」，但在此之前，
 *   界面上的「是 / 不是」**只能用手指按** —— 那就不是零输入，是把手机换成了遥控器。
 *   这一层是「应一声」这件事落地的地方：语音识别出一句很短的话，
 *   由它决定这算不算一次回答、算哪一种回答。
 *
 * 纯 Kotlin、零 Android 依赖，所以判定规则可以直接跑单元测试。
 * 这件事很值得测 —— 这里的坑不是"识别不准"，而是**中文里的否定被肯定词吃掉**：
 *   「不是」含「是」，「不用」含「用」，「不想」含「想」。
 *   只要用 contains 判词，判断的先后顺序就直接决定对错。
 *
 * ⚠️ 它不做的两件事，写在这里免得以后被误解：
 *   ① **不猜**。识别结果不在词表里就返回 UNKNOWN —— 宁愿这一问算"没答上来"
 *      （引擎里 UNKNOWN 不更新信念），也不能把老人没说的话硬判成「是」。
 *   ② **不压过按钮**。它只是一条附加通道，手指点的判断永远优先级最高。
 */
object AnswerJudge {

    /**
     * 一次判定的结果。
     *
     * @param answer   判成了哪一种回答
     * @param heard    识别到的原话。**界面上要照实显示** —— 护工一眼就能看出哪里听错了，
     *                 这比后台悄悄记一行日志有用得多。
     * @param confident 是否是有把握的判定。
     *                 明确说法（是 / 不是 / 再说一遍）算有把握；
     *                 只有一声「嗯」这种应答音算没把握 —— 口音、环境噪声也可能被判成它。
     *                 没把握也照样作答（床边没人能立刻纠正），但界面会标出来。
     */
    data class Judgement(
        val answer: Answer,
        val heard: String,
        val confident: Boolean
    )

    // ============================================================ 词表
    //
    // 分两级，是因为「一个词表 + contains」在这里必然会出错：
    //   · 「没听清」含「没」、「听不清」含「不」 —— 请求重说会被否定吃掉
    //   · 「不是」含「是」、「不用」含「用」、「不想」含「想」 —— 否定会被肯定吃掉
    // 所以无歧义的**短语**先定下来；剩下的单字只对短回答生效。

    /** 一级｜请求重说。必须最先判 —— 这些词里嵌着否定单字。 */
    private val PHRASE_REPEAT = listOf(
        "再说", "重复", "没听清", "没听明白", "听不清", "听不到", "大点声", "大声点"
    )

    /** 一级｜否定。摆在肯定前面，否则「不是」会被「是」半路截走。 */
    private val PHRASE_NO = listOf(
        "不是", "不要", "不用", "不想", "没有", "不行", "不对"
    )

    /** 一级｜明确肯定。能主动说出口的这些，基本没有别的意思。 */
    private val PHRASE_YES = listOf(
        "是的", "是啊", "对的", "好的", "可以", "行的", "中的", "嗯嗯"
    )

    /** 二级｜单字否定。只在短回答里认，避免「今天天气不错」被判成「不是」。 */
    private val CHAR_NO = listOf("不", "没", "别", "否", "甭", "莫")

    /** 二级｜含糊的重问词。放这里而不是一级：它在长句里出现时多半是叙述，不是请求。 */
    private val WORD_REPEAT = listOf("什么", "啥", "哪个", "哪一", "咋")

    /** 二级｜单字肯定。 */
    private val CHAR_YES = listOf("是", "对", "好", "要", "想", "行", "中")

    /**
     * 二级｜只有一声应答音。
     *
     * ⚠️ 单独拆出来是有意的：一声「嗯」既是床前最常见的肯定，
     *    也最容易被方言口音、翻身摩擦声、隔壁床的电视误触发。
     *    所以它判「是」，但带着 confident = false 出去，让界面把听到的原话说出来。
     */
    private val FILLER = listOf("嗯", "哦", "哎", "诶", "唉")

    /**
     * 二级单字匹配的长度上限。
     *
     * 单字否定（「不」「没」）装在任何一个长句里都会误伤 ——「我今天感觉不错」里就有个「不」。
     * 老人回答本来就是一个字两个字，所以只对短回答启用单字匹配，长句只认一级短语。
     */
    private const val SHORT_TEXT_MAX = 4

    // ============================================================ 判定

    /**
     * 判一句。顺序：**短语（重说 → 否定 → 肯定）→ 短句单字（否定 → 重问 → 肯定 → 应答音）→ 放弃**。
     */
    fun judge(raw: String): Judgement {
        val heard = raw.trim()
        val t = normalize(heard)
        if (t.isEmpty()) return Judgement(Answer.UNKNOWN, heard, false)

        // ① 一级：无歧义短语。顺序不能动 ——「没听清」必须死在「没」前面。
        if (PHRASE_REPEAT.any { t.contains(it) }) return Judgement(Answer.REPEAT, heard, true)
        if (PHRASE_NO.any { t.contains(it) }) return Judgement(Answer.NO, heard, true)
        if (PHRASE_YES.any { t.contains(it) }) return Judgement(Answer.YES, heard, true)

        // ② 二级：只认短回答，长句一律不猜
        if (t.length <= SHORT_TEXT_MAX) {
            if (CHAR_NO.any { t.contains(it) }) return Judgement(Answer.NO, heard, true)
            if (WORD_REPEAT.any { t.contains(it) }) return Judgement(Answer.REPEAT, heard, true)
            if (CHAR_YES.any { t.contains(it) }) return Judgement(Answer.YES, heard, true)
            if (FILLER.any { t.contains(it) }) return Judgement(Answer.YES, heard, false)
        }

        // ③ 不在词表里：不猜。UNKNOWN 在引擎里不更新信念，比猜错安全。
        return Judgement(Answer.UNKNOWN, heard, false)
    }

    /**
     * 归一化：去掉标点与空白、全角转半角。
     *
     * 识别结果常常是「嗯，对。」或「不是！」这种带标点的，
     * 不归一化的话 contains 会被逗号句号挡住。
     */
    private fun normalize(s: String): String = buildString {
        for (raw in s) {
            // 先折半角，再统一按「只留字母数字」过滤。
            // ⚠️ 顺序不能反：全角逗号「，」折完是 ','，必须在过滤这一步丢掉，
            //    若在折半角那一步直接放行，它就会留在串里把 contains 挡掉。
            val c = if (raw in '！'..'～') (raw.code - 0xFEE0).toChar() else raw
            if (c.isLetterOrDigit()) append(c.lowercaseChar())
        }
    }
}
