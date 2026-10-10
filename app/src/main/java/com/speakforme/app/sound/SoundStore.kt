package com.speakforme.app.sound

import android.content.Context
import com.speakforme.app.audio.SoundEmbedder
import com.speakforme.app.core.SoundMeaning
import com.speakforme.app.core.SoundCodec
import com.speakforme.app.core.SoundWord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 「他的一套声音」的落盘。
 *
 * ★ 和 `care/CareStore` 的三个选择**刻意不一样**，因为数据性格不同：
 *
 *   | | 护理记录 | 这套声音 |
 *   |---|---|---|
 *   | 数量 | 一天几十条、只增不减 | 最多四个意思、经常被编辑 |
 *   | 丢了怎么办 | 时间线上缺一块，补不回来 | 重录一遍就好 |
 *   | 写法 | **追加**（断电只丢最后一行） | **整表重写**（改一个词条要动整体） |
 *   | 格式 | JSON Lines（家属看得懂） | 一个 JSON 对象（故意不给人读） |
 *
 *   ⚠️ 最后一条是有意的：里面的样本是 1024 个浮点数的编码，
 *      家属打开只会看到一屏乱码，然后以为自己弄坏了什么。
 *      这个文件不该被鼓励去翻 —— 要看效果，界面上有一个"试试看"。
 *
 * ⚠️ 只写应用私有目录（filesDir）：不需要任何存储权限。
 */
object SoundStore {

    private const val FILE_NAME = "sound_words.json"

    /**
     * 文件格式版本。
     *
     * 🔴 读到不认识的版本一律**当作空的**，而不是尽力解析 ——
     *    这套东西丢了大不了重录一次，而"半读懂的样本"会让设备
     *    对着病人乱认，那个代价比丢掉大得多。
     *
     * v1 → v2：词条里那个字段从 `answer`（这一声算不算一次应答）
     *          换成了 `meaning`（这一声到底什么意思）。
     *          v1 的老文件**照样能读**（见 [parseMeaning]），但不再写。
     */
    private const val VERSION = 2

    /** 落盘在单线程上排队，保证"后一次保存不会先落"。 */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sound-store").apply { isDaemon = true }
    }

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    // ------------------------------------------------------------------ 读

    /**
     * 读出全部词条。**同步**（几 KB，毫秒级）—— 界面要拿它来画。
     *
     * ★ 任何一处坏掉都只丢那一处：坏文件 → 空表；坏词条 → 跳过一个；
     *   坏样本 → 只丢那一段。绝不整份放弃，也绝不半信半疑地用。
     */
    fun load(ctx: Context): List<SoundWord> {
        val f = file(ctx)
        if (!f.isFile) return emptyList()

        val text = try {
            f.readText(Charsets.UTF_8)
        } catch (_: Throwable) {
            return emptyList()
        }
        val root = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return emptyList() // 被截断 / 改坏了 —— 当空的重来
        }

        // ⚠️ v1 也放行 —— 老设备升上来不能把教过的声音全抹掉。
        //    认不出的版本仍然一律当空的，理由见 [VERSION]。
        val version = root.optInt("version", 0)
        if (version != 1 && version != VERSION) return emptyList()
        // 🔴 维度对不上 = 这批样本是另一版模型录的。
        //    它们和现在的模型不在同一个坐标系里，拿去比距离只会得到垃圾 ——
        //    宁可让家属重录，也不能让设备拿着旧坐标乱认。
        if (root.optInt("dim", 0) != SoundEmbedder.DIM) return emptyList()

        val arr = root.optJSONArray("words") ?: return emptyList()
        val out = ArrayList<SoundWord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            val label = o.optString("label", "")
            if (id.isEmpty() || label.isEmpty()) continue

            val samples = ArrayList<FloatArray>()
            val ss = o.optJSONArray("samples")
            if (ss != null) {
                for (j in 0 until ss.length()) {
                    val raw = ss.optString(j, "")
                    if (raw.isEmpty()) continue
                    SoundCodec.decode(raw)
                        ?.takeIf { it.size == SoundEmbedder.DIM }
                        ?.let { samples.add(it) }
                }
            }
            out.add(SoundWord(id, label, samples, parseMeaning(o, version)))
        }
        return out
    }

    // ------------------------------------------------------------------ 写

    /**
     * 整表写回。**不阻塞调用方**。
     *
     * ⚠️ 异步的代价：刚刚 [save] 完立刻 [load]，可能读到旧内容
     *    （落盘还在排队）。所以界面**不要靠 load 来回读自己刚改的东西** ——
     *    手里那份 List 就是最新的，落盘只是把它存下来。
     */
    fun save(ctx: Context, words: List<SoundWord>) {
        val app = ctx.applicationContext
        val text = toJson(words).toString()
        try {
            io.execute { writeAtomically(app, text) }
        } catch (_: Throwable) {
            writeAtomically(app, text) // 线程池都起不来就同步写一次，总比丢了好
        }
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

    // ------------------------------------------------------------------ 内部

    private fun toJson(words: List<SoundWord>): JSONObject = JSONObject().apply {
        put("version", VERSION)
        put("dim", SoundEmbedder.DIM)
        put("words", JSONArray().apply {
            for (w in words) {
                put(JSONObject().apply {
                    put("id", w.id)
                    put("label", w.label)
                    put("meaning", w.meaning.code)
                    put("samples", JSONArray().apply {
                        for (s in w.samples) put(SoundCodec.encode(s))
                    })
                })
            }
        })
    }

    private fun writeAtomically(ctx: Context, text: String) {
        try {
            val f = file(ctx)
            f.parentFile?.mkdirs()
            // 先写 .tmp 再改名 —— 床边设备随时可能被拔电（农村常态），
            // 直接往目标文件写，断电会留下一份**半截的 JSON**，
            // 而半截 JSON 解析出来的东西比没有更糟。
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (f.exists()) f.delete()
            tmp.renameTo(f)
        } catch (_: Throwable) {
            // 存不下来不该让产品崩 —— 床边设备正在干活，界面上的那份还在
        }
    }

    /**
     * 读一个词条的意思。
     *
     * v2 直接读 `meaning`；v1 从 `answer` 迁过来（YES→[SoundMeaning.Yes]、
     * NO→[SoundMeaning.No]、其余→[SoundMeaning.Unknown]）。
     *
     * ⚠️ v1 没有 needId 这个概念，所以老词条迁过来**都是 Unknown** ——
     *    这是对的，不是妥协：v1 的 label 是家属打进去的猜名，
     *    从来没被病人确认过。它本来就该回到「还没破译」，等着被重新问一遍。
     *    样本保留着，所以重新破译不用重录。
     */
    private fun parseMeaning(o: JSONObject, version: Int): SoundMeaning {
        if (version >= 2) return SoundMeaning.ofCode(o.optString("meaning", ""))
        return when (o.optString("answer", "")) {
            "YES" -> SoundMeaning.Yes
            "NO" -> SoundMeaning.No
            else -> SoundMeaning.Unknown
        }
    }
}
