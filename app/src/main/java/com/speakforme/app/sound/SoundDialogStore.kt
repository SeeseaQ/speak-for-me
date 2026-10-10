package com.speakforme.app.sound

import android.content.Context
import com.speakforme.app.core.Answer
import com.speakforme.app.core.Need
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 破译过程的**记忆文件**。
 *
 * ══════════════════════════════════════════════════════════════════
 * 它不是审计日志，是这个 Agent 的工作记忆
 * ══════════════════════════════════════════════════════════════════
 *
 * 「他这一声是什么意思」，在问出来之前**谁都不知道**。
 * 这个文件记的就是这个从不知道到知道的过程：
 *
 *   · 问了哪一句（记的是**实际念出来的原话**，不是题号）、他答的是什么
 *   · 当时它在哪几个意思之间犹豫（信念前三名）
 *   · 最后定成了什么、一共问了几轮
 *   · 或者：问了几轮也定不下来 —— 那一句要写得清楚，
 *     但**不许把「没定下来」记成「失败」**：那不是失败，
 *     是「这一声不在我认识的范围内」，而这本身就是一条有用的信息。
 *
 * ★ 为什么用 JSON Lines（一行一条、只追加），而不是一份 JSON 对象：
 *   和 `care/CareStore` 同例，理由也一样 ——
 *   床边设备随时可能被拔电。追加写最坏只丢**最后一行**；
 *   整表重写一旦在写的过程中断电，**整份**就没了。
 *
 * ★ 为什么和 `sound_words.json` 分成两个文件：
 *   那边是「现在有哪些词条」（**状态**：经常被编辑、整表重写）；
 *   这边是「这个结论是怎么来的」（**过程**：只增不改）。
 *   两种性格的数据混在一个文件里，迟早要为其中一方的写入方式牺牲另一方。
 *
 * ⚠️ 只写应用私有目录（filesDir）：不需要任何存储权限。
 */
object SoundDialogStore {

    private const val FILE_NAME = "sound_dialog.jsonl"

    /**
     * 一条事件。
     *
     * ⚠️ 除了 [at] 全部可空 —— 这是**故意**的：读一份写了一半的行、
     *    或者未来版本写进来的行时，不该因为缺一个字段就整份读不出来。
     */
    data class Event(
        val at: Long,
        val kind: String,
        val word: String?,
        val questionId: String?,
        val said: String?,
        val answer: String?,
        val needId: String?,
        val label: String?,
        val asked: Int?,
        val confidence: Double?,
        val top: String?,
        val why: String?,
        /** 他答这一声时**哪条通道给的答案**（见 [Source]）。 */
        val src: String?,
        /** 他答这一声时**我们看见的脸**（[com.speakforme.app.core.FaceExpression.encode]）。 */
        val face: String?,
    )

    /**
     * 事件类型。
     *
     * ⚠️ 写成常量字符串、不写成枚举：这些字符串**就是文件里的内容**。
     *    换成枚举就得再写一层 name 映射 —— 多一层可以出错的地方，
     *    而且改名时会静默地对不上（又是一次「看不到的失败」）。
     */
    object Kind {
        /** 问了一句、他答了。 */
        const val ASK = "ask"

        /** 破译出来了：这一声绑上了某个意思。 */
        const val DECODED = "decoded"

        /** 问不出来 —— 这一声**不绑定**任何意思。 */
        const val UNCLEAR = "unclear"

        /** 家属中途退出了。 */
        const val ABORTED = "aborted"
    }

    /**
     * 答案是**从哪条通道**来的。
     *
     * ★ 为什么要记这个（这一层迟早要用）：
     *   「他怎么表示是 / 怎么表示不是」这件事，现在还是我们替他规定的
     *   （三个大键 + `AnswerJudge` 的词表 + 四种面部动作）。
     *   要把它变成**病人自己的**，第一步就是留下证据：
     *   他每次到底是按的键、发的声、还是做的动作。
     *   攒够了才能看出「他一直只用其中一条」或者「他有一条从没用过」。
     *
     * ⚠️ 这些字符串**就是文件里的内容**，改名等于换格式 —— 和 [Kind] 同一条纪律。
     */
    object Source {
        const val KEY_YES = "key:yes"
        const val KEY_NO = "key:no"
        const val KEY_REPEAT = "key:repeat"

        /** 语音识别判出来的（`AnswerJudge` 的词表）。 */
        const val VOICE = "voice"

        /** 四种面部动作之一 —— 后面接的是动作名。 */
        const val FACE_PREFIX = "face:"

        /** 等到超时都没人应 —— 不是"不是"，是"没反应"。 */
        const val TIMEOUT = "timeout"
    }

    /** 追加写在单线程上排队，保证先后顺序（这比"写得多快"重要）。 */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sound-dialog").apply { isDaemon = true }
    }

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    // ------------------------------------------------------------------ 写

    /**
     * 记一轮问答。
     *
     * @param said 实际念出来的那句话 —— 记它、不记题面的原因：
     *             以后想复核"病人当时听到的是什么"，这才是答案。
     * @param top  当时的信念前三名，形如 `"N02:0.412,N03:0.220"`。
     *             有它才能事后看出「它当时是在哪两个之间犹豫」——
     *             比只记一句「问过」有用得多，也是调先验表的唯一依据。
     * @param src  答案是**从哪条通道**来的（[Source]）。默认 null = 没记，
     *             老版本写进来的行就是这个样子。
     * @param face 他答这一声时我们看见的脸（[FaceExpression.encode]），
     *             形如 `"jawOpen:0.750|p3.500,y-12.250,r0.000"`。
     *             ★ 这是**唯一一条把"他的脸"和"他的答案"配在一起的记录** ——
     *             要认「他是怎么表示是/否的」，只能从这种配对里统计，别无他法。
     *             ⚠️ 它是**观察**，不是结论：这里不许出现任何"他觉得疼"之类的判断。
     */
    fun ask(
        ctx: Context,
        wordId: String?,
        questionId: String,
        said: String,
        answer: Answer,
        top: List<Pair<Need, Double>>,
        src: String? = null,
        face: String? = null,
    ) {
        enqueue(
            ctx,
            line(Kind.ASK, now()) { o ->
                o.putOpt("word", wordId)
                o.put("q", questionId)
                o.put("said", said)
                o.put("a", answer.name)
                o.put("top", top.joinToString(",") { (n, p) -> n.id + ":" + fmt(p) })
                o.putOpt("src", src?.ifBlank { null })
                o.putOpt("face", face?.ifBlank { null })
            },
        )
    }

    /** 破译成功：这一声 = [label]（[needId]）。 */
    fun decoded(
        ctx: Context,
        wordId: String?,
        needId: String,
        label: String,
        asked: Int,
        confidence: Double,
    ) {
        enqueue(
            ctx,
            line(Kind.DECODED, now()) { o ->
                o.putOpt("word", wordId)
                o.put("need", needId)
                o.put("label", label)
                o.put("asked", asked)
                o.put("conf", fmt(confidence))
            },
        )
    }

    /** 问不出来。**不绑定**，这一声回到「还不知道」。 */
    fun unclear(ctx: Context, wordId: String?, asked: Int, reason: String) {
        enqueue(
            ctx,
            line(Kind.UNCLEAR, now()) { o ->
                o.putOpt("word", wordId)
                o.put("asked", asked)
                o.put("why", reason)
            },
        )
    }

    /** 家属中途退出了（不是问不出来，是他不想问了）。 */
    fun aborted(ctx: Context, wordId: String?, asked: Int) {
        enqueue(
            ctx,
            line(Kind.ABORTED, now()) { o ->
                o.putOpt("word", wordId)
                o.put("asked", asked)
            },
        )
    }

    /** 清空（换病人 / 重新开始一趟照护时用）。 */
    fun clear(ctx: Context) {
        val app = ctx.applicationContext
        try {
            io.execute { file(app).delete() }
        } catch (_: Throwable) {
            file(app).delete()
        }
    }

    // ------------------------------------------------------------------ 读

    /**
     * 读出全部事件。
     *
     * ★ 任何一处坏掉都只丢那一处：坏行 → 跳过一行；读不出来 → 空表。
     *   绝不整份放弃 —— 这个文件的价值全在"它是连续的"。
     */
    fun load(ctx: Context): List<Event> {
        val f = file(ctx)
        if (!f.isFile) return emptyList()

        val lines = try {
            f.readLines(Charsets.UTF_8)
        } catch (_: Throwable) {
            return emptyList()
        }

        val out = ArrayList<Event>(lines.size)
        for (raw in lines) {
            if (raw.isBlank()) continue
            parse(raw)?.let { out.add(it) }
        }
        return out
    }

    // ------------------------------------------------------------------ 内部

    /** 现在几点。抽出来只为一件事：让单测能固定时间。 */
    private fun now(): Long = System.currentTimeMillis()

    /**
     * 造一行。**纯函数**（时间由调用方给）。
     *
     * ★ 为什么把它和落盘分开：落盘那一半要 Context，在 JVM 单测里跑不了；
     *   而序列化这一半**没有任何理由跟着一起测不了** ——
     *   文件格式恰恰是那种「写错了要等老设备升级才暴露」的东西。
     */
    internal fun line(kind: String, at: Long, body: (JSONObject) -> Unit): String =
        JSONObject().apply {
            put("t", at)
            put("kind", kind)
            body(this)
        }.toString()

    /** [line] 的逆。**坏行返回 null，不抛** —— 见 [load]。 */
    internal fun parse(raw: String): Event? {
        val o = try {
            JSONObject(raw)
        } catch (_: Throwable) {
            return null // 半截的行（断电时写进去的）—— 跳过，不影响前面那些
        }
        return Event(
            at = o.optLong("t", 0L),
            kind = o.optString("kind", ""),
            word = o.str("word"),
            questionId = o.str("q"),
            said = o.str("said"),
            answer = o.str("a"),
            needId = o.str("need"),
            label = o.str("label"),
            asked = if (o.has("asked")) o.optInt("asked") else null,
            confidence = if (o.has("conf")) o.optDouble("conf") else null,
            top = o.str("top"),
            why = o.str("why"),
            // ⚠️ 老版本写进来的行没有这两个字段 —— str() 会给 null，
            //    不是空串。这样「没记」和「记了一个空值」在读取端分得开。
            src = o.str("src"),
            face = o.str("face"),
        )
    }

    private fun enqueue(ctx: Context, oneLine: String) {
        val app = ctx.applicationContext
        val text = oneLine + "\n"
        try {
            io.execute { append(app, text) }
        } catch (_: Throwable) {
            append(app, text) // 线程池起不来就同步写一次，总比丢了好
        }
    }

    private fun append(ctx: Context, text: String) {
        try {
            val f = file(ctx)
            f.parentFile?.mkdirs()
            // ★ 追加模式。不加 fsync —— 代价是断电可能丢最后一行，
            //   而这正是选 JSON Lines 的前提：丢得起那一行。
            FileOutputStream(f, true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        } catch (_: Throwable) {
            // 记不下来不该让产品崩 —— 床边设备正在干活，病人还在等着被理解
        }
    }

    /** 取一个可空字符串：空串一律当"没有"，避免 "" 和 null 两种"没有"混着用。 */
    private fun JSONObject.str(key: String): String? =
        if (!has(key)) null else optString(key, "").ifBlank { null }

    private fun fmt(d: Double): String = String.format(Locale.US, "%.3f", d)
}
