package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「这一声是什么意思」这个类型本身的规矩。
 *
 * 它小，但它是**落盘格式**的载体 —— `code` 的写法一改，
 * 老设备升上来就会读出一堆 Unknown。所以这几条要钉死。
 */
class SoundMeaningTest {

    @Test
    fun every_meaning_survives_the_code_round_trip() {
        val all = listOf(
            SoundMeaning.Yes,
            SoundMeaning.No,
            SoundMeaning.Unknown,
            SoundMeaning.About("N02"),
            SoundMeaning.About("N99"),
        )
        for (m in all) {
            assertEquals("$m 的 code 往返对不上", m, SoundMeaning.ofCode(m.code))
        }
    }

    @Test
    fun a_broken_code_becomes_unknown_rather_than_a_blank_meaning() {
        // 🔴 "about:" 后面什么都没有时**不能**造出一个 needId 是空串的 About ——
        //    那会在界面上显示成「这一声是「」」，比 Unknown 难查得多，
        //    而且 lookup 会静默地查不到任何东西。
        assertEquals(SoundMeaning.Unknown, SoundMeaning.ofCode("about:"))
        assertEquals(SoundMeaning.Unknown, SoundMeaning.ofCode(""))
        assertEquals(SoundMeaning.Unknown, SoundMeaning.ofCode("疼"))
        assertEquals(SoundMeaning.Unknown, SoundMeaning.ofCode("YES"))
        assertEquals(SoundMeaning.Unknown, SoundMeaning.ofCode("yes "))
    }

    @Test
    fun the_code_does_not_change_without_notice() {
        // 这几个字面量就是文件里的内容。改了它们 = 改文件格式 =
        // 必须同时改 SoundStore 的迁移表，所以在这里钉住。
        assertEquals("yes", SoundMeaning.Yes.code)
        assertEquals("no", SoundMeaning.No.code)
        assertEquals("unknown", SoundMeaning.Unknown.code)
        assertEquals("about:N02", SoundMeaning.About("N02").code)
    }

    @Test
    fun an_unknown_meaning_has_no_need_behind_it() {
        // 只有 About 才指向一个需求；Unknown / Yes / No 都不指向任何东西。
        // 界面靠这个区分「还不知道」和「已经知道是什么事」。
        val w = SoundWord(id = "w1", label = "还没问出来", samples = emptyList())
        assertEquals(SoundMeaning.Unknown, w.meaning)
        assertEquals(null, w.need)

        assertEquals("身上疼", w.withMeaning(SoundMeaning.About("N02")).need?.label)
        assertEquals(null, w.withMeaning(SoundMeaning.Yes).need)
        assertEquals(null, w.withMeaning(SoundMeaning.About("N99_nonexistent")).need)
    }

    @Test
    fun changing_the_meaning_does_not_touch_the_samples_or_the_id() {
        val s = floatArrayOf(1f, 0f, 0f)
        val w = SoundWord(id = "w1", label = "还没问出来", samples = listOf(s))
        val after = w.withMeaning(SoundMeaning.About("N02")).copy(label = "身上疼")

        assertEquals("w1", after.id)
        assertEquals(1, after.samples.size)
        assertEquals(1f, after.samples[0][0], 0.0001f)
        assertEquals(SoundMeaning.About("N02"), after.meaning)
    }
}
