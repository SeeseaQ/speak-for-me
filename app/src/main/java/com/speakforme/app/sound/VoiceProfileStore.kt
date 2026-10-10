package com.speakforme.app.sound

import android.content.Context
import com.speakforme.app.core.Rhythm
import com.speakforme.app.core.SoundCodec
import com.speakforme.app.core.VoiceOwner
import com.speakforme.app.core.VoiceProfile
import com.speakforme.app.core.VoiceSample
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * 「他的声音」档案 `voice_profile.jsonl` —— 设备自己标出来的「他的」/「旁人的」样本，一行一条。
 *
 * ★ 只存 YAMNet 嵌入（1024 个数）和节奏，**不存音频**：嵌入没法还原成人声（同 [SoundStore]）。
 * ★ 标签只来自摄像头（[VoiceOwner.selfLabel]）—— 不来自家属、护工，也不来自打分器自己。
 *
 * 文件只追加；读的时候交给 [VoiceProfile.add]，它自己只留每边最近的 [VoiceProfile.KEEP] 条。
 */
object VoiceProfileStore {

    private const val FILE_NAME = "voice_profile.jsonl"

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "voice-profile").apply { isDaemon = true } }

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    fun append(ctx: Context, label: VoiceOwner.Label, s: VoiceSample) {
        val app = ctx.applicationContext
        val text = line(label, s, System.currentTimeMillis()) + "\n"
        io.execute {
            try {
                FileOutputStream(file(app), true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            } catch (_: Throwable) {
            }
        }
    }

    fun load(ctx: Context): VoiceProfile {
        val f = file(ctx)
        if (!f.exists()) return VoiceProfile()
        return try {
            var p = VoiceProfile()
            for (raw in f.readLines(Charsets.UTF_8)) {
                val (label, s) = parse(raw) ?: continue
                p = p.add(label, s)
            }
            p
        } catch (_: Throwable) {
            VoiceProfile()
        }
    }

    fun clear(ctx: Context) {
        try {
            file(ctx).delete()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------ 纯函数（JVM 单测可跑）

    internal fun line(label: VoiceOwner.Label, s: VoiceSample, t: Long): String = JSONObject().apply {
        put("t", t)
        put("label", label.name)
        s.rhythm?.let {
            put("pulses", it.pulses)
            put("voicedMs", it.voicedMs)
        }
        s.embedding?.let { put("e", SoundCodec.encode(it)) }
    }.toString()

    /** 坏行返回 null，不抛。 */
    internal fun parse(raw: String): Pair<VoiceOwner.Label, VoiceSample>? {
        if (raw.isBlank()) return null
        return try {
            val o = JSONObject(raw)
            val label = VoiceOwner.Label.valueOf(o.getString("label"))
            val rhythm = if (o.has("pulses")) Rhythm(o.getInt("pulses"), o.optInt("voicedMs", 0)) else null
            val e = if (o.has("e")) SoundCodec.decode(o.getString("e")) else null
            label to VoiceSample(e, rhythm)
        } catch (_: Throwable) {
            null
        }
    }
}
