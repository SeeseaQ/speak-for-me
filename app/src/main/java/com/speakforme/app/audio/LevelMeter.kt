package com.speakforme.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.max

/**
 * 只量「有多响」的麦克风 —— 每 100 毫秒报一个峰值，**不留任何音频**。
 *
 * ★ 为什么不用 [WavRecorder]：那个是为「录一段送识别」写的，会把整段 PCM 攒在内存里、
 *   听到静音就自己停。「认识您」页要的是**一直开着、只看电平**：一坐十几分钟，
 *   攒 PCM 是白占几十兆内存，而且我们刻意不存他的声音（只存几个数，见 ResponseFeatures.voice）。
 *
 * ⚠️ 回调在录音线程上，别在里面碰界面。
 */
class LevelMeter {

    companion object {
        private const val SAMPLE_RATE = 16000
    }

    @Volatile
    private var running = false
    private var record: AudioRecord? = null

    /** @return false = 麦克风起不来（没权限 / 被占用）。调用方静默降级，按键和摄像头照常。 */
    @SuppressLint("MissingPermission")
    fun start(onLevel: (peak: Int) -> Unit): Boolean {
        if (running) return true
        val ch = AudioFormat.CHANNEL_IN_MONO
        val enc = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, ch, enc)
        if (minBuf <= 0) return false
        val ar = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, ch, enc, max(minBuf, SAMPLE_RATE))
        } catch (_: Throwable) {
            return false
        }
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            return false
        }
        try {
            ar.startRecording()
        } catch (_: Throwable) {
            ar.release()
            return false
        }
        record = ar
        running = true
        Thread({
            val frame = ShortArray(SAMPLE_RATE / 10) // 100 毫秒一帧，和 WavRecorder 一致
            while (running) {
                val n = try {
                    ar.read(frame, 0, frame.size)
                } catch (_: Throwable) {
                    -1
                }
                if (n <= 0) continue
                var peak = 0
                for (i in 0 until n) peak = max(peak, abs(frame[i].toInt()))
                onLevel(peak)
            }
            try {
                ar.stop()
            } catch (_: Throwable) {
            }
            ar.release()
        }, "level-meter").start()
        return true
    }

    /** 幂等。 */
    fun stop() {
        running = false
        record = null
    }
}
