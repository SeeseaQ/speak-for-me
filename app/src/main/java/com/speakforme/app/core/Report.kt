package com.speakforme.app.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话记录。
 *
 * 这个类解决的是一件很小但很硬的事：**护工没有护理记录，出了问题说不清。**
 * 护士有 HIS，护工什么都没有。而本产品本来就在记录「几点几分、问了什么、答了什么」，
 * 顺手把它排成人能看的一页，就是护工那份「我没做错」的证据。
 *
 * 对患者它是临床线索，对照护者它是清白 —— 同一份记录，两个出口。
 */
object Report {

    private val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)

    /** 只保留真正的「是 / 不是」。重复播报和超时不进记录 —— 那不是回答。 */
    fun dialog(trace: List<Pair<Question, Answer>>): String =
        trace.filter { it.second == Answer.YES || it.second == Answer.NO }
            .mapIndexed { i, (q, a) ->
                "${i + 1}. ${q.text} —— ${if (a == Answer.YES) "是" else "不是"}"
            }
            .joinToString("\n")
            .ifBlank { "（这一轮没有产生有效回答）" }

    fun build(
        conclusion: String,
        confidence: Double,
        asked: Int,
        seconds: Int,
        trace: List<Pair<Question, Answer>>,
        polished: String? = null,
        note: String? = null
    ): String {
        val sb = StringBuilder()
        sb.append("时间      ").append(fmt.format(Date())).append('\n')
        sb.append("结论      ").append(conclusion)
        if (confidence > 0.0) {
            sb.append("（把握 ").append((confidence * 100).toInt()).append("%）")
        }
        sb.append('\n')
        sb.append("问了几问  ").append(asked).append(" 问\n")
        sb.append("用了多久  ").append(seconds).append(" 秒\n")
        sb.append('\n').append("追问过程\n").append(dialog(trace))
        if (!polished.isNullOrBlank()) {
            sb.append("\n\n发给子女\n").append(polished)
        }
        if (!note.isNullOrBlank()) {
            sb.append("\n\n").append(note)
        }
        return sb.toString()
    }
}
