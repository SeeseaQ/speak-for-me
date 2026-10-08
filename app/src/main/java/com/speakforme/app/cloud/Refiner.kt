package com.speakforme.app.cloud

/**
 * 云端「润色」与「兜底」两个提示词。
 *
 * ★ 红线写在提示词里，不写在文档里。
 *   产品绝不自己下诊断 —— 这两段 system prompt 的硬规则就是这条红线的执行处：
 *   只描述观察、只翻译需求，不猜病名、不给医疗建议、不说「请及时就医」。
 *   专业评委会盯着这一点看，所以它必须在代码里，而不是在 PPT 上。
 */
object Refiner {

    private const val SYS_POLISH = """你是一个床边沟通助手。用户会给你一段「是 / 不是」问答记录，
以及系统据此推断出的老人需求。你的任务只有一个：把它说成一句完整、自然、口语的话，准备发给老人的子女。

硬规则，一条都不能违反：
1. 只说老人想要什么，一个句子，不超过 25 个字。
2. 不许诊断病因，不许出现任何病名，不许给医疗建议。
3. 不许出现「建议」「注意」「及时就医」「可能是」这类字眼。
4. 不许加引号，不许说「根据记录」，不许解释你是怎么判断的。
5. 只输出这一句话，前后不要任何多余内容。"""

    private const val SYS_TRIAGE = """你是床边沟通助手的兜底模块。系统的固定问句没能问出老人的需求。
请给照护者一段「过去看一眼什么」的提示，帮他决定下一步该看哪里。

硬规则，一条都不能违反：
1. 只描述可以亲眼看到的东西：姿势、表情、呼吸快慢、有没有出汗、嘴唇干不干、被褥湿没湿、
   手脚凉不凉、有没有皱着眉或一直盯着一个方向。
2. 绝对不许下诊断，不许猜病名，不许提药，不许说「可能是XX病」。
3. 最多 3 条，每条不超过 20 个字。
4. 只输出这 3 条，一条一行，行首用「· 」，不要任何其他内容。"""

    /**
     * 把推断结果说成一句给子女的话。
     * 云端不可用时返回 null，上层会直接用本地模板句（第 8 节 §11 有兜底话术）。
     */
    fun polish(reportSentence: String, confidence: Double, dialog: String): String? {
        val user = buildString {
            append("推断结果：").append(reportSentence)
            append("\n把握度：").append((confidence * 100).toInt()).append("%")
            append("\n问答记录：\n").append(dialog)
        }
        val out = Bailian.chat(SYS_POLISH, user, maxTokens = 120) ?: return null
        val cleaned = out.replace("\n", " ").trim().trim('"', '「', '」', '“', '”')
        // 云端偶尔会不听话。出现越界字眼就丢弃它，用本地模板 —— 红线不能靠信任模型。
        val banned = listOf("建议", "就医", "病", "药", "注意", "可能是")
        if (cleaned.isBlank() || cleaned.length > 60 || banned.any { cleaned.contains(it) }) return null
        return cleaned
    }

    /** 兜底：给照护者一段观察提示。同样是"看什么"，不是"是什么"。 */
    fun triage(dialog: String, seconds: Int): String? {
        val user = "问答记录（没能收敛）：\n$dialog\n已经问了 $seconds 秒。"
        val out = Bailian.chat(SYS_TRIAGE, user, maxTokens = 180) ?: return null
        val banned = listOf("病", "药", "就医", "建议")
        val lines = out.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filter { line -> banned.none { line.contains(it) } }
            .take(3)
        if (lines.isEmpty()) return null
        return "可以去看一眼：\n" + lines.joinToString("\n") { if (it.startsWith("·")) it else "· $it" }
    }
}
