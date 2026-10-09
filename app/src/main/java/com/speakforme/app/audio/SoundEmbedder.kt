package com.speakforme.app.audio

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.audio.audioembedder.AudioEmbedder
import com.google.mediapipe.tasks.audio.core.RunningMode
import com.google.mediapipe.tasks.components.containers.AudioData
import com.google.mediapipe.tasks.components.containers.AudioData.AudioDataFormat
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.speakforme.app.core.SoundFrames
import com.speakforme.app.core.SoundVocabulary

/**
 * YAMNet 嵌入的薄封装 —— **把一小段声音变成 1024 个数**。
 *
 * ★ 这一层只干一件事：波形进、向量出。判定"这是谁的那一声"是
 *   `core/SoundVocabulary` 的事。
 *   分开的好处和面部那条一样（见 `face/FaceLandmarkerHelper`）：
 *   判定逻辑能在 JVM 上测，而这一层只有真机能验，代码越薄越好。
 *
 * ★ 那 1024 个数是什么：
 *   YAMNet 在 AudioSet（200 万段真人标注的日常声音）上学的表示。
 *   **同一种声音的两次，这串数字挨得近；两种不同的声音，离得远。**
 *   于是"认得出老人自己那一声"就变成了在这串数字上量夹角。
 *
 * ⚠️ 为什么不用语音识别（ASR）来做这件事：
 *   ASR 的输出是**词**。一声哼里没有词，它只会返回空。
 *   而"这是不是他刚才那一声"根本不需要有词 —— 需要的是"像不像"。
 *
 * 🔴 生命周期很硬（和 FaceLandmarkerHelper 同一个坑）：
 *   它持有 MediaPipe 的原生资源，**必须**在不用时调 [close]，
 *   否则下一次创建会报 "already initialized"。
 *
 * 🔴 [embed] 是**同步阻塞**的（AUDIO_CLIPS 模式），单次约几十毫秒。
 *    绝不能在主线程调 —— 它会卡住界面，而床边设备的界面卡住 = 家属以为死机了。
 */
class SoundEmbedder(private val context: Context) {

    companion object {
        private const val TAG = "SoundEmbedder"

        /** assets 里的模型（见 tools/fetch_audio_model.py）。 */
        const val MODEL_ASSET = "yamnet_embedding.tflite"

        /** YAMNet 嵌入的维度。**这是跨版本不能变的东西**：变了旧样本就全废。 */
        const val DIM = 1024

        const val SAMPLE_RATE = 16000

        /**
         * YAMNet 一个窗口要看的采样数 = 0.975 秒 × 16000。
         *
         * ⚠️ 比这个短的声音**必须补零补够**，否则模型拿不到一整帧。
         *    而老人一声「嗯」通常只有两三百毫秒 —— 也就是说绝大多数正常使用
         *    都要走补零这条路。这不是边界情况，是常态。
         *
         * 值本身定义在 `core/SoundFrames`（纯 Kotlin，测试读得到），这里只是引用。
         */
        const val WINDOW_SAMPLES = SoundFrames.WINDOW_SAMPLES

        /**
         * 一段声音最长按多少算。
         *
         * 超过就会被切成十几个窗口，把它们的嵌入平均起来 ——
         * 那个东西已经不是"这一声像什么"了，是"这三秒里平均像什么"。
         * 所以宁可只取中间三秒。**真正的把关在上一层**：
         * 一段很长的发声本来就该被当成"他在说话"，根本不该走到这里。
         */
        const val MAX_SAMPLES = SAMPLE_RATE * 3
    }

    private var embedder: AudioEmbedder? = null

    /** [embed] 会碰 MediaPipe 的原生句柄，同一时刻只能有一个人用。 */
    private val lock = Any()

    /** 是否已成功初始化。 */
    var isReady: Boolean = false
        private set

    /** 初始化失败的原因，给家属看的一句人话。 */
    var failureReason: String? = null
        private set

    /**
     * 加载模型。失败**不抛异常** —— 这套声音是**附加**功能，
     * 它起不来不该让整个 App 挂掉，更不该让按键通道跟着塌。
     */
    fun init(): Boolean {
        if (isReady) return true

        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET)
                // CPU：和面部那条一致。嵌入是几十毫秒一次的事，不值得为它冒
                // GPU delegate 在各家驱动上 init 失败的风险。
                .setDelegate(Delegate.CPU)
                .build()

            val options = AudioEmbedder.AudioEmbedderOptions.builder()
                .setBaseOptions(baseOptions)
                // 一次一整段（我们不是在做实时流），同步返回，好写也好测
                .setRunningMode(RunningMode.AUDIO_CLIPS)
                // 让 MediaPipe 直接给出单位向量 —— 少一处"忘了归一化"的机会
                .setL2Normalize(true)
                // 🔴 必须是 false。量化之后 floatEmbedding() 返回的是**空数组**，
                //    真正的内容在 quantizedEmbedding() 里，而那是给"整数量化比距离"
                //    用的 8 bit 表示，和我们要算的余弦不是一回事。
                .setQuantize(false)
                .build()

            embedder = AudioEmbedder.createFromOptions(context, options)
            isReady = true
            failureReason = null
            Log.i(TAG, "声音模型加载成功（$DIM 维嵌入）")
            true
        } catch (e: Exception) {
            // 最常见的原因就是忘了跑 tools/fetch_audio_model.py，
            // 或者 APK 里没带上 assets 里的模型。
            isReady = false
            failureReason = "这台手机暂时用不了「他自己的声音」"
            Log.e(TAG, "模型加载失败（assets 里有 $MODEL_ASSET 吗？）", e)
            false
        }
    }

    /**
     * 算一段声音的嵌入。
     *
     * @param pcm16 **已经切好的那一小段**（用 `core/SoundFrames.longestRun` 切）。
     *              ⚠️ 别把整轮录音（含几秒底噪）直接丢进来 —— 那算出来的是
     *              "床边是什么环境"，不是"他发了个什么声音"。
     * @return 归一化后的 [DIM] 维向量；算不出来返回 null
     */
    fun embed(pcm16: ShortArray): FloatArray? {
        val ae = embedder ?: return null
        if (!isReady || pcm16.isEmpty()) return null

        val samples = SoundFrames.toFloat(pcm16)

        // 太长 → 只取中间（理由见 MAX_SAMPLES）。注意这是**防御性**的截断，
        // 正常的调用路径上不该出现 —— 出现说明上游该拦的没拦。
        val clipped = if (samples.size > MAX_SAMPLES) {
            val off = (samples.size - MAX_SAMPLES) / 2
            samples.copyOfRange(off, off + MAX_SAMPLES)
        } else {
            samples
        }

        // 短于一个窗口 → 补零补够（见 WINDOW_SAMPLES 的注释：这是常态，不是边界）
        val padded = SoundFrames.padTo(clipped, WINDOW_SAMPLES)

        return try {
            synchronized(lock) {
                val format = AudioDataFormat.builder()
                    .setNumOfChannels(1)
                    .setSampleRate(SAMPLE_RATE.toFloat())
                    .build()
                val data = AudioData.create(format, padded.size)
                data.load(padded)

                val result = ae.embed(data)
                val vectors = result.embeddingResults()
                    .flatMap { it.embeddings() }
                    .map { it.floatEmbedding() }
                    .filter { it.isNotEmpty() }

                collapse(vectors)
            }
        } catch (e: Exception) {
            // 单次算不出来不该打断整条通道 —— 记一笔，让调用方当作"这次没听到"
            Log.w(TAG, "这一段算不出嵌入，跳过", e)
            null
        }
    }

    /**
     * 把窗口们合成一个向量。
     *
     * ★ 用**先归一化再平均、平均完再归一化**：
     *   如果直接平均，一段长声音（十几个窗口）的模长会比一声短的（一个窗口）小得多，
     *   于是两个长度不同的发音会因为**长度**而不是**音色**被判定为不同 ——
     *   而长度恰恰是这里最不该参与判定的东西（老人今天哼得长一点明天短一点是常态）。
     */
    private fun collapse(vectors: List<FloatArray>): FloatArray? {
        if (vectors.isEmpty()) return null
        if (vectors.size == 1) return vectors[0]

        val dim = vectors[0].size
        val acc = FloatArray(dim)
        var used = 0
        for (v in vectors) {
            if (v.size != dim) continue // 理论上不会发生，防一手
            val u = SoundVocabulary.normalize(v) ?: continue
            for (i in 0 until dim) acc[i] += u[i]
            used++
        }
        if (used == 0) return null
        return SoundVocabulary.normalize(acc)
    }

    /** 释放原生资源。**必须调**，否则再次创建会失败。 */
    fun close() {
        synchronized(lock) {
            try {
                embedder?.close()
            } catch (e: Exception) {
                Log.w(TAG, "释放声音模型时出错", e)
            } finally {
                embedder = null
                isReady = false
            }
        }
    }
}
