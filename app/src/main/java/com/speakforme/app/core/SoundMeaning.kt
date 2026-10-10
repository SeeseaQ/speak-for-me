package com.speakforme.app.core

/**
 * 这一声是什么意思。
 *
 * ══════════════════════════════════════════════════════════════════
 * 为什么需要这个类型（而不是把意思存成一个字符串）
 * ══════════════════════════════════════════════════════════════════
 *
 * 早期版本里 `SoundWord` 存的是一个自由文本 `label`（家属打进去的「疼」）。
 * 那条路对床边这个场景是断的：
 *   · 病人说不出话，也可能看不懂字 —— 名字不该由他输
 *   · 农村家里没有护工，家属（常常是老伴）未必会打中文
 *   · 就算打出来了，那个名字还是**家属猜的**，不是病人确认过的
 *
 * ★ 现在换成「破译」：Agent 用语音一句一句问「这一声是表示疼吗」，
 *   病人用他已经会的方式答是 / 不是，问到他确认为止（见 [SoundProbe]）。
 *
 * ★ 为什么 [About] 里存的是 needId 而不是一句文本：
 *   它直接指向 [QuestionBank] 的需求 ⇒ 这一声一旦破译出来，
 *   接上的是**整条护理链路**（`Need` 带着 category / keywords，
 *   可以记进护理记录、可以触发待办），而不只是一个给人看的词。
 *
 * ⚠️ 为什么不用 `Answer` 当这个字段：
 *   那个枚举回答的是「这一声在系统里扮演什么角色」，
 *   而现在要回答的是「病人在说什么」。后者才是这一层的存在理由。
 *   两者混在一个字段里，就会出现「它说自己是个应答、但没人知道应答的是什么」。
 */
sealed class SoundMeaning {

    /** 这一声的意思是「是」。 */
    object Yes : SoundMeaning()

    /** 这一声的意思是「不是」。 */
    object No : SoundMeaning()

    /**
     * 这一声表示一件具体的事，例：身上疼、想喝水、要翻身。
     *
     * [needId] 是 [QuestionBank] 里 [Need.id]（「N02」这种），**不是 label** ——
     * label 是给人看的、会随措辞调整而变；needId 是稳定的锚。
     */
    data class About(val needId: String) : SoundMeaning()

    /**
     * 还不知道这一声是什么意思。
     *
     * 🔴 这是**初始状态**，也是唯一诚实的默认值。破译不出来时也回到这里 ——
     *    而不是退到「最像的那个」：那等于设备替病人说了句他没说过的话。
     */
    object Unknown : SoundMeaning()

    /**
     * 落盘用的短名。
     *
     * ⚠️ 改这里的字符串 = 改文件格式。要同时改
     *    [com.speakforme.app.sound.SoundStore] 的迁移表，
     *    否则老设备升上来会读出一堆 [Unknown]。
     */
    val code: String
        get() = when (this) {
            is Yes -> CODE_YES
            is No -> CODE_NO
            is About -> PREFIX_ABOUT + needId
            is Unknown -> CODE_UNKNOWN
        }

    companion object {
        private const val CODE_YES = "yes"
        private const val CODE_NO = "no"
        private const val CODE_UNKNOWN = "unknown"
        private const val PREFIX_ABOUT = "about:"

        /** [code] 的逆。**认不出来一律 [Unknown] —— 不猜。** */
        fun ofCode(s: String): SoundMeaning = when {
            s == CODE_YES -> Yes
            s == CODE_NO -> No
            s == CODE_UNKNOWN -> Unknown
            s.startsWith(PREFIX_ABOUT) && s.length > PREFIX_ABOUT.length ->
                About(s.substring(PREFIX_ABOUT.length))
            else -> Unknown
        }
    }
}
