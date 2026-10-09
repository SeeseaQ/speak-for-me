package com.speakforme.app.core

import kotlin.math.abs

/**
 * 音频的前处理 —— **纯 Kotlin、零 Android 依赖、可单测**。
 *
 * ★ 它解决的是一个很容易被跳过的问题：
 *   交给嵌入模型的不该是"护工按下按钮之后的那几秒"，而是**他实际出声的那一小段**。
 *   一段 3 秒的录音里有 2.7 秒是房间的底噪 —— 把它整段送进去，
 *   模型看到的就主要是"床边是什么环境"，而不是"他发了个什么声音"。
 *
 * ⚠️ 为什么不做成"录音层回调告诉我起止时刻"（那样更省事）：
 *   录音层回调走的是**实时线程**，而且要在不同设备上把时间戳、
 *   缓冲对齐都弄对 —— 那是又一堆只有真机才能验的错。
 *   拿着完整的 PCM 自己扫一遍，是**纯函数**，在 JVM 上想测多少遍测多少遍。
 *   代价只是多扫一遍数组（16 kHz × 几秒 = 几万个数，可以忽略）。
 */
object SoundFrames {

    /** 与录音层一致。 */
    const val SAMPLE_RATE = 16000

    /**
     * "这一段有没有人出声"的线。
     *
     * 🔴 **必须和 `audio/WavRecorder.VOICE_PEAK` 保持同一个值。**
     *    两边漂了会出很怪的 bug：录音层认为"有人说话"、切段这一层认为"全是静音"，
     *    于是拿去比对的声音被切成空 —— 表现为"教了但怎么都不认"。
     *    （单测里有一条专门钉这个数。）
     */
    const val VOICE_PEAK = 1600

    /** 分帧长度。20 ms —— 比录音层的 100 ms 细，能切得更准。 */
    const val FRAME_MS = 20

    /**
     * YAMNet 一个窗口要看的采样数 = 0.975 秒 × 16000。
     *
     * ★ 放在这里（而不是 `audio/SoundEmbedder` 里）的理由和 [VOICE_PEAK] 一样：
     *   它是**关于音频的尺寸**，而这一层是纯 Kotlin 的，测试能直接读它。
     *   写在 Android 那一侧就只能靠注释同步，迟早漂。
     */
    const val WINDOW_SAMPLES = 15600

    /**
     * 一段发声至少要有这么久才算"他发了个音"。
     *
     * ⚠️ 比 [VoicePulseDetector] 的 minPulseMs(130) 还短一点是故意的：
     *    那一层要的是"这是不是一个刻意的短促信号"（所以要求至少两帧），
     *    这一层要的只是"这里有人声"（垃圾桶的活儿），
     *    真正判定"是不是一声"的活儿在词汇表那一层。
     *    这里卡太死会把虚弱的老人声一起丢掉。
     */
    const val MIN_RUN_MS = 120

    /** 有声音的一帧，峰值至少要到这个高度（float 域，[-1,1]）。 */
    private const val VOICE_THRESHOLD = VOICE_PEAK / 32768f

    /**
     * 16 bit PCM → [-1, 1] 的浮点。
     *
     * ★ 除以 32768 而不是 32767：这是"补码满量程"的定义 ——
     *   short 的取值范围是 -32768..32767，负半边比正半边多一个。
     *   除以 32767 会让 +32767 变成 1.00003，越界。
     */
    fun toFloat(pcm16: ShortArray): FloatArray {
        val out = FloatArray(pcm16.size)
        for (i in pcm16.indices) out[i] = pcm16[i] / 32768f
        return out
    }

    /**
     * 找出这一段里所有"有人在发声"的区间（采样下标，闭区间）。
     *
     * ★ 为什么返回**所有**区间、而不是最长那一段了事：
     *   一次录到两下（老人"嗯、嗯"了两声，或者清了嗓子又哼一下），
     *   这件事对使用者是有意义的 —— 界面要能说"这一段里有两次发声，
     *   最好只录一次"，而不是默默拿最长的那段去当样本。
     *   录样本这件事一旦录串了，后面认不出来都不知道为什么。
     */
    fun voiceRuns(pcm: FloatArray): List<IntRange> {
        if (pcm.isEmpty()) return emptyList()

        val frame = SAMPLE_RATE * FRAME_MS / 1000
        val minSamples = SAMPLE_RATE * MIN_RUN_MS / 1000

        val runs = ArrayList<IntRange>()
        var start = -1
        var i = 0
        while (i < pcm.size) {
            val end = minOf(i + frame, pcm.size)
            var peak = 0f
            for (j in i until end) {
                val a = abs(pcm[j])
                if (a > peak) peak = a
            }

            if (peak >= VOICE_THRESHOLD) {
                if (start < 0) start = i
            } else if (start >= 0) {
                if (i - start >= minSamples) runs.add(start until i)
                start = -1
            }
            i = end
        }
        // 收尾：声音一直拖到录音结束（录音层是在静音里停的，所以这里少见但不该漏）
        if (start >= 0 && pcm.size - start >= minSamples) runs.add(start until pcm.size)

        return runs
    }

    /** 最长的一段发声。全静音返回 null。 */
    fun longestRun(pcm: FloatArray): IntRange? =
        voiceRuns(pcm).maxByOrNull { it.count() }

    /**
     * 把一段声音补零到指定长度，**补在两头**（声音居中）。
     *
     * ★ 为什么居中而不是补在末尾：
     *   YAMNet 是按 0.975 秒的窗口滑着看的。补在末尾等于告诉它
     *   "先出声、再一大段安静"，补在开头则是反过来 —— 两种都会让窗口里
     *   有一大半是静音。居中是让"这一声"落在窗口中间，最中性。
     *
     * ⚠️ 已经够长就原样返回（不截断）—— 截断该由调用方决定，
     *    因为"多出来的部分要不要算"是个业务问题，不是数学问题。
     */
    fun padTo(pcm: FloatArray, n: Int): FloatArray {
        if (n <= 0 || pcm.size >= n) return pcm
        val out = FloatArray(n)
        System.arraycopy(pcm, 0, out, (n - pcm.size) / 2, pcm.size)
        return out
    }
}
