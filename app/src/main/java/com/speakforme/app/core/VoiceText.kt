package com.speakforme.app.core

/**
 * 播报文本的规范化。
 *
 * ★ 为什么单独抽出来：**压平语调必须只有一处实现。**
 *
 *   这个产品的第三条硬约束来自 PAS 临床规范（NHS partner-assisted scanning）：
 *     "Avoid using a rising intonation, as if you are asking a question."
 *   逐项念选项时**必须用平调** —— 用了升调就成了暗示，患者会顺着语调答「是」，
 *   那样拿到的是被诱导出来的答案，不是他真实的意图。落地方式是把句尾「？」换成「。」。
 *
 *   而这句话同时被三处依赖：**① 云端合成、② 离线缓存的文件名、③ 系统 TTS**。
 *   2026-10-07 抓到一个 bug 正是因为这个函数当初是 `Speaker` 的私有方法：
 *   预生成那边用带「？」的原文写盘，播报这边用压平后的文本查盘，**两个 key 对不上**，
 *   25 个问句全部查不到缓存，于是永远回退普通话。
 *
 *   ⇒ 现在压平只有这一处实现，而且 [com.speakforme.app.audio.AudioCache] 在算 key 时
 *      **内部强制调用它**，所以「写盘」和「查盘」两条路不可能再分叉。
 */
object VoiceText {

    /**
     * 句尾问号 → 句号。别的什么都不动。
     *
     * ⚠️ 必须是**幂等**的：`flatten(flatten(x)) == flatten(x)`。
     *    因为缓存 key 那层会再调一次，上游调用方也会调一次。
     */
    fun flatten(text: String): String {
        val t = text.trimEnd()
        return when {
            t.endsWith("？") -> t.dropLast(1) + "。"
            t.endsWith("?") -> t.dropLast(1) + "。"
            else -> t
        }
    }
}
