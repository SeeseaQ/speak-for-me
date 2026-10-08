package com.speakforme.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.speakforme.app.Config
import com.speakforme.app.core.VoiceText
import java.io.File
import java.util.Locale

/**
 * 播报。对外只有两个动作：把一句话念出来 / 播一个音频文件。
 *
 * 播放顺序（**先查缓存，再退系统 TTS**）：
 *   ① 本地缓存里有这句 → 直接放。
 *      题库那 47 句（× 9 套音色）**随 APK 内置**，所以这是常态 ——
 *      不填 Key、不联网也能听到方言。见 [AudioCache.releaseBundled]。
 *   ② 没有（题库之外的临时句子，比如云端润色后的结论）→ 用系统 TTS 顶一下，
 *      同时在后台请云端合成、写进缓存，下一次这句就是离线可用的了。
 *   ③ 系统 TTS 也没有（部分国产 ROM 确实没有中文引擎）→ 静默失败，
 *      界面照常走，只是不发声。这一点在设置页有明确提示，不做假动作。
 */
class Speaker(private val ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var langOk = false
    private var player: MediaPlayer? = null
    private var onDone: (() -> Unit)? = null

    companion object {
        private const val UTT = "speak_for_me"
        private const val MAX_TTS_WAIT_TICKS = 12
    }

    // ------------------------------------------------------------ 对外

    /** 系统 TTS 能不能用。设置页拿它给用户一句实话。 */
    val systemTtsUsable: Boolean get() = ttsReady && langOk

    init {
        initTts()
    }

    fun speak(text: String, done: (() -> Unit)? = null) {
        if (text.isBlank()) {
            done?.invoke()
            return
        }
        stop()
        onDone = done

        // ★ 所有播报都从这里出去，所以「压平语调」放在这一层做，
        //   云端合成、离线缓存、系统引擎三条路一次全覆盖，不会漏。
        val spoken = flattenIntonation(text)

        val cached = AudioCache.get(ctx, spoken)
        if (cached != null) {
            playFile(cached)
            return
        }
        // 没缓存：先让系统引擎顶上，同时后台把它补进离线包
        AudioCache.prefetchInBackground(ctx, spoken)
        speakWithTts(spoken)
    }

    fun play(file: File, done: (() -> Unit)? = null) {
        stop()
        onDone = done
        playFile(file)
    }

    fun stop() {
        try {
            player?.stop()
        } catch (_: Throwable) {
        }
        try {
            player?.release()
        } catch (_: Throwable) {
        }
        player = null
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
    }

    fun shutdown() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
        ttsReady = false
    }

    /** 运行期改了语速/音色之后调一次，让 TTS 参数跟上。 */
    fun refreshParams() {
        tts?.let { applyParams(it) }
    }

    // ------------------------------------------------------------ 内部

    private fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(ctx) { status ->
            if (status != TextToSpeech.SUCCESS) {
                ttsReady = false
                return@TextToSpeech
            }
            val t = tts ?: return@TextToSpeech
            try {
                val r = t.setLanguage(Locale.SIMPLIFIED_CHINESE)
                langOk = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) = finish()

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) = finish()

                    override fun onError(utteranceId: String?, errorCode: Int) = finish()
                })
                applyParams(t)
            } catch (_: Throwable) {
                langOk = false
            }
            ttsReady = true
        }
    }

    private fun applyParams(t: TextToSpeech) {
        try {
            t.setSpeechRate(Config.speechRate)
            t.setPitch(1.0f)
            t.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (_: Throwable) {
        }
    }

    /**
     * 按 PAS 临床规范把问句「压平」。
     *
     * ⚠️ 实现已搬到 [VoiceText.flatten]，这里只留一层转发 —— 原因是**这个函数必须只有一处实现**：
     *    它同时决定「云端发什么文本」「离线缓存叫什么文件名」「系统 TTS 念什么」三件事。
     *    2026-10-07 抓到的 bug 就是因为它当初是这里的私有方法：预生成那边写盘用带「？」的原文、
     *    播报这边查盘用压平后的文本，两个 key 对不上，25 个问句全部查不到缓存。
     *    现在压平只有一处，而且 `AudioCache.key()` 内部强制调用它。详见 [VoiceText]。
     *
     * 至于「平调」这件事的覆盖面：三条播放路径（离线缓存 / 云端合成 / 系统引擎）
     * 都要先过 [speak]，所以在这里做一次就够了。
     * ⚠️ 云端那条路**不带**语气 instruction —— 把语气要求拼进方言指令必被服务端拒
     *    （400 / Engine return error code: 428），见 EXPERIMENTS.md §7.4。
     */
    private fun flattenIntonation(text: String): String = VoiceText.flatten(text)

    private fun speakWithTts(text: String, attempt: Int = 0) {
        val t = tts
        if (t == null || !ttsReady) {
            initTts()
            if (attempt >= MAX_TTS_WAIT_TICKS) {
                finish()
                return
            }
            main.postDelayed({ speakWithTts(text, attempt + 1) }, 500)
            return
        }
        applyParams(t)
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val r = try {
            t.speak(text, TextToSpeech.QUEUE_FLUSH, params, UTT)
        } catch (_: Throwable) {
            TextToSpeech.ERROR
        }
        if (r == TextToSpeech.ERROR) finish()
    }

    private fun playFile(f: File) {
        try {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(f.absolutePath)
            mp.setOnPreparedListener { it.start() }
            mp.setOnCompletionListener { finish() }
            mp.setOnErrorListener { _, _, _ ->
                finish()
                true
            }
            mp.prepareAsync()
        } catch (_: Throwable) {
            finish()
        }
    }

    private fun finish() {
        main.post {
            val cb = onDone
            onDone = null
            cb?.invoke()
        }
    }
}
