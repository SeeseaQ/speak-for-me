package com.speakforme.app.core

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 嵌入向量的存盘编码 —— **纯 Kotlin、零 Android 依赖、可单测**。
 *
 * ★ 为什么要编码、不直接存 JSON 数组：
 *   一个样本是 1024 个 float。
 *   · 写成 JSON 数字数组：约 10 KB 一个样本，而且 `toString()` 会把尾数抹掉几位
 *     （对余弦的影响很小，但那是"悄悄改变了存进去的东西"，不是好事）；
 *   · 写成 Base64 的定长字节：约 5.5 KB，而且**存进去什么、读出来就是什么**
 *     （float 的 32 位原样搬运，往返完全相等）。
 *   一个词条 5 个样本、最多 4 个词条 ⇒ 20 个样本，110 KB 上下，一个文本文件装得下。
 *
 * ⚠️ 用 `kotlin.io.encoding.Base64`（Kotlin 标准库）而不是 `android.util.Base64`：
 *   后者是 Android 类，一碰就没法在 JVM 上测。这个编码要保证"写进去的能读回来"，
 *   而那个保证只有测试能给。
 */
@OptIn(ExperimentalEncodingApi::class)
object SoundCodec {

    /** 一个 float 占几个字节。 */
    private const val BYTES_PER_FLOAT = 4

    /** 把一段嵌入编成可存进文本文件的字符串。 */
    fun encode(v: FloatArray): String {
        val buf = ByteBuffer.allocate(v.size * BYTES_PER_FLOAT)
            // 🔴 必须指定字节序。默认是大端，但写死了才叫"定长格式" ——
            //    将来换个平台读同一份文件，不该因为默认值变了就读出一堆乱数。
            .order(ByteOrder.LITTLE_ENDIAN)
        for (x in v) buf.putFloat(x)
        return Base64.encode(buf.array())
    }

    /**
     * 把存下来的字符串读回嵌入。
     *
     * ⚠️ 坏数据一律返回 null，**不抛异常** —— 一份被截断的文件只该让那一个样本作废，
     *    不该让整个「他的声音」界面打不开。
     */
    fun decode(s: String): FloatArray? = try {
        val bytes = Base64.decode(s)
        if (bytes.isEmpty() || bytes.size % BYTES_PER_FLOAT != 0) {
            null
        } else {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            FloatArray(bytes.size / BYTES_PER_FLOAT) { buf.getFloat() }
        }
    } catch (_: Throwable) {
        null
    }
}
