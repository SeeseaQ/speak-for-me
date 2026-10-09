package com.speakforme.app.core

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 嵌入向量的存盘编码（[SoundCodec]）。
 *
 * ★ 这一层的唯一职责是**保证写进去的能原样读回来**。
 *   听起来没什么，但它是整个"家属录的样本明天还在不在"的前提 ——
 *   而这件事一旦出问题，症状是"昨天教的今天不认了"，
 *   家属会以为是自己没教好。
 *
 * ⚠️ 这里要 opt-in 标准库的实验性 Base64，因为我们验的正是**字节层**的东西
 *    （字节序、长度、往返逐位相等）—— 只靠 [SoundCodec] 自己的接口验不到。
 */
@OptIn(ExperimentalEncodingApi::class)
class SoundCodecTest {

    @Test
    fun an_embedding_survives_the_round_trip_exactly() {
        // 🔴 核心不变式：**逐位相等**，不是"差不多"。
        //    float 的 32 位原样搬运 —— 这里如果引入任何舍入，
        //    就是"存进去的东西和读出来的不是同一个"。
        val v = FloatArray(1024) { (it % 37) * 0.0137f - 0.25f }
        val back = SoundCodec.decode(SoundCodec.encode(v))
        assertNotNull(back)
        assertEquals(v.size, back!!.size)
        for (i in v.indices) {
            assertEquals("第 $i 个数变了", v[i], back[i], 0f)
        }
    }

    @Test
    fun it_handles_the_awkward_values() {
        // 零、负数、极小、极大 —— 都是嵌入里真会出现的值
        val v = floatArrayOf(0f, -0f, 1f, -1f, Float.MIN_VALUE, Float.MAX_VALUE, 1e-30f, -1e30f)
        val back = SoundCodec.decode(SoundCodec.encode(v))!!
        for (i in v.indices) assertEquals(v[i], back[i], 0f)
    }

    @Test
    fun an_empty_embedding_is_treated_as_missing_data() {
        // ⚠️ 这和"往返必须逐位相等"不冲突，因为**空嵌入本来就不是一个合法的嵌入**：
        //    一段录不到声音的音频不会有嵌入（见 SoundEmbedder.embed 的空判断）。
        //    所以这条链路的语义是"存下来是个空串 = 这一段没有"，
        //    而不是"存下来一个长度为零的向量"。
        //    存储层也根本不会写出空样本（SoundStore.load 会跳过空串）。
        //    这条钉的是：万一真写进去了，读出来**不能变成一个能参与判定的东西**。
        assertNull(SoundCodec.decode(SoundCodec.encode(FloatArray(0))))
    }

    @Test
    fun the_encoded_form_is_a_single_line() {
        // ⚠️ 它要被放进一行 JSON 里。若编码结果带换行，整个文件的结构就断了。
        val s = SoundCodec.encode(FloatArray(1024) { it * 0.001f })
        assertFalse("不该含换行", s.contains('\n'))
        assertFalse("不该含回车", s.contains('\r'))
        assertTrue("应当是纯 ASCII", s.all { it.code in 32..126 })
    }

    @Test
    fun the_encoded_form_is_compact_enough_for_a_text_file() {
        // 4 KB 的原始数据编成 5.5 KB 上下的文本 —— 20 个样本 110 KB，一个文本文件装得下。
        // （对比：写成 JSON 数字数组要 10 KB 一个样本，而且会丢尾数。）
        val s = SoundCodec.encode(FloatArray(1024) { it * 0.001f })
        assertTrue("编码后不该翻倍：${s.length}", s.length < 1024 * 4 * 2)
    }

    @Test
    fun garbage_decodes_to_null_instead_of_blowing_up() {
        // ⚠️ 一份被截断的文件只该让**那一个样本**作废，
        //    不该让整个「他的声音」界面打不开。
        assertNull(SoundCodec.decode("这不是 base64!!!"))
        assertNull(SoundCodec.decode(""))
    }

    @Test
    fun a_byte_count_that_is_not_a_multiple_of_four_is_rejected() {
        // 一个 float 是 4 个字节。长度对不上说明数据被切过 ——
        // 硬按 4 个一组读会把后面的全部读错位，不如整个丢掉。
        val s = Base64.encode(byteArrayOf(1, 2, 3))
        assertNull(SoundCodec.decode(s))
    }

    @Test
    fun the_byte_order_is_pinned() {
        // 🔴 小端是**写死的**，不是用平台默认值。
        //    这条测试钉的是"换台机器读同一份文件，读出来的还是同一串数"。
        val v = floatArrayOf(1f)
        val bytes = Base64.decode(SoundCodec.encode(v))
        assertEquals(4, bytes.size)
        // IEEE 754 的 1.0f = 0x3F800000，小端写在后面
        assertEquals(0x00.toByte(), bytes[0])
        assertEquals(0x00.toByte(), bytes[1])
        assertEquals(0x80.toByte(), bytes[2])
        assertEquals(0x3F.toByte(), bytes[3])
    }
}
