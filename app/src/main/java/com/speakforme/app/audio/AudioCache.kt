package com.speakforme.app.audio

import android.content.Context
import com.speakforme.app.Config
import com.speakforme.app.cloud.Bailian
import com.speakforme.app.core.VoiceText
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * 语音缓存 —— 这个产品「断网也能出声」的物理基础。
 *
 * ★ 三层，优先级从高到低：
 *
 *   ① **内置语音包**（`assets/voice/` 目录下的 mp3，随 APK 发布）
 *      第一次启动时释放到 `filesDir/voice/`，之后就是普普通通的缓存文件。
 *      为什么要内置：目标场景是**农村、床边、经常没网**。把题库里那 47 句
 *      × 9 套音色（普通话 + 8 方言）全部预先生成好打包进来，
 *      装完这台设备就**不填 Key、不联网也能完整跑完全流程**。
 *      生成脚本：`tools/build_voice_pack.py`。
 *
 *   ② **运行时补进缓存的句子**（有网且填了 Key 时）
 *      题库之外的、临时生成的句子 —— 例如云端润色后的那句结论。
 *      补进来之后，下次同一句就离线可用了。
 *
 *   ③ 都没有 → `Speaker` 回退系统 TTS（国产 ROM 上经常没有中文引擎，所以这一层最不可靠）
 *
 * ⚠️ **文件名就是缓存 key**，所以内置语音包的文件名必须由同一个 [key] 规则算出来 ——
 *    生成脚本里第三处实现了同一套算法。改这里必须同步改脚本，否则 App 一个都命中不了。
 *
 * 🔴 两个必须写死的细节，都是实测踩出来的：
 *   · **压平语调要先做**（见 [VoiceText.flatten]）：key 里用的是压平后的文本。
 *     不做的话，写盘用「？」、查盘用「。」，永远对不上。
 *   · **缓存 key 必须带上方言**（[Config.dialect]）：不带的话，一切换方言就命中上一套
 *     普通话的音频 —— 界面显示「生成成功」，实际播出来还是旧音频。
 *   · 数字格式固定用 [Locale.US]，否则在逗号小数点的地区会算出不同的 key，
 *     和生成脚本对不上。
 */
object AudioCache {

    /** 编码格式。`mp3` 是 wav 的一半体积（实测 3512 B/字 vs 6718 B/字），MediaPlayer 直接播。 */
    const val FMT = "mp3"

    private const val ASSET_DIR = "voice"
    private const val MIN_VALID_BYTES = 512L

    /**
     * 内置语音包的版本号。**重新跑生成脚本后必须 +1**，否则老设备不会重新释放。
     * 记在 `files/voice/.pack_rev` 里当标记。
     */
    private const val PACK_REV = "1"

    /**
     * 内置语音包是**按这两个参数**生成的（与生成脚本里的 VOICE / RATE 一致）。
     *
     * ⚠️ 用户在设置页改了语速或音色，缓存 key 就变了 ⇒ **内置包全部不再命中**，
     *    只能联网重新预生成。所以设置页要拿它俩来提前警告，而不是让人纳闷
     *    「明明打包了怎么又念普通话」。
     */
    const val PACK_VOICE = "longanhuan_v3"
    const val PACK_RATE = 0.8f

    private const val MARKER = ".pack_rev"

    fun dir(ctx: Context): File =
        File(ctx.filesDir, "voice").apply { if (!exists()) mkdirs() }

    /**
     * 缓存 key。**输入先压平**，所以调用方传原句还是压平句都一样 —— 这是「写盘 / 查盘
     * 不可能分叉」的保证（见 [VoiceText] 的说明）。
     */
    private fun key(text: String, voice: String, rate: Float, dialect: String): String {
        val raw = String.format(
            Locale.US, "%s|%s|%.2f|%s",
            VoiceText.flatten(text), voice, rate, dialect
        )
        val md = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun file(ctx: Context, text: String): File =
        File(dir(ctx), key(text, Config.ttsVoice, Config.speechRate, Config.dialect) + "." + FMT)

    /**
     * 按**指定方言**取音频文件 —— 方言选择页试听用。
     *
     * 和 [file] 的唯一区别：方言是参数，而不是 [Config.dialect]。
     * 试听的时候用户**还没选**，Config 里那个值代表的是「他上次选的」，
     * 不是「他此刻正在听的那一格」。
     *
     * ⚠️ 音色 / 语速默认跟当前 Config 走（试听就该听到真实会播的声音），
     *    但调用方可以传 [PACK_VOICE] / [PACK_RATE] 去兜底 —— 见 DialectPickerActivity。
     */
    fun fileFor(
        ctx: Context,
        text: String,
        dialect: String,
        voice: String = Config.ttsVoice,
        rate: Float = Config.speechRate,
    ): File = File(dir(ctx), key(text, voice, rate, dialect) + "." + FMT)

    /** 命中才算数，语义同 [get]。 */
    fun getFor(
        ctx: Context,
        text: String,
        dialect: String,
        voice: String = Config.ttsVoice,
        rate: Float = Config.speechRate,
    ): File? = fileFor(ctx, text, dialect, voice, rate)
        .takeIf { it.exists() && it.length() > MIN_VALID_BYTES }

    /** 命中才算数：文件存在且不是个空壳。 */
    fun get(ctx: Context, text: String): File? =
        file(ctx, text).takeIf { it.exists() && it.length() > MIN_VALID_BYTES }

    fun put(ctx: Context, text: String, bytes: ByteArray): File? {
        if (bytes.size <= MIN_VALID_BYTES) return null
        return try {
            val f = file(ctx, text)
            f.writeBytes(bytes)
            f
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 已经存了多少句 —— 设置页用来显示「离线包」进度。
     * ⚠️ 必须排掉版本标记文件（`.pack_rev`），它不是音频。
     */
    fun cachedCount(ctx: Context): Int =
        dir(ctx).listFiles { f -> f.isFile && f.name != MARKER && f.length() > MIN_VALID_BYTES }?.size ?: 0

    /** 内置语音包里有多少句（APK 的 assets 里有几个音频）。 */
    fun bundledCount(ctx: Context): Int = try {
        ctx.assets.list(ASSET_DIR)?.count { it.endsWith("." + FMT) } ?: 0
    } catch (_: Throwable) {
        0
    }

    /**
     * 当前的音色 / 语速还是不是内置包生成时那一套。false = 内置包全部不命中。
     */
    fun packMatchesConfig(): Boolean =
        Config.ttsVoice == PACK_VOICE &&
            kotlin.math.abs(Config.speechRate - PACK_RATE) < 0.001f

    /**
     * 把内置语音包从 assets 释放到 `filesDir/voice/`。
     *
     * 幂等 + 带版本标记：标记对得上就直接返回 0，所以只有「首次安装」和「换了新包」
     * 这两种情况才会真的做 IO。**这个调用是同步的**，放在 `App.onCreate` 里 ——
     * 它必须在第一句播报之前完成，否则首问会白白回退成普通话。实测 400 多个小文件
     * 复制一次在一秒以内，之后每次启动都只是读一个标记文件。
     *
     * ⚠️ 不做 zip 解压是因为 mp3 本身已经压过，再包一层 zip 省不下体积。
     */
    fun releaseBundled(ctx: Context): Int {
        val dst = dir(ctx)
        val marker = File(dst, MARKER)
        if (marker.exists() && marker.readText().trim() == PACK_REV) return 0

        val names = try {
            ctx.assets.list(ASSET_DIR)
        } catch (_: Throwable) {
            null
        } ?: return 0

        var copied = 0
        for (name in names) {
            if (!name.endsWith("." + FMT)) continue
            val out = File(dst, name)
            try {
                ctx.assets.open("$ASSET_DIR/$name").use { ins ->
                    out.outputStream().use { outs -> ins.copyTo(outs, 64 * 1024) }
                }
                copied++
            } catch (_: Throwable) {
                // 单个文件失败不致命：那一句回退系统 TTS，其余照常
            }
        }
        if (copied > 0) {
            try {
                marker.writeText(PACK_REV)
            } catch (_: Throwable) {
            }
        }
        return copied
    }

    /**
     * 清空离线包。
     *
     * ⚠️ 会把内置语音包一起删掉（含版本标记），所以调用方必须紧接着再调一次
     * [releaseBundled] 把它铺回来，否则这台设备会退化成「只能靠系统 TTS 念普通话」。
     */
    fun clear(ctx: Context): Int {
        val files = dir(ctx).listFiles() ?: return 0
        var n = 0
        for (f in files) if (f.delete()) n++
        return n
    }

    /**
     * 有网时顺手把这一句补进缓存。失败了就失败了，不影响这次播放。
     * 主要服务的是**题库之外的临时句子**（云端润色后的结论），题库那 47 句已经在内置包里了。
     */
    fun prefetchInBackground(ctx: Context, text: String) {
        if (!Config.cloudEnabled) return
        if (get(ctx, text) != null) return
        Thread {
            try {
                val bytes = Bailian.tts(text) ?: return@Thread
                put(ctx, text, bytes)
            } catch (_: Throwable) {
                // 静默失败：这是加速项，不是必需项
            }
        }.start()
    }
}
