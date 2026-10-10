package com.speakforme.app

import android.content.Context

/**
 * 老人用哪种方式回答这台设备。
 *
 * ★ 为什么这是个选择，而不是写死一条：
 *   目标人群的障碍类型**不一样**。
 *   脑卒中后失语的人**说不了话** —— 语音通道对他们等于没有，按键才是主路径；
 *   重度偏瘫、手不能动的人正好相反，只能出声。
 *   所以这些通道是**并列**的，不存在哪条更"高级"。
 *
 * ⚠️ 不变式：**屏幕上的三个大键在任何档位下都可用，关不掉。**
 *    它是底线通道 —— 没网、没 Key、麦克风被别的应用占着、方言识别不出来，
 *    最后都得靠它。真把它关了，设备会出现「两条路都走不通」的死状态。
 *
 * ─────────────────────────────────────────────────────────────────────────
 * ★ 2026-10-09 扩展：从「一条/两条」改成**可叠加的能力位**
 *
 * 原来只有 BOTH / TOUCH_ONLY 两个值，是二选一的开关。加上面部通道后这个模型不够用了 ——
 * 「能按键、能出声、能动头」这三件事**可以同时成立，也可以任意组合**：
 *   · 有的病人三样都行（那三路一起等，谁先来算谁）；
 *   · 有的病人说不了话但手能动、头能动（按键 + 面部）；
 *   · 有的病人只剩眼球能控制（那只能靠面部——但它最难，误判代价最大）。
 * 硬塞成枚举会立刻爆炸（3 个能力 = 8 种组合），而且漏掉「三样都行」这种最常见的情况。
 *
 * ⚠️ 所以**外观上仍然保留两档**（老的 SharedPreferences 照读），
 *    但内部改成三个布尔 —— 见 [Config.channels] 的 `touch` / `voice` / `face`。
 *    这样界面只需要问三个是非题，不需要家属理解「组合」这个概念。
 *
 * ⚠️ 与 [InputMode] 的区别（别混）：
 *    [InputMode] 是**从能力位反推出来的只读快照**（`channels.voice` 为真就是 BOTH），
 *    真源是 [Config.channels]；`voiceUsable` / `pulseUsable` / `faceUsable`
 *    管的是**此刻真的能用吗**（还要叠加网络、Key、摄像头权限）。
 *    界面提示与权限申请以后者为准 —— 免得让老人对着一条走不通的路使劲。
 * 🔴 **写配置一律走 [Config.setChannels]**：这两个字段都会被写盘，而 [Config.load]
 *    以能力位为准。直接写 [InputMode] 只会改到旧布尔，能力位留着旧值 ——
 *    现象是「家属明明关掉了，重启后又自己开回来」。
 */
enum class InputMode {
    /** 两条都能用：能出声就应一声，不方便就按屏幕。默认。 */
    BOTH,

    /** 只用按键。给说不了话、环境太吵、或不希望被录音的人。**麦克风完全不启动，也不申请录音权限。** */
    TOUCH_ONLY;

    /** 配置上是否启用语音通道（还要叠加「有没有云端识别能力」，见 [Config.voiceUsable]）。 */
    val usesVoice: Boolean get() = this == BOTH
}

/**
 * 首次启动时家属勾选的「这位病人能用哪几路」。
 *
 * ★ 为什么单独一个类，不直接散在 Config 里：
 *    它要被打包成一份**不可变快照**传给判定层（`core/` 里的纯算法不许碰 Android 的 Config）。
 *    见 `core/RespondChannels.kt` —— 那一层是可单测的，所以不能依赖 SharedPreferences。
 *
 * ⚠️ 三个字段**互相独立**，不是互斥选项。全 false 是合法状态（等价于「只用按键」），
 *    因为不变式说按键永远可用 —— 不需要在这里重复表达。
 */
data class ChannelCapability(
    /** 手 / 手腕 / 前臂能动，能按屏幕。 */
    val touch: Boolean = true,
    /** 能出声（哼、啊、咳都算），走云端识别判定。 */
    val voice: Boolean = true,
    /** 头能自主动，或能自主眨眼。走摄像头视觉判定。 */
    val face: Boolean = false,
) {
    companion object {
        /** 没选过时的默认值：与从前行为一致（按键 + 应一声）。 */
        val DEFAULT = ChannelCapability(touch = true, voice = true, face = false)

        /** 从旧的两档枚举迁移（老设备升级上来时用）。 */
        fun fromLegacy(mode: InputMode): ChannelCapability = when (mode) {
            InputMode.BOTH -> DEFAULT
            InputMode.TOUCH_ONLY -> ChannelCapability(touch = true, voice = false, face = false)
        }
    }
}

/**
 * 全部可变配置集中在这里。
 *
 * ★ 重要设计决定：**默认状态下不填任何东西，产品也是完整可用的**。
 *   没配 API Key 时自动走「本地模板 + 系统 TTS」，这恰好就是农村断网时的兜底路径。
 *   也就是说「云端增强」是加速项，不是依赖项 —— 拔掉网线，整条闭环照样跑完。
 *   这一条不是省事，是方案里「端云协同」那部分能不能站住的关键。
 */
object Config {
    private const val PREF = "speak_for_me"

    // ------------------------------------------------- 方言：这一块全是实测得出的硬约束

    /**
     * 系统音色里，**唯一**能同时吃「方言指令」的那一个。
     *
     * 🔴 实测（2026-10-07，见 EXPERIMENTS.md §7.2）：
     *    同一句 `请用四川话表达。`，`longanhuan_v3` 返回 200，
     *    而 `longanyang` 返回 400（Engine return error code: 428）。
     *    换 `cosyvoice-v2` 模型也不行（418）。
     * ⇒ 所以默认音色就用它 —— 这个产品的默认姿态就是讲方言。
     */
    const val VOICE_DIALECT_CAPABLE = "longanhuan_v3"

    /**
     * 实测**服务端会接受**的方言（8 个，见 EXPERIMENTS.md §7.3）。
     *
     * ⚠️ 客家话、潮汕话**做不到** —— 实测直接 400。这两样只能走「声音复刻」：
     *    拿家属或本人的声音复刻一个音色，再用它去念。
     * ⚠️ 界面上是**下拉**，不是输入框。为什么，见 [dialectInstruction]。
     */
    val VERIFIED_DIALECTS = listOf(
        "四川话", "广东话", "湖南话", "东北话",
        "河南话", "陕西话", "山东话", "安徽话"
    )

    /**
     * 方言的**当地叫法**，只影响显示，不影响合成（合成指令仍用 [VERIFIED_DIALECTS] 里的书面名，
     * 语音包的文件名也是按书面名算的 —— 见 AudioCache.key）。
     * 「广东话」当地人自称「白话」，只写书面名，老人可能认不出那是自己说的话。
     */
    val DIALECT_LOCAL_NAMES = mapOf(
        "广东话" to "白话 · 粤语"
    )

    /** 主界面那一行用：「广东话（白话 · 粤语）」。 */
    fun dialectDisplay(name: String): String =
        DIALECT_LOCAL_NAMES[name]?.let { "$name（$it）" } ?: name

    /** 百炼 API Key。空 = 纯本地模式。 */
    var apiKey: String = ""

    /** OpenAI 兼容接口。百炼控制台上开通后直接用这个地址。 */
    var baseUrl: String = "https://dashscope.aliyuncs.com/compatible-mode/v1"

    /** 语音合成走 DashScope 原生协议，不是兼容模式，地址单独一个。 */
    var ttsUrl: String = "https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer"

    /** 提问策略 / 收敛成句用的文本模型。 */
    var chatModel: String = "qwen-plus"

    /** 方言识别。注意 qwen3-asr-flash 单段音频有大小上限，见 README。 */
    var asrModel: String = "qwen3-asr-flash"

    /** 语音合成模型。cosyvoice-v3-flash 是能听指令方言的那一档。 */
    var ttsModel: String = "cosyvoice-v3-flash"

    /**
     * 音色。填系统音色名（如 [VOICE_DIALECT_CAPABLE]）或声音复刻得到的声音 ID。
     *
     * ⚠️ 默认值**不再是 `longanyang`** —— 那个音色吃不下方言指令（实测 400）。
     *    想换回别的音色可以在设置页改，但要注意它和 [dialect] 的搭配，
     *    搭配错了会被服务端拒，见 [dialectVoiceMismatch]。
     */
    var ttsVoice: String = VOICE_DIALECT_CAPABLE

    /**
     * 方言名，例如「四川话」。**空 = 不讲方言，用普通话。**
     *
     * ⚠️ 只放 [VERIFIED_DIALECTS] 里那几种，不要放开自由输入 —— 原因见 [dialectInstruction]。
     */
    var dialect: String = ""

    /**
     * 「这台设备讲哪种话」有没有被**明确选过**。用途只有一个：判断首次启动要不要弹选择页。
     *
     * ⚠️ 为什么不直接用 `dialect.isBlank()` 当「没选过」：
     *    **普通话也是一个合法的明确选择。** 用空串兼任「没选过」，
     *    结果就是「我就要普通话」的那台设备**每次启动都被问一遍** ——
     *    那不叫引导，那叫骚扰。
     */
    var dialectChosen: Boolean = false

    /**
     * 真正发给服务端的方言指令。**由 [dialect] 算出来，不接受外部赋值。**
     *
     * 🔴 这里踩过一个血坑。服务端对这句话的格式**严格到离谱**。
     *    2026-10-07 拿 8 种写法各打了一次真实请求（见 EXPERIMENTS.md §7.4）：
     *
     *      ✓ 请用四川话表达。        → 200
     *      ✗ 请用四川话表达          → 400   ← 少一个中文句号就不行
     *      ✗ 请用四川话。            → 400
     *      ✗ 四川话                  → 400
     *      ✗ 请用四川话表达！        → 400   ← 感叹号也不行
     *      ✗ " 请用 四川话 表达。 "  → 400   ← 前后/中间带空格也不行
     *      ✗ 同样的句子重复拼很多遍   → 400
     *
     *    ⇒ 所以**不能让用户自己拼这句话**。老版本是让家属在设置页手填，
     *      而那段提示语写的「例：请用四川话表达」**本身就少一个句号** ——
     *      照着填必然被拒，然后静默回退系统 TTS，用户看到的是「没生效但也没报错」。
     *      现在改成：界面只选方言名（下拉），这句话由代码拼，格式不可能错。
     *
     * ⚠️ 也**不能**在这句后面追加语气要求（比如「用平缓陈述的语气念出来」）——
     *    拼了必被拒（400 / Engine return error code: 428）。
     *    平调这件事只能留在文本层做，见 `Speaker.flattenIntonation()`。
     */
    val dialectInstruction: String
        get() = if (dialect.isBlank()) "" else "请用${dialect}表达。"

    /**
     * 配置自相矛盾了吗：选了方言，却配了个吃不下方言指令的音色。
     *
     * 实测只有 [VOICE_DIALECT_CAPABLE] 能吃系统方言指令。这个标志用来让设置页
     * **提前**警告，而不是等 40 多句全部合成失败之后才发现。
     * 声音复刻得到的声音 ID 不在此列（它支持任意指令），所以不会误报。
     */
    val dialectVoiceMismatch: Boolean
        get() = dialect.isNotBlank() && ttsVoice != VOICE_DIALECT_CAPABLE

    /** 播报语速。1.0 是正常，失语症患者需要更慢。 */
    var speechRate: Float = 0.8f

    /** 每题给老人多少秒反应时间。到点只提示一次，不催、不倒计时。 */
    var waitSeconds: Int = 6

    /** 这台设备上的称呼，用在发给子女的句子里（例：老陈 / 爸 / 3 床）。 */
    var elderName: String = "老陈"

    /** 结论发给谁。结论页按钮上显示「发给 ${childName}」，设置页可改（独生女、护工照顾都常见）。 */
    var childName: String = "儿子"

    /** 值守模式：开机自启 + 常驻通知。床边设备默认开。 */
    var watchMode: Boolean = true

    /**
     * 护理提醒：定时检查「翻身 / 皮肤检查」有没有超时，超了就发通知。
     *
     * ★ 默认开。依据是官方的间隔要求（白天每 2 小时、夜间不超过 3 小时，
     *   见 [com.speakforme.app.core.CarePlan]）—— 一个连续熬夜的家属，
     *   在第 40 天是不会自己记住这件事的。
     *
     * ⚠️ 把它做成开关而不是写死，理由只有一个：**提醒如果关不掉，人就会把通知权限整个关掉**，
     *    连带着把别的重要通知一起关掉。给一个能关的开关，是让它活得更久。
     */
    var careRemind: Boolean = true

    /** 防误触：界面用系统「屏幕固定」锁住，长按标题才能退出。 */
    var lockTask: Boolean = true

    /**
     * 老人用哪种方式回答。默认两条通道都给。
     *
     * ★ 两条通道**并列**，不是「语音为主、按键为辅」：
     *   能出声的应一声，手能动的按屏幕，哪样方便用哪样。
     * ⚠️ 无论选哪档，**三个大键一直可用** —— 见 [InputMode] 的说明。
     *
     * ⚠️ 这是**旧字段，只为兼容保留**。真正决定开哪几路的是 [channels]。
     *    两者在 [load] / [save] 里保持同步，别只改一边。
     */
    var inputMode: InputMode = InputMode.BOTH

    /**
     * 家属在**首次启动**时勾选的通道能力（2026-10-09 新增）。
     *
     * ★ 为什么不放在设置页、而是首启问一次：
     *   因为「这个病人能用哪几路」是**病人的属性**，不是使用偏好 —— 它不会天天变。
     *   每问一次都让家属选一遍，等于把「零学习成本」这条产品承诺自己拆掉。
     *   首次问清楚，之后一直用；要改去设置页改。
     *
     * ⚠️ 三个值互相独立，可任意组合 —— 见 [ChannelCapability] 的说明。
     *
     * ⚠️ setter 私有：**必须走 [setChannels]**。
     *   因为 [inputMode] 与它是两个字段却描述同一件事，直接赋值会让两者脱节，
     *   出现「设置页显示两条通道、实际只跑一条」的静默不一致。
     *   （这个项目已经因为「写盘与查盘用的 key 不是同一个」栽过一次 —— EXPERIMENTS.md §8.4。）
     */
    var channels: ChannelCapability = ChannelCapability.DEFAULT
        private set

    /**
     * 通道能力**问过没有**（2026-10-09 新增）。
     *
     * ★ 与 `dialectChosen` 同一个模式、同一个坑：
     *   不能靠「字段有没有值」来判断要不要问 —— 因为没选过和选了全默认，
     *   在存储上长得一模一样。必须单独存一个「问过」的标记，
     *   否则**老设备每次升级都会被多问一遍**，而且选了「全默认」的人永远问不完。
     */
    var channelsChosen: Boolean = false

    /**
     * 这台手机是放在**病人床边**的，还是**家属 / 护工**自己的（2026-10-11 用户拍板拆成两个模式）。
     *
     * ★ 两种身份是两台手机，不是一台手机上的两个页面：
     *   护工一个人管 8–12 床、整天在走，家属多半不在床边 —— 消息得送到**他们自己的手机**上。
     *   床边那台只给病人用：卡通形象 + 问句 + 三个大键，家属的东西不出现在他面前。
     */
    var role: Role = Role.BEDSIDE

    /** 身份**问过没有**。同 [dialectChosen] 的理由：没选过和选了默认值，存储上长得一样。 */
    var roleChosen: Boolean = false

    /** 有 Key 才算能上云。 */
    val cloudEnabled: Boolean get() = apiKey.isNotBlank()

    /**
     * 语音这条通道**此刻真的能用**吗。两个条件缺一不可：
     *   ① 配置允许；② 有云端识别能力（识别走云端）。
     * 界面提示与权限申请都以它为准 —— 免得让老人对着一条走不通的路使劲。
     */
    val voiceUsable: Boolean get() = channels.voice && cloudEnabled

    /**
     * 「哼一声 / 哼两声」这条子路此刻能用吗（2026-10-10 新增）。
     *
     * ★ 为什么不并进 [voiceUsable]：
     *   那个字段回答的是「**能听懂他说了什么词**吗」—— 那件事要联网。
     *   而"哼了几声"是**纯本地**的（只看音量包络，不认识内容，
     *   见 `core/VoicePulseDetector`）。
     *   两者条件正好**互补**：联网时装了识别就不再数声数（免得把「嗯嗯」听成两声），
     *   不联网时数声数反而成了唯一还走得通的那条路。
     *
     * ⚠️ 它只管**配置意愿**；麦克风权限在 MainActivity 那边另判。
     */
    val pulseUsable: Boolean get() = channels.voice && !cloudEnabled

    /**
     * 面部（点头 / 眨眼）这条通道**此刻真的能用**吗（2026-10-09 新增）。
     *
     * ⚠️ 它的门槛比语音低（不用网络、不花钱），但**必须家属在首启时明确同意**：
     *    摄像头是隐私敏感项，而且这是「设备盯着病人看」——
     *    不能因为"技术上能做"就默认打开。
     * ⚠️ 这里只反映**配置意愿**；摄像头权限有没有、画面拿不拿得到，
     *    由 `face/FaceChannel` 自己判断并在失败时静默降级（不影响另外两路）。
     */
    val faceUsable: Boolean get() = channels.face

    // ---------------------------------------------------------------- 读写

    fun load(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        apiKey = sp.getString(K_API, "") ?: ""
        baseUrl = sp.getString(K_BASE, baseUrl) ?: baseUrl
        ttsUrl = sp.getString(K_TTSURL, ttsUrl) ?: ttsUrl
        chatModel = sp.getString(K_CHAT, chatModel) ?: chatModel
        asrModel = sp.getString(K_ASR, asrModel) ?: asrModel
        ttsModel = sp.getString(K_TTS, ttsModel) ?: ttsModel
        ttsVoice = sp.getString(K_VOICE, ttsVoice) ?: ttsVoice
        dialect = migrateLegacyDialect(sp.getString(K_DIALECT, "") ?: "")
        // 老版本没有这个标记。那时候方言非空 = 当时明确选过，
        // 所以用「非空」当默认值，别让老设备升级后被多问一遍。
        dialectChosen = sp.getBoolean(K_DIALECT_CHOSEN, dialect.isNotBlank())
        speechRate = sp.getFloat(K_RATE, speechRate)
        waitSeconds = sp.getInt(K_WAIT, waitSeconds)
        elderName = sp.getString(K_ELDER, elderName) ?: elderName
        childName = sp.getString(K_CHILD, childName) ?: childName
        watchMode = sp.getBoolean(K_WATCH, watchMode)
        lockTask = sp.getBoolean(K_LOCK, lockTask)
        careRemind = sp.getBoolean(K_CARE, careRemind)
        inputMode = loadInputMode(sp)
        // 三个能力位：没存过就按旧的 inputMode 迁移，保证老设备行为不变
        // ⚠️ 这里不走 setChannels —— 它是"恢复已选"，不该反手把 channelsChosen 置真
        //    （老设备升级时 channelsChosen 要按下面那行的规则算，不能被覆盖）
        channels = ChannelCapability(
            touch = ChannelCapability.DEFAULT.touch,
            voice = sp.getBoolean(K_CH_VOICE, inputMode.usesVoice),
            face = sp.getBoolean(K_CH_FACE, false),
        )
        // 老版本没有这个标记。那时候「能出声」就是全部能力，已经问过了，
        // 所以用「旧值存在」当默认 —— 别让老设备升级后被多问一遍。
        channelsChosen = sp.getBoolean(K_CH_CHOSEN, sp.contains(K_VOICE_ANSWER))
        role = runCatching { Role.valueOf(sp.getString(K_ROLE, null) ?: "") }.getOrDefault(Role.BEDSIDE)
        // 老版本没有身份这回事：已经走完首启（选过通道）的那台，就是放在床边的 —— 别让它升级后被多问一遍
        roleChosen = sp.getBoolean(K_ROLE_CHOSEN, channelsChosen)
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().apply {
            putString(K_API, apiKey)
            putString(K_BASE, baseUrl)
            putString(K_TTSURL, ttsUrl)
            putString(K_CHAT, chatModel)
            putString(K_ASR, asrModel)
            putString(K_TTS, ttsModel)
            putString(K_VOICE, ttsVoice)
            putString(K_DIALECT, dialect)
            putBoolean(K_DIALECT_CHOSEN, dialectChosen)
            putFloat(K_RATE, speechRate)
            putInt(K_WAIT, waitSeconds)
            putString(K_ELDER, elderName)
            putString(K_CHILD, childName)
            putBoolean(K_WATCH, watchMode)
            putBoolean(K_LOCK, lockTask)
            putBoolean(K_CARE, careRemind)
            putString(K_INPUT_MODE, inputMode.name)
            // 旧字段也写一份：万一以后回滚到只认布尔的版本，那边仍读得到
            putBoolean(K_VOICE_ANSWER, inputMode.usesVoice)
            // 能力位（新的真源）。同时把 inputMode 反推回去，让两个字段不打架。
            putBoolean(K_CH_VOICE, channels.voice)
            putBoolean(K_CH_FACE, channels.face)
            putBoolean(K_CH_CHOSEN, channelsChosen)
            putString(K_ROLE, role.name)
            putBoolean(K_ROLE_CHOSEN, roleChosen)
        }.apply()
    }

    private const val K_API = "apiKey"
    private const val K_BASE = "baseUrl"
    private const val K_TTSURL = "ttsUrl"
    private const val K_CHAT = "chatModel"
    private const val K_ASR = "asrModel"
    private const val K_TTS = "ttsModel"
    private const val K_VOICE = "ttsVoice"
    private const val K_DIALECT = "dialectInstruction"
    private const val K_DIALECT_CHOSEN = "dialectChosen"
    private const val K_RATE = "speechRate"
    private const val K_WAIT = "waitSeconds"
    private const val K_ELDER = "elderName"
    private const val K_CHILD = "childName"
    private const val K_WATCH = "watchMode"
    private const val K_LOCK = "lockTask"
    private const val K_CARE = "careRemind"
    private const val K_VOICE_ANSWER = "voiceAnswer"
    private const val K_INPUT_MODE = "inputMode"
    // 2026-10-09 新增：通道能力位。注意 key 用 "ch_" 前缀，与业务前缀区分开
    private const val K_CH_VOICE = "chVoice"
    private const val K_CH_FACE = "chFace"
    private const val K_CH_CHOSEN = "channelsChosen"
    private const val K_ROLE = "role"
    private const val K_ROLE_CHOSEN = "roleChosen"

    /**
     * 兼容旧版本存下来的**自由文本**方言指令。
     *
     * 老版本这个字段存的是整句话（例如「请用四川话表达，用平缓陈述的语气念出来」），
     * 现在只存方言名。不做迁移的话，老设备升级后会因为取不到值而**静默退回普通话** ——
     * 那正好是这套代码的老毛病：功能没了，还不报错。
     */
    private fun migrateLegacyDialect(raw: String): String {
        val s = raw.trim()
        if (s.isBlank()) return ""
        if (s in VERIFIED_DIALECTS) return s
        // 从「请用四川话表达…」这类旧值里把「四川话」抠出来
        val hit = Regex("([\\u4e00-\\u9fa5]{1,4}话)").find(s)
        return hit?.groupValues?.get(1) ?: ""
    }

    /** 读输入方式。兼容旧版本存下的布尔值 voiceAnswer（true → 双通道，false → 只用按键）。 */
    private fun loadInputMode(sp: android.content.SharedPreferences): InputMode {
        val saved = sp.getString(K_INPUT_MODE, null)
        if (saved != null) {
            for (m in InputMode.values()) if (m.name == saved) return m
        }
        return if (sp.getBoolean(K_VOICE_ANSWER, true)) InputMode.BOTH else InputMode.TOUCH_ONLY
    }

    /**
     * 改通道能力 —— **必须走这个函数，不要直接赋值 [channels]**。
     *
     * ⚠️ 为什么要有它：[inputMode] 与 [channels] 是两个字段却描述同一件事。
     *    直接写 `channels = xxx` 会让两者脱节，而 [save] 里两边都会被写盘 ——
     *    下次 [load] 时以能力位为准、再用 inputMode 兜底，就会出现
     *    「设置页显示两条通道、实际只跑一条」这类**静默不一致**。
     *    这个项目已经因为「写盘与查盘用的 key 不是同一个」栽过一次
     *    （见 EXPERIMENTS.md §8.4），不再犯第二遍。
     */
    fun setChannels(cap: ChannelCapability) {
        channels = cap
        // 反推旧的二值枚举：只要语音开着就算 BOTH（键位永远在，不用它表达）
        inputMode = if (cap.voice) InputMode.BOTH else InputMode.TOUCH_ONLY
        channelsChosen = true
    }
}

/** 这台手机给谁用（见 [Config.role]）。 */
enum class Role {
    /** 放在病人床边：病人模式。 */
    BEDSIDE,

    /** 家属 / 护工自己的手机：照护者模式。 */
    CAREGIVER,
}
