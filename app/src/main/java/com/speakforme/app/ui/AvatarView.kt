package com.speakforme.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min
import kotlin.math.sin

/**
 * 病人模式的卡通形象（**占位**：纯代码画的一张圆脸，以后换成正式的形象 / 动画）。
 *
 * ★ 它干两件事（2026-10-11 用户定）：
 *   ① **情绪价值** —— 他面对的是一张会笑的脸，不是一块写满字的屏幕；
 *   ② **减少歧义** —— 他不识字也看得懂设备此刻在干什么：
 *      在说话（嘴在动）/ 在听您（眼睛睁大、耳边有声纹）/ 在想（眼睛往上看）/ 好的（眯眼笑）。
 *      「它到底有没有在听我」是失语病人对着设备最常见的困惑。
 *
 * 🔴 硬约束 C5「不许催」：不许闪烁、不许倒计时。所以：
 *   · 状态之间是 **400 毫秒的平滑过渡**，不是跳变；
 *   · 唯一持续的动作是说话时嘴的开合（跟着声音走，1.5 次 / 秒，幅度小）
 *     和极轻的呼吸（4 秒一次、2%）—— 没有任何一闪一闪的东西。
 */
class AvatarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class State { IDLE, SPEAKING, LISTENING, THINKING, HAPPY }

    var state: State = State.IDLE
        set(value) {
            if (field == value) return
            field = value
            blendTo(value)
        }

    // —— 当前的几何参数（在状态之间插值）——
    private var eyeOpen = 1f        // 1 = 睁开的圆眼；0 = 弯成笑眼
    private var eyeSize = 1f        // 在听时略大
    private var gazeY = 0f          // -1 = 往上看（在想）
    private var smile = 0.6f        // 嘴角上扬程度
    private var mouthOpen = 0f      // 说话时由 talk 驱动
    private var listenWaves = 0f    // 耳边的声纹（0~1）

    private var talkPhase = 0f
    private var breath = 0f

    private val face = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E8B26A") }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2B2017") }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2B2017"); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val cheek = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#55E07B5F") }
    private val wave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E8A33D"); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    private var blend: ValueAnimator? = null

    /** 说话时嘴的开合 + 呼吸。只在可见时跑。 */
    private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 4000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val t = it.animatedValue as Float
            breath = sin(t * 2 * Math.PI).toFloat()
            talkPhase = t
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ticker.start()
    }

    override fun onDetachedFromWindow() {
        ticker.cancel()
        blend?.cancel()
        super.onDetachedFromWindow()
    }

    private fun blendTo(s: State) {
        val from = floatArrayOf(eyeOpen, eyeSize, gazeY, smile, listenWaves)
        val to = when (s) {
            State.IDLE -> floatArrayOf(1f, 1f, 0f, 0.6f, 0f)
            State.SPEAKING -> floatArrayOf(1f, 1f, 0f, 0.4f, 0f)
            State.LISTENING -> floatArrayOf(1f, 1.18f, 0f, 0.35f, 1f)
            State.THINKING -> floatArrayOf(1f, 0.95f, -1f, 0.1f, 0f)
            State.HAPPY -> floatArrayOf(0f, 1f, 0f, 1f, 0f)
        }
        blend?.cancel()
        blend = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400
            addUpdateListener {
                val k = it.animatedValue as Float
                eyeOpen = from[0] + (to[0] - from[0]) * k
                eyeSize = from[1] + (to[1] - from[1]) * k
                gazeY = from[2] + (to[2] - from[2]) * k
                smile = from[3] + (to[3] - from[3]) * k
                listenWaves = from[4] + (to[4] - from[4]) * k
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) * 0.36f * (1f + 0.02f * breath)
        if (r <= 0f) return

        // 说话：嘴随时间开合 —— 一个 4 秒循环里正好 6 次（1.5 次 / 秒），循环接缝处不跳
        mouthOpen = if (state == State.SPEAKING) {
            (0.5f + 0.5f * sin(talkPhase * 6 * 2 * Math.PI).toFloat()) * 0.22f
        } else {
            0f
        }

        // 在听：耳边两组声纹弧
        if (listenWaves > 0.01f) {
            wave.strokeWidth = r * 0.06f
            wave.alpha = (listenWaves * 255).toInt()
            for (i in 1..2) {
                val rr = r * (1.12f + 0.16f * i)
                rect.set(cx - rr, cy - rr, cx + rr, cy + rr)
                canvas.drawArc(rect, -25f, 50f, false, wave)
                canvas.drawArc(rect, 155f, 50f, false, wave)
            }
        }

        canvas.drawCircle(cx, cy, r, face)

        // 腮红
        canvas.drawCircle(cx - r * 0.52f, cy + r * 0.22f, r * 0.14f, cheek)
        canvas.drawCircle(cx + r * 0.52f, cy + r * 0.22f, r * 0.14f, cheek)

        // 眼睛：睁开的圆眼 ↔ 弯弯的笑眼
        val ex = r * 0.36f
        val ey = cy - r * 0.18f + gazeY * r * 0.06f
        val er = r * 0.11f * eyeSize
        for (sx in floatArrayOf(-1f, 1f)) {
            val x = cx + sx * ex
            if (eyeOpen > 0.05f) {
                ink.alpha = (eyeOpen * 255).toInt()
                canvas.drawCircle(x, ey, er, ink)
                // 高光；在想时往上挪一点，像在往上看
                ink.alpha = 255
                face.alpha = (eyeOpen * 230).toInt()
                canvas.drawCircle(x + er * 0.3f, ey - er * (0.35f - gazeY * 0.25f), er * 0.32f, face)
                face.alpha = 255
            }
            if (eyeOpen < 0.95f) {
                stroke.strokeWidth = r * 0.06f
                stroke.alpha = ((1f - eyeOpen) * 255).toInt()
                rect.set(x - er * 1.1f, ey - er * 0.6f, x + er * 1.1f, ey + er * 1.4f)
                canvas.drawArc(rect, 200f, 140f, false, stroke)
                stroke.alpha = 255
            }
        }

        // 嘴：一条上扬的弧；说话时变成张开的椭圆
        val mw = r * 0.42f
        val my = cy + r * 0.38f
        if (mouthOpen > 0.01f) {
            rect.set(cx - mw * 0.45f, my - r * mouthOpen * 0.5f, cx + mw * 0.45f, my + r * mouthOpen)
            canvas.drawOval(rect, ink)
        } else {
            stroke.strokeWidth = r * 0.065f
            path.reset()
            path.moveTo(cx - mw / 2, my)
            path.quadTo(cx, my + r * 0.28f * smile, cx + mw / 2, my)
            canvas.drawPath(path, stroke)
        }
    }

    companion object {
        /** 形象下面那一行小字（给家属 / 护工看；病人看脸就够了）。 */
        fun label(s: State): String = when (s) {
            State.IDLE -> "我在这儿"
            State.SPEAKING -> "在跟您说话"
            State.LISTENING -> "在听您"
            State.THINKING -> "我想一想"
            State.HAPPY -> "好的"
        }
    }
}
