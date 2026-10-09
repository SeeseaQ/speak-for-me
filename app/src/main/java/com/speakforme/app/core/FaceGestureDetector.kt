package com.speakforme.app.core

/**
 * 一次面部动作被解出来的结果。
 *
 * ⚠️ 只有这四种，且**没有「不确定」以外的兜底**：
 *    解不出来就什么都不返回（调用方继续等），
 *    绝不用"最像的那个"顶上 —— 这是这个项目从头到尾的纪律。
 */
enum class FaceGesture {
    /** 长闭眼（≥ [FaceChannelParams.blinkHoldMs]）—— 表示「是」。 */
    BLINK,

    /** 连眨两下 —— 表示「不是」。 */
    DOUBLE_BLINK,

    /** 点头（低头再抬起）—— 表示「是」。 */
    NOD,

    /** 摇头（左右摆再回中）—— 表示「不是」。 */
    SHAKE,
}

/**
 * 面部通道的判定参数。全部可调，且**默认值都取保守端**。
 *
 * ★ 为什么保守：这里的错误方向不对称。
 *   漏检 = 老人多做一次动作（烦，但安全）；
 *   误检 = **设备替病人说了一句他没说的话** —— 这是医疗场景里最不能接受的一类错误。
 *   所以每个阈值都往「宁可不认」那边压。
 */
data class FaceChannelParams(
    /**
     * 长闭眼要持续多久才算「是」。
     *
     * ★ 为什么不用「单次眨眼」：
     *   人**无意识眨眼 15–20 次/分**（见 DATA_EVIDENCE.md §八 L3 硬约束 3）。
     *   如果单次眨眼就算一次应答，那设备会在老人完全没想说话的时候不停地"收到回答"。
     *   2 秒是 PAS 临床做法里常用的长闭眼时长。
     */
    val blinkHoldMs: Long = 2000L,

    /** 连眨两下：两次眨眼之间的最大间隔。超过就不算"连着"。 */
    val doubleBlinkGapMs: Long = 600L,

    /** 连眨两下的总窗口：从第一下开始算，超过就不认。 */
    val doubleBlinkWindowMs: Long = 1600L,

    /**
     * 眼睛「闭上」的判定线（blendshape 分数）。
     * MediaPipe 的 eyeBlinkLeft/Right 在 0~1 之间，越大越像闭眼。
     * ⚠️ 用 0.6 而不是 0.5：宁可漏掉几次眨眼，也别把"半眯着"当成闭眼。
     */
    val eyeClosedScore: Float = 0.6f,

    /**
     * 点头/摇头的最小幅度（度）。
     *
     * ★ 为什么是 15°：实测经验值。太小会把「调整姿势」「咳嗽时的抖动」算进来；
     *   太大则卒中后颈部控制差的人做不出来（他们本来幅度就小）。
     * ⚠️ 真机必须重调 —— 这个数字**在荣耀 BVL-AN16 上验证之前都算待定**。
     */
    val headMoveMinDeg: Float = 15f,

    /** 点头/摇头要持续多久（毫秒）—— 防"抖一下"被当成一次动作。 */
    val headMoveMinDurationMs: Long = 300L,

    /**
     * 动作做完之后，要回到中位多久才算「一次完整的动作」。
     *
     * ★ 为什么必须有这一条：
     *   没有它，老人只要把头低下去保持不动，系统就会以为他一直在点头 ——
     *   一次低头能触发无数次应答。要求「回中」把动作钉成离散事件。
     */
    val returnToNeutralMs: Long = 400L,

    /** 回中判定：偏离中位小于这个角度就算回来了（度）。 */
    val neutralToleranceDeg: Float = 10f,

    /** 两次面部应答之间的强制冷却 —— 防止一次动作被连着解两次。 */
    val cooldownMs: Long = 1500L,
)

/**
 * 头部姿态角（度）。由 `face/` 那层从 MediaPipe 的变换矩阵解出来，这里只做判定。
 *
 * ★ 为什么把「解矩阵」和「判动作」分成两层：
 *   解矩阵要 MediaPipe（Android/原生依赖），判动作是纯逻辑。
 *   分开之后，**判定层可以在 JVM 上跑单测**（就像 ConvergenceEngine 那样），
 *   不用真机、不用摄像头 —— 这在只有一台设备的情况下是唯一能快速迭代的路。
 *
 * ⚠️ 坐标约定（写在这里免得两边对不上）：
 *   pitch 正 = 低头；负 = 抬头
 *   yaw   正 = 向右转；负 = 向左转
 *   roll  正 = 向右歪头
 */
data class HeadPose(
    val pitch: Float,
    val yaw: Float,
    val roll: Float,
) {
    companion object {
        val NEUTRAL = HeadPose(0f, 0f, 0f)
    }
}

/**
 * 面部通道的判定器 —— **纯 Kotlin、零 Android 依赖、可单测**。
 *
 * ★ 它解决的是什么问题：
 *   摄像头层只会告诉你"这一帧眼睛闭着、那一帧头低了 20 度"。
 *   那是**状态**，不是**应答**。病人需要的是「点头 = 是」这件事能被认出来，
 *   而点头是一个**时序模式**（低下 → 抬起 → 回中），不是某一帧的角度值。
 *   这一层就是状态 → 事件的转换。
 *
 * ⚠️ 三个它刻意不做的事（与 AnswerJudge 同一条纪律）：
 *   ① **不猜**。看不清、动得不够、时间不对 → 什么都不返回。
 *   ② **不压过按钮**。它只是一条附加通道（调用方保证按键优先级最高）。
 *   ③ **不做左右眼区分**。卒中后中枢性面瘫常见，单侧眼睑闭合无力会让病人
 *      做不到自主单眼眨；而"病人主观哪只眼"与"画面哪只眼"的对应**无法自动验证**，
 *      标反就是「是/否颠倒」—— 比不能用更危险。详见 DATA_EVIDENCE.md §八 L3。
 *
 * ─── 用法 ───
 * 摄像头每来一帧就调一次 [onFrame]（传当前时间戳、姿态、双眼闭合分），
 * 返回非 null 就表示解出了一个完整动作。拿不到人脸时调 [onFaceLost]（重置状态）。
 *
 * ⚠️ 它是**有状态**的，且状态只在一次等待窗口内有意义 ——
 *    每次开始等待应答前调 [reset]，否则上一轮的姿态残留会污染这一轮。
 */
class FaceGestureDetector(
    private val params: FaceChannelParams = FaceChannelParams(),
) {

    // ---------------------------------------------------------------- 状态

    /** 眼睛从哪一刻开始闭着的；null = 当前睁着。 */
    private var closedSinceMs: Long? = null

    /** 已经完成的单次眨眼时刻（用于判「连眨两下」）。 */
    private var lastBlinkAtMs: Long? = null

    /** 点头/摇头的进行状态。 */
    private var headRun: HeadRun? = null

    /** 上一次解出动作的时刻 —— 冷却用。 */
    private var lastGestureAtMs: Long? = null

    /**
     * 一个正在进行的头部动作。
     *
     * ★ 为什么要记 startPose 而不是只记"最低点"：
     *   判断「点头」需要知道**从哪出发**。只看向下幅度的话，
     *   一个本来就低着头的人（比如枕头垫得高）永远判不出点头。
     */
    private data class HeadRun(
        val axis: Axis,
        /** 动作方向：+1 = 正方向（低头 / 右转），-1 = 负方向。 */
        val direction: Int,
        val startedAtMs: Long,
        /** 这次动作达到过的最大偏离量（度）。 */
        var peakAbsDeg: Float,
        /** 是否已经「回中」了 —— 回了中才允许结算。 */
        var returnedToNeutral: Boolean,
    )

    /** 哪个轴在动。 */
    private enum class Axis { PITCH, YAW }

    // ---------------------------------------------------------------- 输入

    /**
     * 摄像头来了一帧。
     *
     * @param nowMs 帧时间戳（毫秒，单调递增）
     * @param pose 当前头部姿态角
     * @param eyeClosedScore 双眼闭合分（取左右较大者，0~1）
     * @return 解出来的动作；没有就是 null
     */
    fun onFrame(nowMs: Long, pose: HeadPose, eyeClosedScore: Float): FaceGesture? {
        // 冷却期内一律不判 —— 一次动作不该被连着解两次
        val last = lastGestureAtMs
        if (last != null && nowMs - last < params.cooldownMs) {
            // 冷却期也要继续维护"闭眼起始时刻"，否则长闭眼会被冷却打断
            trackEyeClosure(nowMs, eyeClosedScore)
            return null
        }

        // ① 先判眨眼（纯眼部，与头部动作互斥处理：头部动作优先级更低）
        val eyeGesture = resolveEyeGesture(nowMs, eyeClosedScore)
        if (eyeGesture != null) {
            lastGestureAtMs = nowMs
            clearHeadRun()
            return eyeGesture
        }

        // ② 再判点头 / 摇头
        val headGesture = resolveHeadGesture(nowMs, pose)
        if (headGesture != null) {
            lastGestureAtMs = nowMs
            return headGesture
        }

        return null
    }

    /**
     * 这一帧没看到人脸（老人转头了 / 光线太暗 / 摄像头被挡）。
     *
     * ★ 为什么必须显式告诉判定层、而不是让它自己超时：
     *   "看不到脸"和"看到一张静止的脸"在数据上都是"没有变化"，
     *   但含义完全相反。把丢脸当成静止，会让一个**已经离开画面**的人
     *   继续被判定为"点头完成"。
     * ⇒ 丢脸一律清空进行中的动作，宁可这次不认。
     */
    fun onFaceLost() {
        clearHeadRun()
        closedSinceMs = null
        lastBlinkAtMs = null
    }

    /**
     * 开始一次新的等待窗口前调用 —— 清空全部时序状态。
     *
     * ⚠️ 不调这个，上一问残留的姿态/眨眼时间会算进这一问：
     *    典型症状是「刚问完就立刻收到一个应答」，而老人根本没动。
     */
    fun reset() {
        clearHeadRun()
        closedSinceMs = null
        lastBlinkAtMs = null
        lastGestureAtMs = null
    }

    // ---------------------------------------------------------------- 眨眼

    /** 维护「从什么时候开始闭眼」，返回闭眼已持续多久（没闭着就是 null）。 */
    private fun trackEyeClosure(nowMs: Long, score: Float): Long? {
        if (score >= params.eyeClosedScore) {
            if (closedSinceMs == null) closedSinceMs = nowMs
            return nowMs - closedSinceMs!!
        }
        closedSinceMs = null
        return null
    }

    /**
     * 眨眼类动作：长闭眼（是）/ 连眨两下（不是）。
     *
     * ★ 顺序很关键：**先判长闭眼，再判连眨**。
     *   反过来会出现「长闭眼被当成第一次眨眼，第二次闭眼才结算」的错位。
     *   这和 AnswerJudge 里「先判否定词再判肯定词」是同一类坑。
     */
    private fun resolveEyeGesture(nowMs: Long, score: Float): FaceGesture? {
        val closed = score >= params.eyeClosedScore

        // 睁着眼：可能是「刚刚结束一次眨眼」
        if (!closed) {
            val since = closedSinceMs
            if (since != null) {
                val heldMs = nowMs - since
                closedSinceMs = null

                // 长闭眼 → 是
                if (heldMs >= params.blinkHoldMs) {
                    lastBlinkAtMs = null // 长闭眼后不该再叠一次"连眨"
                    return FaceGesture.BLINK
                }

                // 短眨 → 看看能不能凑成「连眨两下」
                val prev = lastBlinkAtMs
                if (prev != null && nowMs - prev <= params.doubleBlinkWindowMs) {
                    lastBlinkAtMs = null
                    return FaceGesture.DOUBLE_BLINK
                }
                lastBlinkAtMs = nowMs
            }
            return null
        }

        // 闭着眼：检查是否已经超过"长闭眼"门槛 —— 不等睁眼就先报，
        // 因为老人闭着眼等设备反应，实时性比"等一个完整的睁闭循环"更重要
        val since = closedSinceMs ?: run {
            closedSinceMs = nowMs
            return null
        }
        if (nowMs - since >= params.blinkHoldMs) {
            closedSinceMs = null
            lastBlinkAtMs = null
            return FaceGesture.BLINK
        }

        // 闭着但还不够久 —— 也有可能这只是连眨的第一下
        // （第一下很短的眨眼，老人可能已经闭眼了在等第二下）
        return null
    }

    // ---------------------------------------------------------------- 头部

    /**
     * 点头 / 摇头的时序判定。
     *
     * 状态机：**从中位出发 → 偏离超过阈值并保持 → 回到中位 → 结算**
     *
     * ★ 为什么要求「从相对中位出发」而不是用绝对角度：
     *   病人躺着，头本身就可能是歪的（枕头高度、体位）。
     *   用绝对角度会把"本来就低着的头"当成一次持续点头。
     * ⇒ 以**这一轮窗口开始时看到的姿态**为中位基准 —— 见 [neutralPose]。
     *
     * ⚠️ 已知局限（写下来免得以后当成 bug）：
     *   病人完全侧躺时，摄像头的 pitch 轴可能变成实际的 roll 轴，
     *   「点头」会以 roll 变化的形式出现，而这里只看 pitch/yaw。
     *   ⇒ 这一版**不处理侧躺**，真机验证时若发现此情况，再决定是否按体位动态选轴。
     */
    private fun resolveHeadGesture(nowMs: Long, pose: HeadPose): FaceGesture? {
        // 先记录中位基准（这一轮第一次看到脸时的姿态）
        val neutral = neutralPose ?: run {
            neutralPose = pose
            return null
        }

        val dPitch = pose.pitch - neutral.pitch
        val dYaw = pose.yaw - neutral.yaw

        val absP = kotlin.math.abs(dPitch)
        val absY = kotlin.math.abs(dYaw)

        val run = headRun

        // 没有进行中的动作：看是否要起一个新的
        if (run == null) {
            // 偏离小的那个轴不算；两轴都超阈值时取偏离更大的（避免斜着扭头被双算）
            val axis: Axis
            val dir: Int
            val peak: Float
            when {
                absP >= params.headMoveMinDeg && absP >= absY -> {
                    axis = Axis.PITCH; dir = if (dPitch > 0) 1 else -1; peak = absP
                }
                absY >= params.headMoveMinDeg -> {
                    axis = Axis.YAW; dir = if (dYaw > 0) 1 else -1; peak = absY
                }
                else -> return null
            }
            headRun = HeadRun(
                axis = axis,
                direction = dir,
                startedAtMs = nowMs,
                peakAbsDeg = peak,
                returnedToNeutral = false,
            )
            return null
        }

        // 有进行中的动作：更新峰值 / 判断是否回中
        val current = if (run.axis == Axis.PITCH) absP else absY
        if (current > run.peakAbsDeg) run.peakAbsDeg = current

        val isNeutralNow = absP < params.neutralToleranceDeg && absY < params.neutralToleranceDeg

        if (isNeutralNow && run.peakAbsDeg >= params.headMoveMinDeg) {
            if (!run.returnedToNeutral) {
                run.returnedToNeutral = true
                // 记下"回到了中位"的时刻 —— 回中也要保持一小段才结算
            } else if (nowMs - run.startedAtMs >= params.headMoveMinDurationMs + params.returnToNeutralMs) {
                // 结算
                val gesture = when (run.axis) {
                    Axis.PITCH -> FaceGesture.NOD
                    Axis.YAW -> FaceGesture.SHAKE
                }
                headRun = null
                return gesture
            }
        } else if (!isNeutralNow) {
            // 又偏出去了 —— 视为同一动作的延续，但回中的要求重新计时
            if (run.returnedToNeutral) run.returnedToNeutral = false
        }

        return null
    }

    private fun clearHeadRun() {
        headRun = null
        neutralPose = null
    }

    /** 这一轮窗口的中位基准姿态。第一次看到脸时记录，[reset] 时清空。 */
    private var neutralPose: HeadPose? = null
}
