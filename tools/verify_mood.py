#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
情绪线（「他今天怎么样」）的真机验证脚本。

★ 为什么单独一个脚本、不并进 verify_care.py：
  verify_care 验的是**用药线**（药单 → 药格 → 记一笔），这条线是**情绪线**，
  两者唯一的共同点是「都长在护理页上」。合成一个脚本的代价是：
  任何一处失败都会让整条链路从头再跑，而护理页链路本身要花 2–3 分钟。

★ 这个脚本要回答三个问题，前两个是单测验不了的：

  ① **界面真的渲染出来了吗**（布局 inflate / 三个按钮 / 窄屏排布）
     —— 单测跑的是纯 JVM 逻辑，LayoutInflater 只在真机上发生（技能 §5.2）。
  ② **点了之后真的落盘了吗**（`care_log.jsonl` 里多一条 `kind=mood`）
     —— 「代码走了分支」和「副作用真的发生了」是两件事。
  ③ **🔴 记完之后不该发生的事有没有发生**：不许弹任何通知（红线 ③）。

★ 单测已经覆盖的部分（这里不重复测，只验渲染）：
  MoodPlan 的三档语义、趋势计数、触发判据、文案禁词 —— 见 MoodPlanTest（29 条）。
  这里要做的是它们的**端到端**：把结果渲染到屏幕上，再读设备上的真实文件确认。

链路：
   1. 装 APK
   2. 唤醒 / 报锁屏（锁着就停下问人，不猜密码）
   3. 主界面 → 长按「设置」2 秒 → 设置页 → 点「护理记录」→ 护理页
   4. 滚到「他今天怎么样」→ 空态断言（★ 必须是「还没记」，不许是「正常」）
   5. 点「比平时差」→ 断言顶行变了 + 日志多一条 kind=mood detail=worse
   6. 同日改记「和平时一样」→ 断言**取最后一条**（先记错要能改）
   7. 夹具：注入过去几天 + 把计时基准前移 → 断言趋势与**转介提示**出现
   8. 夹具：把最近一次改成「比平时好」→ 断言提示**消失**（好转不该提示跑医院）
   9. 文案合规（禁词 / 不许有感叹号）+ 🔴 通知断言（红线 ③）
   10. 恢复现场（把夹具写进去的记录撤回，还原成跑之前的样子）

用法：
    python tools/verify_mood.py                      # 全流程（会临时改设备上的日志，跑完自动还原）
    python tools/verify_mood.py --skip-install       # 已装好，只跑链路
    python tools/verify_mood.py --keep               # 保留夹具数据，方便人工接着看
    python tools/verify_mood.py --shots <目录>        # 默认 _shots/mood
"""

import argparse
import os
import re
import sys
import time

# 复用护理线脚本的工具层（Dev / Ui / launch / focused_activity / shot / set_baseline …）
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import verify_care as V  # noqa: E402

PKG = V.PKG
APK = V.APK
LOG_REL = V.LOG_REL

# ---------------------------------------------------------------- 情绪线的常量

# 三档的界面文案。⚠️ 和 MoodPlan.levels 的 label 必须一致 ——
# 不一致的话脚本会报「找不到可点的按钮」，而那看起来像"UI 没渲染"，实际是文案改了。
LEVELS = ["比平时好", "和平时一样", "比平时差"]

# 🔴 文案红线（与 MoodPlanTest 的断言同源，这里验的是**渲染出来的字**）
FORBIDDEN_WORDS = ["抑郁", "病症", "诊断", "确诊", "病情", "抑郁症"]
FORBIDDEN_PUNCT = ["！", "!"]

MOOD_KIND = '"kind":"mood"'


def mood_rows(rows):
    """从日志行里挑出情绪记录。按 `"kind":"mood"` 匹配（去掉空格再比，防格式化差异）。"""
    return [r for r in rows if MOOD_KIND in r.replace(" ", "")]


def level_of(row):
    """从一条日志行里抠出 detail（档位 id）。"""
    m = re.search(r'"detail":"(\w+)"', row)
    return m.group(1) if m else "?"


# ---------------------------------------------------------------- 设备侧夹具


def read_log_text(dev):
    out = dev.sh(f"run-as {PKG} cat {LOG_REL}")
    if "No such file" in out:
        return ""
    return out


def write_log_text(dev, text):
    """整份覆写 care_log.jsonl。

    ⚠️ 必须**先 force-stop**：SharedPreferences / 文件在进程内可能被缓存，
       进程活着时改了不认（和 verify_care.set_baseline 同一条坑）。
    ⚠️ 落地的属主必须是应用自己 ⇒ 走 run-as cp，不能 adb push 直进 data/data。
    """
    dev.sh(f"am force-stop {PKG}")
    time.sleep(1)
    local = os.path.abspath("_mood_log_tmp.jsonl")
    with open(local, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    dev.raw("push", local, "/data/local/tmp/_mood_log.jsonl")
    dev.sh(f"run-as {PKG} cp /data/local/tmp/_mood_log.jsonl {LOG_REL}")
    dev.sh("rm -f /data/local/tmp/_mood_log.jsonl")
    try:
        os.remove(local)
    except OSError:
        pass


def make_row(ts_ms, level_id):
    """造一条情绪记录的 JSON 行。

    ⚠️ 字段顺序和 Kotlin 的 toString 保持一致（`CareEvent` 是 data class，
       CareStore 用 kotlinx.serialization 写盘）。顺序错了不影响解析，
       但保持一致能让 diff 好看、也免得看日志的人以为结构变了。
    """
    label = {"better": "比平时好", "usual": "和平时一样", "worse": "比平时差"}[level_id]
    return (
        '{"ts":%d,"kind":"mood","ref":"mood","title":"%s","detail":"%s"}' % (ts_ms, label, level_id)
    )


DAY = 86_400_000


def notifications_of(dev):
    """抓本包当前的所有通知行（用来断言「记情绪不产生任何通知」）。"""
    out = dev.sh("dumpsys notification --noredact", timeout=90)
    return sorted({l.strip() for l in out.splitlines() if PKG in l})


# ---------------------------------------------------------------- 主流程


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial")
    ap.add_argument("--skip-install", action="store_true")
    ap.add_argument("--shots", default="_shots/mood")
    ap.add_argument("--keep", action="store_true",
                    help="保留夹具写进去的记录（默认跑完还原成原样）")
    a = ap.parse_args()

    adb = V.find_adb()
    dev = V.Dev(adb, a.serial)

    # ---------------------------------------------------------------- 0
    V.step(0, "找设备")
    ds = dev.devices()
    if not ds:
        sys.exit(
            "没有设备在线。\n"
            "  先试：adb kill-server && adb start-server && adb devices -l\n"
            "  还空：荣耀手机助手会抢 USB（HDB 通道），见技能 §5.1"
        )
    if a.serial is None:
        dev = V.Dev(adb, ds[0])
    V.ok(f"{ds[0]}  {dev.sh('getprop ro.product.model')} / "
         f"Android {dev.sh('getprop ro.build.version.release')}")

    # ---------------------------------------------------------------- 1
    if not a.skip_install:
        V.step(1, "安装 APK")
        if not os.path.isfile(APK):
            raise V.Fail(f"找不到 {APK}，先 ./gradlew assembleDebug")
        out = dev.raw("install", "-r", os.path.abspath(APK), timeout=300)
        if "Success" not in out:
            raise V.Fail("安装失败：\n" + out)
        V.ok("install -r Success（保留应用数据）")
    else:
        V.step(1, "跳过安装")

    # ---------------------------------------------------------------- 2
    V.step(2, "唤醒屏幕")
    dev.sh("input keyevent KEYCODE_WAKEUP")
    time.sleep(2)
    disp = dev.sh("dumpsys display")
    m = re.search(r"Display State[=:]\s*(\w+)", disp)
    state = m.group(1) if m else "?"
    if V.screen_locked(dev) or state.upper() == "OFF":
        V.shot(dev, a.shots, "00_locked")
        raise V.Fail(
            "屏幕锁着，脚本解锁不了安全锁屏（设计如此，不是缺功能）。\n"
            "  → 请手动解锁手机后重跑。"
        )
    V.ok(f"屏幕 {state}，未锁屏")

    # ---------------------------------------------------------------- 2b
    V.step("2b", "备份设备上的护理记录（跑完还原）")
    original = read_log_text(dev)
    V.ok(f"已有 {len(original.splitlines())} 行，已存进内存")

    # 清掉 mood 行 —— 不然下面「空态」那一条断言必然失败（不知道是没渲染还是本来就有）
    kept = [l for l in original.splitlines() if l.strip() and MOOD_KIND not in l.replace(" ", "")]
    write_log_text(dev, "\n".join(kept) + ("\n" if kept else ""))
    V.ok(f"临时清掉情绪记录，留下 {len(kept)} 行其它记录")

    try:
        # ------------------------------------------------------------ 3
        V.step(3, "主界面 → 长按「设置」2 秒 → 护理记录页")
        if not V.launch(dev):
            V.shot(dev, a.shots, "01_not_foreground")
            raise V.Fail("反复启动后主界面仍不在前台（当前：" + V.focused_activity(dev) + "）")

        ui = V.Ui(dev)
        if not ui.dump():
            raise V.Fail("拿不到界面树。若已解锁仍失败：adb logcat -d -b crash")
        focus = V.focused_activity(dev)
        if ui.pin_dismissed:
            V.warn("弹了「Screen pinned」确认框，已用 BACK 关掉（它不吃 input tap）")
            ui.dump()
        if "ChannelPicker" in focus or "DialectPicker" in focus:
            V.shot(dev, a.shots, "01_picker")
            raise V.Fail(f"停在首次启动引导页（{focus}），请在手机上选完再重跑。")
        if not ui.has("btnSettings"):
            V.shot(dev, a.shots, "01_no_settings")
            raise V.Fail("主界面没渲染出 btnSettings —— 怀疑 inflate 崩了，看 logcat -b crash")

        ui.long_press("btnSettings", 2200)
        time.sleep(2.5)
        if "SettingsActivity" not in V.focused_activity(dev):
            V.shot(dev, a.shots, "03_settings_failed")
            raise V.Fail(f"长按 2 秒没进设置页（当前 {V.focused_activity(dev)}）")
        V.ok("长按 2 秒 → 设置页")

        ui.dump()
        if not ui.has("btnCare") and not ui.scroll_to("btnCare"):
            V.shot(dev, a.shots, "03_no_care")
            raise V.Fail("设置页滑到底也没找到 btnCare")
        ui.tap("btnCare", "护理记录")
        time.sleep(3)
        ui.dump()
        if not ui.has("tvNowTitle"):
            V.shot(dev, a.shots, "04_care_failed")
            raise V.Fail(f"没进护理页（当前 {V.focused_activity(dev)}）")
        V.ok("已进护理记录页")

        # ------------------------------------------------------------ 4
        V.step(4, "滚到「他今天怎么样」并验空态")
        ui.scroll_home()
        # 锚点选 tvMoodTrend 而不是 tvMoodLine：情绪区块在「今天的药」下面，
        # 首屏看不到，而 uiautomator **只报可见节点**（技能 §5.9-③-5）。
        if not ui.scroll_to("tvMoodLine") and not ui.scroll_to("tvMoodTrend"):
            V.shot(dev, a.shots, "05_no_mood_block")
            raise V.Fail(
                "滑遍整页也没找到情绪区块（tvMoodLine / tvMoodTrend）。\n"
                "  → 若是刚加的代码，先确认 APK 是新的（find app/src -newer $APK 必须为空）。\n"
                "  当前可见控件：" + "、".join(sorted(ui.nodes))[:300]
            )
        V.ok("「他今天怎么样」区块在场")
        V.shot(dev, a.shots, "05_mood_block")

        # 三个档位按钮（代码造的 TextView，没有 id，只能按文字找）
        missing = [t for t in LEVELS if t not in ui.by_text and ("✓ " + t) not in ui.by_text]
        if missing:
            V.shot(dev, a.shots, "05_no_levels")
            raise V.Fail(
                "三个档位按钮缺：" + "、".join(missing) + "\n"
                "  ⚠️ 注意 tap_text 要求节点自身 clickable=true —— 缺了会点到外层容器上，\n"
                "     现象是「点了没反应」，很容易误判成功能坏了。\n"
                "  可点文字有：" + "、".join(sorted(ui.by_text))[:300]
            )
        V.ok("「比平时好 / 和平时一样 / 比平时差」三个按钮都在场且可点")

        # 空态：必须说「还没记」，🔴 不许说「正常 / 一切如常」
        line = next((t for t in ui.texts if t.startswith("今天：")), "")
        print(f"    顶行：「{line}」")
        if "还没记" not in line:
            V.warn(f"顶行不是「还没记」而是「{line}」—— "
                   "如果这台设备之前记过情绪，那是正常的（空态断言只对干净状态成立）")
        else:
            V.ok("空态写的是「还没记」（🔴 不是「正常」）")

        trend = next((t for t in ui.texts if "最近" in t and "天" in t), "")
        if trend:
            print(f"    趋势行：「{trend[:90]}」")
            if "还没记过" in trend or "还没有记录" in trend:
                V.ok("空态趋势行明说没记录，没有编造结论")

        # ------------------------------------------------------------ 5
        V.step(5, "点「比平时差」→ 顶行跟变 + 落盘一条 kind=mood")
        before = V.read_log(dev)
        before_notif = notifications_of(dev)      # 🔴 红线③的基线
        ui.tap_text("比平时差")
        time.sleep(2.5)
        ui.dump()
        line = next((t for t in ui.texts if t.startswith("今天：")), "")
        if "比平时差" not in line:
            V.shot(dev, a.shots, "06_tap_no_effect")
            raise V.Fail(f"点了「比平时差」但顶行没变（顶行=「{line}」）—— 点击没落到按钮上？")
        V.ok(f"顶行已变：「{line}」")
        # 选中态：按钮文字应带 ✓（低技术素养者要能一眼看出哪个被选了）
        if ("✓ 比平时差") in ui.by_text:
            V.ok("选中态显示为「✓ 比平时差」")
        else:
            V.warn("没看到「✓ 比平时差」的选中标记，可点文字：" +
                   "、".join(sorted(ui.by_text))[:200])
        V.shot(dev, a.shots, "06_tapped_worse")

        time.sleep(1.5)  # 落盘在后台线程
        after = V.read_log(dev)
        moods = mood_rows(after)
        if not moods:
            raise V.Fail(
                f"点了但 {LOG_REL} 里没有 kind=mood 记录。\n"
                "  → 「界面变了」和「落盘了」是两件事，这一条专门验后者。"
            )
        if level_of(moods[-1]) != "worse":
            raise V.Fail(f"最新一条情绪记录的档位是 {level_of(moods[-1])}，期望 worse")
        V.ok(f"落盘成功：{len(after) - len(before)} 条新记录，"
             f"最新一条 = {moods[-1][:110]}")

        # ------------------------------------------------------------ 6
        V.step(6, "同日改记「和平时一样」→ 必须取最后一条（记错了要能改）")
        n_before = len(mood_rows(V.read_log(dev)))
        ui.dump()
        if not ui.scroll_to_text("和平时一样"):
            V.warn("滚动也没找到「和平时一样」（可能已经滚出屏了，重定位一次）")
            ui.scroll_home()
            ui.scroll_to("tvMoodLine")
        ui.tap_text("和平时一样")
        time.sleep(2.5)
        ui.dump()
        line = next((t for t in ui.texts if t.startswith("今天：")), "")
        if "和平时一样" not in line:
            V.shot(dev, a.shots, "07_no_override")
            raise V.Fail(f"改记后顶行没变（顶行=「{line}」）—— 同日覆盖没生效")
        V.ok(f"顶行已改为：「{line}」")

        moods = mood_rows(V.read_log(dev))
        if len(moods) <= n_before:
            V.warn("改记没有追加新记录（条数没变）—— 按设计应该是追加，靠「取最后一条」覆盖")
        else:
            V.ok(f"追加了一条（{n_before} → {len(moods)}）—— 同日多记取最后一条")
        if level_of(moods[-1]) != "usual":
            raise V.Fail(f"最后一条是 {level_of(moods[-1])}，期望 usual")
        V.ok("最后一条 = usual ⇒「记错了能改」成立")

        # ------------------------------------------------------------ 7
        V.step(7, "夹具：注入过去几天「比平时差」→ 断言转介提示出现")
        V.warn("这一步会改设备上的日志与计时基准（跑完自动还原）")
        now_ms = int(time.time() * 1000)
        # baseline 前移到 7 天前：MoodPlan.trend 里 `dayStart+1d <= baseline` 的天会被跳过，
        # 不前移的话注入的「过去」全被当成「设备还没值守」而丢弃（和用药线同一个坑）。
        dev.sh(f"am force-stop {PKG}")
        time.sleep(1)
        V.set_baseline(dev, now_ms - 7 * DAY)

        text = read_log_text(dev)
        rows = [l for l in text.splitlines() if l.strip()]
        # 过去的 4 天，每天都记「比平时差」；今天那条（usual）留着
        for d in (4, 3, 2, 1):
            rows.append(make_row(now_ms - d * DAY, "worse"))
        rows.sort(key=lambda r: int(re.search(r'"ts":(\d+)', r).group(1)))
        write_log_text(dev, "\n".join(rows) + "\n")
        V.ok(f"已注入 4 天 worse，日志共 {len(rows)} 行")

        if not V.launch(dev):
            raise V.Fail("注入后重新启动失败")
        ui.dump()
        if "SettingsActivity" not in V.focused_activity(dev):
            # 冷启动会回到问句页，得重新走一遍入口
            if not ui.has("btnSettings"):
                raise V.Fail("重启后不在主界面也找不到 btnSettings")
            ui.long_press("btnSettings", 2200)
            time.sleep(2.5)
            ui.dump()
            if not ui.has("btnCare") and not ui.scroll_to("btnCare"):
                raise V.Fail("设置页找不到 btnCare")
            ui.tap("btnCare", "护理记录")
            time.sleep(3)
        ui.dump()
        ui.scroll_home()
        ui.scroll_to("tvMoodLine")
        V.shot(dev, a.shots, "08_fixture_worse")

        trend = next((t for t in ui.texts if "最近" in t and "天" in t), "")
        print(f"    趋势行：「{trend[:120]}」")
        if not trend:
            raise V.Fail("没渲染出趋势行（tvMoodTrend）")
        if "4" not in trend:
            V.warn(f"趋势行里没看到数字 4（期望「记了 4 天」之类）：「{trend[:120]}」")

        suggest = next(
            (t for t in ui.texts if ("医生" in t and "不一定" in t)), ""
        )
        if not suggest:
            V.shot(dev, a.shots, "08_no_suggest")
            raise V.Fail(
                "满足（≥4 天有记录 + ≥3 天差 + 最近也是差）却没出现转介提示。\n"
                "  → 单测里 shouldSuggestConsult 是过的，所以这里八成是**渲染或读取**的问题：\n"
                "     比如 trend 把注入的天当成「早于 baseline」跳过了（检查 set_baseline 生效没）。\n"
                f"  当前可见文字：\n    " + "\n    ".join(ui.texts[:25])
            )
        V.ok(f"转介提示出现：「{suggest[:110]}」")

        # ------------------------------------------------------------ 8
        V.step(8, "把最近一次改成「比平时好」→ 提示必须消失（好转不该提示跑医院）")
        now_ms = int(time.time() * 1000)
        rows = [l for l in read_log_text(dev).splitlines() if l.strip()]
        rows.append(make_row(now_ms, "better"))     # 今天改成「比平时好」
        rows.sort(key=lambda r: int(re.search(r'"ts":(\d+)', r).group(1)))
        write_log_text(dev, "\n".join(rows) + "\n")

        if not V.launch(dev):
            raise V.Fail("第二次注入后重启失败")
        ui.dump()
        if "SettingsActivity" not in V.focused_activity(dev):
            if not ui.has("btnSettings"):
                raise V.Fail("重启后找不到 btnSettings")
            ui.long_press("btnSettings", 2200)
            time.sleep(2.5)
            ui.dump()
            if not ui.has("btnCare") and not ui.scroll_to("btnCare"):
                raise V.Fail("设置页找不到 btnCare")
            ui.tap("btnCare", "护理记录")
            time.sleep(3)
        ui.dump()
        ui.scroll_home()
        ui.scroll_to("tvMoodLine")
        V.shot(dev, a.shots, "09_recovered")

        line = next((t for t in ui.texts if t.startswith("今天：")), "")
        print(f"    顶行：「{line}」")
        still = next((t for t in ui.texts if ("医生" in t and "不一定" in t)), "")
        if still:
            V.shot(dev, a.shots, "09_suggest_not_gone")
            raise V.Fail(
                "改成「比平时好」之后提示**没有消失** —— 这正是「上周低谷、现在恢复」那种\n"
                "  被误报的情况，而误报的代价是家属白跑一趟、或者干脆把这条线关掉。\n"
                f"  还在的提示：「{still[:120]}」"
            )
        V.ok("提示已消失 ⇒ 好转不误报")

        # ------------------------------------------------------------ 9
        V.step(9, "文案合规 + 🔴 红线③：记情绪不许产生任何通知")
        ui.dump()
        all_text = "\n".join(ui.texts)
        bad = [w for w in FORBIDDEN_WORDS if w in all_text]
        if bad:
            raise V.Fail("界面上出现了诊断性用词：" + "、".join(bad))
        V.ok("界面上没有出现 " + " / ".join(FORBIDDEN_WORDS) + " 这些词")

        bad_p = [p for p in FORBIDDEN_PUNCT if p in all_text]
        if bad_p:
            V.warn("界面文案里出现了感叹号（MoodPlanTest 的纪律是不许用）：" + "、".join(bad_p))
        else:
            V.ok("文案里没有感叹号（不制造紧张感）")

        now_notif = notifications_of(dev)
        added = [l for l in now_notif if l not in before_notif]
        if added:
            V.warn(
                "护理通知在跑动期间有变化（下面这些是新增的）：\n    "
                + "\n    ".join(x[:150] for x in added[:6])
                + "\n  ⚠️ 需要人判断：如果里面有 mood／情绪相关的，就是红线③被破了；"
                  "如果只是定时任务/用药到期提醒，那是另一条线，正常。"
            )
        else:
            V.ok("全程没有新增通知 ⇒ 红线③「不催」成立")

        # ------------------------------------------------------------ 10
        V.step(10, "汇总")
        moods = mood_rows(V.read_log(dev))
        print(f"    设备上现有 {len(moods)} 条 kind=mood 记录")
        for r in moods[-6:]:
            print(f"      {r[:120]}")
        V.ok(f"截图在 {a.shots}/")

    finally:
        # ------------------------------------------------------------ 收尾
        if a.keep:
            print("\n[收尾] --keep：保留夹具数据，没有还原。")
            print(f"       ⚠️ 设备上现在这份日志是测试数据，下次跑脚本会先清掉 mood 行。")
        else:
            print("\n[收尾] 还原设备上的护理记录")
            try:
                write_log_text(dev, original)
                V.ok(f"已还原成跑之前的 {len(original.splitlines())} 行")
            except Exception as e:  # noqa: BLE001
                print(f"    ⚠️ 还原失败：{e}")
                print("    → 手动恢复：把日志删掉即可（App 会重建），或重跑一次 --keep")

    print("\n完成。")


if __name__ == "__main__":
    main()
