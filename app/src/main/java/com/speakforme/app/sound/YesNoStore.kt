package com.speakforme.app.sound

import android.content.Context
import com.speakforme.app.core.AnchorTrial
import com.speakforme.app.core.Answer
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 第 0 层的记忆文件 `yesno_trials.jsonl` —— 每一道「答案已知」的题一行。
 *
 * ★ 为什么单开一个文件、不并进 `sound_dialog.jsonl`：
 *   那边记的是「问他这一声是什么意思」，正确答案**不知道**；
 *   这边每一行都带着**设备自己知道的正确答案**（`truth`）。两种行混在一起，
 *   读的人一不留神就会把「他答了是」当成「答案是是」—— 而那正是这一层要防的事。
 *
 * ★ 存的是**特征数**不是视频：每一项「相对他静息时变了多少」。没法还原成他的脸。
 *
 * 格式（一行）：
 *   {"t":…, "anchor":"beep", "truth":true, "pressed":"YES", "f":"head:pitch:7.000,bs:jawOpen:0.210"}
 *   `f` 为空串 = 那几秒没看到脸（**不是**「他没动」）。
 */
object YesNoStore {

    private const val FILE_NAME = "yesno_trials.jsonl"

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "yesno-store").apply { isDaemon = true } }

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    fun append(ctx: Context, trial: AnchorTrial) {
        val app = ctx.applicationContext
        val text = line(trial) + "\n"
        io.execute {
            try {
                FileOutputStream(file(app), true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            } catch (_: Throwable) {
                // 记不下来不该让产品崩
            }
        }
    }

    fun load(ctx: Context): List<AnchorTrial> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return try {
            f.readLines(Charsets.UTF_8).mapNotNull(::parse)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clear(ctx: Context) {
        try {
            file(ctx).delete()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------ 纯函数（JVM 单测可跑）

    internal fun line(t: AnchorTrial): String = JSONObject().apply {
        put("t", t.t)
        put("anchor", t.anchor)
        put("truth", t.truth)
        t.pressed?.let { put("pressed", it.name) }
        t.owner?.let { put("owner", String.format(Locale.US, "%.3f", it).toDouble()) }
        put("f", t.features.entries.joinToString(",") { (k, v) -> "$k:${String.format(Locale.US, "%.3f", v)}" })
    }.toString()

    /** 坏行返回 null，不抛 —— 写了一半的最后一行不该让整份读不出来。 */
    internal fun parse(raw: String): AnchorTrial? {
        if (raw.isBlank()) return null
        return try {
            val o = JSONObject(raw)
            if (!o.has("truth")) return null
            val feats = LinkedHashMap<String, Float>()
            val f = o.optString("f", "")
            if (f.isNotBlank()) {
                for (item in f.split(',')) {
                    // 特征名自己带一个冒号（"head:pitch"），值在最后一个冒号之后
                    val cut = item.lastIndexOf(':')
                    if (cut <= 0) return null
                    val v = item.substring(cut + 1).toFloatOrNull() ?: return null
                    feats[item.substring(0, cut)] = v
                }
            }
            AnchorTrial(
                truth = o.getBoolean("truth"),
                anchor = o.optString("anchor", "?"),
                features = feats,
                pressed = if (o.has("pressed")) runCatching { Answer.valueOf(o.getString("pressed")) }.getOrNull() else null,
                t = o.optLong("t", 0L),
                owner = if (o.has("owner")) o.optDouble("owner").toFloat() else null,
            )
        } catch (_: Throwable) {
            null
        }
    }
}
