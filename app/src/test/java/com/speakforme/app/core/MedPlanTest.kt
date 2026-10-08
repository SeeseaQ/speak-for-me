package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * 药单的测试。
 *
 * ★ 这个文件钉的是四件**只有真机上才会暴露、而且暴露时不会报错**的事：
 *
 *   ① **宽限期与窗口的边界**（29 分 / 30 分、180 分 / 181 分）——
 *      算错了不会崩，只会让家属在"刚端上饭"或者"已经过去一下午"的时候被提醒。
 *      这两种提醒的代价是同一个：他关掉通知权限。
 *   ② **设备开始值守之前的时段不许催** —— 中午才装上的设备，
 *      下午追问"早上那顿吃了吗"，是在撒谎。
 *   ③ **漏记 ≠ 没吃** —— 文案里必须写清这一点。这是三条红线里最容易在改文案时被破的。
 *   ④ **护理任务 id 不能撞上用药格键** —— 两类记录共存在同一个文件里，
 *      撞了不会报错，只会让某条护理记录被当成一次服药打卡。
 *
 * 这个项目在"静默失败"上栽过（方言指令少一个句号，静默退回普通话），所以宁可多写几条。
 */
class MedPlanTest {

    // ---------------------------------------------------------------- 夹具

    /** 2026-10-08 起。用本地时区构造，和 [MedPlan.timeToday] 同一套算法。 */
    private fun at(day: Int, hour: Int, minute: Int): Long {
        val c = Calendar.getInstance()
        c.set(2026, Calendar.OCTOBER, day, hour, minute, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    private val longAgo = at(1, 0, 0) // 十天前就装上了

    /** 三种药：早一种、睡前一种、早晚一种。覆盖"不是每种都吃三次"这个真实形状。 */
    private val plan = MedPlan.Plan(
        meds = listOf(
            MedPlan.Med("m1", "阿司匹林", "antiplatelet", listOf(MedPlan.MORNING)),
            MedPlan.Med("m2", "阿托伐他汀", "statin", listOf(MedPlan.BEDTIME)),
            MedPlan.Med("m3", "氨氯地平", "bp", listOf(MedPlan.MORNING, MedPlan.EVENING))
        )
    )

    // ---------------------------------------------------------------- 排程：宽限与窗口

    @Test
    fun `空药单不催`() {
        assertTrue(MedPlan.dueDoses(at(8, 9, 0), MedPlan.EMPTY, emptySet(), longAgo).isEmpty())
    }

    @Test
    fun `到点前不催`() {
        // 07:59，早上的药还没到点；睡前更没到
        assertTrue(MedPlan.dueDoses(at(8, 7, 59), plan, emptySet(), longAgo).isEmpty())
    }

    @Test
    fun `宽限期内不催`() {
        // 08:29 —— 过了 29 分钟，可能正在喂，别吵
        assertTrue(MedPlan.dueDoses(at(8, 8, 29), plan, emptySet(), longAgo).isEmpty())
    }

    @Test
    fun `过了宽限就催`() {
        // 08:31 —— 早上的两种药（m1 单早、m3 早晚）都逾期 31 分钟
        val due = MedPlan.dueDoses(at(8, 8, 31), plan, emptySet(), longAgo)
        assertEquals(2, due.size)
        assertEquals(listOf("m1", "m3"), due.map { it.med.id })
        assertEquals(MedPlan.MORNING, due[0].slot.id)
    }

    @Test
    fun `窗口边界是180分钟`() {
        // 08:00 + 180 分 = 11:00，这一刻还在窗口内
        assertEquals(2, MedPlan.dueDoses(at(8, 11, 0), plan, emptySet(), longAgo).size)
        // 11:01 超出窗口 —— 早上那顿不再响（界面上仍然看得见，见后面的测试）
        assertTrue(MedPlan.dueDoses(at(8, 11, 1), plan, emptySet(), longAgo).isEmpty())
    }

    @Test
    fun `记过的格子不再催`() {
        val handled = setOf(MedPlan.doseKey("m1", MedPlan.MORNING))
        val due = MedPlan.dueDoses(at(8, 9, 0), plan, handled, longAgo)
        assertEquals(1, due.size)
        assertEquals("m3", due[0].med.id)
    }

    @Test
    fun `记了没吃也算处理过了`() {
        // 家属确认过"今天没吃"—— 那是已经处理完的信息，再催就是没听懂人话
        val handled = setOf(
            MedPlan.doseKey("m1", MedPlan.MORNING),
            MedPlan.doseKey("m3", MedPlan.MORNING)
        )
        assertTrue(MedPlan.dueDoses(at(8, 9, 0), plan, handled, longAgo).isEmpty())
    }

    @Test
    fun `每种药只吃自己勾选的时段`() {
        // 19:00：只该催「氨氯地平 · 晚」，阿司匹林（单早）和睡前药都不该出现
        val due = MedPlan.dueDoses(at(8, 19, 0), plan, emptySet(), longAgo)
        assertEquals(1, due.size)
        assertEquals("m3", due[0].med.id)
        assertEquals(MedPlan.EVENING, due[0].slot.id)
    }

    @Test
    fun `睡前药到点才催`() {
        // 21:45 只过了 15 分钟，宽限内
        assertTrue(MedPlan.dueDoses(at(8, 21, 45), plan, emptySet(), longAgo).isEmpty())
        // 22:01 逾期 31 分钟
        val due = MedPlan.dueDoses(at(8, 22, 1), plan, emptySet(), longAgo)
        assertEquals(1, due.size)
        assertEquals("m2", due[0].med.id)
    }

    @Test
    fun `逾期最久的排最前`() {
        // ⚠️ 这一条必须自己调时刻才测得到：四个默认时段两两至少隔 180 分钟，
        //    而窗口正好是 180 分钟 —— 也就是说按默认时刻，**永远不会有两格同时到点**，
        //    排序这段代码根本走不到。把早/中挪到 19:00 和 19:20，两格才都在窗口内。
        val custom = MedPlan.Plan(
            meds = listOf(
                MedPlan.Med("a", "A", "other", listOf(MedPlan.MORNING)), // 19:00 → 逾期 60 分
                MedPlan.Med("b", "B", "other", listOf(MedPlan.NOON))     // 19:20 → 逾期 40 分
            ),
            minutes = mapOf(
                MedPlan.MORNING to 19 * 60,
                MedPlan.NOON to 19 * 60 + 20
            )
        )
        val due = MedPlan.dueDoses(at(8, 20, 0), custom, emptySet(), longAgo)
        assertEquals(2, due.size)
        // 拖得最久的排最前 —— 它离"已经出问题了"那一端最近
        assertEquals("a", due[0].med.id)
        assertEquals(60, due[0].lateMinutes)
        assertEquals(40, due[1].lateMinutes)
    }

    // ---------------------------------------------------------------- 排程：设备值守起点

    @Test
    fun `设备开始值守之前的时段不催`() {
        // 设备今天中午 12:00 才装上，13:00 检查 —— 早上那顿不归它管
        val baseline = at(8, 12, 0)
        assertTrue(MedPlan.dueDoses(at(8, 13, 0), plan, emptySet(), baseline).isEmpty())
    }

    @Test
    fun `设备值守之后的时段照常催`() {
        // 今天 10:00 装上，19:00 检查：晚上的药（18:30）该催
        val baseline = at(8, 10, 0)
        val due = MedPlan.dueDoses(at(8, 19, 0), plan, emptySet(), baseline)
        assertEquals(1, due.size)
        assertEquals(MedPlan.EVENING, due[0].slot.id)
    }

    // ---------------------------------------------------------------- 打卡键

    @Test
    fun `打卡键可以双向解析`() {
        val k = MedPlan.doseKey("m1", MedPlan.MORNING)
        assertEquals("m1:morning", k)
        val p = MedPlan.parseDoseKey(k)
        assertNotNull(p)
        assertEquals("m1", p!!.first)
        assertEquals(MedPlan.MORNING, p.second)
    }

    @Test
    fun `坏了就不能解析成药格`() {
        assertFalse(MedPlan.isDoseRef(""))
        assertFalse(MedPlan.isDoseRef("m1"))
        assertFalse(MedPlan.isDoseRef("m1:"))
        assertFalse(MedPlan.isDoseRef(":morning"))
        assertTrue(MedPlan.isDoseRef("m1:morning"))
    }

    @Test
    fun `护理任务的id不会被当成用药格`() {
        // 两类记录共存在 care_log.jsonl 里，撞了不会报错 ——
        // 只会让某条护理记录被算成一次服药打卡，然后统计里多出几格
        for (t in CarePlan.tasks) {
            assertFalse(
                "护理任务 id「${t.id}」被误认成用药格了 —— 药格键必须和它不重叠",
                MedPlan.isDoseRef(t.id)
            )
        }
        assertFalse(MedPlan.isDoseRef(QuestionBank.UNKNOWN_ID))
    }

    // ---------------------------------------------------------------- 打卡状态读取

    @Test
    fun `今天打卡取最后一条可以改正`() {
        val now = at(8, 9, 0)
        val events = listOf(
            CareEvent(at(8, 8, 35), CareEvent.KIND_MED, "m1:morning", "阿司匹林 · 早", MedPlan.TAKEN),
            CareEvent(at(8, 8, 40), CareEvent.KIND_MED, "m1:morning", "阿司匹林 · 早", MedPlan.MISSED)
        )
        // 顺序颠倒也要给出一样的答案 —— 依赖调用方顺序迟早会出错
        for (list in listOf(events, events.reversed())) {
            val h = MedLog.handledToday(list, now)
            assertEquals(MedPlan.MISSED, h["m1:morning"])
            assertFalse(MedPlan.isTaken(h["m1:morning"]!!))
        }
    }

    @Test
    fun `昨天的打卡不影响今天`() {
        val events = listOf(
            CareEvent(at(7, 8, 35), CareEvent.KIND_MED, "m1:morning", "阿司匹林 · 早", MedPlan.TAKEN)
        )
        assertTrue(MedLog.handledToday(events, at(8, 9, 0)).isEmpty())
    }

    @Test
    fun `护理记录不会混进用药状态`() {
        val events = listOf(
            CareEvent(at(8, 8, 35), CareEvent.KIND_DONE, CarePlan.TURN, "翻身", ""),
            CareEvent(at(8, 8, 36), CareEvent.KIND_NEED, "N01", "想喝水", "")
        )
        assertTrue(MedLog.handledToday(events, at(8, 9, 0)).isEmpty())
    }

    @Test
    fun `漏记的格子通知不响但界面上看得见`() {
        // 下午 15:00：早上的药早出了 3 小时窗口
        val now = at(8, 15, 0)
        val one = MedPlan.Plan(
            meds = listOf(MedPlan.Med("m1", "阿司匹林", "antiplatelet", listOf(MedPlan.MORNING)))
        )
        // 不再响
        assertTrue(MedPlan.dueDoses(now, one, emptySet(), longAgo).isEmpty())
        // 但界面上仍然列着 —— 该响的和该显示的，本来就是两件事
        val missed = MedLog.missedToday(now, one, emptySet(), longAgo)
        assertEquals(1, missed.size)
        assertEquals("m1:morning", missed[0].key)
    }

    // ---------------------------------------------------------------- 依从性统计

    @Test
    fun `依从性把漏记和没吃分开算`() {
        val now = at(8, 23, 0) // 23:00，今天每一格都到点了
        val events = listOf(
            // 10-08：m1 早 + m3 早 记了（m2 睡前 和 m3 晚 都没人记）
            CareEvent(at(8, 8, 10), CareEvent.KIND_MED, "m1:morning", "x", MedPlan.TAKEN),
            CareEvent(at(8, 8, 11), CareEvent.KIND_MED, "m3:morning", "x", MedPlan.TAKEN),
            // 10-07：m1 早 记成没吃，m3 早晚都吃了（m2 睡前 没人记）
            CareEvent(at(7, 8, 10), CareEvent.KIND_MED, "m1:morning", "x", MedPlan.MISSED),
            CareEvent(at(7, 8, 11), CareEvent.KIND_MED, "m3:morning", "x", MedPlan.TAKEN),
            CareEvent(at(7, 19, 0), CareEvent.KIND_MED, "m3:evening", "x", MedPlan.TAKEN)
        )
        val a = MedPlan.adherence(events, now, plan, longAgo, days = 2)
        // 每天 **4** 格（m1早 + m2睡前 + m3早 + m3晚）× 2 天。
        // ⚠️ 别把 m2（睡前）漏掉 —— 它正是「一次都没记过」的那一格，
        //    漏了的话 notLogged 会被算成 1，而真实答案是 3。
        assertEquals(8, a.expected)
        assertEquals(5, a.logged)
        assertEquals(4, a.taken)
        assertEquals(1, a.missed)     // 10-07 那次明确的「没吃」
        assertEquals(3, a.notLogged)  // 10-08 睡前 + 10-08 晚 + 10-07 睡前：没人记
        assertEquals(4f / 8f, a.rate!!, 0.001f)
        // 关键：漏记的那几次必须**不算进"没吃"**，也不能算进"吃了" ——
        // 它们只是"没人记"，而这两件事混起来，日报就会冤枉家属。
        assertTrue(a.notLogged > a.missed)
    }

    @Test
    fun `还没到点的格子不计入依从性`() {
        val a = MedPlan.adherence(emptyList(), at(8, 9, 0), plan, longAgo, days = 1)
        // 09:00 只有早上的两格到点
        assertEquals(2, a.expected)
        assertEquals(0, a.logged)
    }

    @Test
    fun `设备值守之前的时段不计入依从性`() {
        val baseline = at(8, 10, 0) // 今天 10:00 才装上
        val a = MedPlan.adherence(emptyList(), at(8, 23, 0), plan, baseline, days = 1)
        // 早上的（08:00）早于基线不算；晚上（18:30）和睡前（21:30）算
        assertEquals(2, a.expected)
    }

    @Test
    fun `样本太小不报率`() {
        assertFalse(MedPlan.Adherence(2, 2, 2).meaningful)
        assertTrue(MedPlan.Adherence(5, 5, 4).meaningful)
        // 一次药都没到过的时候，率是 null 而不是 0 —— 「没有数据」和「全都没吃」不是一回事
        assertTrue(MedPlan.Adherence(0, 0, 0).rate == null)
    }

    @Test
    fun `依从性文案不许把漏记说成没吃`() {
        val s = MedPlan.humanAdherence(MedPlan.Adherence(7, 5, 4), 7)
        assertTrue(s.contains("该记 7 次"))
        assertTrue(s.contains("记了 5 次"))
        // 三条红线之三：设备只知道"家属记了没"，不知道"他吃了没"
        assertTrue("必须写清漏记不等于没吃：$s", s.contains("不等于是没吃"))
    }

    // ---------------------------------------------------------------- 药单本身

    @Test
    fun `四种时段都有默认时刻且互不重复`() {
        assertEquals(4, MedPlan.slots.size)
        for (s in MedPlan.slots) {
            assertTrue("时段「${s.label}」的默认时刻越界", s.defaultMinuteOfDay in 0 until 24 * 60)
        }
        assertEquals(4, MedPlan.slots.map { it.defaultMinuteOfDay }.toSet().size)
        assertEquals(4, MedPlan.slots.map { it.id }.toSet().size)
    }

    @Test
    fun `每个药类都有名字和为什么`() {
        assertEquals(MedPlan.kinds.size, MedPlan.kinds.map { it.id }.toSet().size)
        for (k in MedPlan.kinds) {
            assertTrue("药类「${k.id}」缺 label", k.label.isNotBlank())
            assertTrue("药类「${k.label}」缺 why", k.why.isNotBlank())
        }
        // 除了「其他」，每一类都要给可选药名 —— 不给的话家属就得自己打
        // 「阿托伐他汀」这种字，而他多半打不出来，然后就不填了
        for (k in MedPlan.kinds.filter { it.id != MedPlan.OTHER }) {
            assertTrue("药类「${k.label}」没给可选药名", k.names.isNotEmpty())
        }
    }

    @Test
    fun `药单文案里不许出现剂量或调整用药的字眼`() {
        val text = buildString {
            for (k in MedPlan.kinds) append(k.label).append(' ').append(k.why).append(' ')
            for (s in MedPlan.slots) append(s.label).append(' ')
            append(MedPlan.humanState(MedPlan.TAKEN)).append(' ')
            append(MedPlan.humanState(MedPlan.MISSED)).append(' ')
            for (a in listOf(MedPlan.Adherence(7, 5, 4), MedPlan.Adherence(0, 0, 0))) {
                append(MedPlan.humanAdherence(a, 7)).append(' ')
            }
        }
        // 红线① ②：不碰处方、不写剂量。界面上出现一个字，家属就会当成建议读
        for (w in listOf("加量", "减量", "加药", "减药", "停药", "换药", "剂量", "毫克", "mg", "片")) {
            assertFalse("药单文案里出现了「$w」 —— 那是医嘱，不该由我们说", text.contains(w))
        }
    }

    @Test
    fun `药名空的时候退回药类名`() {
        assertEquals("降脂（他汀）", MedPlan.Med("m9", "", "statin", listOf(MedPlan.MORNING)).label)
        assertEquals("药", MedPlan.Med("m9", "", "不存在的类", listOf(MedPlan.MORNING)).label)
    }

    @Test
    fun `没排时段的药不算进药单`() {
        assertTrue(MedPlan.isEmpty(MedPlan.EMPTY))
        // 填了一半就关掉页面 —— 这种药不排程，否则会按默认时刻催一个还没填完的东西
        assertTrue(MedPlan.isEmpty(MedPlan.Plan(meds = listOf(MedPlan.Med("m1", "阿司匹林", "antiplatelet")))))
        assertFalse(MedPlan.isEmpty(plan))
        assertEquals(4, MedPlan.doseCount(plan)) // m1:1 + m2:1 + m3:2
    }

    @Test
    fun `自定义时刻覆盖默认值`() {
        val custom = plan.copy(minutes = mapOf(MedPlan.MORNING to 6 * 60))
        assertEquals(360, MedPlan.minuteOf(custom, MedPlan.MORNING))
        // 06:31 就该催了
        assertEquals(2, MedPlan.dueDoses(at(8, 6, 31), custom, emptySet(), longAgo).size)
        // 而默认药单此刻还没到点
        assertTrue(MedPlan.dueDoses(at(8, 6, 31), plan, emptySet(), longAgo).isEmpty())
        // 没被覆盖的时段仍用默认值
        assertEquals(18 * 60 + 30, MedPlan.minuteOf(custom, MedPlan.EVENING))
    }

    @Test
    fun `今天的进度只算已经到点的格子`() {
        // 19:00：到点的是 m1早、m3早、m3晚（睡前还没到）
        val h = setOf(MedPlan.doseKey("m1", MedPlan.MORNING))
        val p = MedPlan.todayProgress(at(8, 19, 0), plan, h)
        assertEquals(1, p.done)
        assertEquals(3, p.total)
    }

    // ---------------------------------------------------------------- 给人看的字

    @Test
    fun `时刻格式化`() {
        assertEquals("08:00", MedPlan.humanMinute(8 * 60))
        assertEquals("21:30", MedPlan.humanMinute(21 * 60 + 30))
        assertEquals("00:05", MedPlan.humanMinute(5))
    }

    @Test
    fun `打卡状态的中文`() {
        assertEquals("已服", MedPlan.humanState(MedPlan.TAKEN))
        assertEquals("没吃", MedPlan.humanState(MedPlan.MISSED))
        assertTrue(MedPlan.isTaken(MedPlan.TAKEN))
        assertFalse(MedPlan.isTaken(MedPlan.MISSED))
    }

    @Test
    fun `今天一行统计`() {
        val now = at(8, 19, 0)
        val h = mapOf(
            MedPlan.doseKey("m1", MedPlan.MORNING) to MedPlan.TAKEN,
            MedPlan.doseKey("m3", MedPlan.MORNING) to MedPlan.MISSED
        )
        val line = MedLog.todayLine(now, plan, h)
        assertTrue("应含 2/3：$line", line.contains("2/3"))
        assertTrue("应含吃过的次数：$line", line.contains("1 次吃过了"))
        // 空药单不该冒出一句"今天 0/0"。返回空串，让界面去显示引导
        assertEquals("", MedLog.todayLine(now, MedPlan.EMPTY, emptyMap()))
    }

    @Test
    fun `空药单的一天统计不吓唬人`() {
        // 有药但今天还没到点 —— 要说"还没到点"，不是"0/0 已记"
        val planLate = MedPlan.Plan(
            meds = listOf(MedPlan.Med("m2", "他汀", "statin", listOf(MedPlan.BEDTIME)))
        )
        assertEquals("今天的药还没到点。", MedLog.todayLine(at(8, 9, 0), planLate, emptyMap()))
    }
}
