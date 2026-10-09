package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * 情绪记录与趋势判定的单元测试（纯 JVM）。
 *
 * ★ 这一层测的重点**不是"算法对不对"，是"红线有没有被守住"**：
 *   情绪数据和用药打卡不一样 —— 它记的是**一个人看起来怎么样**。
 *   算错一个数只是报错；越界说一句「他抑郁了」是在伤害人。
 *   ⇒ 所以下面有一半的用例是在测**"不许做什么"**：
 *     不许在样本太少时下结论、不许把"没记"当成"一般"、
 *     不许因为没记就催、不许自动替家属填。
 */
class MoodPlanTest {

    /** 造一个"某天某时刻"的时间戳。 */
    private fun at(dayOffsetFromToday: Int, hour: Int = 20): Long {
        val c = Calendar.getInstance()
        c.add(Calendar.DAY_OF_YEAR, dayOffsetFromToday)
        c.set(Calendar.HOUR_OF_DAY, hour)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    /** 今天 20:00。 */
    private fun now(): Long = at(0)

    /** 很久以前（baseline = 早就开始值守了）。 */
    private fun longAgo(): Long = at(-400)

    /** 记一天。返回那条 event（便于拼列表）。 */
    private fun log(dayOffset: Int, level: String): CareEvent =
        MoodPlan.event(at(dayOffset), level)

    // ================================================================ 档位

    @Test
    fun only_three_levels() {
        // ★ 三档是刻意的：五档会让家属在中间三档之间反复犹豫，
        //   而"犹豫的那两秒"就是他不记了的原因。
        assertEquals(3, MoodPlan.levels.size)
    }

    @Test
    fun unknown_level_is_rejected_not_defaulted() {
        // 🔴 不猜：给一个不存在的档位，应该返回一条**空记录**而不是"默认一般"。
        //   自动填一个值 = 设备替家属做了观察，这违反了红线 ④。
        val e = MoodPlan.event(now(), "完全不存在")
        assertEquals("", e.title)
    }

    @Test
    fun every_level_has_plain_words() {
        // 家属一天最多看两眼，标签必须短且不带评判语气。
        for (lv in MoodPlan.levels) {
            assertTrue("档位 ${lv.id} 的标签太长", lv.label.length <= 8)
            assertFalse("档位标签里不该出现「情绪」这类定性词", lv.label.contains("情绪"))
        }
    }

    // ================================================================ 记录与覆盖

    @Test
    fun one_day_one_record_last_wins() {
        // 同一格一天之内可以改（先点"比平时好"又改成"比平时差"），以当天最后一条为准。
        val events = listOf(
            MoodPlan.event(at(0, 9), MoodPlan.BETTER),
            MoodPlan.event(at(0, 21), MoodPlan.WORSE),
        )
        assertEquals(MoodPlan.WORSE, MoodPlan.stateOf(events, CareLog.dayStart(now())))
    }

    @Test
    fun not_logged_is_null_not_usual() {
        // 🔴 关键区别：「没记」**不等于**「和平时一样」。
        //   把没记当成"一般"，等于设备替家属做了观察，而且会把趋势稀释成假的平稳。
        val events = listOf(log(-1, MoodPlan.WORSE))
        assertNull(MoodPlan.stateOf(events, CareLog.dayStart(now())))
    }

    @Test
    fun records_from_other_days_do_not_leak() {
        val events = listOf(log(-1, MoodPlan.WORSE), log(-2, MoodPlan.BETTER))
        assertNull(MoodPlan.stateOf(events, CareLog.dayStart(now())))
    }

    @Test
    fun mood_events_do_not_confuse_other_kinds() {
        // 用药与护理记录用的也是同一个 CareEvent 类型，别串了。
        val events = listOf(
            CareEvent(at(0), CareEvent.KIND_MED, "aspirin:morning", "阿司匹林 · 早", "taken"),
            CareEvent(at(0), CareEvent.KIND_DONE, "turn", "翻身", ""),
        )
        assertNull(MoodPlan.stateOf(events, CareLog.dayStart(now())))
    }

    // ================================================================ 趋势

    @Test
    fun trend_counts_by_level() {
        val events = listOf(
            log(0, MoodPlan.WORSE),
            log(-1, MoodPlan.WORSE),
            log(-2, MoodPlan.BETTER),
            log(-3, MoodPlan.USUAL),
        )
        val t = MoodPlan.trend(events, now(), longAgo())
        assertEquals(4, t.logged)
        assertEquals(1, t.better)
        assertEquals(1, t.usual)
        assertEquals(2, t.worse)
    }

    @Test
    fun trend_reports_latest_level_and_how_old() {
        val events = listOf(
            log(-2, MoodPlan.BETTER),
            log(-1, MoodPlan.WORSE),
        )
        val t = MoodPlan.trend(events, now(), longAgo())
        assertEquals(MoodPlan.WORSE, t.latestLevel)
        assertEquals(1, t.latestDaysAgo)
    }

    @Test
    fun trend_ignores_days_before_baseline() {
        // 设备装上之前的日子不该算成"没记"。
        val baseline = at(-4)
        val events = listOf(
            log(-10, MoodPlan.WORSE),  // baseline 之前
            log(-1, MoodPlan.USUAL),
        )
        val t = MoodPlan.trend(events, now(), baseline)
        assertEquals("baseline 之前的记录不该被算进来", 1, t.logged)
    }

    @Test
    fun trend_only_looks_at_window() {
        // 窗口是 14 天，更早的记录不该进来。
        val events = (0..20).map { log(-it, MoodPlan.WORSE) }
        val t = MoodPlan.trend(events, now(), longAgo(), days = 14)
        assertEquals(14, t.logged)
    }

    @Test
    fun coverage_is_logged_over_window() {
        val events = listOf(log(0, MoodPlan.USUAL), log(-1, MoodPlan.USUAL))
        val t = MoodPlan.trend(events, now(), longAgo(), days = 10)
        assertEquals(0.2f, t.coverage, 0.001f)
    }

    // ================================================ 触发提示（红线最密集的地方）

    @Test
    fun too_few_days_never_triggers() {
        // 🔴 红线：样本太少不许下结论。
        //   3 天里有 3 天差 —— 这仍然什么都说明不了（可能他感冒了三天）。
        val events = listOf(
            log(0, MoodPlan.WORSE),
            log(-1, MoodPlan.WORSE),
            log(-2, MoodPlan.WORSE),
        )
        val t = MoodPlan.trend(events, now(), longAgo())
        assertFalse("只记了 3 天就出结论 = 制造错觉", t.meaningful)
        assertFalse(MoodPlan.shouldSuggestConsult(t))
    }

    @Test
    fun enough_days_but_few_worse_days_does_not_trigger() {
        // 记了 10 天，只有 2 天差 —— 这是正常波动，不该提示跑医院。
        val events = listOf(
            log(0, MoodPlan.USUAL),
            log(-1, MoodPlan.USUAL),
            log(-2, MoodPlan.BETTER),
            log(-3, MoodPlan.WORSE),
            log(-4, MoodPlan.WORSE),
            log(-5, MoodPlan.USUAL),
            log(-6, MoodPlan.USUAL),
            log(-7, MoodPlan.BETTER),
            log(-8, MoodPlan.USUAL),
            log(-9, MoodPlan.USUAL),
        )
        val t = MoodPlan.trend(events, now(), longAgo())
        assertTrue(t.meaningful)
        assertFalse(MoodPlan.shouldSuggestConsult(t))
    }

    @Test
    fun enough_worse_days_but_recovered_does_not_trigger() {
        // 🔴 第三条判据：最近一次必须是"差"。
        //   上周有过一段低谷、现在恢复了 —— 那正是**好转**，不该提示跑医院。
        val events = listOf(
            log(0, MoodPlan.USUAL),
            log(-1, MoodPlan.USUAL),
            log(-2, MoodPlan.USUAL),
            log(-3, MoodPlan.WORSE),
            log(-4, MoodPlan.WORSE),
            log(-5, MoodPlan.WORSE),
        )
        val t = MoodPlan.trend(events, now(), longAgo())
        assertTrue(t.meaningful)
        assertFalse("已经好转了还提示 = 制造虚惊", MoodPlan.shouldSuggestConsult(t))
    }

    @Test
    fun sustained_low_mood_triggers() {
        // 记了 6 天，其中 4 天差，且最近一次也是差 —— 这才是该提示的样子。
        val events = listOf(
            log(0, MoodPlan.WORSE),
            log(-1, MoodPlan.WORSE),
            log(-2, MoodPlan.USUAL),
            log(-3, MoodPlan.WORSE),
            log(-4, MoodPlan.WORSE),
            log(-5, MoodPlan.BETTER),
        )
        val t = MoodPlan.trend(events, now(), longAgo())
        assertTrue(t.meaningful)
        assertTrue(MoodPlan.shouldSuggestConsult(t))
    }

    @Test
    fun all_better_never_triggers() {
        val events = (0..9).map { log(-it, MoodPlan.BETTER) }
        assertFalse(MoodPlan.shouldSuggestConsult(MoodPlan.trend(events, now(), longAgo())))
    }

    // ================================================ 措辞红线（重要到需要测试）

    @Test
    fun suggest_text_never_diagnoses() {
        // 🔴🔴 最重要的一条：这个产品**没有资格说任何人抑郁**。
        //   达到阈值时只能说"该带他找医生看看"。
        //   有人改文案时如果不小心写了"他可能抑郁了"，这条测试会先红。
        val events = listOf(
            log(0, MoodPlan.WORSE),
            log(-1, MoodPlan.WORSE),
            log(-2, MoodPlan.USUAL),
            log(-3, MoodPlan.WORSE),
            log(-4, MoodPlan.WORSE),
        )
        val text = MoodPlan.humanSuggest(MoodPlan.trend(events, now(), longAgo()))

        for (forbidden in listOf("抑郁", "病症", "诊断", "确诊", "抑郁症", "病情")) {
            assertFalse("提示文案里出现了诊断性词汇「$forbidden」：$text", text.contains(forbidden))
        }
        // 必须落到"找医生"这个可执行的下一步上
        assertTrue("提示里必须给出下一步：找医生。实际：$text", text.contains("医生"))
    }

    @Test
    fun suggest_text_does_not_alarm_with_punctuation() {
        val events = listOf(
            log(0, MoodPlan.WORSE), log(-1, MoodPlan.WORSE),
            log(-2, MoodPlan.USUAL), log(-3, MoodPlan.WORSE), log(-4, MoodPlan.WORSE),
        )
        val text = MoodPlan.humanSuggest(MoodPlan.trend(events, now(), longAgo()))
        // 出现这行字的时刻家属多半已经在担心了，不该再加情绪
        assertFalse("不该用感叹号加重情绪", text.contains("！"))
        assertFalse("不该用感叹号加重情绪", text.contains("!"))
        assertFalse("不该用问号制造焦虑", text.contains("？"))
        // 要明说"这不一定说明什么" —— 给他一个不加戏的读法
        assertTrue("应当说明这不一定说明什么：$text", text.contains("不一定"))
    }

    @Test
    fun trend_text_reports_counts_not_scores() {
        // ★ 故意不报"平均分"：忽好忽坏比一直平稳更需要被看见，
        //   平均会把最要紧的信息抹掉。
        val events = listOf(log(0, MoodPlan.WORSE), log(-1, MoodPlan.BETTER))
        val text = MoodPlan.humanTrend(MoodPlan.trend(events, now(), longAgo()))
        assertTrue("应该报各档天数：$text", text.contains("1 天"))
        assertFalse("不该出现分数/平均：$text", text.contains("平均"))
        assertFalse("不该出现分数/平均：$text", text.contains("分"))
    }

    @Test
    fun empty_trend_text_says_not_logged_not_all_well() {
        val text = MoodPlan.humanTrend(MoodPlan.trend(emptyList(), now(), longAgo()))
        // 🔴 "还没记过"绝不能说成"一切正常"
        assertTrue(text.contains("没有记过") || text.contains("还没有"))
        assertFalse(text.contains("正常"))
        assertFalse(text.contains("都好"))
    }

    // ================================================ "不催"（红线 ③）

    @Test
    fun logged_today_is_false_when_not_logged() {
        assertFalse(MoodPlan.loggedToday(emptyList(), now()))
        assertFalse(MoodPlan.loggedToday(listOf(log(-1, MoodPlan.USUAL)), now()))
    }

    @Test
    fun logged_today_is_true_after_logging() {
        assertTrue(MoodPlan.loggedToday(listOf(log(0, MoodPlan.WORSE)), now()))
        assertEquals("比平时差", MoodPlan.todayLabel(listOf(log(0, MoodPlan.WORSE)), now()))
    }

    @Test
    fun no_scheduled_task_is_created_for_mood() {
        // 🔴 红线 ③：情绪**不发提醒**。
        //   药漏记了要催（漏了真会复发）；情绪"今天没记"什么都不代表。
        //   一条"你还没记录他的情绪"的通知只会让家属觉得又多了一份工。
        val ids = CarePlan.tasks.map { it.id }
        assertFalse(
            "情绪记录不许进护理任务表（会变成催家属）：$ids",
            ids.any { it.contains("mood", ignoreCase = true) }
        )
        assertFalse(
            "情绪记录不许进护理任务表：$ids",
            CarePlan.tasks.any { it.title.contains("情绪") }
        )
    }

    @Test
    fun no_need_link_creates_a_mood_task() {
        // 情绪记录只由**家属主动点**产生，不从病人说的话自动生成。
        // （病人说"心里害怕"走 N19 那条"陪他说说话"，不是自动记一条情绪。）
        for ((needId, link) in CarePlan.links) {
            assertFalse(
                "需求 $needId 不该自动生成情绪记录任务",
                link.taskIds.any { it.contains("mood", ignoreCase = true) }
            )
        }
    }

    // ================================================ 时刻（只是建议，不是通知）

    @Test
    fun suggest_time_is_in_the_evening() {
        // 早上人还没过完这一天，家属答不出"今天怎么样"。傍晚复盘才自然。
        assertEquals(20 * 60, MoodPlan.SUGGEST_MINUTE_OF_DAY)
        val t = MoodPlan.timeToday(now())
        val c = Calendar.getInstance().apply { timeInMillis = t }
        assertEquals(20, c.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, c.get(Calendar.MINUTE))
    }

    @Test
    fun suggest_time_is_today_not_tomorrow() {
        val t = MoodPlan.timeToday(now())
        assertEquals(CareLog.dayStart(now()), CareLog.dayStart(t))
    }

    // ================================================ 常量自检

    @Test
    fun thresholds_are_conservative() {
        // 阈值方向自检：这两个数必须站在"宁可不提示"那一边。
        // 谁把它们放松了，这条测试应该先红。
        assertTrue("样本门槛太低，容易用几天数据下结论", MoodPlan.MIN_DAYS_FOR_SIGNAL >= 4)
        assertTrue("触发门槛太低，容易制造虚惊", MoodPlan.WORSE_DAYS_TO_FLAG >= 3)
    }

    @Test
    fun ref_is_stable_and_identifiable() {
        // ref 用固定值（一天一条，靠 dayStart 分天）—— 与用药的 medId:slotId 同一套。
        assertEquals("mood", MoodPlan.REF)
        assertTrue(MoodPlan.isMoodRef("mood"))
        assertFalse(MoodPlan.isMoodRef("aspirin:morning"))
        assertNotNull(MoodPlan.level(MoodPlan.WORSE))
    }
}
