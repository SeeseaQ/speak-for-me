package com.speakforme.app.care

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.speakforme.app.CareActivity
import com.speakforme.app.R
import com.speakforme.app.core.CarePlan
import com.speakforme.app.core.MedLog
import com.speakforme.app.core.MedPlan

/**
 * 护理提醒的通知出口。
 *
 * ★ 为什么必须走**系统通知**，而不是弹在 App 界面上：
 *   ① 提醒的接收者是**家属 / 护工，不是病人**。翻身是家属要做的动作。
 *      把它显示在病人屏上，会污染这个产品最硬的一条设计原则 ——
 *      **病人屏只放问句**（见 MainActivity 文件头）。
 *   ② 床边那台手机是**放在屋里、界面一直停在提问页**的。
 *      家属在厨房、在另一间屋，唯一能触达他的就是通知栏 + 提示音。
 *
 * 两个通道分开，因为它们的"该不该吵醒人"不一样：
 *   · [CHANNEL_DUE]  定时任务逾期  → 默认优先级，会响，但是预期之内的事
 *   · [CHANNEL_LINK] 病人说了什么  → 高优先级，"可能正在出事"那几条要能立刻被看到
 */
object CareNotifier {

    private const val CHANNEL_DUE = "care_due"
    private const val CHANNEL_LINK = "care_link"

    private const val ID_DUE = 2001
    private const val ID_LINK = 2002

    // ------------------------------------------------------------------ 通道

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = ctx.getSystemService(NotificationManager::class.java) ?: return

        if (mgr.getNotificationChannel(CHANNEL_DUE) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_DUE,
                    "护理任务提醒",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "该翻身了、该查皮肤了"
                    setShowBadge(true)
                }
            )
        }

        if (mgr.getNotificationChannel(CHANNEL_LINK) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_LINK,
                    "他说的话转成护理动作",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "病人说了什么，顺手该做什么"
                    setShowBadge(true)
                }
            )
        }
    }

    private fun openCare(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, CareActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun post(ctx: Context, id: Int, n: Notification) {
        try {
            ctx.getSystemService(NotificationManager::class.java)?.notify(id, n)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 定时任务

    /** 定时任务逾期：合并成一条通知，不做成每任务一条 —— 通知栏塞满等于没有通知。 */
    fun notifyDue(ctx: Context, due: List<CarePlan.DueTask>, elderName: String) {
        if (due.isEmpty()) return
        ensureChannels(ctx)

        val top = due.first()
        val title = if (due.size == 1) {
            "该给${elderName.ifBlank { "老人" }}${top.task.title}了"
        } else {
            "该给${elderName.ifBlank { "老人" }}${top.task.title}了（还有 ${due.size - 1} 项）"
        }

        val body = buildString {
            append(top.task.title).append("　超时 ").append(CarePlan.humanOverdue(top.overdueMinutes))
            if (due.size > 1) {
                append("　·　")
                append(due.drop(1).joinToString("、") { it.task.title })
            }
        }

        val n = NotificationCompat.Builder(ctx, CHANNEL_DUE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(top.task.detail))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(openCare(ctx))
            .build()

        post(ctx, ID_DUE, n)
    }

    /** 任务做完了，把提醒撤掉。 */
    fun cancelDue(ctx: Context) {
        try {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_DUE)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 到点该记的药

    private const val ID_MED = 2003

    /**
     * 到了服药时刻、还没人记的那几格。
     *
     * ★ 为什么**单开一条通知**，不并进 [notifyDue]：
     *   两者是不同的动作（翻身是一件事，吃药是另一件事）。合起来写，标题会变成
     *   「该给老人翻身、吃药、拍背了（还有 2 项）」—— 一句话里三个动作，
     *   家属读完还是不知道先做哪个。分开之后，每一条都能带自己的说明。
     *
     * ⚠️ 措辞红线（和护理页一致）：**只说「记」，不说「该吃药了」。**
     *    设备能知道的只有「家属记了没」，不知道他到底吃没吃。
     *    「该吃早上的药了」听上去是医嘱 —— 那是我们没资格下的东西。
     *    所以标题永远是「该记一下……的药了」。
     */
    fun notifyMed(ctx: Context, due: List<MedPlan.DueDose>, elderName: String) {
        if (due.isEmpty()) return
        ensureChannels(ctx)

        val who = elderName.ifBlank { "老人" }
        val top = due.first()
        val title = if (due.size == 1) {
            "该记一下${who}的药了"
        } else {
            "该记一下${who}的药了（还有 ${due.size - 1} 格）"
        }

        val body = buildString {
            append(MedLog.label(top.med, top.slot))
            append("　该 ").append(MedPlan.humanClock(top.at))
            append("　超时 ").append(CarePlan.humanOverdue(top.lateMinutes))
            if (due.size > 1) {
                append("　·　")
                append(due.drop(1).joinToString("、") { MedLog.label(it.med, it.slot) })
            }
        }

        val n = NotificationCompat.Builder(ctx, CHANNEL_DUE)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    body + "\n\n记「吃过了」或「没吃」都算记下来，点错了也能改。" +
                        "这里只是记账 —— 吃什么、吃多少，都按医生的处方来。"
                )
            )
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(openCare(ctx))
            .build()

        post(ctx, ID_MED, n)
    }

    /** 药都记完了，把提醒撤掉。 */
    fun cancelMed(ctx: Context) {
        try {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_MED)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 表达联动

    /**
     * 病人说了某件事，而它对应一个护理动作。
     *
     * 措辞刻意**只说该做什么，不下任何结论** —— 设备没有资格判断病情，
     * 它只是把"他说的话"翻译成"一个动作"。
     */
    fun notifyLink(ctx: Context, needLabel: String, note: String, urgent: Boolean) {
        ensureChannels(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_LINK)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(if (urgent) "⚠️ 他说了「$needLabel」" else "他说了「$needLabel」")
            .setContentText(note)
            .setStyle(NotificationCompat.BigTextStyle().bigText(note))
            .setPriority(
                if (urgent) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT
            )
            .setAutoCancel(true)
            .setContentIntent(openCare(ctx))
            .build()
        post(ctx, ID_LINK, n)
    }
}
