package com.speakforme.app

import android.content.Context

/**
 * 老人用哪种方式回答这台设备。
 *
 * ★ 为什么这是个选择，而不是写死一条：
 *   目标人群的障碍类型**不一样**。
 *   脑卒中后失语的人**说不了话** —— 语音通道对他们等于没有，按键才是主路径；
 *   重度偏瘫、手不能动的人正好相反，只能出声。
 *   所以这两条通道是**并列**的，不存在哪条更"高级"。
 *
 * ⚠️ 不变式：**屏幕上的三个大键在任何档位下都可用，关不掉。**
 *    它是底线通道 —— 没网、没 Key、麦克风被别的应用占着、方言识别不出来，
 *    最后都得靠它。真把它关了，设备会出现「两条路都走不通」的死状态。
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
     */
    var inputMode: InputMode = InputMode.BOTH

    /** 有 Key 才算能上云。 */
    val cloudEnabled: Boolean get() = apiKey.isNotBlank()

    /**
     * 语音这条通道**此刻真的能用**吗。两个条件缺一不可：
     *   ① 配置允许（[inputMode] 不是「只用按键」）；② 有云端识别能力（识别走云端）。
     * 界面提示与权限申请都以它为准 —— 免得让老人对着一条走不通的路使劲。
     */
    val voiceUsable: Boolean get() = inputMode.usesVoice && cloudEnabled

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
}
