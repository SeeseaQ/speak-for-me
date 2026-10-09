package com.speakforme.app.core

/**
 * 面部动作 → 应答 的映射。
 *
 * ★ 为什么单独一层、不直接写在 CameraX 的代码里：
 *   [FaceGestureDetector] 回答的是「他做没做出一个动作」（纯时序问题），
 *   这一层回答的是「这个动作算什么意思」（语义问题）。
 *   分开之后语义可以单测 —— 而且**改语义不用碰摄像头代码**。
 *
 *   它和 [AnswerJudge] 是同一位置的兄弟：一个管"听来的话"，一个管"看来的动作"，
 *   出口都是 [Answer]。三条通道（按钮 / 声音 / 面部）到这一层全部归一，
 *   下游的 [ConvergenceEngine] 不需要知道答案是从哪来的。
 *
 * ⚠️ 四种动作两两一对，是**刻意的对称**：
 *   点头 / 长闭眼   = 是
 *   摇头 / 连眨两下 = 不是
 *
 * ★ 为什么不给每种动作安排不同的意思（比如让"长闭眼"表示"再说一遍"）：
 *   病人换一个动作的成本很高 —— 卒中后颈部控制差的人点不了头，
 *   这时候「眨眼」是他仅剩的那一个动作，它必须能说"是"也能说"不是"。
 *   而且**两个意思已经够表达全部需求**：收敛引擎平均 6.65 问，每问只要一个是/不是。
 *   「再说一遍」照样留在按钮上，不必占用一个身体动作。
 */
object GestureAnswer {

    /**
     * 这个动作是什么意思。
     *
     * ⚠️ 注意它**没有"判不出来"这个出口** —— 因为 [FaceGesture] 本身就没有这一项：
     *    看不清、动得不够、时间不对时，判定层返回的是 null，根本走不到这里。
     *    这是这个项目从头到尾的纪律：**解不出来就什么都不返回，绝不用"最像的那个"顶上。**
     */
    fun of(g: FaceGesture): Answer = when (g) {
        FaceGesture.NOD, FaceGesture.BLINK -> Answer.YES
        FaceGesture.SHAKE, FaceGesture.DOUBLE_BLINK -> Answer.NO
    }

    /**
     * 给家属看的一句话 —— **照实说他是怎么做出来的**。
     *
     * ★ 为什么要显示这个（和 `AnswerJudge.Judgement.heard` 同一个理由）：
     *   家属就在床边，一眼能看出「他是真点头了，还是设备看错了」。
     *   写「已收到回答」等于把唯一的复核线索藏起来。
     *
     * ⚠️ 不写「（摄像头判断）」这类字眼：床边的人不关心是哪个传感器，
     *    只关心他刚才做了什么。
     */
    fun describe(g: FaceGesture): String = when (g) {
        FaceGesture.NOD -> "点了点头"
        FaceGesture.SHAKE -> "摇了摇头"
        FaceGesture.BLINK -> "闭了一会儿眼"
        FaceGesture.DOUBLE_BLINK -> "连眨了两下眼"
    }
}
