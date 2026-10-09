package com.speakforme.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.speakforme.app.core.SoundFrames
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.max

/**
 * 录音，输出 16 kHz / 单声道 / 16 bit 的 WAV。
 *
 * 为什么不用 MediaRecorder 直接录 m4a：
 *   语音识别接口对 wav / mp3 的支持最稳，m4a 属于"能用但不保证"的格式。
 *   而且 16 kHz 单声道正好是识别模型的推荐输入，不做重采样。
 *   20 秒的音频约 640 KB，Base64 之后 850 KB 左右，远低于接口 10 MB 的上限。
 *
 * 自动停：说到一半开始算静音，静音超过 2.2 秒就收工。老人说话慢，
 * 这个阈值不能太短，否则一句话没说完就断了。
 *
 * ★ 两种用法，诉求正好相反，所以 [start] 给了两个可调的超时：
 *   · **自动听老人应答** —— 一直没人说话时要尽快放弃，否则每一问都会
 *     把一段 6 秒的空白录成音频去烧一次识别。用 noSpeechMillis。
 *   · **护工手动录一句** —— 按了键之后老人可能要想几秒才开口，这时候不能催。
 *     noSpeechMillis 传 0（不限），只靠 maxMillis 兜底。
 */
class WavRecorder(private val outFile: File) {

    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        /**
         * "这一段有没有人说话"的线（约 5% 满量程，能滤掉翻身的摩擦声）。
         *
         * 🔴 值本身定义在 `core/SoundFrames` 里，这里只是引用 —— 因为**有两个地方要用它**：
         *   录音层拿它判断"要不要送去识别"，切段那一层拿它切出"他哼的是哪一声"。
         *   两处各写一个字面量、然后漂了，会出很怪的 bug：
         *   录音层认为有人说话、切段层认为全是静音 ⇒ 拿去比对的声音被切成空，
         *   表现为"教了但怎么都不认"，而且查不出来。
         */
        private const val VOICE_PEAK = SoundFrames.VOICE_PEAK
        private const val MAX_WAIT_MS = 4000L

        /**
         * 把一个 [writeWav] 写出来的 WAV 读回 16 bit PCM。
         *
         * ★ 它是给「他自己的声音」那条线用的：录完之后要拿原始采样去算嵌入，
         *   而 [stop] 只交出文件。让调用方自己去 `readBytes().drop(44)` 是危险的 ——
         *   44 是当前这份头的长度，以后有人往头里加一个块，那个数字就错了，
         *   而**错位读出来的数在一段余弦里看起来"也是有值的"**，不会报错。
         *   ⇒ 所以这里按块解析，找 `data`。
         *
         * @return PCM 采样；文件不是 WAV、没有 data 块、或长度是奇数时返回 null
         */
        fun readPcm16(wav: File): ShortArray? {
            val bytes = try {
                wav.readBytes()
            } catch (_: Throwable) {
                return null
            }
            if (bytes.size < 12) return null

            // 从 12 开始：跳过 "RIFF" + 文件长度 + "WAVE"
            var off = 12
            while (off + 8 <= bytes.size) {
                val id = String(bytes, off, 4, Charsets.US_ASCII)
                val size = leInt(bytes, off + 4)
                if (size < 0) return null // 坏文件：负数会让 off 往回走，变成死循环
                if (id == "data") {
                    val start = off + 8
                    val n = minOf(size, bytes.size - start)
                    if (n < 2) return null
                    return ShortArray(n / 2) { i -> leShort(bytes, start + i * 2) }
                }
                // 块长度按偶数对齐（RIFF 的规定）
                off += 8 + size + (size and 1)
            }
            return null
        }

        private fun leInt(b: ByteArray, at: Int): Int =
            (b[at].toInt() and 0xFF) or
                ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or
                ((b[at + 3].toInt() and 0xFF) shl 24)

        private fun leShort(b: ByteArray, at: Int): Short =
            (((b[at + 1].toInt() and 0xFF) shl 8) or (b[at].toInt() and 0xFF)).toShort()
    }

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private val pcm = ByteArrayOutputStream(1 shl 21)

    @Volatile
    private var running = false

    /**
     * 这一段里到底出没出现过人声。
     *
     * 它和"录到了多少字节"是两件事：没有人说话时，缓冲区里同样会堆满静音采样。
     * [stop] 靠这个标记区分「没人说话」和「说了但没听清」——
     * 前者应当直接返回 null，不要送去识别。
     */
    @Volatile
    private var heardVoice = false

    val isRecording: Boolean get() = running

    /**
     * @param maxMillis         最长录多久
     * @param silenceStopMillis 出现过人声之后，静音多久算说完
     * @param noSpeechMillis    一直没人出声时等多久放弃。0 = 不限（手动录音用）。
     *                          只在**还没出现过人声**时计时，所以不会把说了一半的话截断。
     * @param onLevel           每算出一帧电平就回调一次（毫秒时间戳, 峰值）。
     *                          给 `core/VoicePulseDetector` 数"哼了几声"用 ——
     *                          ★ 它拿的是**电平**不是音频，所以那条路完全在本地，
     *                          不需要联网、不需要识别、不花一分钱。
     *                          ⚠️ 回调在**录音线程**上执行，别在里面碰界面。
     */
    @SuppressLint("MissingPermission")
    fun start(
        maxMillis: Long = 20000L,
        silenceStopMillis: Long = 2200L,
        noSpeechMillis: Long = 0L,
        onLevel: ((nowMs: Long, peak: Int) -> Unit)? = null,
    ): Boolean {
        if (running) return false
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuf <= 0) return false

        val ar = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE, CHANNEL, ENCODING,
                max(minBuf, SAMPLE_RATE) // 至少 1 秒缓冲，避免读不及时丢帧
            )
        } catch (_: Throwable) {
            return false
        }
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            return false
        }

        record = ar
        synchronized(pcm) { pcm.reset() }
        heardVoice = false
        running = true
        try {
            ar.startRecording()
        } catch (_: Throwable) {
            running = false
            ar.release()
            record = null
            return false
        }

        worker = Thread {
            val frame = ShortArray(SAMPLE_RATE / 10) // 100 ms 一帧
            val bytes = ByteArray(frame.size * 2)
            var voiced = false
            var lastVoiceAt = System.currentTimeMillis()
            val startedAt = System.currentTimeMillis()

            while (running) {
                val n = try {
                    ar.read(frame, 0, frame.size)
                } catch (_: Throwable) {
                    -1
                }
                if (n <= 0) continue

                var peak = 0
                for (i in 0 until n) {
                    val v = abs(frame[i].toInt())
                    if (v > peak) peak = v
                }
                val now = System.currentTimeMillis()
                if (peak > VOICE_PEAK) {
                    voiced = true
                    heardVoice = true
                    lastVoiceAt = now
                }
                // 把电平递给哼声判定器（可空）—— 它只需要"响不响"，不需要音频内容
                onLevel?.invoke(now, peak)

                var j = 0
                for (i in 0 until n) {
                    val v = frame[i].toInt()
                    bytes[j++] = (v and 0xFF).toByte()
                    bytes[j++] = ((v shr 8) and 0xFF).toByte()
                }
                synchronized(pcm) { pcm.write(bytes, 0, j) }

                if (voiced && now - lastVoiceAt > silenceStopMillis) break
                // 全程没人出声 —— 早点收工，别攒出一段纯静音送去识别。
                // 注意这里看的是 voiced（本段是否说过话），不是 heardVoice，两者同义但局部更快。
                if (!voiced && noSpeechMillis > 0 && now - startedAt > noSpeechMillis) break
                if (now - startedAt > maxMillis) break
            }
            releaseRecord()
        }.also { it.start() }

        return true
    }

    /**
     * 停止并落盘。
     *
     * 返回 null 有两种情况，上层不必区分，照实说「没听到声音」即可：
     *   · 全程没人说话（包括"刚开录就被叫停"）
     *   · 有效时长太短（不到半秒，基本等于没说出来）
     * 这不是错误，是床边场景的常态。
     */
    fun stop(): File? {
        running = false
        worker?.let {
            try {
                it.join(MAX_WAIT_MS)
            } catch (_: InterruptedException) {
            }
        }
        worker = null
        releaseRecord()
        // ★ 没人说话时缓冲区里同样堆满了静音采样，光看字节数分辨不出来 —— 必须看这个标记。
        if (!heardVoice) return null
        return writeWav()
    }

    // ------------------------------------------------------------ 内部

    private fun releaseRecord() {
        try {
            record?.stop()
        } catch (_: Throwable) {
        }
        try {
            record?.release()
        } catch (_: Throwable) {
        }
        record = null
    }

    private fun writeWav(): File? {
        val data = synchronized(pcm) { pcm.toByteArray() }
        if (data.size < SAMPLE_RATE) return null // 不到半秒，基本等于没说话
        return try {
            outFile.parentFile?.mkdirs()
            RandomAccessFile(outFile, "rw").use { raf ->
                raf.setLength(0)
                raf.writeBytes("RIFF")
                raf.write(intLe(36 + data.size))
                raf.writeBytes("WAVE")
                raf.writeBytes("fmt ")
                raf.write(intLe(16))
                raf.write(shortLe(1)) // PCM
                raf.write(shortLe(1)) // 单声道
                raf.write(intLe(SAMPLE_RATE))
                raf.write(intLe(SAMPLE_RATE * 2)) // byte rate
                raf.write(shortLe(2)) // block align
                raf.write(shortLe(16)) // bits per sample
                raf.writeBytes("data")
                raf.write(intLe(data.size))
                raf.write(data)
            }
            outFile
        } catch (_: Throwable) {
            null
        }
    }

    private fun intLe(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte()
    )

    private fun shortLe(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte()
    )
}
