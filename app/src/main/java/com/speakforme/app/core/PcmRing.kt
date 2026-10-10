package com.speakforme.app.core

/**
 * 只留最近几秒原始采样的环形缓冲 —— 回答窗口一关，从里面把「他那一声」切出来交给 YAMNet。
 *
 * ★ 为什么不像 WavRecorder 那样整段攒：「认识您」页一开十几分钟，攒下来是几十兆，
 *   而且我们刻意不留他的声音。这里固定只占 [capacity] 个采样（12 秒 ≈ 375 KB），
 *   旧的自动被新的盖掉；切出来的那一小段算完嵌入就扔，**不落盘**。
 *
 * 写在录音线程、读在后台线程 —— 两边都加锁。
 */
class PcmRing(private val capacity: Int) {

    private val buf = ShortArray(capacity)

    /** 从开始到现在一共写进来多少个采样（只增不减）—— 用它当「时间轴」。 */
    @get:Synchronized
    var total: Long = 0L
        private set

    @Synchronized
    fun write(pcm: ShortArray, n: Int = pcm.size) {
        for (i in 0 until n) {
            buf[((total + i) % capacity).toInt()] = pcm[i]
        }
        total += n
    }

    /**
     * 取 [from, to) 这一段（按 [total] 的时间轴）。
     * @return 已经被盖掉 / 还没写到 / 区间是空的 = null
     */
    @Synchronized
    fun slice(from: Long, to: Long): ShortArray? {
        val a = from.coerceAtLeast(0L)
        val z = to.coerceAtMost(total)
        if (z <= a || a < total - capacity) return null
        return ShortArray((z - a).toInt()) { buf[((a + it) % capacity).toInt()] }
    }

    @Synchronized
    fun reset() {
        total = 0L
    }
}
