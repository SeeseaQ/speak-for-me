package com.speakforme.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 护理任务表的测试。
 *
 * ★ 这个文件存在的意义，不是为了证明"代码能跑"，而是钉住四件**无声失败**：
 *   ① 新增了一条需求，却忘了给它配护理动作 —— 产品照样跑，只是那一条联动悄悄没了
 *   ② 联动指向了一个不存在的任务 id —— 界面上会显示空白，但不会报错
 *   ③ 夜间间隔退化成白天间隔 —— 家属半夜被 2 小时一响的提醒吵醒，然后干脆关掉通知
 *   ④ 第一次装上就报逾期 —— 假警报，代价是这个提醒从此不被相信
 *
 * 这四件事的共同点是：**都不崩、都不报错**，只是功能没了。
 * 这个项目在这上面栽过（方言指令少一个句号，静默回退普通话），所以宁可多写几条。
 */
class CarePlanTest {

    // ---------------------------------------------------------------- 任务表本身

    @Test
    fun `翻身是白天2小时夜间3小时`() {
        val turn = CarePlan.task(CarePlan.TURN)
        assertNotNull(turn)
        assertEquals(120, CarePlan.intervalMinutes(turn!!, isNight = false))
        assertEquals(180, CarePlan.intervalMinutes(turn, isNight = true))
    }

    @Test
    fun `不定时任务不参与定时提醒`() {
        val water = CarePlan.task(CarePlan.WATER)!!
        assertFalse("饮水是按需的，不该有间隔", water.scheduled)
        assertEquals(0, CarePlan.intervalMinutes(water, isNight = false))
        assertEquals(0, CarePlan.intervalMinutes(water, isNight = true))
    }

    @Test
    fun `皮肤检查早晚各一次`() {
        val skin = CarePlan.task(CarePlan.SKIN)!!
        assertEquals(12 * 60, CarePlan.intervalMinutes(skin, isNight = false))
    }

    @Test
    fun `夜间边界`() {
        assertFalse(CarePlan.isNightHour(21))
        assertTrue(CarePlan.isNightHour(22))
        assertTrue(CarePlan.isNightHour(23))
        assertTrue(CarePlan.isNightHour(0))
        assertTrue(CarePlan.isNightHour(5))
        assertFalse(CarePlan.isNightHour(6))
        assertFalse(CarePlan.isNightHour(12))
    }

    @Test
    fun `每条定时任务都有正的白天间隔`() {
        for (t in CarePlan.tasks) {
            if (!t.scheduled) continue
            assertTrue("${t.title} 被标成定时却没有间隔", t.dayIntervalMinutes > 0)
        }
    }

    // ---------------------------------------------------------------- 联动映射

    /**
     * 🔴 最重要的一条：**每一条需求都必须有护理联动。**
     *
     * 漏一个的后果是：老人说了这件事，设备念出来了，但护理侧什么都没发生 ——
     * 而这正是我们做这条线的全部理由（把"他说的话"变成"一个动作"）。
     */
    @Test
    fun `题库里每一条需求都有联动规则`() {
        val missing = QuestionBank.needs.map { it.id }.filter { CarePlan.linkFor(it) == null }
        assertTrue("这些需求没有配护理动作：$missing", missing.isEmpty())
    }

    @Test
    fun `联动指向的任务id全部存在`() {
        val bad = ArrayList<String>()
        for (t in CarePlan.tasks) assertNotNull(CarePlan.byId[t.id])
        for ((needId, link) in CarePlan.links) {
            for (taskId in link.taskIds) {
                if (CarePlan.task(taskId) == null) bad.add("$needId → $taskId")
            }
        }
        assertTrue("联动指向了不存在的任务：$bad", bad.isEmpty())
    }

    @Test
    fun `每条联动的说明都不是空话`() {
        for ((needId, link) in CarePlan.links) {
            assertTrue("$needId 的说明太短，等于没写", link.note.length >= 8)
        }
    }

    @Test
    fun `身上疼要指向查皮肤`() {
        // 这是这条线最该被记住的一条：卧床的人说疼，第一嫌疑是压疮。
        val link = CarePlan.linkFor("N02")
        assertNotNull(link)
        assertTrue("身上疼必须带出皮肤检查", link!!.taskIds.contains(CarePlan.SKIN))
        assertTrue(link.note.contains("皮肤"))
    }

    @Test
    fun `想翻身要带出翻身查皮肤拍背三件`() {
        val link = CarePlan.linkFor("N03")!!
        assertTrue(link.taskIds.contains(CarePlan.TURN))
        assertTrue(link.taskIds.contains(CarePlan.SKIN))
        assertTrue(link.taskIds.contains(CarePlan.PAT))
    }

    @Test
    fun `喘不上气是有紧急标记的`() {
        assertTrue(CarePlan.linkFor("N09")!!.urgent)
        assertTrue(CarePlan.linkFor("N10")!!.urgent)
        assertTrue(CarePlan.linkFor("N11")!!.urgent)
    }

    @Test
    fun `普通需求不该标成紧急`() {
        // 紧急标多了，紧急就贬值了 —— 真出事那一次就没人当回事。
        assertFalse(CarePlan.linkFor("N01")!!.urgent)
        assertFalse(CarePlan.linkFor("N15")!!.urgent)
        assertFalse(CarePlan.linkFor("N17")!!.urgent)
    }

    @Test
    fun `饮水提示必须点出吞咽风险`() {
        // 卧床的卒中患者常伴吞咽障碍，稀水最容易被呛进肺里。
        // 一条"记得多喝水"的提醒在这个人群里是有害的。
        val note = CarePlan.linkFor("N01")!!.note
        assertTrue("饮水提醒必须提到呛 / 稠度", note.contains("呛") || note.contains("稠"))
    }

    // ---------------------------------------------------------------- 排程

    @Test
    fun `刚装上不该立刻报逾期`() {
        // 第一次装好时没有任何记录。如果这时就喊"你两小时没翻身了"，
        // 那是一句假话 —— 而假警报的代价是这个提醒从此不被相信。
        val now = 1_700_000_000_000L
        val due = CarePlan.dueTasks(now, emptyMap(), baseline = now, isNight = false)
        assertFalse("刚装上就报逾期了", due.any { it.isOverdue })
        assertTrue(due.all { it.neverDone })
    }

    @Test
    fun `超过两小时要报逾期`() {
        val base = 1_700_000_000_000L
        val now = base + 121L * 60_000L // 2 小时零 1 分
        val due = CarePlan.dueTasks(now, emptyMap(), baseline = base, isNight = false)
        val turn = due.firstOrNull { it.task.id == CarePlan.TURN }
        assertNotNull(turn)
        assertTrue(turn!!.overdueMinutes > 0)
        assertEquals(1, turn.overdueMinutes)
    }

    @Test
    fun `做过一次之后从那次重新计时`() {
        val base = 1_700_000_000_000L
        val doneAt = base + 30L * 60_000L
        val now = base + 100L * 60_000L // 距完成 70 分钟，不到 2 小时
        val due = CarePlan.dueTasks(
            now,
            mapOf(CarePlan.TURN to doneAt),
            baseline = base,
            isNight = false
        )
        val turn = due.first { it.task.id == CarePlan.TURN }
        assertFalse("距上次完成才 70 分钟，不该逾期", turn.isOverdue)
        assertFalse(turn.neverDone)
        assertEquals(doneAt, turn.lastDoneAt)
    }

    @Test
    fun `夜间用三小时这一档`() {
        val base = 1_700_000_000_000L
        // 距基准 2 小时 30 分：白天算逾期，夜间不算
        val now = base + 150L * 60_000L
        val day = CarePlan.dueTasks(now, emptyMap(), base, isNight = false)
            .first { it.task.id == CarePlan.TURN }
        val night = CarePlan.dueTasks(now, emptyMap(), base, isNight = true)
            .first { it.task.id == CarePlan.TURN }
        assertTrue("白天 2.5 小时该逾期", day.isOverdue)
        assertFalse("夜间 3 小时这一档不该逾期", night.isOverdue)
    }

    @Test
    fun `逾期最久的排最前`() {
        val base = 1_700_000_000_000L
        // 距基准 13 小时：翻身(2h) 逾期 11 小时，皮肤检查(12h) 逾期 1 小时
        val now = base + 13L * 3600_000L
        val due = CarePlan.dueTasks(now, emptyMap(), base, isNight = false)
        assertEquals(CarePlan.TURN, due.first().task.id)
    }

    @Test
    fun `overdueOnly 只留逾期的`() {
        val base = 1_700_000_000_000L
        val now = base + 60L * 60_000L // 1 小时：两条都没到点
        assertTrue(CarePlan.overdueOnly(now, emptyMap(), base).isEmpty())
    }

    // ---------------------------------------------------------------- 文案

    @Test
    fun `间隔写成给人看的话`() {
        assertEquals("每 2 小时", CarePlan.humanInterval(120))
        assertEquals("每 3 小时", CarePlan.humanInterval(180))
        assertEquals("每 30 分钟", CarePlan.humanInterval(30))
        assertEquals("按需", CarePlan.humanInterval(0))
    }

    @Test
    fun `逾期写成给人看的话`() {
        assertEquals("45 分钟", CarePlan.humanOverdue(45))
        assertEquals("2 小时", CarePlan.humanOverdue(120))
        assertEquals("2 小时 15 分", CarePlan.humanOverdue(135))
    }

    // ---------------------------------------------------------------- 记录

    @Test
    fun `lastDone 取最近的那一次`() {
        val events = listOf(
            CareEvent(1000L, CareEvent.KIND_DONE, CarePlan.TURN, "翻身"),
            CareEvent(3000L, CareEvent.KIND_DONE, CarePlan.TURN, "翻身"),
            CareEvent(2000L, CareEvent.KIND_DONE, CarePlan.SKIN, "皮肤检查"),
            CareEvent(9999L, CareEvent.KIND_NEED, "N02", "身上疼") // 病人说的不算完成
        )
        val m = CareLog.lastDone(events)
        assertEquals(3000L, m[CarePlan.TURN])
        assertEquals(2000L, m[CarePlan.SKIN])
        assertNull("need 不该被当成完成记录", m["N02"])
    }

    @Test
    fun `日报把护理动作和他说的话分开算`() {
        val now = 1_700_000_000_000L // 固定时刻，dayStart 由它推
        val base = CareLog.dayStart(now) + 3600_000L
        val events = listOf(
            CareEvent(base + 1000L, CareEvent.KIND_DONE, CarePlan.TURN, "翻身"),
            CareEvent(base + 2000L, CareEvent.KIND_DONE, CarePlan.TURN, "翻身"),
            CareEvent(base + 3000L, CareEvent.KIND_DONE, CarePlan.SKIN, "皮肤检查"),
            CareEvent(base + 4000L, CareEvent.KIND_NEED, "N02", "身上疼"),
            CareEvent(base + 5000L, CareEvent.KIND_NEED, "N02", "身上疼"),
            CareEvent(base + 6000L, CareEvent.KIND_NEED, "N01", "想喝水")
        )
        val s = CareLog.summary(events, now, "老陈")
        assertTrue(s, s.contains("翻身 2 次"))
        assertTrue(s, s.contains("皮肤检查 1 次"))
        assertTrue(s, s.contains("身上疼 2 次"))
        assertTrue(s, s.contains("老陈说过"))
    }

    @Test
    fun `没有记录时日报不装作有事`() {
        val now = 1_700_000_000_000L
        assertEquals("今天还没有记录。", CareLog.summary(emptyList(), now, "老陈"))
    }

    @Test
    fun `跨天的记录不算进今天`() {
        val now = 1_700_000_000_000L
        val yesterday = CareLog.dayStart(now) - 3600_000L
        val events = listOf(
            CareEvent(yesterday, CareEvent.KIND_DONE, CarePlan.TURN, "翻身")
        )
        assertTrue(CareLog.today(events, now).isEmpty())
        // 但 lastDone 还是要看见昨天那次 —— 否则今天一开机就报"从没翻过身"
        assertEquals(yesterday, CareLog.lastDone(events)[CarePlan.TURN])
    }

    @Test
    fun `tally 按次数从多到少`() {
        val events = listOf(
            CareEvent(1L, CareEvent.KIND_NEED, "N01", "想喝水"),
            CareEvent(2L, CareEvent.KIND_NEED, "N02", "身上疼"),
            CareEvent(3L, CareEvent.KIND_NEED, "N01", "想喝水"),
            CareEvent(4L, CareEvent.KIND_NEED, "N01", "想喝水")
        )
        val t = CareLog.tally(events, CareEvent.KIND_NEED)
        assertEquals("想喝水" to 3, t[0])
        assertEquals("身上疼" to 1, t[1])
    }
}
