package com.speakforme.app.core

import java.util.Calendar

/**
 * 护理任务表 —— 产品从「替病人说话」扩到「床边的护理中枢」的那一半。
 *
 * ★ 为什么这块值得做（三条都不是"顺手加的"）：
 *
 *   ① **它不依赖任何输入通道。** 病人一句话都说不了、手指也动不了，这张表照样成立。
 *      表达线有一条硬边界：病人不配合，产品就停摆。这一条把边界拆掉了 ——
 *      而这恰好是我们想覆盖的下一批人（卒中后认知障碍、痴呆中晚期、长期卧床）。
 *      ⚠️ 也因此：**给这批人加"眨眼 / 声音通道"是零增益的**，他们手指能动、也能发声。
 *
 *   ② **有官方依据，不是我们发明的。** 任务内容与间隔全部照抄官方护理规范
 *      （北京市卫健委、《中国医药报》，详见 DATA_EVIDENCE.md §9）。
 *      官方甚至明确要求家属"记录翻身时间、饮食量、伤口变化" ——
 *      我们要做的是把这件事自动化，而不是发明一套新的护理流程。
 *
 *   ③ **把"病人说的话"变成"护理动作"，这才是护城河。**
 *      单纯定时提醒没有壁垒（手机自带闹钟就是）。但
 *      「他说身上疼 ⇒ 提示去看皮肤，因为疼可能是压疮前兆」不是闹钟能做的。
 *      见 [links]。
 *
 * ⚠️ **一条硬约束：这张表永远不出现在病人屏上。**
 *    病人屏只放问句（见 MainActivity 的文件头）。护理任务是给家属 / 护工看的，
 *    放在病人面前既没用（他不识字、也做不了这个动作）又会挤掉问句。
 *    所以它只走**家属侧界面 + 系统通知**两条路。
 */
object CarePlan {

    // ------------------------------------------------------------------ 任务定义

    /**
     * 一条护理任务。
     *
     * [dayIntervalMinutes] = 0 表示**不定时**：它该不该做由「家属按需」或「病人说了什么」决定，
     * 不由钟表决定。给不定时的任务硬塞一个间隔，是把自己的假设当成护理规范。
     */
    data class CareTask(
        val id: String,
        val title: String,
        /** 一行做法说明。给家属看的，所以写"怎么做"而不是"为什么"。 */
        val detail: String,
        /** 白天间隔（分钟），0 = 不定时。 */
        val dayIntervalMinutes: Int,
        /** 夜间间隔（分钟），0 = 夜间沿用白天间隔。 */
        val nightIntervalMinutes: Int = 0,
        /** 要不要纳入定时提醒。不定时的任务不提醒。 */
        val scheduled: Boolean = true
    )

    const val TURN = "turn"
    const val SKIN = "skin"
    const val PAT = "pat"
    const val INTAKE = "intake"
    const val WATER = "water"
    const val MED = "med"
    const val TOILET = "toilet"
    const val POSITION = "position"
    const val OBSERVE = "observe"

    /**
     * 全部任务。**只有前两条是定时的**，因为只有它们的安全间隔是官方写死的。
     * 其余都是"按需"：给它们编一个间隔，等于替医生开医嘱。
     */
    val tasks: List<CareTask> = listOf(
        CareTask(
            id = TURN,
            title = "翻身",
            detail = "白天每 2 小时一次，夜间不超过 3 小时。" +
                "极度消瘦、或者皮肤已经出现「指压不变白」的红斑时，要加密到 1 小时甚至 30 分钟。",
            dayIntervalMinutes = 120,
            nightIntervalMinutes = 180
        ),
        CareTask(
            id = SKIN,
            title = "皮肤检查",
            detail = "早晚各一次，重点看尾骶、足跟、髋部这些骨突处。" +
                "局部发红超过 30 分钟不消退 = 压疮早期前兆；**已经发红的部位不要按摩、不要热敷**。",
            dayIntervalMinutes = 720
        ),
        CareTask(
            id = PAT,
            title = "拍背排痰",
            detail = "每次翻身后顺手做：空心掌由下往上叩击 5–10 分钟。" +
                "卧床者肺部感染风险高，这一条和翻身是连在一起做的。",
            dayIntervalMinutes = 0,
            scheduled = false
        ),
        CareTask(
            id = INTAKE,
            title = "进食",
            detail = "先坐起来、床头抬到 45° 以上再喂；一口 3–4 ml，糊状优先。" +
                "吃完保持半卧 30–60 分钟再放下 —— 立刻躺平容易反流误吸。",
            dayIntervalMinutes = 0,
            scheduled = false
        ),
        CareTask(
            id = WATER,
            title = "饮水",
            detail = "⚠️ **不要直接喂稀水。** 卧床的卒中患者常伴吞咽障碍，" +
                "稀薄液体是最容易被呛进肺里的那一类。先确认稠度、让人坐起来、小口给，" +
                "喝完听一下声音有没有变湿哑。",
            dayIntervalMinutes = 0,
            scheduled = false
        ),
        CareTask(
            id = MED,
            title = "用药",
            detail = "★ 这条在下面「今天的药」里单独记 —— 照处方填一次药单，到点会自动提醒。" +
                "中国卒中患者出院 3 个月后他汀持续率只有 37.85%（CNSR II），" +
                "也就是说近三分之二的人已经停了；而坚持服药的人，" +
                "全因死亡风险只有不坚持的 32%（HR 0.32）。" +
                "认知障碍的人最容易漏服和重复服 —— 喂完当场记一笔，别靠脑子记。" +
                "⚠️ 我们只记「吃了没」，不加药、不减药、不换药，也不写剂量。",
            dayIntervalMinutes = 0,
            scheduled = false
        ),
        CareTask(
            id = TOILET,
            title = "排泄与清洁",
            detail = "排完立刻清洁擦干。**潮湿是压疮的头号诱因**，也是尿路感染的来源。" +
                "擦完顺手看一眼皮肤褶皱处。",
            dayIntervalMinutes = 0,
            scheduled = false
        ),
        CareTask(
            id = POSITION,
            title = "体位调整",
            detail = "侧卧推荐 30° 倾斜（比 90° 侧卧好）；仰卧会把重量全压在尾骶上。" +
                "坐位一次不超过 30 分钟，尾骶部怕剪切力。",
            dayIntervalMinutes = 0,
            scheduled = false
        ),
        CareTask(
            id = OBSERVE,
            title = "过去看一眼",
            detail = "这条不是护理动作，是行动指令：设备这边说不清楚，人得过去。",
            dayIntervalMinutes = 0,
            scheduled = false
        )
    )

    val byId: Map<String, CareTask> = tasks.associateBy { it.id }

    fun task(id: String): CareTask? = byId[id]

    // ------------------------------------------------------------------ 表达联动

    /**
     * 病人说了某件事 → 顺手该做的护理动作。
     *
     * [note] 是**写给家属看的那一句**，会进本地记录，也会在需要时推成通知。
     * 写法上刻意只说"该做什么、要注意什么"，不做任何判断 ——
     * 诊断权在医生手里，我们只负责把他说的那句话，翻译成一个护理动作。
     */
    data class CareLink(
        val needId: String,
        val taskIds: List<String>,
        val note: String,
        /**
         * 需要**立刻有人过去**。只有"可能正在出事"的那几条才是 ——
         * 喘不上气可能是误吸、想吐可能呛、头晕可能跌倒。把普通需求也标成紧急，
         * 紧急就贬值了，真出事那一次没人当回事。
         */
        val urgent: Boolean = false
    )

    /**
     * 20 条需求 → 护理动作的完整映射。**这是这一层唯一有智力含量的部分。**
     *
     * 几条特意写进去的临床常识：
     *   · N02 身上疼 → **查皮肤**。卧床者说疼，第一嫌疑是压疮（《中国医药报》：72 小时内发生率 60%）
     *   · N09 喘不上气 → 不能当"喘"处理，**可能是误吸**（误吸性肺炎 30 天死亡率 21%–30%）
     *   · N03 想翻身 → 翻身 + 查皮肤 + 拍背，**三件连做**（官方护理规范就是这么排的）
     *   · N19 心里害怕 → 这一条没有护理动作，只有"陪他说话"。
     *     失语者抑郁发生率 62%–70%，情绪本身就是需要处理的临床问题。
     */
    val links: Map<String, CareLink> = listOf(
        CareLink(
            "N01", listOf(WATER, INTAKE),
            "他想喝水 —— 先确认吞咽情况：稀水最容易呛，改成稠一点的、坐起来、小口给。"
        ),
        CareLink(
            "N02", listOf(SKIN, POSITION),
            "他说身上疼 —— 疼可能是压疮的前兆。先去看皮肤：" +
                "尾骶、足跟、髋部这些骨突处有没有发红；已经发红的地方不要按摩、不要热敷。"
        ),
        CareLink(
            "N03", listOf(TURN, SKIN, PAT),
            "他要翻身 —— 翻完顺手做另外两件：看一遍皮肤、拍一次背。" +
                "官方护理规范就是把这三件连着排的。"
        ),
        CareLink(
            "N04", listOf(TOILET, SKIN),
            "他想上厕所 —— 排完及时清洁擦干。潮湿是压疮的头号诱因。"
        ),
        CareLink(
            "N05", emptyList(),
            "他说冷 —— 加被；同时摸一下额头：发热的人常常先是觉得冷。"
        ),
        CareLink(
            "N06", listOf(SKIN),
            "他说热 —— 减被通风；出汗会让皮肤更脆，先擦干再翻。"
        ),
        CareLink(
            "N07", listOf(INTAKE, POSITION),
            "他说饿了 —— 先坐起来（床头 45° 以上）再喂，一口 3–4 ml，糊状优先。"
        ),
        CareLink(
            "N08", listOf(POSITION, SKIN),
            "他想坐起来 —— 摇高床头后注意尾骶部的剪切力，坐位一次不超过 30 分钟。"
        ),
        CareLink(
            "N09", listOf(OBSERVE),
            "⚠️ 喘不上气要立刻过去看 —— 不要只当成「喘」。卧床者这可能是误吸，" +
                "而误吸性肺炎 30 天死亡率是 21%–30%。",
            urgent = true
        ),
        CareLink(
            "N10", listOf(OBSERVE),
            "⚠️ 立刻过去看 —— 先把头侧过去。呕吐物误吸的风险很高。",
            urgent = true
        ),
        CareLink(
            "N11", listOf(OBSERVE),
            "他说头晕 —— 别让他自己坐起来，防跌倒；顺手量个血压。",
            urgent = true
        ),
        CareLink(
            "N12", emptyList(),
            "他想见家里人 —— 打个视频，或者把照片放大给他看。"
        ),
        CareLink(
            "N13", listOf(OBSERVE),
            "他想打电话 —— 结论页那个呼叫键就能直接拨出去，不用再翻通讯录。"
        ),
        CareLink(
            "N14", listOf(SKIN),
            "他说身上痒 —— 看有没有皮疹或压红。别让他挠破：" +
                "卧床的人一旦破损，很难长好。"
        ),
        CareLink(
            "N15", listOf(POSITION, SKIN),
            "他说困了 —— 侧卧 30° 比仰卧安全，仰卧会把重量全压在尾骶上。"
        ),
        CareLink("N16", emptyList(), "嫌吵 —— 关掉电视或收音机，安静下来他也更容易答得上来。"),
        CareLink("N17", emptyList(), "想听点什么 —— 放一段他以前爱听的戏。"),
        CareLink(
            "N18", listOf(SKIN, TOILET),
            "他想擦一擦 —— 擦完重点看皮肤褶皱处，那里最容易烂。"
        ),
        CareLink(
            "N19", emptyList(),
            "他说害怕 —— 先陪他说会儿话。失语的人抑郁发生率 62%–70%，" +
                "情绪本身就是需要处理的问题，不是「哄一哄」。"
        ),
        CareLink(
            "N20", listOf(SKIN),
            "眼睛不舒服 —— 看有没有异物；面瘫那侧眼睑常闭不严，角膜会干，要点人工泪液。"
        ),
        CareLink(
            QuestionBank.UNKNOWN_ID, listOf(OBSERVE),
            "题库没覆盖到他说的事 —— 直接过去看一眼，别猜。",
            urgent = true
        )
    ).associateBy { it.needId }

    fun linkFor(needId: String): CareLink? = links[needId]

    // ------------------------------------------------------------------ 定时排程

    /** 夜间定义：22:00 – 06:00。官方规范对夜间给的是更宽的间隔（3 小时）。 */
    const val NIGHT_FROM_HOUR = 22
    const val NIGHT_TO_HOUR = 6

    /**
     * 小时 → 算不算夜间。
     * 单独抽出来是因为它是**纯函数**：这样边界（21:59 / 22:00 / 05:59 / 06:00）
     * 才能被单元测试钉住。靠 `Calendar.getInstance()` 的版本没法测。
     */
    fun isNightHour(hour: Int): Boolean = hour >= NIGHT_FROM_HOUR || hour < NIGHT_TO_HOUR

    fun isNight(now: Long): Boolean {
        val c = Calendar.getInstance()
        c.timeInMillis = now
        return isNightHour(c.get(Calendar.HOUR_OF_DAY))
    }

    /** 这个任务此刻的间隔（分钟）。不定时任务返回 0。 */
    fun intervalMinutes(task: CareTask, isNight: Boolean): Int {
        if (!task.scheduled) return 0
        if (!isNight) return task.dayIntervalMinutes
        return if (task.nightIntervalMinutes > 0) task.nightIntervalMinutes else task.dayIntervalMinutes
    }

    /**
     * 一条"已经该做了"的记录。
     *
     * [overdueMinutes] 是从上一次做过到现在，**超出规定间隔多少分钟**。
     * 负数 = 还没到点。
     */
    data class DueTask(
        val task: CareTask,
        val lastDoneAt: Long,
        val overdueMinutes: Int,
        /** 这台设备还没有这条任务的完成记录 —— 用的是首次启动时间当基准。 */
        val neverDone: Boolean
    ) {
        val isOverdue: Boolean get() = overdueMinutes > 0
    }

    /**
     * 算出现在到了该做什么。
     *
     * [baseline] 是"这台设备开始值守的时刻"——**第一次装上时不能立刻喊"你两小时没翻身了"**，
     * 那时候根本没有记录，喊的是一句假话。所以从 baseline 起算，间隔到了才提醒。
     */
    fun dueTasks(
        now: Long,
        lastDone: Map<String, Long>,
        baseline: Long,
        isNight: Boolean = isNight(now)
    ): List<DueTask> {
        val out = ArrayList<DueTask>(2)
        for (t in tasks) {
            val iv = intervalMinutes(t, isNight)
            if (iv <= 0) continue
            val done = lastDone[t.id]
            val from = done ?: baseline
            val elapsed = ((now - from) / 60_000L).toInt()
            out.add(DueTask(t, from, elapsed - iv, done == null))
        }
        // 逾期最久的排最前；同分时按任务表顺序（翻身在前，因为它是 2 小时一档、最紧）
        out.sortWith(
            compareByDescending<DueTask> { it.overdueMinutes }
                .thenBy { tasks.indexOf(it.task) }
        )
        return out
    }

    /** 只挑真正逾期需要提醒的。 */
    fun overdueOnly(now: Long, lastDone: Map<String, Long>, baseline: Long): List<DueTask> =
        dueTasks(now, lastDone, baseline).filter { it.isOverdue }

    /** 「每 2 小时」这种给人看的写法。 */
    fun humanInterval(minutes: Int): String = when {
        minutes <= 0 -> "按需"
        minutes % 60 == 0 -> "每 ${minutes / 60} 小时"
        else -> "每 $minutes 分钟"
    }

    /** 逾期多久了，给人看。 */
    fun humanOverdue(minutes: Int): String = when {
        minutes >= 60 -> "${minutes / 60} 小时${if (minutes % 60 > 0) " ${minutes % 60} 分" else ""}"
        else -> "$minutes 分钟"
    }

    /** 需求 ID → 给记录标题用的短标签。 */
    fun needTitle(need: Need): String = need.label
}
