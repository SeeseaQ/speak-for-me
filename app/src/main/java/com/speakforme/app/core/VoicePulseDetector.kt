package com.speakforme.app.core

/**
 * 一次「哼」被数出来的结果。
 *
 * ⚠️ 只有这两种，**没有"没哼"这个成员** —— 没哼就是什么都不返回（调用方继续等）。
 *    这和 [FaceGesture] 是同一条纪律：解不出来就不要拿"最像的"顶上。
 */
enum class VoicePulse {
    /** 短促地哼了一声 —— 表示「是」。 */
    ONE,

    /** 连着哼了两声 —— 表示「不是」。 */
    TWO,
}

/**
 * 哼声判定的参数。默认值全部取保守端（理由见 [VoicePulseDetector] 的文件注释）。
 *
 * 🔴 **真机必须重调** —— 下面这些数字是在没有真机的情况下、按"老人发声很短很轻"设的起点。
 */
data class VoicePulseParams(
    /**
     * 算作"出声"的音量线（0~32767）。
     *
     * ★ 比 `audio/WavRecorder` 的 VOICE_PEAK(1600) 略高：
     *   那个值是"有没有人说话"的分界（得抓得住轻声说话），
     *   这里要的是"**是不是在刻意发出一个短音**" —— 门槛高一点，
     *   宁可漏掉几声虚弱的哼，也别把翻身、清嗓子、咳嗽算成应答。
     */
    val minPeak: Int = 1800,

    /**
     * 一个脉冲至少持续多久。
     * 比这还短的多半是气流声、被角摩擦，不是喉咙发出的音。
     *
     * ⚠️ 它**必须大于录音层的一帧**（`WavRecorder` 是 100 毫秒一帧）——
     *    否则"只要有一帧响过"就算一个脉冲，这个门槛等于不存在。
     *    130 毫秒的含义是：**至少连着两帧有声**才算一次哼。
     */
    val minPulseMs: Long = 130L,

    /**
     * 一个脉冲最长多久 —— **超过就不算"哼"，算"他在说话"**。
     *
     * ★ 这条是这一层和识别层的分界线：
     *   短促的一声是"信号"（本地就能认），拉长的一段是"话"（要送识别）。
     *   ⚠️ 定太小会把"说话"切成好几个脉冲，凑出一个假的"两声"。
     */
    val maxPulseMs: Long = 700L,

    /** 两声之间最长隔多久还算"连着"的。超过就当成两次独立的哼。 */
    val doubleGapMs: Long = 800L,

    /**
     * 整轮里**累计发声**超过这么久，就当他是在"说话"，不再当脉冲处理。
     *
     * ★ 为什么必须有这一条（否则这个判定器会闯祸）：
     *   说话是有停顿的。「我不要」三个字之间各停两百毫秒，
     *   在包络上就是**三个短脉冲** —— 而从三个短脉冲里随便挑两个挨着的，
     *   就凑成了一个像模像样的「两声」，也就是**替他说了一句「不是」**。
     *   这是这一层唯一可能造成的"凭空说话"，必须堵死。
     *   ⇒ 哼两声的总发声很短（几百毫秒），说一句话的累计发声躲不过这条线。
     */
    val maxVoicedTotalMs: Long = 1200L,

    /**
     * 哼完一声之后，还要等多久才能确认"没有第二声"。
     *
     * ⚠️ 这个等待是**必需的**：一声和两声在听到第一声时长得一模一样，
     *    不等就只能把「是一声」判两次 —— 先判了"是"，紧接着又判成"不是"。
     *    代价是每次应答多等几百毫秒，换的是"绝不把是判成不是"。
     */
    val settleMs: Long = 600L,

    /** 判出一次应答之后的强制冷却 —— 防止一声哼被连着数成好几个脉冲。 */
    val cooldownMs: Long = 1200L,
)

/**
 * 哼声判定器 —— **纯 Kotlin、零 Android 依赖、可单测**。
 *
 * ★ 它解决的是什么问题：
 *   「他哼一声就代表『是』」这个承诺，只有云识别的时候是**做不到的** ——
 *   哼一声没有词，识别不出任何文本；而且识别还要联网、要 Key。
 *   可"哼没哼、哼了几声"这件事**根本不需要认识内容**，
 *   只需要看音量包络 —— **本地就能数，一分钱不花，断网照样有效**。
 *
 * ⇒ 它给这个产品补上的是：**没网、没 Key 的那台旧手机，也能有一条不用手的通道。**
 *   （在此之前 `VoiceAnswer.listen()` 第一行就是「没有识别能力就别开麦克风」，
 *    等于把农村那台没联网的手机上"声音"这条门整个关掉了。）
 *
 * ─── 和面部通道的关系 ───
 *   两者是同一个形状的两条路（见 [FaceGestureDetector]）：
 *   面部用「闭眼的**时长**」和「眨眼的**次数**」区分是 / 不是；
 *   这里用「哼声的**时长**」和「哼的**次数**」区分是 / 不是。
 *   这两个维度，都是从"只剩一点点控制力的人"身上还能稳定取到的东西。
 *
 * ⚠️ 三条它**不做**的事：
 *   ① **不猜**。分不清一声还是两声 → 什么都不返回（调用方继续等）。
 *   ② **不把沉默当否认**。没有声音就是没声音，绝不返回 [VoicePulse.TWO]。
 *   ③ **不抢按钮**。它只是并行的又一条通道，按键永远优先。
 *
 * ─── 用法 ───
 *   录音层每来一帧电平就调一次 [onLevel]（传当前时间戳与这一帧的峰值），
 *   返回非 null 就表示数出了一个完整的"哼"。每次开始等待应答前调 [reset]。
 */
class VoicePulseDetector(
    private val params: VoicePulseParams = VoicePulseParams(),
) {

    // ---------------------------------------------------------------- 状态

    /** 当前这个发声段从哪一刻开始的；null = 此刻是静音。 */
    private var inPulseSinceMs: Long? = null

    /** 上一次合格的脉冲在哪一刻结束（等着看有没有第二声）。 */
    private var lastPulseEndedAtMs: Long? = null

    /** 冷却截止时刻 —— 在这之前一律不判。 */
    private var cooldownUntilMs = 0L

    /** 上一帧的时间戳 —— 用来按真实时间差累加发声时长（帧长不保证固定）。 */
    private var lastFrameAtMs: Long? = null

    /** 这一轮累计发声了多久。见 [VoicePulseParams.maxVoicedTotalMs]。 */
    private var voicedTotalMs = 0L

    /** 已经放弃脉冲判定了吗（判断出他在说话）。一旦放弃，这一轮不再产出任何结果。 */
    private var givenUp = false

    // ---------------------------------------------------------------- 输入

    /**
     * 录音层来了一帧电平。
     *
     * @param nowMs 帧时间戳（毫秒，单调递增）
     * @param peak 这一帧里的音量峰值（0~32767，取绝对值后的最大值）
     * @return 数出来的"哼"；没有就是 null
     */
    fun onLevel(nowMs: Long, peak: Int): VoicePulse? {
        val last = lastFrameAtMs
        val delta = if (last != null && nowMs > last) nowMs - last else 0L
        lastFrameAtMs = nowMs

        if (givenUp) return null

        val loud = peak >= params.minPeak
        // ⚠️ 冷却期内**状态照维护，只是不产出结果**。
        //    在这里直接 return 会把"冷却期里开始的那一声哼"整个抹掉 ——
        //    症状是他明明哼了、设备却像没听见。
        //    （和 FaceGestureDetector 在冷却期仍维护"闭眼起始时刻"是同一个道理。）
        val cooling = nowMs < cooldownUntilMs

        // ── 出声中：维护"从什么时候开始的"，并累计发声总时长
        if (loud) {
            voicedTotalMs += delta
            if (voicedTotalMs > params.maxVoicedTotalMs) {
                // 他在说话，不是在哼 —— 这一轮彻底放弃脉冲判定。
                // ⚠️ 是"放弃"，不是"当成两声"。宁可什么都不说，也不能替他说一句"不是"。
                givenUp = true
                inPulseSinceMs = null
                lastPulseEndedAtMs = null
                return null
            }
            if (inPulseSinceMs == null) inPulseSinceMs = nowMs
            return null
        }

        // ── 静音：看是不是刚结束一个发声段
        val since = inPulseSinceMs
        if (since != null) {
            val heldMs = nowMs - since
            inPulseSinceMs = null

            if (heldMs < params.minPulseMs || heldMs > params.maxPulseMs) {
                // 太短（气流/摩擦）或太长（那是"说话"，交给识别层）——
                // **都不是一次"哼"**，丢掉。
                // ⚠️ 注意这里不返回任何东西：不认，比认错强。
                return null
            }

            if (cooling) {
                // 这一声是在冷却期里结束的：认出来了，但**不当场再响一次** ——
                // 一次动作不该被判两回；也不把它留成"第一声"去凑一个假的"两声"。
                lastPulseEndedAtMs = null
                return null
            }

            val prev = lastPulseEndedAtMs
            // 用「第二声的**起点** − 第一声的**终点**」= 两声之间**纯静音**的长度。
            // ⚠️ 不用 nowMs（第二声的终点）：那会把第二声自己的时长也算进间隔里，
            //    一声拖得长的哼就会被误判成"隔得太远、不算连着"。
            if (prev != null && since - prev <= params.doubleGapMs) {
                // 连着第二声 → 「不是」
                lastPulseEndedAtMs = null
                cooldownUntilMs = nowMs + params.cooldownMs
                return VoicePulse.TWO
            }

            // 第一声。**先不下结论** —— 等够 settleMs 确认没有第二声再说。
            lastPulseEndedAtMs = nowMs
            return null
        }

        if (cooling) return null

        // ── 一直静音：看看是不是"只哼了一声"已经可以定案了
        val prev = lastPulseEndedAtMs
        if (prev != null && nowMs - prev >= params.settleMs) {
            lastPulseEndedAtMs = null
            cooldownUntilMs = nowMs + params.cooldownMs
            return VoicePulse.ONE
        }

        return null
    }

    /**
     * 开始一次新的等待窗口前调用 —— 清空全部时序状态。
     *
     * ⚠️ 不调这个，上一问残留的时间戳会算进这一问：
     *    典型症状是「刚问完就立刻收到一个应答」，而老人根本没出声。
     */
    fun reset() {
        inPulseSinceMs = null
        lastPulseEndedAtMs = null
        cooldownUntilMs = 0L
        lastFrameAtMs = null
        voicedTotalMs = 0L
        givenUp = false
    }
}

/**
 * [VoicePulse] → 应答 的映射与说法。
 *
 * ★ 和 [GestureAnswer] 是同一个位置的兄弟：一个管"看来的动作"，一个管"听来的哼声"，
 *   出口都是 [Answer]。三条通道（按钮 / 声音 / 面部）到这里全部归一，
 *   下游的收敛引擎不需要知道答案是从哪来的。
 */
object VoicePulseAnswer {

    fun of(p: VoicePulse): Answer = when (p) {
        VoicePulse.ONE -> Answer.YES
        VoicePulse.TWO -> Answer.NO
    }

    /**
     * 这一声哼**算不算有把握**。
     *
     * 🔴 两者刻意不一样（理由和 [AnswerJudge.Judgement.confident] 那条一模一样）：
     *   · **一声** = 没把握。单单一响和一次清嗓子、一声咳嗽在包络上很难分，
     *     口音环境都可能让它发生 → 界面要如实标出来，让护工知道这次偏"猜"。
     *   · **两声** = 有把握。**刻意重复一次**这个动作几乎不可能偶然发生 ——
     *     偶然咳嗽咳成间隔 800 毫秒的整齐两下，比一声偶然响起的概率低得多。
     *
     * ⚠️ 这个不对称不是洁癖：误报的代价两边差得远。
     *    把一声咳嗽当成"是"，老人会被迫确认一个他没说的需求；
     *    而两声判错的成本低得多。
     */
    fun confident(p: VoicePulse): Boolean = when (p) {
        VoicePulse.ONE -> false
        VoicePulse.TWO -> true
    }

    /**
     * 给家属看的一句话 —— 照实说他是怎么答的。
     *
     * ⚠️ 一声刻意只写「嗯」不写「哼了一声」：
     *    主界面对没把握的判定会显示成「听到一声「嗯」，按「是」来」，
     *    写"哼了一声"会变成「听到一声「哼了一声」」，读起来是重复的。
     */
    fun describe(p: VoicePulse): String = when (p) {
        VoicePulse.ONE -> "嗯"
        VoicePulse.TWO -> "嗯，嗯"
    }
}
