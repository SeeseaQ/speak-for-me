package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * [PitchTracker] / [PitchContour]：用**合成的哼声**钉住「升、降、拐弯、顿一下」分不分得开。
 *
 * ★ 合成音不是真人的「嗯」—— 这里证明的是「音调走向算对了」，
 *   不证明「他的两种嗯在真机上分得开」。后者看「认识您」页的诊断栏。
 */
class PitchTest {

    private val sr = 16000

    /** 一段哼声：音高从 f0a 按 [path] 走到 f0b（path 取 0..1 返回 0..1 的插值位置），带两个谐波，像人声。 */
    private fun hum(ms: Int, f0: (Double) -> Double, amp: Double = 0.3): ShortArray {
        val n = sr * ms / 1000
        var phase = 0.0
        return ShortArray(n) { i ->
            val f = f0(i.toDouble() / n)
            phase += 2 * PI * f / sr
            val v = amp * (sin(phase) + 0.5 * sin(2 * phase) + 0.25 * sin(3 * phase)) / 1.75
            (v * 32767).toInt().toShort()
        }
    }

    private fun silence(ms: Int) = ShortArray(sr * ms / 1000)

    private fun noise(ms: Int, amp: Double = 0.3, seed: Long = 1): ShortArray {
        val r = java.util.Random(seed)
        return ShortArray(sr * ms / 1000) { ((r.nextDouble() * 2 - 1) * amp * 32767).toInt().toShort() }
    }

    private fun frames(vararg parts: ShortArray): List<PitchFrame> {
        val t = PitchTracker()
        val all = parts.fold(ShortArray(0)) { acc, p -> acc + p }
        // 按录音层的节奏，一次喂 100 毫秒 —— 也顺带测了跨块拼接
        val out = ArrayList<PitchFrame>()
        var i = 0
        while (i < all.size) {
            val n = minOf(1600, all.size - i)
            out += t.feed(all.copyOfRange(i, i + n))
            i += n
        }
        return out
    }

    private val quiet = frames(silence(500))

    private fun shape(vararg parts: ShortArray): PitchShape? = PitchContour.of(quiet, frames(*parts))

    @Test
    fun tracks_a_steady_hum() {
        val fs = frames(hum(500, { 150.0 }))
        val voiced = fs.mapNotNull { it.f0 }
        assertTrue("一半以上的帧应当认出音高", voiced.size > fs.size / 2)
        val mid = voiced.sorted()[voiced.size / 2]
        assertEquals(150f, mid, 3f)
    }

    @Test
    fun flat_hum_is_one_piece_and_flat() {
        val s = shape(silence(200), hum(500, { 140.0 }), silence(300))!!
        assertEquals(1, s.segments)
        assertTrue(s.describe(), s.riseSt < 1f && s.fallSt < 1f && s.dipSt < 1f && s.peakSt < 1f)
        assertEquals(0.5f, s.voicedS, 0.08f)
    }

    @Test
    fun rising_and_falling_are_told_apart() {
        val up = shape(hum(500, { 130.0 + 50.0 * it }))!!   // 130 → 180 Hz ≈ +5.6 半音
        val down = shape(hum(500, { 180.0 - 50.0 * it }))!!
        assertTrue(up.describe(), up.riseSt > 3f && up.fallSt == 0f)
        assertTrue(down.describe(), down.fallSt > 3f && down.riseSt == 0f)
    }

    @Test
    fun dip_then_rise_is_seen() {
        // 「嗯？」那种先往下、再往上拐
        val s = shape(hum(600, { x -> if (x < 0.5) 170.0 - 60.0 * x * 2 else 110.0 + 60.0 * (x - 0.5) * 2 }))!!
        assertTrue(s.describe(), s.dipSt > 3f)
    }

    @Test
    fun a_catch_in_the_middle_is_a_break() {
        // 带顿挫的「嗯—嗯」：中间断 120 毫秒
        val s = shape(hum(250, { 150.0 }), silence(120), hum(250, { 150.0 }))!!
        assertEquals(2, s.segments)
        val f = ResponseFeatures.pitch(s)
        assertEquals(1f, f[ResponseFeatures.PITCH_BREAK])
        assertEquals(0f, f[ResponseFeatures.PITCH_ONE])
    }

    @Test
    fun a_tiny_gap_is_not_a_break() {
        // 30 毫秒的小抖动不算「顿」—— 否则一口气哼完的也会被切成两段
        val s = shape(hum(250, { 150.0 }), silence(30), hum(250, { 150.0 }))!!
        assertEquals(1, s.segments)
    }

    @Test
    fun only_the_loudest_group_counts() {
        // 真机：舍友游戏里成调的配乐（远一点、轻一点）+ 他凑近手机哼的一声下降的「嗯」。
        // 只该算他那一团：一段、下降；配乐不能把它变成「中间一顿」或者「先升后降」
        val game = hum(600, { 300.0 + 80.0 * it }, amp = 0.08)
        val his = hum(400, { 160.0 - 40.0 * it }, amp = 0.35)
        val s = shape(game, silence(500), his, silence(500), hum(400, { 250.0 }, amp = 0.06))!!
        assertEquals(s.describe(), 1, s.segments)
        assertEquals(2, s.otherGroups)
        assertTrue(s.describe(), s.fallSt > 3f && s.peakSt < 1f)
        assertEquals(0.4f, s.voicedS, 0.08f)
    }

    @Test
    fun noise_is_not_a_hum() {
        // 舍友游戏里的爆炸、脚步：响，但没有周期 —— 不能被当成他哼了一声
        assertNull(shape(noise(800)))
    }

    @Test
    fun hum_in_noise_is_still_found() {
        val n = noise(800, amp = 0.03, seed = 7)
        val h = hum(800, { 150.0 }, amp = 0.3)
        val mixed = ShortArray(h.size) { (h[it] + n[it]).toShort() }
        val base = PitchTracker().feed(noise(500, amp = 0.03, seed = 9))
        val s = PitchContour.of(base, frames(mixed))
        assertNotNull("底噪里的哼声应当还认得出", s)
    }

    @Test
    fun silence_returns_null_not_zero() {
        assertNull(shape(silence(800)))
        assertTrue("没听到 = 空表，不是一堆 0", ResponseFeatures.pitch(null).isEmpty())
    }

    @Test
    fun learner_can_tell_plain_hum_from_hum_with_a_catch() {
        // 2026-10-11 真机受试的那套表示：一口气的「嗯」= 是，中间顿一下的「嗯—嗯」= 不是
        val yes = { ResponseFeatures.pitch(shape(hum(400, { 150.0 }))) }
        val no = { ResponseFeatures.pitch(shape(hum(220, { 150.0 }), silence(120), hum(220, { 150.0 }))) }
        val trials = List(3) { AnchorTrial(true, "beep", yes()) } + List(3) { AnchorTrial(false, "beep", no()) }
        val learner = YesNoLearner()
        val r = learner.learn(trials)
        assertTrue("学不出来：${r.cues.map { it.feature }}", learner.canRead(r))
        assertEquals(ResponseFeatures.PITCH_ONE, r.best(true)!!.feature)
        assertEquals(ResponseFeatures.PITCH_BREAK, r.best(false)!!.feature)
        assertEquals(Answer.YES, learner.predict(yes(), r))
        assertEquals(Answer.NO, learner.predict(no(), r))
    }

    @Test
    fun sparkline_shows_the_turn() {
        val s = shape(hum(600, { x -> if (x < 0.5) 170.0 - 60.0 * x * 2 else 110.0 + 60.0 * (x - 0.5) * 2 }))!!
        val line = PitchContour.sparkline(s.trace)
        assertTrue(line, line.first() > line[line.length / 2] && line.last() > line[line.length / 2])
    }

    @Test
    fun ring_keeps_the_latest_and_refuses_overwritten() {
        val r = PcmRing(10)
        r.write(ShortArray(8) { it.toShort() })
        r.write(ShortArray(5) { (100 + it).toShort() })
        assertEquals(13L, r.total)
        assertNull("前 3 个已经被盖掉", r.slice(0, 5))
        assertEquals(listOf<Short>(7, 100, 101), r.slice(7, 10)!!.toList())
        assertNull(r.slice(12, 20)?.takeIf { it.size > 1 })
    }

    @Test
    fun mouth_counts_lip_press_not_only_jaw() {
        // 真机：闭嘴哼「嗯」时 jawOpen 0.00、抿嘴 0.20、下唇上推 0.31
        val f = mapOf(
            ResponseFeatures.SHAPE + "jawOpen" to 0f,
            ResponseFeatures.SHAPE + "mouthPressRight" to 0.20f,
            ResponseFeatures.SHAPE + "mouthShrugLower" to 0.31f,
            ResponseFeatures.SHAPE + "eyeBlinkLeft" to 0.9f,
        )
        assertEquals(0.31f, VoiceOwner.mouthOf(f)!!, 1e-6f)
        assertNull("没看到脸", VoiceOwner.mouthOf(emptyMap()))
    }
}
