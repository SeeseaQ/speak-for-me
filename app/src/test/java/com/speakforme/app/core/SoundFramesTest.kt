package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音频前处理（[SoundFrames]）。
 *
 * ★ 这一层存在的理由：交给嵌入模型的不该是"护工按下按钮之后的那几秒"，
 *   而是**他实际出声的那一小段**。整段送进去，模型看到的是"床边是什么环境"。
 */
class SoundFramesTest {

    private val rate = SoundFrames.SAMPLE_RATE

    // ────────────────────────────────────────────── 造数据

    /** 一段静音。 */
    private fun silence(ms: Int) = FloatArray(rate * ms / 1000)

    /** 一段"有人在发声"。用交替正负，免得变成直流分量。 */
    private fun voiced(ms: Int, amp: Float = 0.3f) =
        FloatArray(rate * ms / 1000) { if (it % 2 == 0) amp else -amp }

    // ────────────────────────────────────────────── 归一化

    @Test
    fun sixteen_bit_pcm_becomes_float_in_unit_range() {
        val f = SoundFrames.toFloat(shortArrayOf(0, 16384, -16384, 32767, -32768))
        assertEquals(0f, f[0], 1e-6f)
        assertEquals(0.5f, f[1], 1e-6f)
        assertEquals(-0.5f, f[2], 1e-6f)
        // ⚠️ 除数是 32768 而不是 32767：short 的负半边比正半边多一个，
        //    除 32767 会让 -32768 变成 -1.00003，越界。
        assertTrue("满量程不该越过 ±1", kotlin.math.abs(f[3]) <= 1f)
        assertEquals(-1f, f[4], 1e-6f)
    }

    @Test
    fun an_empty_recording_does_not_crash() {
        assertTrue(SoundFrames.toFloat(ShortArray(0)).isEmpty())
        assertTrue(SoundFrames.voiceRuns(FloatArray(0)).isEmpty())
        assertNull(SoundFrames.longestRun(FloatArray(0)))
    }

    // ────────────────────────────────────────────── 切段

    @Test
    fun it_finds_the_one_place_where_he_made_a_sound() {
        val pcm = silence(200) + voiced(300) + silence(200)
        val runs = SoundFrames.voiceRuns(pcm)
        assertEquals(1, runs.size)
        assertEquals(rate * 300 / 1000, runs[0].count())
    }

    @Test
    fun it_finds_both_sounds_when_there_were_two() {
        // 「嗯、嗯」了两声 —— 界面要能说"这一段里有两次发声"，
        // 而不是默默拿最长的那段当样本。录样本这件事一旦录串了，后面认不出来都不知道为什么。
        val pcm = silence(100) + voiced(200) + silence(300) + voiced(200) + silence(100)
        val runs = SoundFrames.voiceRuns(pcm)
        assertEquals(2, runs.size)
        assertEquals(rate * 200 / 1000, runs[0].count())
        assertEquals(rate * 200 / 1000, runs[1].count())
    }

    @Test
    fun pure_silence_has_no_sound_in_it() {
        assertTrue(SoundFrames.voiceRuns(silence(1000)).isEmpty())
    }

    @Test
    fun a_noise_that_is_below_the_line_does_not_count() {
        // 床单的摩擦、远处的电视 —— 都在这条线下面
        val faint = FloatArray(rate / 2) { 0.01f } // 远远低于 1600/32768 ≈ 0.049
        assertTrue(SoundFrames.voiceRuns(faint).isEmpty())
    }

    @Test
    fun a_too_brief_blip_does_not_count() {
        // 60 毫秒的"咔"一声 —— 不是喉咙发出来的
        val pcm = silence(200) + voiced(60) + silence(200)
        assertTrue("低于最短发声长度的不该算", SoundFrames.voiceRuns(pcm).isEmpty())
    }

    @Test
    fun a_sound_that_runs_to_the_end_of_the_recording_is_still_caught() {
        // 录音层是在静音里停的，所以这种少见 —— 但不该漏
        val pcm = silence(100) + voiced(300)
        val runs = SoundFrames.voiceRuns(pcm)
        assertEquals(1, runs.size)
        assertEquals(rate * 300 / 1000, runs[0].count())
    }

    @Test
    fun the_longest_sound_wins() {
        val pcm = silence(100) + voiced(160) + silence(200) + voiced(400) + silence(100)
        val longest = SoundFrames.longestRun(pcm)
        assertEquals(rate * 400 / 1000, longest!!.count())
    }

    @Test
    fun the_cut_is_accurate_to_one_frame() {
        // 切段是按 20 毫秒一帧粗判的，所以一段 150 毫秒的声会被切成 160 毫秒。
        // ⚠️ 这不是 bug，是刻意的：宁可多带一点点，也别把声音的头尾削掉 ——
        //    起音和收尾恰恰是不同哼法之间差别最大的地方（一个上扬、一个下沉）。
        val pcm = silence(200) + voiced(150) + silence(200)
        val run = SoundFrames.longestRun(pcm)!!
        assertTrue("不该把声音切短", run.count() >= rate * 150 / 1000)
        assertTrue("最多多出一帧", run.count() <= rate * (150 + SoundFrames.FRAME_MS) / 1000)
    }

    @Test
    fun there_is_no_longest_sound_when_nothing_was_said() {
        assertNull(SoundFrames.longestRun(silence(500)))
    }

    @Test
    fun the_voice_threshold_is_the_same_line_the_recorder_uses() {
        // 🔴 这是一个**跨模块的约定**，不是本文件自己的参数。
        //    录音层拿它判断"这一段要不要送去识别"，这一层拿它切"他哼的是哪一声"。
        //    值现在只有一个真源（WavRecorder 引用这里）—— 这条测试是那个真源的哨兵：
        //    谁改了它，这里会红，提醒他去看录音层的行为是不是还成立。
        assertEquals(1600, SoundFrames.VOICE_PEAK)

        // 行为上：刚好低于线的不算、到了线的算
        val line = SoundFrames.VOICE_PEAK / 32768f
        val justBelow = FloatArray(rate / 2) { line * 0.99f }
        val atLine = FloatArray(rate / 2) { line }
        assertTrue(SoundFrames.voiceRuns(justBelow).isEmpty())
        assertEquals(1, SoundFrames.voiceRuns(atLine).size)
    }

    // ────────────────────────────────────────────── 补零

    @Test
    fun a_short_sound_is_padded_up_to_one_model_window() {
        // 老人一声「嗯」通常两三百毫秒，而模型一个窗口要 0.975 秒 ——
        // 所以补零是**常态**，不是边界情况。
        val short = voiced(300)
        val padded = SoundFrames.padTo(short, SoundFrames.WINDOW_SAMPLES)
        assertEquals(SoundFrames.WINDOW_SAMPLES, padded.size)
    }

    @Test
    fun the_padding_goes_on_both_sides_so_the_sound_sits_in_the_middle() {
        val short = FloatArray(100) { 0.5f }
        val padded = SoundFrames.padTo(short, 1000)
        assertEquals(1000, padded.size)
        assertEquals(0f, padded[0], 1e-6f)
        assertEquals(0f, padded[999], 1e-6f)
        assertEquals(0.5f, padded[500], 1e-6f)

        // 第一处非零应当落在正中间
        val firstVoice = padded.indexOfFirst { it != 0f }
        assertEquals(450, firstVoice)
    }

    @Test
    fun a_sound_that_is_already_long_enough_is_left_alone() {
        // ⚠️ 返回的是**同一个数组**，不是拷贝 —— 长声音的截断该由调用方决定
        //    （"多出来的部分要不要算"是业务问题，不是数学问题）
        val long = voiced(2000)
        val same = SoundFrames.padTo(long, SoundFrames.WINDOW_SAMPLES)
        assertSame(long, same)
    }

    @Test
    fun padding_an_empty_sound_still_produces_a_window() {
        val padded = SoundFrames.padTo(FloatArray(0), SoundFrames.WINDOW_SAMPLES)
        assertEquals(SoundFrames.WINDOW_SAMPLES, padded.size)
        assertTrue(padded.all { it == 0f })
    }
}
