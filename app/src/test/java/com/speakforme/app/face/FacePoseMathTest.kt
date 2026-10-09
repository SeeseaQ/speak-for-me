package com.speakforme.app.face

import com.speakforme.app.core.HeadPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * 矩阵 → 姿态角 的解算测试（纯 JVM）。
 *
 * ★ 为什么这一层必须测：
 *   "点头 = 是、摇头 = 不是"这件事，全靠这里的**正负号约定**撑着。
 *   符号反了不会崩、不会报错，只会让设备**把「是」听成「不是」** ——
 *   这是这个项目里最危险的一类 bug。
 *   而且它在真机上表现为"好像也动了一下"，很难眼力发现。
 *   ⇒ 所以这里不靠肉眼，靠**构造已知旋转的矩阵再解回来**。
 *
 * 手法：按列主序自己造一个绕某轴旋转 θ 的 4×4 矩阵，喂给 [FacePoseMath.poseFromMatrix]，
 *      断言解出来的角度符号与大小都对得上我们的约定。
 */
class FacePoseMathTest {

    /** 按列主序摊平 4×4 旋转矩阵（无平移）。r[row][col]。 */
    private fun matrix(r: Array<FloatArray>): FloatArray {
        val out = FloatArray(16)
        // 列主序：out[col*4 + row] = r[row][col]
        for (row in 0..3) for (col in 0..3) out[col * 4 + row] = r[row][col]
        return out
    }

    private fun identity() = matrix(
        arrayOf(
            floatArrayOf(1f, 0f, 0f, 0f),
            floatArrayOf(0f, 1f, 0f, 0f),
            floatArrayOf(0f, 0f, 1f, 0f),
            floatArrayOf(0f, 0f, 0f, 1f),
        )
    )

    /** 绕 X 轴旋转 θ（弧度），标准右手系（+Y 上、+Z 朝观察者）。 */
    private fun rotX(theta: Float) = matrix(
        arrayOf(
            floatArrayOf(1f, 0f, 0f, 0f),
            floatArrayOf(0f, cos(theta), -sin(theta), 0f),
            floatArrayOf(0f, sin(theta), cos(theta), 0f),
            floatArrayOf(0f, 0f, 0f, 1f),
        )
    )

    /** 绕 Y 轴旋转 θ。 */
    private fun rotY(theta: Float) = matrix(
        arrayOf(
            floatArrayOf(cos(theta), 0f, sin(theta), 0f),
            floatArrayOf(0f, 1f, 0f, 0f),
            floatArrayOf(-sin(theta), 0f, cos(theta), 0f),
            floatArrayOf(0f, 0f, 0f, 1f),
        )
    )

    /** 绕 Z 轴旋转 θ。 */
    private fun rotZ(theta: Float) = matrix(
        arrayOf(
            floatArrayOf(cos(theta), -sin(theta), 0f, 0f),
            floatArrayOf(sin(theta), cos(theta), 0f, 0f),
            floatArrayOf(0f, 0f, 1f, 0f),
            floatArrayOf(0f, 0f, 0f, 1f),
        )
    )

    private fun deg(d: Float) = d / 57.29577951308232f

    // ---------------------------------------------------------- 基准

    @Test
    fun identity_matrix_is_neutral_pose() {
        val p = FacePoseMath.poseFromMatrix(identity())
        assertNotNull(p)
        assertEquals(0f, p!!.pitch, 0.01f)
        assertEquals(0f, p.yaw, 0.01f)
        assertEquals(0f, p.roll, 0.01f)
    }

    // -------------------------------------------------- 符号约定（核心！）

    @Test
    fun looking_down_gives_positive_pitch() {
        // ★ 这是整套约定的第一根钉子：
        //   低头必须得到 **正** pitch。反了的话，判定层会把抬头当点头。
        //
        //   物理依据（别凭直觉猜，这里推过一遍）：
        //   标准脸坐标 +Y 向上、+Z 朝向观察者。绕 X 轴**正**向旋转 = 按右手定则，
        //   +Y 转向 +Z，也就是「头顶向前倒」= **低头**。
        //   ⇒ rotX(+20°) 必须解出 pitch = +20。
        //
        //   🔴 我一开始凭直觉给它加了负号，被这条测试当场抓住 ——
        //      症状会是"看着像在动、就是认不出来"，真机上极难发现。
        val p = FacePoseMath.poseFromMatrix(rotX(deg(20f)))!!
        assertEquals("低头方向的符号反了，会导致「点头」认不出来", 20f, p.pitch, 0.5f)
    }

    @Test
    fun turning_right_gives_positive_yaw() {
        // ★ 第二根钉子：向右转必须得到 **正** yaw。
        //   绕 Y 正向旋转 = 脸转向 +X 侧 = 向右转 ⇒ yaw = +20。
        val p = FacePoseMath.poseFromMatrix(rotY(deg(20f)))!!
        assertEquals("左右方向的符号反了，会导致「摇头」认不出来", 20f, p.yaw, 0.5f)
    }

    @Test
    fun tilting_right_gives_positive_roll() {
        // 歪头是三个轴里**唯一**需要翻号的（绕 Z 正向 = 往 -X 侧歪）。
        val p = FacePoseMath.poseFromMatrix(rotZ(deg(-20f)))!!
        assertEquals("歪头方向的符号对不上", 20f, p.roll, 0.5f)
    }

    @Test
    fun opposite_directions_produce_opposite_signs() {
        // 低头 vs 抬头、左转 vs 右转 —— 符号必须相反，不能"两个都正"。
        val up = FacePoseMath.poseFromMatrix(rotX(deg(25f)))!!
        val down = FacePoseMath.poseFromMatrix(rotX(deg(-25f)))!!
        assertTrue("不同方向的俯仰必须异号", up.pitch * down.pitch < 0f)

        val right = FacePoseMath.poseFromMatrix(rotY(deg(25f)))!!
        val left = FacePoseMath.poseFromMatrix(rotY(deg(-25f)))!!
        assertTrue("不同方向的偏转必须异号", right.yaw * left.yaw < 0f)
    }

    // ---------------------------------------------------------- 幅度

    @Test
    fun magnitude_is_preserved() {
        // 解出来的角度大小要准 —— 判定层的 15° 阈值才有意义。
        for (d in listOf(10f, 15f, 30f, 45f)) {
            val p = FacePoseMath.poseFromMatrix(rotX(deg(d)))!!
            assertEquals("$d° 的俯仰解出来偏差太大", d, p.pitch, 0.5f)
        }
    }

    // ---------------------------------------------------------- 边界

    @Test
    fun null_or_short_matrix_returns_null() {
        // 不猜：长度不对就是 null，绝不用"补零"顶上。
        assertNull(FacePoseMath.poseFromMatrix(null))
        assertNull(FacePoseMath.poseFromMatrix(FloatArray(15)))
        assertNull(FacePoseMath.poseFromMatrix(FloatArray(0)))
    }

    @Test
    fun nan_matrix_returns_null() {
        // MediaPipe 跟踪丢失时会给出带 NaN 的矩阵。
        // 放过去的话，后面所有 `abs(x) >= 15` 比较都会静默变 false，
        // 判定器看起来"没反应"，其实一直在吃垃圾数据。
        val bad = identity().also { it[0] = Float.NaN }
        assertNull("带 NaN 的矩阵必须被拒掉", FacePoseMath.poseFromMatrix(bad))

        val inf = identity().also { it[5] = Float.POSITIVE_INFINITY }
        assertNull("带 Inf 的矩阵必须被拒掉", FacePoseMath.poseFromMatrix(inf))
    }

    @Test
    fun gimbal_lock_is_detected() {
        // 接近 ±90° 时 yaw/roll 解不稳定 —— 给它一个"不可信"的出口。
        assertTrue(FacePoseMath.isNearGimbalLock(HeadPose(pitch = 85f, yaw = 0f, roll = 0f)))
        assertTrue(FacePoseMath.isNearGimbalLock(HeadPose(pitch = -88f, yaw = 0f, roll = 0f)))
        assertFalse(FacePoseMath.isNearGimbalLock(HeadPose(pitch = 30f, yaw = 40f, roll = 0f)))
    }

    @Test
    fun implausible_pose_is_rejected() {
        // 人转头不可能超过 90°。超出就是解错了，别放过去。
        assertFalse(FacePoseMath.isRotationPlausible(HeadPose(pitch = 120f, yaw = 0f, roll = 0f)))
        assertFalse(FacePoseMath.isRotationPlausible(HeadPose(pitch = 0f, yaw = -95f, roll = 0f)))
        assertTrue(FacePoseMath.isRotationPlausible(HeadPose(pitch = 45f, yaw = -45f, roll = 30f)))
    }

    // ------------------------------------------------------ 眼睛闭合分

    @Test
    fun eye_closure_takes_the_max_of_two_eyes() {
        // ★ 取最大值而不是平均 —— 中枢性面瘫病人常常只有一侧眼睑能闭合，
        //   取平均会把他的长闭眼稀释掉，等于这条通道对他直接失效。
        val half = FacePoseMath.eyeClosureFrom(
            listOf("eyeBlinkLeft" to 0.2f, "eyeBlinkRight" to 0.9f)
        )
        assertEquals("只有一只眼能闭的人，必须靠另一只眼表达", 0.9f, half, 0.001f)
    }

    @Test
    fun eye_closure_ignores_unrelated_blendshapes() {
        val v = FacePoseMath.eyeClosureFrom(
            listOf("jawOpen" to 0.9f, "mouthSmile" to 0.8f, "browInnerUp" to 0.7f)
        )
        assertEquals("不相干的表达式不该被当成闭眼", 0f, v, 0.001f)
    }

    @Test
    fun missing_blendshapes_means_eyes_open() {
        // 拿不到就当作"没闭眼"，同样是"宁可不认"。
        assertEquals(0f, FacePoseMath.eyeClosureFrom(null), 0.001f)
        assertEquals(0f, FacePoseMath.eyeClosureFrom(emptyList()), 0.001f)
    }

    // ------------------------------------------------------ 距离工具

    @Test
    fun angle_distance_is_zero_for_same_pose() {
        val p = HeadPose(pitch = 10f, yaw = 20f, roll = 30f)
        assertEquals(0f, FacePoseMath.angleDistance(p, p), 0.001f)
    }

    @Test
    fun angle_distance_measures_across_all_three_axes() {
        val a = HeadPose(0f, 0f, 0f)
        assertEquals(10f, FacePoseMath.angleDistance(a, HeadPose(10f, 0f, 0f)), 0.001f)
        assertEquals(10f, FacePoseMath.angleDistance(a, HeadPose(0f, 10f, 0f)), 0.001f)
        assertEquals(10f, FacePoseMath.angleDistance(a, HeadPose(0f, 0f, 10f)), 0.001f)
    }
}
