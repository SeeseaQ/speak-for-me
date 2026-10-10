package com.speakforme.app.core

/**
 * 一张脸在**这一刻**的样子 —— 52 个表情系数 + 当时的头部姿态。
 *
 * ★ 为什么要有这一层（它和 [FaceGestureDetector] 的分工）：
 *   [FaceGestureDetector] 回答的是「他做没做出**四种约定动作**之一」（点头/摇头/长闭眼/连眨）。
 *   那是**我们已经替他规定好**的四个动作 —— 而很多病人做不出这四个里的任何一个。
 *   这一层回答的是另一个问题：**他的脸此刻是什么样**（哪些肌肉在动、动了多少）。
 *
 *   一句话：前者是「他有没有照我们说的做」，后者是「我们到底看见了什么」。
 *   对按不了键、也做不出规定动作的病人，只有后者能拿来用。
 *
 * ★ 为什么不用「情绪」这个词：
 *   ① 四条红线之一是**绝不自动判定**。判「他情绪低落 / 他疼」是在替病人下结论。
 *   ② 更硬的技术理由：**中枢性面瘫**让一侧脸动不了（卒中后极常见）。
 *      任何"看整张脸判情绪"的分类器都会把面瘫脸判成悲伤 —— 不笑就是悲伤。
 *      这是**错的且有伤害的**结论（家属会真的以为他抑郁）。见 DATA_EVIDENCE.md §八 L3。
 *   ⇒ 所以这一层只输出**几何量**（哪块肌肉动了多少），一个"意思"都不下。
 *      和 [HeadPose] 的 pitch/yaw/roll 是同一个性质：纯描述，不含判断。
 *
 * ★ 系数来自哪：
 *   MediaPipe Face Landmarker 的 blendshape 输出，ARKit 标准的 52 项，取值 0~1。
 *   ⚠️ 它是**逐肌肉**的 —— 所以单侧面瘫时，能动的那些系数照样是有效的读数。
 *      这是它比"情绪分类器"更适合这批病人的**根本原因**。
 *
 * ⚠️ 刻意**不写成 data class**：[scores] 是 FloatArray，而 Kotlin 给数组生成的
 *    equals/hashCode 是**引用比较** —— 写成 data class 会让两个内容相同的表情判为不等，
 *    症状是"记忆文件里每一条都被当成新样本"。同 [SoundWord] 的处理。
 */
class FaceExpression(
    /** 每一项系数的名字（MediaPipe 的 categoryName，如 `mouthSmileLeft`）。 */
    val names: List<String>,
    /** 与 [names] 一一对应的分数（0~1）。 */
    val scores: FloatArray,
    /** 当时的头部姿态。看不到脸或姿态不可信时是 null。 */
    val pose: HeadPose?,
) {

    /**
     * 动得最明显的 [n] 项（降序）。
     *
     * ⚠️ 只返回**分数 ≥ [MOVING] 的**。低于这条线的系数虽然也有个大小，
     *    但那只是回归模型的噪声底 —— 静止的脸上也总能挑出"最大的三个"，
     *    把它们显示出来等于**凭空指出一些并不存在的表情**。
     *    挑不出任何一项时返回空表，调用方应照实说"看不出变化"。
     */
    fun moving(n: Int = 3): List<Pair<String, Float>> {
        val out = ArrayList<Pair<String, Float>>(names.size)
        for (i in names.indices) {
            if (names[i] == NEUTRAL) continue // 基准分不是表情，是这一帧的整体偏置
            val s = scores.getOrElse(i) { 0f }
            if (s >= MOVING) out.add(names[i] to s)
        }
        out.sortByDescending { it.second }
        return if (out.size <= n) out else out.subList(0, n).toList()
    }

    /**
     * 给床边的人看的一句话 —— **照实说他脸上哪块肌肉在动**。
     *
     * ★ 为什么必须显示这个（和 `AnswerJudge.Judgement.heard` 同一个理由）：
     *   家属就坐在床边，一眼能看出"他是真皱眉了，还是设备看错了"。
     *   写「已识别到表情」等于把唯一的复核线索藏起来。
     */
    fun describe(): String {
        val m = moving()
        if (m.isEmpty()) return NO_CHANGE
        return m.joinToString(" · ") { (name, _) -> zhOf(name) }
    }

    /**
     * 编码成一行紧凑文本，给记忆文件用。
     *
     * ★ 只存 [moving] 的几项，不存全部 52 项：
     *   52 项 × 每次作答 ≈ 900 字符/条，一天下来记忆文件会大到没法读。
     *   而这一层的用途本来就只有两个（给家属看"设备看见了什么"、
     *   给通道破译当特征），两者都只需要"最明显的几项"。
     *   ⚠️ 但**姿态要全存** —— 点头/摇头的信息在姿态里，不在系数里。
     */
    fun encode(): String {
        val body = moving().joinToString(",") { (name, s) -> "$name:${fmt(s)}" }
        val p = pose ?: return body
        val head = "p${fmt(p.pitch)},y${fmt(p.yaw)},r${fmt(p.roll)}"
        // 🔴 系数一项都没有时，**也必须**带上分隔符（结果形如 "|p20.000,y1.000,r2.000"）。
        //    写成 `if (body.isEmpty()) head` 看起来更省字符，实际是个陷阱：
        //    [decode] 靠「有没有第二个 part」判断这一行里有没有姿态，
        //    少了那个 `|` 它就分不清"这是姿态"还是"这是一行坏系数" ——
        //    症状是**整帧的脸部读数被丢掉**，而且偏偏丢在最需要它的时候：
        //    系数全灭时，姿态是这一帧唯一有用的读数（点头/摇头在姿态里，不在系数里）。
        //    （2026-10-10 单测抓到的，见 the_head_pose_is_kept_even_when_no_muscle_is_above_the_line）
        return "$body|$head"
    }

    override fun toString(): String = "FaceExpression(${describe()})"

    companion object {

        /** 分数到多少才算「这块肌肉在动」。低于它一律不提 —— 宁可不认。 */
        const val MOVING = 0.3f

        /** 一个字都没有时的说法。不许编。 */
        const val NO_CHANGE = "看不出表情变化"

        /** MediaPipe 输出里的第一项，是整体基准分，不是某块肌肉。 */
        private const val NEUTRAL = "_neutral"

        /** 保留三位小数 —— 够表达 0~1 的差异，又不至于把一行撑长。 */
        private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.3f", v)

        /**
         * 从 MediaPipe 的 `(名字, 分数)` 序列建一个。
         *
         * ⚠️ 顺序**照原样保留**，不排序 —— 排序会让"第几项对应哪个系数"这件事
         *    依赖一个隐式约定，而 [encode] 的要落盘、要跨版本读回来。
         */
        fun of(entries: List<Pair<String, Float>>, pose: HeadPose?): FaceExpression =
            FaceExpression(entries.map { it.first }, entries.map { it.second }.toFloatArray(), pose)

        /**
         * [encode] 的逆。坏文本返回 null，不抛 —— 记忆文件是只追加的，坏行必须能跳过。
         *
         * 格式（见 [encode]）：`系数项,系数项|p姿态,y姿态,r姿态`
         *   · 有 `|` ⇒ 后半段是姿态。**系数段可以是空的**（`"|p20.000,…"`）。
         *   · 没 `|` ⇒ 这一行只有系数，姿态是"当时不可信"，不是"没有姿态"。
         */
        fun decode(raw: String): FaceExpression? {
            if (raw.isBlank()) return null
            val parts = raw.split('|')
            val names = ArrayList<String>()
            val scores = ArrayList<Float>()
            for (item in parts[0].split(',')) {
                if (item.isBlank()) continue
                val i = item.lastIndexOf(':')
                if (i <= 0) continue
                val v = item.substring(i + 1).toFloatOrNull() ?: continue
                names.add(item.substring(0, i))
                scores.add(v)
            }
            // ⚠️ 判据是 `parts.size > 1`（出现过 `|`），**不是** names 非空 ——
            //    系数全灭时 names 恰好是空的，而那正是姿态最要紧的一帧。
            var pose: HeadPose? = null
            if (parts.size > 1) {
                var pitch: Float? = null
                var yaw: Float? = null
                var roll: Float? = null
                for (item in parts[1].split(',')) {
                    if (item.length < 2) continue
                    val v = item.substring(1).toFloatOrNull() ?: continue
                    when (item[0]) {
                        'p' -> pitch = v
                        'y' -> yaw = v
                        'r' -> roll = v
                    }
                }
                if (pitch != null && yaw != null && roll != null) pose = HeadPose(pitch, yaw, roll)
            }
            if (names.isEmpty() && pose == null) return null
            return FaceExpression(names, scores.toFloatArray(), pose)
        }

        /**
         * blendshape 名字 → 给人看的中文。
         *
         * ★ 为什么要翻译（而不是直接显示 `mouthSmileLeft`）：
         *   这句话是给**床边的家属**看的，不是给看日志的工程师看的。
         *   显示英文名等于让家属自己去猜"这块肌肉是哪块"。
         *
         * ⚠️ 译文要**指位置**（左/右、上/下），不要指情绪。
         *   「嘴角上提」是描述，「高兴」是判断 —— 后者撞红线。
         */
        private val ZH: Map<String, String> = mapOf(
            NEUTRAL to "基准",
            "browDownLeft" to "压左眉", "browDownRight" to "压右眉",
            "browInnerUp" to "皱眉心",
            "browOuterUpLeft" to "抬左眉梢", "browOuterUpRight" to "抬右眉梢",
            "cheekPuff" to "鼓腮",
            "cheekSquintLeft" to "左颊上提", "cheekSquintRight" to "右颊上提",
            "eyeBlinkLeft" to "左眼闭", "eyeBlinkRight" to "右眼闭",
            "eyeLookDownLeft" to "左眼向下", "eyeLookDownRight" to "右眼向下",
            "eyeLookInLeft" to "左眼向内", "eyeLookInRight" to "右眼向内",
            "eyeLookOutLeft" to "左眼向外", "eyeLookOutRight" to "右眼向外",
            "eyeLookUpLeft" to "左眼向上", "eyeLookUpRight" to "右眼向上",
            "eyeSquintLeft" to "眯左眼", "eyeSquintRight" to "眯右眼",
            "eyeWideLeft" to "睁大左眼", "eyeWideRight" to "睁大右眼",
            "jawForward" to "下巴前伸", "jawLeft" to "下巴左移",
            "jawOpen" to "张嘴", "jawRight" to "下巴右移",
            "mouthClose" to "闭嘴",
            "mouthDimpleLeft" to "左酒窝", "mouthDimpleRight" to "右酒窝",
            "mouthFrownLeft" to "左嘴角下垂", "mouthFrownRight" to "右嘴角下垂",
            "mouthFunnel" to "嘴成 O 型",
            "mouthLeft" to "嘴左移", "mouthRight" to "嘴右移",
            "mouthLowerDownLeft" to "左下唇下拉", "mouthLowerDownRight" to "右下唇下拉",
            "mouthPressLeft" to "左唇压紧", "mouthPressRight" to "右唇压紧",
            "mouthPucker" to "撅嘴",
            "mouthRollLower" to "下唇内卷", "mouthRollUpper" to "上唇内卷",
            "mouthShrugLower" to "下唇上耸", "mouthShrugUpper" to "上唇上耸",
            "mouthSmileLeft" to "左嘴角上提", "mouthSmileRight" to "右嘴角上提",
            "mouthStretchLeft" to "左嘴角横拉", "mouthStretchRight" to "右嘴角横拉",
            "mouthUpperUpLeft" to "左上唇上提", "mouthUpperUpRight" to "右上唇上提",
            "noseSneerLeft" to "左皱鼻", "noseSneerRight" to "右皱鼻",
        )

        /**
         * 查中文名。
         *
         * ⚠️ 表里没有的名字**原样返回**，不编一个中文出来。
         *   MediaPipe 以后加了新系数，界面上显示英文名虽然难看，
         *   但**至少是真的** —— 比一个猜的中文名安全。
         */
        fun zhOf(name: String): String = ZH[name] ?: name

        /** 这套名字表覆盖了官方 52 项中的多少项 —— 给单测钉住，防止以后漏项。 */
        val knownNameCount: Int get() = ZH.size

        /** 全部 52 项名字，按官方 index 顺序（0 = _neutral）。 */
        val OFFICIAL_NAMES: List<String> = listOf(
            "_neutral",
            "browDownLeft", "browDownRight", "browInnerUp",
            "browOuterUpLeft", "browOuterUpRight",
            "cheekPuff", "cheekSquintLeft", "cheekSquintRight",
            "eyeBlinkLeft", "eyeBlinkRight",
            "eyeLookDownLeft", "eyeLookDownRight",
            "eyeLookInLeft", "eyeLookInRight",
            "eyeLookOutLeft", "eyeLookOutRight",
            "eyeLookUpLeft", "eyeLookUpRight",
            "eyeSquintLeft", "eyeSquintRight",
            "eyeWideLeft", "eyeWideRight",
            "jawForward", "jawLeft", "jawOpen", "jawRight",
            "mouthClose",
            "mouthDimpleLeft", "mouthDimpleRight",
            "mouthFrownLeft", "mouthFrownRight",
            "mouthFunnel", "mouthLeft",
            "mouthLowerDownLeft", "mouthLowerDownRight",
            "mouthPressLeft", "mouthPressRight",
            "mouthPucker", "mouthRight",
            "mouthRollLower", "mouthRollUpper",
            "mouthShrugLower", "mouthShrugUpper",
            "mouthSmileLeft", "mouthSmileRight",
            "mouthStretchLeft", "mouthStretchRight",
            "mouthUpperUpLeft", "mouthUpperUpRight",
            "noseSneerLeft", "noseSneerRight",
        )
    }
}
