package com.speakforme.app.audio

import android.content.Context
import android.util.Log
import com.speakforme.app.core.SoundFrames
import com.speakforme.app.core.SoundVocabulary
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * YAMNet 嵌入的薄封装 —— **把一小段声音变成 1024 个数**。
 *
 * ★ 这一层只干一件事：波形进、向量出。判定"这是谁的那一声"是
 *   `core/SoundVocabulary` / `core/VoiceOwner` 的事。
 *   分开的好处和面部那条一样（见 `face/FaceLandmarkerHelper`）：
 *   判定逻辑能在 JVM 上测，而这一层只有真机能验，代码越薄越好。
 *
 * ★ 那 1024 个数是什么：
 *   YAMNet 在 AudioSet（200 万段真人标注的日常声音）上学的表示。
 *   **同一种声音的两次，这串数字挨得近；两种不同的声音，离得远。**
 *
 * 🔴 2026-10-11 从 MediaPipe AudioEmbedder 换成直接跑 TFLite（同一个模型文件）。
 *   真机现象：「认识您」页先开了摄像头（MediaPipe 人脸），再建 AudioEmbedder 就报
 *   `No registered object with name: …AudioEmbedderGraph`，**不开摄像头的页面却好好的**。
 *   推断：tasks-vision 与 tasks-audio 各带一份原生库、共用同一套 Java 入口，
 *   先加载的那份（人脸）接管了调用，而它里面没有声音的计算图。
 *   ⇒ 声音这条不再走 MediaPipe，两套原生库不再打架；主流程以后同时开脸和声音也没事。
 *
 * ⚠️ 模型的输入输出**在 init 时照实读出来核对**，不假设：
 *   期望输入是一段 16 kHz 波形（[WINDOW_SAMPLES] 个 float），输出里有一个末维 = [DIM] 的张量。
 *   对不上就不启用，并把实际形状写进 [lastError] —— 诊断栏能直接看到。
 *
 * 🔴 [embed] 是**同步阻塞**的，单次约几十毫秒。绝不能在主线程调。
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
         * ⚠️ 老人一声「嗯」通常只有两三百毫秒 —— 绝大多数正常使用都要补零，这是常态。
         * 值本身定义在 `core/SoundFrames`（纯 Kotlin，测试读得到），这里只是引用。
         */
        const val WINDOW_SAMPLES = SoundFrames.WINDOW_SAMPLES

        /** 长于一个窗口时，窗口之间挪多少（半个窗口，重叠一半）。 */
        private const val HOP_SAMPLES = WINDOW_SAMPLES / 2

        /**
         * 一段声音最长按多少算。超过只取中间三秒 ——
         * 真正的把关在上一层：一段很长的发声本来就该被当成"他在说话"。
         */
        const val MAX_SAMPLES = SAMPLE_RATE * 3
    }

    private var interpreter: Interpreter? = null
    private var inputIsBatched = false
    private var embeddingOutput = -1

    /** [embed] 会碰原生句柄，同一时刻只能有一个人用。 */
    private val lock = Any()

    /** 是否已成功初始化。 */
    var isReady: Boolean = false
        private set

    /** 初始化失败的原因，给家属看的一句人话。 */
    var failureReason: String? = null
        private set

    /** 原始原因（给诊断栏看）—— 荣耀等机型会滤掉 App 日志，界面是唯一能核对的地方。 */
    var lastError: String? = null
        private set

    /** 实际读到的输入 / 输出形状，给诊断栏看。 */
    var shapes: String? = null
        private set

    /**
     * 加载模型。失败**不抛异常** —— 这套声音是**附加**功能，
     * 它起不来不该让整个 App 挂掉，更不该让按键通道跟着塌。
     */
    fun init(): Boolean {
        if (isReady) return true
        return try {
            val itp = Interpreter(loadModel(), Interpreter.Options().setNumThreads(2))

            // —— 核对输入：一段波形 ——
            val inShape = itp.getInputTensor(0).shape()
            inputIsBatched = when {
                inShape.size == 1 -> false
                inShape.size == 2 && inShape[0] == 1 -> true
                else -> return fail(itp, "输入形状不认识：${inShape.contentToString()}")
            }
            // 有的版本是变长输入，统一定成一个窗口
            val want = if (inputIsBatched) intArrayOf(1, WINDOW_SAMPLES) else intArrayOf(WINDOW_SAMPLES)
            if (!inShape.contentEquals(want)) itp.resizeInput(0, want)
            itp.allocateTensors()

            // —— 找嵌入那个输出：末维 = 1024 ——
            val outs = (0 until itp.outputTensorCount).map { itp.getOutputTensor(it).shape() }
            shapes = "输入 ${inShape.contentToString()} → 输出 ${outs.joinToString { it.contentToString() }}"
            embeddingOutput = outs.indexOfFirst { it.isNotEmpty() && it.last() == DIM }
            if (embeddingOutput < 0) return fail(itp, "找不到 $DIM 维的输出：$shapes")

            interpreter = itp
            isReady = true
            failureReason = null
            lastError = null
            Log.i(TAG, "声音模型加载成功：$shapes")
            true
        } catch (e: Throwable) {
            isReady = false
            failureReason = "这台手机暂时用不了「他自己的声音」"
            lastError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(160)
            Log.e(TAG, "模型加载失败（assets 里有 $MODEL_ASSET 吗？）", e)
            false
        }
    }

    /**
     * 算一段声音的嵌入。
     *
     * @param pcm16 **已经切好的那一小段**。⚠️ 别把整轮录音（含几秒底噪）直接丢进来。
     * @return 归一化后的 [DIM] 维向量；算不出来返回 null
     */
    fun embed(pcm16: ShortArray): FloatArray? {
        if (!isReady || pcm16.isEmpty()) return null
        val samples = SoundFrames.toFloat(pcm16)
        val clipped = if (samples.size > MAX_SAMPLES) {
            val off = (samples.size - MAX_SAMPLES) / 2
            samples.copyOfRange(off, off + MAX_SAMPLES)
        } else {
            samples
        }
        val padded = SoundFrames.padTo(clipped, WINDOW_SAMPLES)

        return try {
            synchronized(lock) {
                val itp = interpreter ?: return null
                val vectors = ArrayList<FloatArray>()
                var off = 0
                while (true) {
                    vectors += runWindow(itp, padded.copyOfRange(off, off + WINDOW_SAMPLES))
                    if (off + WINDOW_SAMPLES + HOP_SAMPLES > padded.size) break
                    off += HOP_SAMPLES
                }
                collapse(vectors)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "这一段算不出嵌入，跳过", e)
            null
        }
    }

    /** 跑一个窗口。模型可能一次给出好几帧（[帧数, 1024]），全部收下，由 [collapse] 合成。 */
    private fun runWindow(itp: Interpreter, window: FloatArray): List<FloatArray> {
        val input: Any = if (inputIsBatched) arrayOf(window) else window
        val outputs = HashMap<Int, Any>()
        for (i in 0 until itp.outputTensorCount) {
            outputs[i] = allocate(itp.getOutputTensor(i).shape())
        }
        itp.runForMultipleInputsOutputs(arrayOf(input), outputs)
        return flattenRows(outputs.getValue(embeddingOutput))
    }

    private fun allocate(shape: IntArray): Any = when (shape.size) {
        0 -> FloatArray(1)
        1 -> FloatArray(shape[0])
        2 -> Array(shape[0]) { FloatArray(shape[1]) }
        else -> Array(shape[0]) { Array(shape[1]) { FloatArray(shape.drop(2).fold(1) { a, b -> a * b }) } }
    }

    private fun flattenRows(o: Any): List<FloatArray> = when (o) {
        is FloatArray -> if (o.size == DIM) listOf(o) else emptyList()
        is Array<*> -> o.flatMap { if (it != null) flattenRows(it) else emptyList() }
        else -> emptyList()
    }

    /**
     * 把窗口们合成一个向量：**先归一化再平均、平均完再归一化** ——
     * 否则长短不同的两声会因为**长度**而不是**音色**被判成不同。
     */
    private fun collapse(vectors: List<FloatArray>): FloatArray? {
        if (vectors.isEmpty()) return null
        if (vectors.size == 1) return SoundVocabulary.normalize(vectors[0])
        val acc = FloatArray(DIM)
        var used = 0
        for (v in vectors) {
            val u = SoundVocabulary.normalize(v) ?: continue
            for (i in 0 until DIM) acc[i] += u[i]
            used++
        }
        if (used == 0) return null
        return SoundVocabulary.normalize(acc)
    }

    private fun loadModel(): MappedByteBuffer {
        // assets 里的 .tflite 是不压缩的（build.gradle.kts 的 noCompress），可以直接 mmap
        context.assets.openFd(MODEL_ASSET).use { fd ->
            FileInputStream(fd.fileDescriptor).use { s ->
                return s.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }
    }

    private fun fail(itp: Interpreter, why: String): Boolean {
        itp.close()
        isReady = false
        failureReason = "这台手机暂时用不了「他自己的声音」"
        lastError = why
        Log.e(TAG, why)
        return false
    }

    /** 释放原生资源。 */
    fun close() {
        synchronized(lock) {
            interpreter?.close()
            interpreter = null
            isReady = false
        }
    }
}
