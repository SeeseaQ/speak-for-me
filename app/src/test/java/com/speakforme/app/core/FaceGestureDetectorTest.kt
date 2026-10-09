package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 面部通道判定器的单元测试（纯 JVM，不需要手机、不需要摄像头、不需要 MediaPipe）。
 *
 * ★ 为什么这些测试值钱：
 *   摄像头那层（MediaPipe）只能给出**状态**——"这一帧眼睛闭着""这一帧头低了 20 度"。
 *   "点头 = 是"是一个**时序模式**，是这一层解出来的。
 *   而时序判定恰恰是最容易写出"看着对、真跑起来乱触发"的一类代码。
 *   所以这里测的不是"识别准不准"（那是模型的账），
 *   而是**「一段状态序列该不该被解成一个应答」这件事本身对不对**。
 *
 * ⚠️ 全部用例都围绕一条不对称原则：
 *   漏检 = 老人多做一次动作（烦，但安全）；
 *   误检 = **设备替病人说了一句他没说的话**（最不能接受）。
 *   ⇒ 每条"应该认不出来"的用例，和"应该认出来"的用例同等重要。
 */
class FaceGestureDetectorTest {

    /** 默认参数开一个判定器。所有测试从零状态开始。 */
    private fun detector(params: FaceChannelParams = FaceChannelParams()) =
        FaceGestureDetector(params)

    // 帧序列的两个小工具 —— 让测试读起来是"发生了什么"，不是"调了多少次函数"。

    /** 连续喂若干帧相同的输入（用来模拟"保持某个姿势一段时间"）。 */
    private fun FaceGestureDetector.feed(
        fromMs: Long,
        toMs: Long,
        stepMs: Long = 100L,
        pose: HeadPose = HeadPose.NEUTRAL,
        eyeClosed: Float = 0f,
    ): FaceGesture? {
        var last: FaceGesture? = null
        var t = fromMs
        while (t <= toMs) {
            onFrame(t, pose, eyeClosed)?.let { last = it }
            t += stepMs
        }
        return last
    }

    /** 一次短眨：闭 eyeClosedMs 毫秒再睁开。返回睁眼那一帧的结果（短眨是在"睁眼"时结算的）。 */
    private fun FaceGestureDetector.shortBlink(
        startMs: Long,
        eyeClosedMs: Long = 150L,
    ): FaceGesture? {
        onFrame(startMs, HeadPose.NEUTRAL, 0.9f)
        onFrame(startMs + eyeClosedMs, HeadPose.NEUTRAL, 0.9f)
        // 睁眼 + 100ms：结算发生在"发现已经睁开了"的这一帧
        return onFrame(startMs + eyeClosedMs + 100, HeadPose.NEUTRAL, 0.1f)
    }

    // ================================================================ 长闭眼 → 是

    @Test
    fun long_eye_closure_is_blink() {
        // 闭眼 2 秒（阈值）以上应该报 BLINK，且**不等睁眼就先报** ——
        // 老人闭着眼在等设备反应，等到睁眼才响应就太慢了。
        val d = detector()

        // 前 1.9 秒不该有任何输出
        assertNull(d.feed(0L, 1900L, pose = HeadPose.NEUTRAL, eyeClosed = 0.9f))

        // 超过 2 秒 → 认
        assertEquals(FaceGesture.BLINK, d.feed(2000L, 2100L, eyeClosed = 0.9f))
    }

    @Test
    fun a_quick_flicker_is_not_blink() {
        // 只闭了 400ms —— 这可能只是无意识眨眼（人每分钟眨 15–20 次）。
        // 认了它，设备就会在老人完全没想说话的时候不停"收到回答"。
        val d = detector()
        assertNull(d.feed(0L, 400L, eyeClosed = 0.9f))
        assertNull(d.onFrame(500L, HeadPose.NEUTRAL, 0.1f))
    }

    @Test
    fun half_closed_eyes_do_not_count() {
        // 0.5 分是"半眯着"—— 阈值 0.6 就是为把它排除掉而存在的。
        // 老人躺着半眯眼很常见，把它当闭眼 = 持续误触发。
        val d = detector()
        assertNull(d.feed(0L, 5000L, eyeClosed = 0.55f))
    }

    // ================================================================ 连眨两下 → 不是

    @Test
    fun two_quick_blinks_is_double_blink() {
        // 间隔很近的两下短眨 → DOUBLE_BLINK。
        val d = detector()
        assertNull(d.shortBlink(startMs = 0L))            // 第一下：只记住，不报
        assertEquals(FaceGesture.DOUBLE_BLINK, d.shortBlink(startMs = 800L))
    }

    @Test
    fun blinks_too_far_apart_are_not_double_blink() {
        // 第二下离第一下太远（超过 doubleBlinkWindowMs=1600），不算"连着眨"。
        // ⚠️ 这条尤其重要：正常眨眼每分钟十几次，间隔超过 1.6 秒的两下太多了，
        //    认了就变成"老人随便眨眨眼，设备就说『不是』"。
        val d = detector()
        d.shortBlink(startMs = 0L)
        assertNull(d.shortBlink(startMs = 3000L))
    }

    @Test
    fun long_closure_is_not_counted_as_first_blink() {
        // ★ 顺序陷阱：长闭眼**不能**被当成"连眨两下"的第一下。
        //   如果先判连眨再判长闭眼，就会出现"2 秒闭眼被记成第一下眨眼，
        //   再眨一下才算……"，等于把「是」错解成「不是」——是/否颠倒。
        //   这和 AnswerJudge 里「先判否定词再判肯定词」是同一类坑。
        val d = detector()

        // 一段长闭眼 → 应该直接得到 BLINK
        assertNull(d.feed(0L, 1900L, eyeClosed = 0.9f))
        assertEquals(FaceGesture.BLINK, d.feed(2000L, 2100L, eyeClosed = 0.9f))

        // 冷却过后再眨一下，绝不该冒出 DOUBLE_BLINK
        // （长闭眼结算时把 lastBlinkAtMs 清空了，所以这一下只能是"新的第一下"）
        assertNull(d.onFrame(3000L, HeadPose.NEUTRAL, 0.1f))
        assertNull(d.shortBlink(startMs = 4000L))
    }

    // ================================================================ 点头 → 是

    @Test
    fun nod_down_then_back_is_nod() {
        // 低头 25° 保持一会儿，再回到中位 → NOD。
        val d = detector()
        val down = HeadPose(pitch = 25f, yaw = 0f, roll = 0f)

        assertNull(d.feed(0L, 200L))                              // 先立中位基准
        assertNull(d.feed(300L, 900L, pose = down))               // 低下去（≥300ms）
        assertEquals(FaceGesture.NOD, d.feed(1000L, 1600L, pose = HeadPose.NEUTRAL)) // 回中并保持
    }

    @Test
    fun shake_left_right_then_back_is_shake() {
        // 左右摆 → SHAKE。
        val d = detector()
        val aside = HeadPose(pitch = 0f, yaw = 30f, roll = 0f)

        assertNull(d.feed(0L, 200L))
        assertNull(d.feed(300L, 900L, pose = aside))
        assertEquals(FaceGesture.SHAKE, d.feed(1000L, 1600L, pose = HeadPose.NEUTRAL))
    }

    @Test
    fun nodding_repeatedly_does_not_retrigger_while_still_down() {
        // ★ 这条是 returnToNeutralMs 存在的全部理由：
        //   老人把头低下去**保持不动**，不能被反复判成"他在一直点头" ——
        //   否则一次低头能触发无数次应答。
        val d = detector()
        val down = HeadPose(pitch = 25f, yaw = 0f, roll = 0f)

        d.feed(0L, 200L)
        d.feed(300L, 900L, pose = down)

        // 一直低着不动，喂 10 秒 —— 中途不该有任何输出
        assertNull(d.feed(1000L, 10000L, pose = down))
    }

    @Test
    fun staying_in_neutral_never_triggers() {
        // 人要是一直没动，判定器就该一直沉默。
        val d = detector()
        assertNull(d.feed(0L, 20000L, pose = HeadPose.NEUTRAL))
    }

    @Test
    fun small_head_jitter_is_not_nod() {
        // 幅度只有 8°，低于 headMoveMinDeg=15 —— 这更像"调整了下姿势"或咳嗽的抖动。
        val d = detector()
        val slight = HeadPose(pitch = 8f, yaw = 3f, roll = 0f)

        d.feed(0L, 200L)
        d.feed(300L, 900L, pose = slight)
        assertNull(d.feed(1000L, 2000L, pose = HeadPose.NEUTRAL))
    }

    @Test
    fun nod_is_relative_to_the_resting_pose_not_absolute() {
        // ★ 病人躺着头本身就是歪的（枕头高度、体位）。
        //   以"这一轮第一次看到的脸"为中位基准 —— 一个本来就低着 30° 的头，
        //   小幅相对变化**不该**被当成点头；但相对于 30° 的基准再低 25° 就该认。
        val d = detector()
        val resting = HeadPose(pitch = 30f, yaw = 0f, roll = 0f)   // 本来就低着
        val tiny = HeadPose(pitch = 34f, yaw = 0f, roll = 0f)      // 相对只动了 4°
        val realNod = HeadPose(pitch = 58f, yaw = 0f, roll = 0f)   // 相对动了 28°

        // 先吃几帧立住"中位 = 低着 30°"这个基准
        d.feed(0L, 400L, pose = resting)

        // 小幅相对变化：不该认
        assertNull(d.feed(500L, 1200L, pose = tiny))
        assertNull(d.feed(1300L, 2000L, pose = resting))

        // 相对基准真的低下去 28°：该认
        assertNull(d.feed(3000L, 3200L, pose = resting))
        assertNull(d.feed(3300L, 3900L, pose = realNod))
        assertEquals(FaceGesture.NOD, d.feed(4000L, 4600L, pose = resting))
    }

    @Test
    fun no_settlement_before_returning_to_neutral() {
        // 只是低下去、还没回来 —— 不能结算成 NOD（动作得是完整的"低下→回中"）。
        val d = detector()
        val down = HeadPose(pitch = 25f, yaw = 0f, roll = 0f)

        d.feed(0L, 200L)
        assertNull(d.feed(300L, 3000L, pose = down))
    }

    // ================================================================ 冷却

    @Test
    fun second_gesture_within_cooldown_is_swallowed() {
        // 冷却 1500ms：一次动作不该被连着解两次。
        val d = detector()
        val down = HeadPose(pitch = 25f, yaw = 0f, roll = 0f)

        assertNull(d.feed(0L, 200L))
        assertNull(d.feed(300L, 900L, pose = down))
        assertEquals(FaceGesture.NOD, d.feed(1000L, 1600L, pose = HeadPose.NEUTRAL))

        // 马上再来一组完整点头 —— 在冷却窗内，不该冒出第二个 NOD
        assertNull(d.feed(1700L, 1800L))
        assertNull(d.feed(1900L, 2500L, pose = down))
        assertNull(d.feed(2600L, 3000L, pose = HeadPose.NEUTRAL))
    }

    @Test
    fun gesture_is_recognized_again_after_cooldown() {
        // 冷却过去之后，同一个动作应该还能再被认出来（否则第二问就失灵了）。
        val d = detector()
        val down = HeadPose(pitch = 25f, yaw = 0f, roll = 0f)

        assertNull(d.feed(0L, 200L))
        assertNull(d.feed(300L, 900L, pose = down))
        assertEquals(FaceGesture.NOD, d.feed(1000L, 1600L, pose = HeadPose.NEUTRAL))

        // 冷却过后（>1500ms）再来一次
        assertNull(d.feed(5000L, 5200L))
        assertNull(d.feed(5300L, 5900L, pose = down))
        assertEquals(FaceGesture.NOD, d.feed(6000L, 6600L, pose = HeadPose.NEUTRAL))
    }

    // ================================================================ 丢脸 / 重置

    @Test
    fun face_lost_discards_gesture_in_progress() {
        // "看不到脸"和"看到一张静止的脸"在数据上都是"没变化"，但含义完全相反。
        // 一个**已经离开画面**的人，绝不能被判成"点头完成"。
        val d = detector()
        val down = HeadPose(pitch = 25f, yaw = 0f, roll = 0f)

        d.feed(0L, 200L)
        d.feed(300L, 900L, pose = down)   // 低头低到一半，人转头走了

        d.onFaceLost()

        // 回来之后摆成中性姿态 —— 不该结算出 NOD
        assertNull(d.feed(1000L, 3000L, pose = HeadPose.NEUTRAL))
    }

    @Test
    fun reset_clears_state_so_last_question_does_not_leak() {
        // ★ 每一问开始前必须 reset。不 reset 的典型症状是
        //   「刚问完就立刻收到一个应答」，而老人根本没动 —— 上一轮的姿态残留
        //   在新窗口里被当成了已完成的动作。
        val d = detector()
        val down = HeadPose(pitch = 25f, yaw = 0f, roll = 0f)

        // 上一问做完一半（已经低下去、还没回中）
        d.feed(0L, 200L)
        d.feed(300L, 900L, pose = down)

        d.reset()

        // 新一问：直接回中不该被算成"上一问的回中"
        assertNull(d.feed(1000L, 3000L, pose = HeadPose.NEUTRAL))
    }

    @Test
    fun reset_also_clears_eye_state() {
        // 闭眼状态同样要清 —— 否则上一问残留的"已经闭了 1.8 秒"会让
        // 新一问刚开始就立刻报 BLINK。
        val d = detector()
        d.feed(0L, 1800L, eyeClosed = 0.9f)   // 闭了 1.8 秒，还没到 2 秒

        d.reset()

        // 新一问里再闭 —— 应该从头计时，不该立刻认
        assertNull(d.feed(2000L, 3000L, eyeClosed = 0.9f))
        assertEquals(FaceGesture.BLINK, d.feed(4000L, 4100L, eyeClosed = 0.9f))
    }

    // ================================================================ 参数自检

    @Test
    fun default_params_are_conservative() {
        // 阈值方向自检：这些默认值必须站在"宁可不认"那一边。
        // 谁把它们改松了，这条测试应该先红。
        val p = FaceChannelParams()
        assertEquals("长闭眼门槛必须是 PAS 常用的 2 秒", 2000L, p.blinkHoldMs)
        assertEquals("闭眼判定线必须高于 0.5（半眯着不算）", 0.6f, p.eyeClosedScore, 0.0001f)
        assert(p.headMoveMinDeg >= 15f) { "头部幅度门槛太松，会把调整姿势算进来" }
        assert(p.cooldownMs >= 1000L) { "冷却太短，一次动作会被连着解两次" }
    }
}
