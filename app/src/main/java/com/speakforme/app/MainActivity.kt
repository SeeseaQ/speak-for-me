package com.speakforme.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.speakforme.app.audio.Speaker
import com.speakforme.app.audio.VoiceAnswer
import com.speakforme.app.audio.WavRecorder
import com.speakforme.app.care.CareNotifier
import com.speakforme.app.care.CareStore
import com.speakforme.app.cloud.Bailian
import com.speakforme.app.cloud.Refiner
import com.speakforme.app.core.Answer
import com.speakforme.app.core.AnswerJudge
import com.speakforme.app.core.CareEvent
import com.speakforme.app.core.CarePlan
import com.speakforme.app.core.ConvergenceEngine
import com.speakforme.app.core.FaceGesture
import com.speakforme.app.core.GestureAnswer
import com.speakforme.app.core.Need
import com.speakforme.app.core.Question
import com.speakforme.app.core.QuestionBank
import com.speakforme.app.core.Report
import com.speakforme.app.core.Turn
import com.speakforme.app.databinding.ActivityMainBinding
import com.speakforme.app.face.FaceChannel
import com.speakforme.app.ui.AvatarView
import com.speakforme.app.service.BedsideService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 床边端主界面 —— 产品本体。
 *
 * 交互设计目标是**多条回答通道并列，哪条能用用哪条**：
 *   ① **按屏幕上的三个大键** —— 手还能动的人走这条，它同时是没网 / 没 Key / 识别失败时的底线通道
 *   ② **应一声** —— 脑卒中后失语的人多数仍能发出「嗯」这类非言语声音，见 [VoiceAnswer]
 *   ③ **点头 / 眨眼** —— 手不能动、也发不出声的人走这条，见 [FaceChannel]
 *   三条**同时在跑**，谁先到算谁的；按键永远优先，也永远关不掉（见 [InputMode]）。
 *
 * ★ 为什么只做这三条，不做接触式开关（捏手、咬开关那种）：
 *   那些都要**专用外设**，而我们的设备就是家里那台闲置旧手机（见 minSdk 24 那条注释）。
 *   这三条里，按键要触摸屏、声音要麦克风、面部要前置摄像头 —— 一台千元机全都有。
 *   ⇒ 通道的选择标准不是「能识别多少种动作」，是「**不用再买任何东西**」。
 *
 * 三条从护理常识来的硬约束，写死在流程里：
 *   ① **不催**。到点只把提示文字软下来（「不着急，我等着…」），不响铃、不重播、不倒计时。
 *   ② **沉默 ≠ 否认**。超时记成 UNKNOWN，不更新信念；「没听清」也不算一次问答。
 *   ③ **不许诊断**。结论只说「他想做什么」，云端润色和兜底提示都被提示词约束过（见 Refiner）。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        /** 常驻服务用它判断界面在不在前台。 */
        @Volatile
        var isVisible: Boolean = false

        private const val REQ_PERMS = 1001
        private const val UTT_HINT = "hint"

        /** 「设置」要按住多久才进。系统默认长按只有 0.5 秒，老人手搭在屏幕上就可能触发。 */
        private const val SETTINGS_HOLD_MS = 2000L
    }

    private enum class Phase { ASKING, RESULT }

    private lateinit var b: ActivityMainBinding
    private lateinit var speaker: Speaker
    private lateinit var voice: VoiceAnswer

    /**
     * 面部通道（点头 / 摇头 / 眨眼）。
     *
     * ★ 为什么是可空而不是 lateinit：
     *   它**随时可能用不了** —— 没权限、摄像头被别的应用占着、模型加载失败。
     *   lateinit 会逼着每处调用先判断"初始化过没有"，而这个类想表达的
     *   本来就不是"有没有这个对象"，是"**这条通道此刻通不通**"。
     *   用 `?.` 一路安全调用，正好和「按键永远兜底」这条不变式对得上。
     */
    private var face: FaceChannel? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var engine = ConvergenceEngine()
    private var current: Question? = null
    private var phase = Phase.ASKING

    /** 每次状态切换都 +1。所有延迟回调都拿它比对，过期的一律不执行。 */
    private var epoch = 0

    private var startedAt = 0L
    private var resultSentence = ""
    private var resultAudio: File? = null

    /** 结论页当前显示的需求。「这个不对」要拿它去排除；兜底页（叫人来看看）时为 null。 */
    private var resultNeedId: String? = null

    /**
     * 这一轮结论带出的**护理动作提示**（见 [CarePlan.linkFor]）。
     *
     * ⚠️ 只写进结论页的**详情区**（家属可展开、默认收起），**不进病人能看到的主区域** ——
     *    病人屏只放问句，这是整个设计里最不能破的一条。见 [CarePlan] 的文件头。
     */
    private var careNote: String = ""

    /** 上一问听到的原话（语音应答用）。显示在提示行里，让护工一眼看出识别对不对。 */
    private var lastHeard: String? = null

    /**
     * 上一问看到的动作（面部应答用），比如「点了点头」。
     *
     * ⚠️ 和 [lastHeard] **互斥** —— 设了一个就清掉另一个。
     *    两个都留着的话，提示行会冒出「听到「嗯」· 看到他点了点头」这种
     *    自相矛盾的话，而实际上只发生了一件事。
     */
    private var lastSaw: String? = null

    /** 面部通道用不了的提示只说一次 —— 每一问都弹一次会变成噪音。 */
    private var faceUnavailableNotified = false

    private var recorder: WavRecorder? = null
    private var askedPerms = false

    /** 上次申请权限时的输入档位。档位变了（比如从「只用按键」改成两条通道）要重新问一次麦克风。 */
    private var askedPermsFor: ChannelCapability? = null
    private var lockedByUs = false
    private var unlockedByUser = false

    /** 本次进程里会话开没开过。用来区分「首次引导回来」和「中途改方言回来」两种情形。 */
    private var sessionStarted = false

    /** 刚从方言选择页回来、且会话已经在跑 —— 见 [onResume]。 */
    private var replayAfterPick = false

    /** 离开这一页时正在等他回答 —— 回来要重念那一问（见 [onPause]）。 */
    private var askInterrupted = false

    /**
     * 通道选择页的返回。
     *
     * ★ 顺序很关键：**先问「他能怎么回答你」，再问「讲哪种话」**。
     *   理由是前者决定"这台设备以后怎么跟他对话"，是更根本的那个问题；
     *   而方言页最后一句「就是这种，开始用」正是收尾的那句话。
     *   反过来（先方言后通道）会让老人先听到一句普通话样本、以为要开始了，
     *   结果又被拦去回答第二个问题。
     *
     * 这一趟回来之后才开始第二问（方言）。真正开场要等方言也定完 ——
     * 见 [pickDialect] 里的 `sessionStarted`。
     */
    private val pickChannels = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // 无论他怎么退出来，[ChannelPickerActivity] 都已经把选择写盘了
        // （含"按返回键退出"这条路，见那一页的 onBackPressed）。
        b.root.post { openDialectPicker(onboarding = true) }
    }

    /**
     * 方言选择页的返回。
     *
     * ⚠️ **「确认」和「按返回键退出」走的是同一条路**：那一页在 `onPause` 里
     *    已经把当前高亮项存好了（默认普通话），所以这里不用看结果码，
     *    一律当作「已经定下来了」处理 —— 不会出现「选了但没生效」。
     */
    private val pickDialect = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshDialectBar()
        if (!sessionStarted) {
            // 首次引导：这一趟回来才真正开场。
            // （onCreate 里刻意**没有**提前 startSession —— 否则老人会在选择页背后
            //   先听到一句普通话，跟他刚选的方言对不上。）
            sessionStarted = true
            startSession()
            if (Config.lockTask) b.root.post { tryLockTask() }
        } else {
            replayAfterPick = true
        }
    }

    /** 身份选择页的返回：选了照护者 ⇒ 去照护者首页；选了床边 ⇒ 接着走原来的首启引导（通道 → 方言）。 */
    private val pickRole = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Config.role == Role.CAREGIVER) {
            // ⚠️ 照护者这条路**只走人、不起任何东西**。
            //    onCreate 里那句 `BedsideService.start()` 在首次打开时会因为
            //    `roleChosen == false` 而空跑（见 BedsideService.start() 的身份闸），
            //    所以这里既不需要补一句 stopService，也不该补 —— 它从来没起来过。
            startActivity(Intent(this, CaregiverActivity::class.java))
            finish()
            return@registerForActivityResult
        }
        // 选了「床边」：身份此刻才定下来，服务在这里真正起来
        BedsideService.start(this)
        when {
            !Config.channelsChosen -> pickChannels.launch(ChannelPickerActivity.intent(this))
            !Config.dialectChosen -> openDialectPicker(onboarding = true)
            else -> {
                sessionStarted = true
                startSession()
                if (Config.lockTask) b.root.post { tryLockTask() }
            }
        }
    }

    // ================================================================= 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ★ 2026-10-11 拆成两个模式：这台是家属 / 护工自己的手机 ⇒ 直接去照护者首页，
        //   床边那一套（常驻服务、麦克风、摄像头、屏幕固定）一样都不启动。
        if (Config.roleChosen && Config.role == Role.CAREGIVER) {
            startActivity(Intent(this, CaregiverActivity::class.java))
            finish()
            return
        }

        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 床边设备整夜开着，不能息屏
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        speaker = Speaker(this)
        voice = VoiceAnswer(this)
        // 无条件建：构造本身几乎不花东西（模型是第一次 startListening 才加载）。
        // 真源判断留给 armWaiters —— 那里读的是 Config.channels.face，
        // 家属在设置里改了通道之后不用重建 Activity 也能生效。
        face = FaceChannel(
            context = this,
            lifecycleOwner = this,
            onGesture = { g -> onFaceGesture(g) },
            onAvailabilityChanged = { ok, reason -> onFaceAvailability(ok, reason) },
        )
        bindClicks()
        // ⚠️ 这一句在**问身份之前**跑。第一次打开时 `Config.roleChosen` 还是 false，
        //    BedsideService.start() 自己那道身份闸会让它空跑 —— 这是有意的：
        //    真正起来是在身份选定之后（见 pickRole 回调）。
        //    ⇒ 别把这句挪到 `if (!Config.roleChosen)` 下面来「修」它，那样
        //      「非首次的床边用户」就永远起不来了（那条路不走 pickRole 回调）。
        BedsideService.start(this)

        // ⓪ 第一次打开：先问这台手机给谁用（病人床边 / 家属护工）。选了照护者就不往下走了
        if (!Config.roleChosen) {
            b.root.post { pickRole.launch(Intent(this, RolePickerActivity::class.java)) }
            return
        }

        // ★ 第一次装好打开：先让他把「这台设备讲哪种话」定下来，再开第一问。
        //   为什么非要先问不可：不问的话老人听到的是默认普通话，
        //   而他说了一辈子的那种话一句都没响过 —— 这个产品最核心的那件事就没发生。
        //   已经定过的（**包含「我就要普通话」这种明确选择**）直接开场，不再打扰。
        //
        // ★ 首次引导的完整顺序（2026-10-09 加通道那一步）：
        //     ① 「他能怎么回答你」（通道）→ ②「他平时说哪种话」（方言）→ ③ 开场
        //   ① 在前，因为它更根本：它决定这台设备**怎么跟他对话**；
        //   而 ② 的确认按钮「就是这种，开始用」天然就是收尾那句话。
        if (!Config.channelsChosen) {
            // 首次：从通道开始走完整条引导链
            b.root.post { pickChannels.launch(ChannelPickerActivity.intent(this)) }
            return
        }
        if (!Config.dialectChosen) {
            // 通道定过、方言还没定（比如从老版本升上来）：直接进方言那一问
            b.root.post { openDialectPicker(onboarding = true) }
            return
        }

        sessionStarted = true
        startSession()
        // 屏幕固定放在开场之后：引导阶段先别锁，免得他卡在选择页上出不去
        if (Config.lockTask) b.root.post { tryLockTask() }
    }

    override fun onResume() {
        super.onResume()
        isVisible = true
        speaker.refreshParams()
        refreshDialectBar()
        // 从设置页回来时参数可能改了，重播一次当前问题以生效
        if (phase == Phase.ASKING) current?.let { b.tvQuestion.text = it.text }
        // 刚在方言选择页换了一种话：把当前这一问用新声音重念一遍。
        // 不重念的话，改完回来「没反应」，人会以为没改成 —— 下一问才生效就太晚了。
        // 从别的页面回来时，那一问在离开时被打断了（见 onPause）—— 也重念一遍再等他答
        if (replayAfterPick || askInterrupted) {
            replayAfterPick = false
            askInterrupted = false
            repeatQuestion()
        }
        requestMissingPermissions()
    }

    override fun onPause() {
        super.onPause()
        isVisible = false
        // 界面不可见就别听了 —— 床边设备可能被家属拿起来，不该在没人看着时开着麦克风
        voice.cancel()
        // 摄像头同理，而且更该关：它比麦克风更有"被盯着"的感觉，也更费电
        face?.stopListening()
        // 🔴 也别再问了。2026-10-11 真机：进了「认识您」页，下面的主页面还在每 45 秒
        //    超时一次、记一个「没反应」、接着念下一问 ——「是不是身上难受」一直在背后响，
        //    还被「认识您」页的麦克风当成声音录进去。
        //    epoch++ 让所有在途的等待 / 念完回调作废；回来时由 onResume 重念这一问。
        if (phase == Phase.ASKING && current != null) askInterrupted = true
        epoch++
        speaker.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!::speaker.isInitialized) return // 照护者手机：onCreate 里直接转走了，什么都没建
        speaker.shutdown()
        voice.cancel()
        face?.release()
        recorder?.stop()
        scope.cancel()
    }

    // ================================================================= 界面

    private fun bindClicks() {
        b.btnYes.setOnClickListener { onAnswer(Answer.YES) }
        b.btnNo.setOnClickListener { onAnswer(Answer.NO) }
        b.btnRepeat.setOnClickListener { repeatQuestion() }
        b.btnSaid.setOnClickListener { onSaidTapped() }
        b.btnSend.setOnClickListener { shareResult() }
        b.btnAgain.setOnClickListener { startSession() }
        b.btnWrong.setOnClickListener { rejectResult() }
        b.btnDetail.setOnClickListener { setDetailShown(b.detailScroll.visibility != View.VISIBLE) }
        bindSettingsHold()
        // 「这台设备讲的是什么话」——常驻入口。
        // 病人在提问时确实可能误触到它；但代价只是弹出一个选择页（有「返回，不改了」），
        // 而「入口藏在设置页里」的代价是家属每次都要翻两层菜单、老人永远找不到。
        // 两害相权，选看得见。
        b.tvDialectBar.setOnClickListener { openDialectPicker(onboarding = false) }
        // 防误触：界面被屏幕固定锁住时，长按标题才能出去
        b.tvHeader.setOnLongClickListener {
            unlockedByUser = true
            try {
                stopLockTask()
            } catch (_: Throwable) {
            }
            toast("已解锁。长按后可以进设置或退出。")
            true
        }
        b.tvResultIcon.setOnLongClickListener {
            shareResult()
            true
        }
        // 结论页的 ✓ 换成了笑脸形象，长按分享的入口跟着挪过去
        b.avatarResult.setOnLongClickListener {
            shareResult()
            true
        }
    }

    private fun startSession() {
        epoch++
        engine = ConvergenceEngine()
        current = null
        resultSentence = ""
        resultAudio = null
        resultNeedId = null
        lastHeard = null
        lastSaw = null
        careNote = ""
        voice.cancel()
        face?.stopListening()
        phase = Phase.ASKING
        startedAt = System.currentTimeMillis()
        b.resultGroup.visibility = View.GONE
        b.askGroup.visibility = View.VISIBLE
        // 「他刚说了一句」属于语音通道。配置成只用按键时，它只会变成误触源，直接收起来。
        // 病人模式（2026-10-11）：「他刚说了一句」是家属在床边按的，不该摆在病人面前。
        // 它要做的事（他主动开口 → 听懂 → 往下问）第二步交给 Agent。
        b.btnSaid.visibility = View.GONE
        b.btnSaid.text = getString(R.string.btn_said)
        step()
    }

    private fun step() {
        when (val t = engine.next()) {
            is Turn.Ask -> showQuestion(t)
            is Turn.Done -> {
                resultNeedId = t.need.id
                onNeedConcluded(t.need, t.confidence)
                showResult(t.need.spoken, t.need.asReport(Config.elderName), t.confidence, t.asked)
            }
            is Turn.Fallback -> {
                onCouldNotAsk(t.reason)
                showFallback(t)
            }
        }
    }

    /**
     * ★ 病人说出一件事之后，顺手做两件后续动作。
     *
     * 这是「护理信息」那条线挂进主流程的**唯一入口** —— 挂在这里是因为
     * [Turn.Done] 是这个产品里"他成功表达了一件事"的唯一出口，多挂几个地方必然漏。
     *
     * 两件事：
     *   ① **记一笔**（本地文件，不联网、不要权限、不需要账号）
     *   ② 如果这件事对应一个护理动作，把提示写进家属区 + 推一条系统通知
     *      （翻身、查皮肤、看误吸……依据见 [CarePlan.links]）
     *
     * ⚠️ 都不能占病人屏。通知走通知栏，提示走结论页的详情区（默认收起）。
     */
    private fun onNeedConcluded(need: Need, confidence: Double) {
        val link = CarePlan.linkFor(need.id)
        careNote = link?.note ?: ""
        CareStore.append(
            this,
            CareEvent(
                ts = System.currentTimeMillis(),
                kind = CareEvent.KIND_NEED,
                ref = need.id,
                title = need.label,
                detail = careNote
            )
        )
        // 通知里带上把握度：他答得含糊的时候，家属看到的就是"可能"，不是"就是"
        if (link != null) {
            val note = if (confidence < 0.5) "（不太确定）$careNote" else careNote
            CareNotifier.notifyLink(this, need.label, note, link.urgent)
        }
    }

    /** 没问出来 —— 也要留痕：这件事发生过，而且需要有人过去看。 */
    private fun onCouldNotAsk(reason: String) {
        careNote = "没问出来（$reason）—— 直接过去看一眼，别猜。"
        CareStore.append(
            this,
            CareEvent(
                ts = System.currentTimeMillis(),
                kind = CareEvent.KIND_ALERT,
                ref = "fallback",
                title = "没问出来",
                detail = careNote
            )
        )
    }

    /**
     * 把护理提示接在详情文案后面。
     *
     * 详情会被重建两次（本地一次、云端润色回来一次），所以合并写成函数 ——
     * 两处各拼一遍，迟早有一处忘记加。
     */
    private fun withCareNote(text: String): String =
        if (careNote.isBlank()) text else text + "\n\n顺手做\n" + careNote

    private fun showQuestion(t: Turn.Ask) {
        val q = t.question
        current = q
        phase = Phase.ASKING
        b.resultGroup.visibility = View.GONE
        b.askGroup.visibility = View.VISIBLE

        b.tvIcon.text = q.group
        b.tvQuestion.text = q.text
        // 「第 N 问 · 已排除 M 种可能」不再显示在老人面前 —— 他看不懂，也是一种催促。
        // 问了几问、怎么答的，结论页的详情里都有（Report.build）。

        val e = ++epoch
        b.tvHint.text = hintText()
        setAvatar(AvatarView.State.SPEAKING)
        speaker.speak(q.text) {
            if (e == epoch && phase == Phase.ASKING) armWaiters(e, q)
        }
    }

    /**
     * 形象的状态 = 设备此刻在干什么。他不识字，也看得出是在说、在听还是在想。
     * 只在主线程调。
     */
    private fun setAvatar(s: AvatarView.State) {
        b.avatar.state = s
        b.tvAvatarState.text = AvatarView.label(s)
    }

    /**
     * 两级等待。都不是"催"：
     *   第一级只是把提示文字软下来；
     *   第二级才认定这次没答上来，且**不更新信念**（沉默不等于否认）。
     *
     * 同时开一条「听他应一声」的通道（[VoiceAnswer]）。它和下面的超时是并行的两条路，
     * 谁先到算谁的：语音判出来了就立刻作答，一直没动静就等超时。
     * 作答 / 换页 / 录手动语音时都会被 cancel —— 见 onAnswer、startSession、onSaidTapped。
     */
    private fun armWaiters(e: Int, q: Question) {
        b.tvHint.text = hintText()
        setAvatar(AvatarView.State.LISTENING)

        voice.listen { j -> if (e == epoch) onVoiceJudged(j) }
        // 面部通道与声音**并列**开着，谁先答算谁的 —— 跟声音与按键的关系完全一样。
        // ⚠️ 起不来就静默跳过：不弹框、不打断老人。这条通道可有可无，
        //    而"点不了头"这件事不该让正在等答案的人先处理一个错误提示。
        if (Config.channels.face) face?.startListening()

        b.tvHint.postDelayed({
            if (e != epoch || phase != Phase.ASKING) return@postDelayed
            b.tvHint.text = getString(R.string.waiting_soft)
        }, Config.waitSeconds * 1000L)

        b.tvHint.postDelayed({
            if (e != epoch || phase != Phase.ASKING) return@postDelayed
            engine.answer(q, Answer.UNKNOWN)
            step()
        }, maxOf(45_000L, Config.waitSeconds * 6000L))
    }

    private fun onAnswer(a: Answer) {
        val q = current ?: return
        if (phase != Phase.ASKING) return
        voice.cancel() // 已经有人作答了，别再听
        face?.stopListening() // 同上 —— 也别再看了
        epoch++ // 让所有等待回调失效
        setAvatar(AvatarView.State.THINKING)
        engine.answer(q, a)
        step()
    }

    /**
     * 老人应了一声，判定结果回来了（[AnswerJudge]）。
     *
     * 两种走法：
     *   · 是 / 不是 → 当作一次正常作答，**和按按钮完全同一条路径**（走 onAnswer）
     *   · 再说一遍   → 自动重播，且不消耗一次问答（引擎里 REPEAT 不更新信念）
     * 至于"说了别的话"，根本不会走到这里 —— VoiceAnswer 已经丢掉了。
     */
    private fun onVoiceJudged(j: AnswerJudge.Judgement) {
        if (phase != Phase.ASKING || current == null) return
        lastHeard = j.heard
        lastSaw = null // 二选一：这一轮他是靠声音答的

        if (j.answer == Answer.REPEAT) {
            b.tvHint.text = "他说「${j.heard}」，再说一遍"
            repeatQuestion()
            return
        }

        // 只有一声应答音时（嗯 / 哦）如实标出来：让护工知道这次偏"猜"，好复核。
        b.tvHint.text = if (j.confident) {
            "听到「${j.heard}」"
        } else {
            "听到一声「${j.heard}」，按「是」来"
        }
        onAnswer(j.answer)
    }

    /**
     * 他做了一个面部动作，判定层已经把它解成 是 / 不是（见 [GestureAnswer]）。
     *
     * ★ 和声音那条路**结构完全一样**：先照实说他是怎么做出来的，再当一次正常作答。
     *   走的是同一个 [onAnswer]，所以按键 / 声音 / 面部三条路对下游引擎完全等价 ——
     *   引擎不需要知道答案是从哪种通道来的。
     *
     * ⚠️ 照实说是为了复核。写「已收到」等于把唯一能核对的那条线索藏起来 ——
     *    家属就在床边，他一眼能看出「他是真点头了，还是设备看错了」。
     */
    private fun onFaceGesture(g: FaceGesture) {
        if (phase != Phase.ASKING || current == null) return
        val what = GestureAnswer.describe(g)
        lastSaw = what
        lastHeard = null // 二选一：这一轮他是靠动作答的
        b.tvHint.text = "看到他$what"
        onAnswer(GestureAnswer.of(g))
    }

    /**
     * 面部通道能不能用变了（[FaceChannel] 在起不来 / 中途被抢走时回调）。
     *
     * ⚠️ 两条纪律：
     *   ① **只提示一次** —— 每一问都弹一次会变成噪音。
     *   ② **只用 toast，绝不弹框** —— 它本来就是可有可无的第二路，
     *      起不来时按键和声音照常。为此打断正在等答案的老人是得不偿失的。
     */
    private fun onFaceAvailability(available: Boolean, reason: String?) {
        if (available) {
            faceUnavailableNotified = false
            return
        }
        if (faceUnavailableNotified) return
        faceUnavailableNotified = true
        toast("点头 / 眨眼这条通道这次用不了：${reason ?: "原因不明"}。按键和声音不受影响。")
    }

    /**
     * 提示行。把上一问听到的原话带上，护工一眼能看出识别对不对。
     *
     * ★ 只提示**现在真的走得通**的那条路：配置成只用按键、或者没填 Key（识别要上云）时，
     *   就别再说「应一声」了 —— 老人对着一条没反应的路使劲，比不提示更糟。
     *   ⚠️ 反过来也成立：**面部通道开着就必须提它**。否则提示行等于亲口否认了一条
     *      真的走得通的路，而只会点头的人会因此以为只能动手。
     */
    private fun hintText(): String {
        // 上一轮如果是靠动作答的，这句里就不必再提动作了 —— 前半句「看到他…」已经证明了它在用
        val withFace = Config.channels.face && lastSaw == null
        val base = getString(
            when {
                // 联网：听得懂他说的是什么词 —— 最好的情况
                Config.voiceUsable -> if (withFace) R.string.hint_answers_face else R.string.hint_answers
                // 没联网但还开着麦克风：本地只数得出"哼了几声"（见 VoicePulseDetector）。
                // ⚠️ 这里必须和「只用按键」区分开 —— 后者会让一个本来哼一声就能答的人
                //    以为只能用手，而这正是这条通道存在的意义。
                Config.pulseUsable -> if (withFace) R.string.hint_pulse_face else R.string.hint_pulse
                withFace -> R.string.hint_face
                else -> R.string.hint_touch_only
            }
        )
        // 二选一（见 lastSaw 的注释）：上一轮是哪一路答的，就只说那一路
        lastSaw?.let { return "看到他$it · $base" }
        return lastHeard?.let { "听到「$it」 · $base" } ?: base
    }

    private fun repeatQuestion() {
        val q = current ?: return
        if (phase != Phase.ASKING) return
        val e = ++epoch
        b.tvHint.text = hintText()
        setAvatar(AvatarView.State.SPEAKING)
        speaker.speak(q.text) {
            if (e == epoch && phase == Phase.ASKING) armWaiters(e, q)
        }
    }

    private fun showResult(spoken: String, report: String, confidence: Double, asked: Int) {
        phase = Phase.RESULT
        val e = ++epoch
        val seconds = ((System.currentTimeMillis() - startedAt) / 1000).toInt()

        showResultPage(canReject = true)
        b.tvResultIcon.text = "✓"
        b.avatarResult.state = AvatarView.State.HAPPY
        // 大字给老人确认用的是**第一人称**（他说得出口的话）
        b.tvResult.text = spoken
        resultSentence = report
        b.tvResultDetail.text = withCareNote(
            Report.build(
                conclusion = spoken + if (confidence < 0.5) "（不太确定）" else "",
                confidence = confidence,
                asked = asked,
                seconds = seconds,
                trace = engine.trajectory
            )
        )

        // 念给他听：先用本地缓存 / 系统 TTS 顶上，别让老人等网络
        speaker.speak(spoken)

        if (!Config.cloudEnabled) return
        scope.launch {
            val dialog = Report.dialog(engine.trajectory)
            val polished = withContext(Dispatchers.IO) { Refiner.polish(report, confidence, dialog) }
            if (e != epoch) return@launch
            if (polished != null) resultSentence = polished

            b.tvResultDetail.text = withCareNote(
                Report.build(
                    conclusion = spoken + if (confidence < 0.5) "（不太确定）" else "",
                    confidence = confidence,
                    asked = asked,
                    seconds = seconds,
                    trace = engine.trajectory,
                    polished = resultSentence,
                    note = if (polished == null) "（云端润色没成功，这句是本地模板生成的）" else null
                )
            )

            // 顺手把要发出去的那句合成本地语音，这样断网也能重播
            val bytes = withContext(Dispatchers.IO) { Bailian.tts(resultSentence) }
            if (e == epoch && bytes != null) {
                resultAudio = com.speakforme.app.audio.AudioCache.put(this@MainActivity, resultSentence, bytes)
            }
        }
    }

    private fun showFallback(t: Turn.Fallback) {
        phase = Phase.RESULT
        val e = ++epoch
        val seconds = ((System.currentTimeMillis() - startedAt) / 1000).toInt()

        resultNeedId = null
        showResultPage(canReject = false)
        b.tvResultIcon.text = "？"
        // 没问出来：不笑（那会像在笑他），也不皱眉（那会像在怪他）—— 安静地「想一想」，然后去叫人
        b.avatarResult.state = AvatarView.State.THINKING
        b.tvResult.text = getString(R.string.fallback_note)
        resultSentence = "老人这边说不清楚，麻烦过去看一眼。"
        b.tvResultDetail.text = withCareNote(
            Report.build(
                conclusion = "没能问出来（${t.reason}）",
                confidence = t.confidence,
                asked = t.asked,
                seconds = seconds,
                trace = engine.trajectory
            )
        )

        speaker.speak(QuestionBank.FALLBACK_SPOKEN)

        if (!Config.cloudEnabled) {
            b.tvResultDetail.append("\n\n（没配 API Key，没法让云端给观察提示）")
            return
        }
        scope.launch {
            val tip = withContext(Dispatchers.IO) {
                Refiner.triage(Report.dialog(engine.trajectory), seconds)
            }
            if (e != epoch) return@launch
            b.tvResultDetail.text = withCareNote(
                Report.build(
                    conclusion = "没能问出来（${t.reason}）",
                    confidence = t.confidence,
                    asked = t.asked,
                    seconds = seconds,
                    trace = engine.trajectory,
                    note = tip ?: "（云端观察提示没成功。请直接过去看一眼。）"
                )
            )
        }
    }

    /**
     * 切到结论页。详情默认收起（给家人看的那一大段字不该占老人面前最大的面积）。
     * [canReject] = 有具体结论可否定时才显示「这个不对」；「叫人来看看」那页没有可否定的东西。
     */
    private fun showResultPage(canReject: Boolean) {
        b.askGroup.visibility = View.GONE
        b.resultGroup.visibility = View.VISIBLE
        setDetailShown(false)
        b.btnWrong.visibility = if (canReject) View.VISIBLE else View.GONE
        val who = Config.childName.ifBlank { getString(R.string.btn_send_default) }
        b.btnSend.text = getString(R.string.btn_send_fmt, who)
    }

    private fun setDetailShown(shown: Boolean) {
        b.detailScroll.visibility = if (shown) View.VISIBLE else View.GONE
        b.btnDetail.setText(if (shown) R.string.btn_detail_hide else R.string.btn_detail_show)
    }

    /**
     * 「这个不对」：排除这个结论，**接着问**（前面的回答都还算数），而不是从头再来。
     * 引擎会先把下一个候选问出来确认，不会连着猜两次（见 ConvergenceEngine.reject）。
     */
    private fun rejectResult() {
        val id = resultNeedId ?: return
        if (phase != Phase.RESULT) return
        resultNeedId = null
        resultSentence = ""
        resultAudio = null
        engine.reject(id)
        step()
    }

    // ================================================================= 「他刚说了一句」

    private fun onSaidTapped() {
        // 手动录音和自动听应答会抢麦克风，先让自动那条让开
        voice.cancel()
        val rec = recorder
        if (rec == null || !rec.isRecording) {
            if (!hasMic()) {
                requestMissingPermissions(true)
                toast("要先允许录音权限")
                return
            }
            val f = File(cacheDir, "said.wav")
            val r = WavRecorder(f)
            if (!r.start()) {
                toast("麦克风起不来，换个设备或检查是否被别的应用占用")
                return
            }
            recorder = r
            b.btnSaid.text = "在听…  再点一下结束"
            return
        }

        // 第二次点：收工
        recorder = null
        b.btnSaid.text = "正在认…"
        val file = rec.stop()
        if (file == null) {
            b.btnSaid.text = getString(R.string.btn_said)
            toast("没听到声音")
            return
        }
        if (!Config.cloudEnabled) {
            b.btnSaid.text = getString(R.string.btn_said)
            toast("方言识别要联网（现在是纯本地模式）")
            return
        }

        scope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    Bailian.asr(file.readBytes())
                } catch (_: Throwable) {
                    null
                }
            }
            b.btnSaid.text = getString(R.string.btn_said)
            if (text.isNullOrBlank()) {
                toast("没听清")
                return@launch
            }
            val hits = QuestionBank.matchBySpeech(text)
            if (hits.isEmpty()) {
                toast("听到「$text」，但没对上任何一个需求")
                return@launch
            }
            engine.boost(hits.map { it.id })
            toast("听到「$text」→ 往「${hits.first().label}」问")
            if (phase == Phase.ASKING) step() else startSession()
        }
    }

    // ================================================================= 送达

    /**
     * 把结论发出去。
     *
     * ⚠️ 一个必须说清楚的现实限制：**第三方应用不能直接往微信里发"语音条"**，
     *    微信没有开放这个接口。所以这里发的是「文字 + 语音文件」。
     *    文案里如果写成"发一条微信语音"，严格说是过度承诺 —— 见 README 的口径提醒。
     */
    private fun shareResult() {
        val text = resultSentence.ifBlank { "老人这边有点事要说，麻烦看一下。" }
        val send = Intent(Intent.ACTION_SEND)
        val audio = resultAudio
        try {
            if (audio != null && audio.exists()) {
                val uri = FileProvider.getUriForFile(this, "$packageName.files", audio)
                send.type = "audio/*"
                send.putExtra(Intent.EXTRA_STREAM, uri)
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                send.type = "text/plain"
            }
            send.putExtra(Intent.EXTRA_TEXT, text)
            send.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.app_name))
            startActivity(Intent.createChooser(send, "发给谁"))
        } catch (t: Throwable) {
            toast("没有可用的分享目标，先复制这句话：$text")
        }
    }

    // ================================================================= 杂项

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    /**
     * 「设置」要**按住 2 秒**才进。
     *
     * 它是给家属的，对老人是误触区：点进去是一屏他看不懂、也不知道怎么退出的表单。
     * 删掉不行（家属要用），所以改成「随手碰一下不算数」。轻点只弹一行字告诉家属怎么进。
     * （系统 setOnLongClickListener 只有约 0.5 秒、不能调，所以自己数时间；松手时照样 performClick。）
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun bindSettingsHold() {
        var entered = false
        val enter = Runnable {
            entered = true
            openSettings()
        }
        b.btnSettings.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    entered = false
                    v.isPressed = true
                    v.postDelayed(enter, SETTINGS_HOLD_MS)
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    v.removeCallbacks(enter)
                    // 没按够 2 秒就松手：告诉家属怎么进
                    if (!entered) toast(getString(R.string.settings_hold_hint))
                    v.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    v.removeCallbacks(enter)
                }
            }
            true
        }
    }

    /** 打开方言选择页。[onboarding] 见 [DialectPickerActivity.intent]。 */
    private fun openDialectPicker(onboarding: Boolean) {
        pickDialect.launch(DialectPickerActivity.intent(this, onboarding))
    }

    /**
     * 刷新顶部那行「这台设备讲的是：四川话」。
     *
     * 放在 [onResume] 而不是只在 onCreate 刷一次：家属从选择页或设置页回来，
     * 这一行必须**立刻**反映真实状态 —— 它既是状态显示又是可点的入口，
     * 显示错了比不显示更糟（会让人以为方言没生效）。
     */
    private fun refreshDialectBar() {
        val name = Config.dialect.ifBlank { getString(R.string.dialect_plain) }
        b.tvDialectBar.text = getString(R.string.dialect_bar_fmt, Config.dialectDisplay(name))
        // 病人模式（2026-10-11）：换方言是家属的事，入口在设置页（长按 2 秒）。病人屏上不留
        b.tvDialectBar.visibility = View.GONE
    }

    private fun tryLockTask() {
        if (unlockedByUser) return
        try {
            startLockTask()
            lockedByUs = true
        } catch (_: Throwable) {
            // 有些 ROM 要先在系统设置里打开「屏幕固定」，失败不影响使用
        }
    }

    private fun hasMic(): Boolean = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    private fun hasCamera(): Boolean = ContextCompat.checkSelfPermission(
        this, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    private fun requestMissingPermissions(force: Boolean = false) {
        // 档位变了就再问一次：用户刚在设置里给这台设备开了语音通道，权限得跟上
        // ⚠️ 这里比对的是 `channels`（真源）而不是 `inputMode`（兼容字段）——
        //    两个字段描述同一件事，但 channels 能表达"三路任意组合"。
        //    用 inputMode 的话，从"按键+语音"改成"按键+语音+面部"时它没变，权限就不会补问。
        if (askedPerms && !force && askedPermsFor == Config.channels) return
        askedPerms = true
        askedPermsFor = Config.channels
        val want = ArrayList<String>()
        // ★ 只用按键的档位不申请麦克风 —— 给说不出话的人装，却弹一个录音权限，是错的
        if (Config.channels.voice && !hasMic()) want.add(Manifest.permission.RECORD_AUDIO)
        // 面部通道要摄像头。同样只在勾了它的时候才要 —— 不勾就不弹无关的权限。
        // ⚠️ 顺序上排在录音后面：摄像头比麦克风更敏感，家属看到两个一起弹时，
        //    至少"录音"这条他刚才在通道页上见过（见 ChannelPickerActivity 的说明）。
        if (Config.channels.face && !hasCamera()) want.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notify = "android.permission.POST_NOTIFICATIONS"
            if (ContextCompat.checkSelfPermission(this, notify) != PackageManager.PERMISSION_GRANTED) {
                want.add(notify)
            }
        }
        if (want.isEmpty()) return
        try {
            ActivityCompat.requestPermissions(this, want.toTypedArray(), REQ_PERMS)
        } catch (_: Throwable) {
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
