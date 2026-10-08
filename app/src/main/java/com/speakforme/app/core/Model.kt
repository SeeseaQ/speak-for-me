package com.speakforme.app.core

/**
 * 这一层是纯 Kotlin，不含任何 Android 依赖 —— 所以它能直接跑单元测试，
 * 也让「提问策略」这件事可以被单独拿出来验证和讲清楚。
 */

/** 老人此刻可能想做 / 想说的一件事。 */
data class Need(
    /** 稳定 ID，题库里的概率矩阵按它索引。 */
    val id: String,
    /** 给照护者看的短标签，例：想喝水。 */
    val label: String,
    /** 老人自己的口吻，用来念给他听，让他确认对不对，例：我想喝水。 */
    val spoken: String,
    /** 大类：身体不适 / 生理需求 / 社交 / 环境 / 情感。 */
    val category: String,
    /**
     * 先验概率。
     * ⚠️ 这是一组**专家先验**（按居家照护里各类需求的出现频率粗排），
     *    不是从真实数据统计出来的。程序里每次都会重新归一化，
     *    所以只要相对大小合理，绝对数值不影响正确性。
     *    真实访谈 / 使用日志到手后，这一列应当被替换。
     */
    val prior: Double,
    /** 语音里出现这些词就认为是在说这件事。用于「他刚说了一句」。 */
    val keywords: List<String>
) {
    /**
     * 转成给子女看的第三人称句子。
     * 「我想喝水」→「老陈想喝水」。
     * 只删开头的「我」，不动后面的内容，所以复合句也不会被改坏。
     */
    fun asReport(elderName: String): String = elderName + spoken.removePrefix("我")
}

/**
 * 一个「是 / 不是」问题。
 *
 * [pYes] 的含义是：**当老人真实想做的是某一件事时，他会对这个问题回答「是」的概率**。
 * 例：当老人真的疼时，「是不是身上疼」这一问答「是」的概率是 0.92；
 *     而「是不是想喝水」这一问，即使他真疼，也可能答「是」，给 0.04。
 * 没有列进 map 的需求一律取 [pYesDefault]。
 */
data class Question(
    val id: String,
    /** 1 = 大类分诊，2 = 具体需求。仅用于展示与兜底，选择本身靠信息增益。 */
    val stage: Int,
    /** 播报给老人的问句。约束：口语、短（尽量 10 字内），因为听的人反应慢。 */
    val text: String,
    /** 屏幕上显示的大类提示，给一个视觉线索（例：身体）。 */
    val group: String,
    val pYes: Map<String, Double>,
    val pYesDefault: Double
)

/** 老人的一种回答。 */
enum class Answer {
    /** 是 */
    YES,

    /** 不是 */
    NO,

    /** 没听清 / 想再听一遍。不算一次问答，也不更新信念。 */
    REPEAT,

    /** 超时没反应。同样不更新信念 —— 沉默不等于否认。 */
    UNKNOWN
}
