package com.speakforme.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.speakforme.app.Config
import com.speakforme.app.MainActivity
import com.speakforme.app.R
import com.speakforme.app.Role
import com.speakforme.app.care.CareNotifier
import com.speakforme.app.care.CareStore
import com.speakforme.app.care.MedStore
import com.speakforme.app.core.CareEvent
import com.speakforme.app.core.CareLog
import com.speakforme.app.core.CarePlan
import com.speakforme.app.core.MedLog
import com.speakforme.app.core.MedPlan
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 床边值守服务。
 *
 * 它存在的理由只有一条：**在场这件事不能交给会走开的人，要交给不会走开的东西。**
 * 护工一个人管 8–12 床、整天在走；床边这台设备必须一直在。
 *
 * 具体只做三件事：
 *   ① 挂着一条常驻通知 —— 让系统知道这个进程不是可以随便回收的缓存
 *   ② START_STICKY —— 被系统内存回收之后自己回来
 *   ③ 开机自启（配合 BootReceiver）—— 停电重启是农村场景的常态，不该需要人重新点开
 *
 * ⚠️ 它**不**做「自己把界面弹到前台」。Android 10 起禁止后台服务启动 Activity，
 *    硬做会被系统静默拦掉，反而让人以为功能生效了。正确做法是把常驻通知点一下就能打开。
 */
class BedsideService : Service() {

    companion object {
        private const val CHANNEL_ID = "bedside"
        private const val NOTIFY_ID = 1001
        const val EXTRA_STATUS = "status"

        /** 护理检查的间隔（秒）。翻身最小间隔是 2 小时，5 分钟看一次足够，也不费电。 */
        private const val TICK_SECONDS = 300L

        /**
         * 同一条任务重复提醒的最小间隔（毫秒）。
         * 40 分钟 —— 提醒了还是没人做，再响一次；但不能每 5 分钟响一次。
         */
        private const val REPEAT_MS = 40L * 60_000L

        fun start(ctx: Context, status: String? = null) {
            // ★ 身份闸 —— 床边值守只属于「病人床边」这台手机。
            //
            // 🔴 它放在这里（唯一的入口），而不是让每个调用点自己记得判断。
            //    理由是踩过的：2026-10-11 实测漏了两处 ——
            //      ① 首次打开时 MainActivity 先起服务、之后才问身份，
            //         用户选了「照护者」却没有谁去停它（全工程 stopService 只有一处）；
            //      ② BootReceiver 只看 watchMode、不看身份，
            //         照护者手机重启后又把床边值守拽起来。
            //    两处的结果一样：照护者手机上挂一条「床边设备一直在值守」，
            //    数小时后还会发出**带提示音**的护理提醒。
            //    靠在调用点各记一次，就一定会有第三次 —— 闸门收在这一处。
            //
            // ⚠️ `roleChosen` 也必须查：首次打开时 `Config.role` 的默认值就是 BEDSIDE，
            //    只查 role 会在「还没问过身份」的时候就把服务起来，而用户可能选照护者。
            //    于是首次打开走到这里会空跑一次，真正起来是在身份选定之后（见 pickRole 回调）。
            if (!Config.roleChosen || Config.role != Role.BEDSIDE) return

            val i = Intent(ctx, BedsideService::class.java).apply {
                if (status != null) putExtra(EXTRA_STATUS, status)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            } catch (_: Throwable) {
                // 前台服务被系统限制时不要崩 —— 主界面自己还能用
            }
        }
    }

    private var lastStatus: String? = null

    /** 上一次为哪条任务发过提醒、什么时候发的。用来抑制重复提醒，见 [checkCareTasks]。 */
    private var lastNotifiedRef: String? = null
    private var lastNotifiedAt = 0L

    /**
     * 用药那一路的重复抑制，**和任务那一路分开记**。
     *
     * ⚠️ 合成一个字段会出错：用药的键是「药 : 时段」，任务的键是「turn / skin」，
     *    两者各自轮换时会把对方的抑制状态冲掉 —— 结果就是该响的没响，或者连着响两次。
     *    两条互不相干的提醒流，就该有两个互不相干的游标。
     */
    private var lastMedKey: String? = null
    private var lastMedAt = 0L

    /**
     * 护理检查的时钟。
     * ⚠️ 用后台线程而不是主线程 Handler：读记录是磁盘 IO，
     *    而这个服务本身是在前台跑着的，卡它一下就是卡住整个应用的通知。
     */
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "care-tick").apply { isDaemon = true }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        goForeground()
        startCareTicker()
    }

    override fun onDestroy() {
        try {
            scheduler.shutdownNow()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra(EXTRA_STATUS)?.let { lastStatus = it }
        goForeground()
        return START_STICKY
    }

    private fun goForeground() {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val text = lastStatus ?: if (Config.cloudEnabled) {
            "有网时上云，断网也能用"
        } else {
            "纯本地模式（没填 API Key）"
        }

        val n: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(getString(R.string.notify_title))
            .setContentText(text)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .build()

        try {
            startForeground(NOTIFY_ID, n)
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 护理提醒

    /**
     * 护理提醒的定时检查。
     *
     * ★ 为什么放在这个服务里，而不是在界面里挂一个 Handler：
     *   界面的生命周期跟着人走 —— 家属切到别的应用、屏幕一关，Handler 就没了。
     *   而"该翻身了"这件事必须**不管界面在不在**都成立。
     *   常驻服务本来就是为了这个而存在的（见类注释）。
     */
    private fun startCareTicker() {
        try {
            scheduler.scheduleWithFixedDelay(
                { runCatching { checkCare() } },
                TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS
            )
        } catch (_: Throwable) {
        }
    }

    /**
     * 看一遍有没有逾期的事，有就发通知。
     *
     * 三道闸，每一道都是被真实场景逼出来的：
     *   ① [Config.careRemind] 关了就不发 —— 提醒关不掉，人就会把通知权限整个关掉
     *   ② 从 [CareStore.baseline] 起算 —— 第一次装上不能立刻喊"你两小时没翻身了"，
     *      那是假警报，而假警报的代价是**再也不信这个提醒**
     *   ③ 同一条 [REPEAT_MS] 内只响一次 —— 每 5 分钟响一次的话，
     *      人会在半小时内关掉通知权限，这个功能就等于从来没存在过
     *
     * ★ 分两路走（护理任务 / 用药），因为它们是**两种不同的动作**，
     *   而且"什么时候不该再催"的规则不一样：护理任务逾期多久都要催，
     *   用药过了窗口就不再响（见 [MedPlan.WINDOW_MINUTES]）—— 早上那顿药
     *   到下午四点才响，得到的不是行动是厌烦。
     */
    private fun checkCare() {
        if (!Config.careRemind) return
        val app = applicationContext
        // 记录只读一次，两路共用 —— 这个函数每 5 分钟跑一次，别读两遍磁盘
        val events = CareStore.readAll(app)
        val baseline = CareStore.baseline(app)
        val now = System.currentTimeMillis()

        checkCareTasks(app, events, baseline, now)
        checkMeds(app, events, baseline, now)
    }

    private fun checkCareTasks(
        app: Context,
        events: List<CareEvent>,
        baseline: Long,
        now: Long
    ) {
        val lastDone = CareLog.lastDone(events)
        val overdue = CarePlan.overdueOnly(now, lastDone, baseline)

        if (overdue.isEmpty()) {
            lastNotifiedRef = null
            CareNotifier.cancelDue(app)
            return
        }

        val top = overdue.first()
        if (top.task.id == lastNotifiedRef && now - lastNotifiedAt < REPEAT_MS) return
        lastNotifiedRef = top.task.id
        lastNotifiedAt = now
        CareNotifier.notifyDue(app, overdue, Config.elderName)
    }

    /**
     * 用药这一路：到点了、还没人记的那几格。
     *
     * ★ 药单为空时**主动撤掉提醒**（而不是什么都不做）：
     *   家属可能刚把药单清了（换人 / 重新开始）。这时候通知栏里挂着一条
     *   「该记一下老人的药了」，点进去却什么都没有 —— 那比不提醒更糟。
     *   撤掉一次是无害的，留下一条点不到东西的通知是有害的。
     */
    private fun checkMeds(
        app: Context,
        events: List<CareEvent>,
        baseline: Long,
        now: Long
    ) {
        val plan = MedStore.load(app)
        if (MedPlan.isEmpty(plan)) {
            lastMedKey = null
            CareNotifier.cancelMed(app)
            return
        }

        val handled = MedLog.handledToday(events, now)
        val due = MedPlan.dueDoses(now, plan, handled.keys, baseline)

        if (due.isEmpty()) {
            lastMedKey = null
            CareNotifier.cancelMed(app)
            return
        }

        val top = due.first()
        // ⚠️ 还没到窗口上限的格子会一直留在 due 里，光靠"顶格是不是变了"挡不住反复响
        if (top.key == lastMedKey && now - lastMedAt < REPEAT_MS) return
        lastMedKey = top.key
        lastMedAt = now
        CareNotifier.notifyMed(app, due, Config.elderName)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notify_channel_name),
            NotificationManager.IMPORTANCE_LOW // 低优先级：不响铃、不弹窗，只静静挂在那儿
        ).apply {
            description = "床边设备一直在值守"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(ch)
    }
}

/** 开机自启：农村停电、老人误关机之后，不需要家里人再教一遍怎么打开。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Config.watchMode) return
        // ⚠️ 这里**不**重复判断身份：照护者手机不该起床边值守这件事，
        //    由 BedsideService.start() 自己那道闸拦（见那里的注释）。
        //    两处都写就是「两个字段描述同一件事」，迟早对不上。
        BedsideService.start(context)
    }
}
