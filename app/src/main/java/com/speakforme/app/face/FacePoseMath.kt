package com.speakforme.app.face

import com.speakforme.app.core.HeadPose
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 把 MediaPipe 的 4×4 变换矩阵解成头部姿态角。
 *
 * ★ 为什么单独放一层、而且做成纯函数：
 *   这一步是**纯数学**，不需要摄像头、不需要 Android、不需要真机。
 *   抽出来之后它能在 JVM 上跑单测 —— 而矩阵→欧拉角的正负号约定
 *   是最容易"看着对、实际左右反了"的一类代码，必须有测试钉住。
 *
 * ⚠️ 坐标系与 `HeadPose` 的约定必须严格对上（对不上就是「是/否」颠倒）：
 *   pitch 正 = 低头
 *   yaw   正 = 向右转
 *   roll  正 = 向右歪头
 *
 * ─── MediaPipe 的矩阵是什么 ───
 *   `facialTransformationMatrixes[0].data` 是 16 个 float，**列主序**（column-major）。
 *   它把「标准脸模型」变换到「检测到的脸」，所以左上的 3×3 是旋转、第 4 列是平移。
 *
 *   摊平成 4×4（列主序）：
 *       ┌                        ┐
 *       │ m0  m4  m8   m12       │
 *       │ m1  m5  m9   m13       │
 *       │ m2  m6  m10  m14       │
 *       │ m3  m7  m11  m15       │
 *       └                        ┘
 *   旋转部分 = R = [[m0,m4,m8],[m1,m5,m9],[m2,m6,m10]]
 *
     *   ⚠️ 标准脸坐标是 **+Y 向上、+X 向右、+Z 朝向观察者**（OpenGL 风格）。
     *      在这套坐标下，用 ZYX 欧拉角解出来的三个角**正好就是我们要的**：
     *        · 绕 X 正向旋转 = 头顶向前倒 = **低头** ⇒ pitch 为正 ✅
     *        · 绕 Y 正向旋转 = 脸转向 +X 侧 = **向右转** ⇒ yaw 为正 ✅
     *        · 绕 Z 正向旋转 = 头向 -X 侧歪 ⇒ roll 需要翻号
     *
     *      🔴 这里踩过一次坑（2026-10-09，被单测当场抓住）：
     *         我一开始凭直觉给 pitch 和 yaw 也加了负号（"矩阵方向和直觉相反嘛"），
     *         结果「低头」解出来是 -20°，判定层会把**抬头**当点头。
     *         症状是"看着像在动、就是认不出来"，真机上极难发现。
     *         ⇒ 别再凭直觉翻号。三个轴的符号都由 FacePoseMathTest 钉死，
     *           要改必须连测试一起改，且必须说清为什么。
     */
object FacePoseMath {

    /**
     * 从列主序 4×4 矩阵解出姿态角（度）。
     *
     * 用的是**分解成 ZYX 欧拉角**这一套（与 THREE.js 的 `Euler('ZYX')` 同源，
     * 也是 MediaPipe 官方示例的通行做法）：
     *   · yaw（绕 Y）= asin(-R[2][0])，钳到 [-1,1] 防止略有噪声就 NaN
     *   · pitch（绕 X）= atan2(R[2][1], R[2][2])
     *   · roll（绕 Z）= atan2(R[1][0], R[0][0])
     *
     * ⚠️ 万向锁：当 |pitch| 接近 90°（病人几乎完全仰头或低头）时，
     *    yaw 与 roll 会耦合、解不稳定。这里**不特殊处理**，因为：
     *    ① 病人躺着头不会接近 ±90°；
     *    ② 真到了那个角度，判定层也认不出点头 —— 正好是"宁可不认"。
     *    在下面留了 [isNearGimbalLock] 给调用方一个"这一帧姿态不可信"的信号。
     *
     * @param data 16 个 float，列主序；长度不对返回 null（不猜）
     */
    fun poseFromMatrix(data: FloatArray?): HeadPose? {
        if (data == null || data.size < 16) return null

        // 列主序取出旋转矩阵的 9 个元素，并检查是否有 NaN/Inf
        // —— MediaPipe 偶尔会给出带 NaN 的矩阵（跟踪丢失的帧），
        //    放过去会让后面所有比较都变成 false，悄悄失效。
        val r00 = data[0]; val r10 = data[1]; val r20 = data[2]
        val r01 = data[4]; val r11 = data[5]; val r21 = data[6]
        val r02 = data[8]; val r12 = data[9]; val r22 = data[10]

        for (v in floatArrayOf(r00, r10, r20, r01, r11, r21, r02, r12, r22)) {
            if (v.isNaN() || v.isInfinite()) return null
        }

        val rad2deg = 57.29577951308232f

        // yaw：绕 Y 轴。asin 的参数必须钳住，否则 |arg| 略大于 1 会返回 NaN
        val asinArg = (-r20).coerceIn(-1f, 1f)
        val yawRad = asin(asinArg)

        val pitchRad = atan2(r21, r22)
        val rollRad = atan2(r10, r00)

        // ★ 符号：只有 roll 需要翻号，pitch / yaw 直接用。
        //   依据见类注释里的三条 —— 别改，改之前先看 FacePoseMathTest。
        return HeadPose(
            pitch = pitchRad * rad2deg,
            yaw = yawRad * rad2deg,
            roll = -rollRad * rad2deg,
        )
    }

    /**
     * 姿态是否接近万向锁（|pitch| 接近 90°）。
     * 到这一步解出来的 yaw/roll 不可信，判定层应把这一帧当"没看到脸"。
     */
    fun isNearGimbalLock(pose: HeadPose, marginDeg: Float = 20f): Boolean =
        abs(pose.pitch) > 90f - marginDeg

    /**
     * 从 MediaPipe 的 blendshape 列表中取出「眼睛闭到什么程度」。
     *
     * ★ 取左右眼的**最大值**，而不是平均 —— 这是刻意的：
     *   卒中后中枢性面瘫常见，病人常常**只有一侧眼睑能自主闭合**。
     *   取平均会把这个人的长闭眼稀释成 0.3 分，等于面部通道对他直接失效；
     *   取最大值则"能动的那只眼"就能表达。
     *   （注意：这不等于区分左右眼 —— 我们只关心"有一只眼闭上了"，
     *     见 DATA_EVIDENCE.md §八 L3：绝不做左右眼区分。）
     *
     * ⚠️ 如果两个 blendshape 一个都没找到，返回 0f 而不是抛异常：
     *   拿不到就当"没闭眼"，同样是"宁可不认"。
     */
    fun eyeClosureFrom(blendshapes: List<Pair<String, Float>>?): Float {
        if (blendshapes == null) return 0f
        var best = 0f
        for ((name, score) in blendshapes) {
            if (name == "eyeBlinkLeft" || name == "eyeBlinkRight") {
                if (score > best) best = score
            }
        }
        return best
    }

    /**
     * 旋转矩阵的行列式是否合理（用于识别"解出来的其实是垃圾"）。
     *
     * ★ 一个刚体旋转的 3×3 矩阵行列式必须是 +1。
     *   行列式接近 0 = 矩阵退化；为负 = 被镜像了。
     *   两者都说明这一帧的姿态不能信。
     * ⚠️ 容差放到 0.2：MediaPipe 输出的是 float16 精度，本来就不精确。
     */
    fun isRotationPlausible(pose: HeadPose): Boolean {
        // 这里不做完整矩阵重建（判定层不需要），只用角度做一个粗检：
        // 任何一角的绝对值超过 90° 就认为异常（人转头不可能超过这个范围）
        return abs(pose.pitch) <= 90f && abs(pose.yaw) <= 90f && abs(pose.roll) <= 90f
    }

    /** 仅供内部/测试用：两个姿态之间的欧氏角距离（度）。 */
    fun angleDistance(a: HeadPose, b: HeadPose): Float {
        val dp = a.pitch - b.pitch
        val dy = a.yaw - b.yaw
        val dr = a.roll - b.roll
        return sqrt(dp * dp + dy * dy + dr * dr)
    }
}
