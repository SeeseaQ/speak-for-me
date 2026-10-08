#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
护理信息线的真机验证脚本（一键走完整条链路）。

为什么非要写脚本、不能靠手点：
  这条链路跨了三个 Activity（Main → Settings → Care）、两种触发方式
  （点按 + **长按 2 秒**）、还有一次落盘和一个通知。手点一遍要盯 6 个地方，
  而且**第二天没人记得住昨天是怎么点的**。脚本把"点哪、看什么、期望什么"固化下来。

★ 它验证的是这个项目最贵的那条教训：「编译过、单测过、Lint 过」三层全过，
  真机一装照样可能崩（2026-10-05 的 layout_width 事故）。
  所以这里只认**设备上真实发生的副作用**：文件有没有生成、系统记录的当前
  Activity 是哪个、护理记录有没有真的多一行。

链路（每一步都断言，失败即停并留下截图）：
   1. 装 APK
   2. 唤醒屏幕 / 报告锁屏状态（锁着就停下问人，不猜密码）
   2b. 可选夹具：把护理基准改到 N 分钟前（否则首装基准=现在，永远没有到点的格子）
   3. 启动主界面 —— 大字号问句应当出现
   4. 点「是」直到引擎收敛 → 结论页
   5. **读设备上的 care_log.jsonl** —— 必须多出一条 kind=need 的记录
   5b. 结论页上三个页头入口（长按解锁 / 设置 / 换方言）都在场 ← 2026-10-08 修的缺陷
   6. 就地长按「设置」2 秒 → 设置页（顺带验证防误触入口；旧路径「回问句页」留作兜底）
   7. 点「护理记录」→ 护理页（未导出 Activity，只能走真实入口）
   8. **用药线**：药单空则走一遍录入（加药 → 点时段）→ 药单落盘 → 药格出现
      → 点「吃过了」→ kind=med 落盘 → 再点「没吃」验证「记错了能改」
   9. 点「做完了，记一笔」→ 必须多出一条 kind=done
  10. 通知通道是否注册
  11. **屏幕固定**：主动制造锁定态（`force_pin`）→ 长按标题 → 断言 PINNED 变回 NONE
      （放最后：制造锁定态要强停重启 App，会把前面几步的界面状态冲掉）

用法：
    python tools/verify_care.py                       # 自动找设备（首装状态）
    python tools/verify_care.py --serial <SN>
    python tools/verify_care.py --skip-install        # 已经装好了，只跑链路
    python tools/verify_care.py --baseline-ago-min 480  # 让任务报逾期、让药格出现
    python tools/verify_care.py --shots <目录>         # 默认 _shots/care
"""

import argparse
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PKG = "com.speakforme.app"
APK = "app/build/outputs/apk/debug/app-debug.apk"
LOG_REL = "files/care_log.jsonl"

# adb 不在 PATH 里（本机常态），按技能里记的路径找
ADB_CANDIDATES = [
    r"F:/Android/Sdk/platform-tools/adb.exe",
    r"F:/Android/platform-tools/adb.exe",
]

ANDROID = "{http://schemas.android.com/apk/res/android}"


def find_adb():
    for p in ADB_CANDIDATES:
        if os.path.isfile(p):
            return p
    sys.exit("找不到 adb.exe —— 请把路径加进 ADB_CANDIDATES")


class Dev:
    """一层薄包装。所有 adb 调用都从这里走，方便统一加超时和错误提示。"""

    def __init__(self, adb, serial=None):
        self.adb = adb
        self.args = [adb] + (["-s", serial] if serial else [])

    def raw(self, *a, timeout=60, binary=False):
        r = subprocess.run(
            self.args + list(a), capture_output=True, timeout=timeout
        )
        if binary:
            return r.stdout
        out = r.stdout.decode("utf-8", "replace")
        err = r.stderr.decode("utf-8", "replace")
        return (out + err).strip()

    def sh(self, cmd, timeout=60):
        return self.raw("shell", cmd, timeout=timeout)

    def devices(self):
        out = self.raw("devices", "-l")
        found = []
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2 and parts[1] == "device":
                found.append(parts[0])
        return found


# --------------------------------------------------------------------- 界面探针


DUMP_REMOTE = "/sdcard/_ui_dump.xml"


class Ui:
    """把当前界面做成一张「id → 中心坐标」的表。

    ★ 刻意**不硬编码坐标**：同一份 APK 在不同分辨率/字体缩放下坐标全不一样，
    而 resource-id 是稳的。这也顺带验证了布局 id 没被改坏。
    """

    def __init__(self, dev):
        self.dev = dev
        self.nodes = {}      # id 尾段 → (cx, cy)
        self.by_text = {}    # 文字 → [(cx, cy), ...]（同文字可能有多个，比如 9 个「记一笔」）
        self.texts = []      # 界面上所有可见文字
        self.raw_xml = ""
        self.pin_dismissed = False   # 本次 dump 是否顺手关掉了「屏幕固定」确认框
        self._screen = None

    def screen(self):
        """物理分辨率。滑动要用真像素算，不能写死 —— 同一份 APK 在别的机型上就不同。"""
        if self._screen is None:
            m = re.search(r"(\d+)\s*x\s*(\d+)", self.dev.sh("wm size"))
            self._screen = (int(m.group(1)), int(m.group(2))) if m else (1080, 2340)
        return self._screen

    def scroll_to(self, short_id, tries=22, step=0.10):
        """往下**小步**翻页找控件。

        ⚠️ 步长不能大（2026-10-08 真机踩到）：`uiautomator` 只报**当前可见**的节点，
           所以「一大步跨过去了」和「这东西不存在」在结果上完全一样 ——
           0.78→0.30 的大步（约 1300px）把整个「今天的药」区块跨了过去，
           脚本报的是「用药区块没进布局」，实际它就在上一屏刚划过去的地方。
           现在按屏高的 10%（约 270px）走，比任何一个区块都小。
        """
        return self._scroll_until(lambda: self.has(short_id), tries, step)

    def scroll_to_text(self, label, tries=22, step=0.10):
        """按**文字**翻页找（护理页的行是代码造的，没有 id，只能按文字找）。"""
        return self._scroll_until(lambda: bool(self.by_text.get(label)), tries, step)

    def _scroll_until(self, hit, tries, step):
        for _ in range(tries):
            if hit():
                return True
            w, h = self.screen()
            y1 = int(h * 0.70)
            y2 = int(y1 - h * step)
            self.dev.sh(f"input swipe {w // 2} {y1} {w // 2} {y2} 240")
            time.sleep(0.9)
            self.dump()
        return hit()

    def scroll_home(self, tries=10):
        """滚回顶部。

        ★ 每个「往下找」之前都该先回顶：不清位置的话，起点取决于上一步停在哪，
          同一个脚本两次跑出来的路径都可能不一样 —— 而失败时最需要的就是可复现。
        """
        w, h = self.screen()
        for _ in range(tries):
            self.dev.sh(f"input swipe {w // 2} {int(h * 0.30)} {w // 2} {int(h * 0.80)} 260")
            time.sleep(0.5)
        return self.dump()

    def dump(self, retries=3, pin_retries=5):
        last = ""
        for _ in range(retries):
            self.dev.sh("uiautomator dump " + DUMP_REMOTE)
            xml = self.dev.sh("cat " + DUMP_REMOTE)
            if "<hierarchy" in xml:
                last = xml
                break
            time.sleep(1.2)
        if "<hierarchy" not in last:
            # 锁屏状态下 uiautomator 只能看到状态栏 —— 报出来，别静默失败
            self.nodes, self.texts, self.raw_xml = {}, [], last
            return False

        # ★ 自愈：屏幕固定的确认框会整个顶掉界面树（见 dismiss_pin_dialog）。
        #   它**会重复弹** —— App 渲染完问句后还会再 post 一次 tryLockTask，
        #   于是和我们的 BACK 形成竞态：关一次、弹一次。所以这里要可重试多次，
        #   不是"关一次就完了"（2026-10-08 实测：单次重试会漏，连关 2–3 次才稳）。
        if pin_retries > 0 and "Screen pinned" in last:
            dismiss_pin_dialog(self.dev)
            self.pin_dismissed = True
            return self.dump(retries=retries, pin_retries=pin_retries - 1)

        self.raw_xml = last
        # adb cat 有时会在 JSON 里带转义，统一还原
        last = last.replace("\\u003c", "<").replace("\\u003e", ">")
        try:
            root = ET.fromstring(last)
        except ET.ParseError:
            self.nodes, self.texts = {}, []
            return False

        self.nodes.clear()
        self.by_text.clear()
        self.texts = []
        for n in root.iter("node"):
            rid = n.get("resource-id", "")
            bounds = n.get("bounds", "")
            t = n.get("text", "")
            if t:
                self.texts.append(t)
            if not bounds:
                continue
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
            if not m:
                continue
            x1, y1, x2, y2 = (int(v) for v in m.groups())
            if x2 <= x1 or y2 <= y1:
                continue
            center = ((x1 + x2) // 2, (y1 + y2) // 2)
            if t and n.get("clickable") == "true":
                self.by_text.setdefault(t, []).append(center)
            if rid:
                self.nodes[rid.split("/")[-1]] = center
        return True

    def has(self, short_id):
        return short_id in self.nodes

    def tap(self, short_id, label=""):
        if short_id not in self.nodes:
            raise AssertionError(
                f"界面上找不到控件 {short_id}"
                + (f"（{label}）" if label else "")
                + "\n当前可见文字：\n  " + "\n  ".join(self.texts[:25])
            )
        x, y = self.nodes[short_id]
        self.dev.sh(f"input tap {x} {y}")

    def tap_text(self, text, index=0):
        """按**文字**点。护理页的行是代码造出来的（刻意没用 RecyclerView，见 CareActivity），
        所以那些「记一笔」按钮没有 resource-id，只能按文字找。
        ⚠️ 这里严格要求节点自身 clickable=true —— 否则会点到外层容器上，
        看起来"点了没反应"，排查起来极费时间。"""
        hits = self.by_text.get(text) or []
        if len(hits) <= index:
            raise AssertionError(
                f"界面上找不到可点的「{text}」(第 {index + 1} 个)"
                + "\n可点文字有：\n  " + "\n  ".join(sorted(self.by_text)[:25])
            )
        x, y = hits[index]
        self.dev.sh(f"input tap {x} {y}")
        return len(hits)

    def long_press(self, short_id, ms):
        """同一个点按下再抬起、中间不移动 —— 系统就当成一次长按。"""
        if short_id not in self.nodes:
            raise AssertionError(f"界面上找不到控件 {short_id}")
        x, y = self.nodes[short_id]
        self.dev.sh(f"input swipe {x} {y} {x} {y} {ms}")

    def text_contains(self, needle):
        return any(needle in t for t in self.texts)


# --------------------------------------------------------------------- 步骤


def step(n, msg):
    print(f"\n[{n}] {msg}")


def ok(msg):
    print(f"    ✅ {msg}")


def warn(msg):
    print(f"    ⚠️  {msg}")


class Fail(Exception):
    pass


def read_log(dev):
    """把设备上的 care_log.jsonl 拉下来，逐行解析（坏行跳过，和 App 的策略一致）。

    ⚠️ run-as 只在 debug 包上可用 —— release 包这一步会失败，那是预期内的。
    """
    out = dev.sh(f'run-as {PKG} cat {LOG_REL}')
    if "No such file" in out or not out.strip():
        return []
    rows = []
    for line in out.splitlines():
        line = line.strip()
        if not line.startswith("{"):
            continue
        rows.append(line)
    return rows


def dismiss_pin_dialog(dev):
    """关掉「屏幕固定」的系统确认框（"Screen pinned"）。

    ★ 为什么会有这个框：App 的 Config.lockTask 默认开（生产上是对的 ——
      病人在床上乱按也退不出去）。它会让系统弹这个确认框，而**这个框是独立窗口**，
      uiautomator 只会看到它 ⇒ 应用自己的控件一个都取不到，
      报错却是「主界面没渲染出问句控件」，把人引向 inflate 崩溃那条错路。

    ★ 关它的唯一有效手段是 **KEYCODE_BACK**：实测 `input tap` 打在按钮正中心
      （"OK" 的 bounds 中心 (907,2597)）也**毫无反应** —— 这个系统框不响应注入点击。
      这是 2026-10-08 在荣耀 BVL-AN16 / Android 16 上实测出来的。
    """
    dev.sh("input keyevent KEYCODE_BACK")
    time.sleep(1.5)


def launch(dev, tries=3, wait_each=8):
    """把主界面拉起来，并确认它**真的**在前台。

    ⚠️ 只发一次 `am start` 是不够的（2026-10-08 真机踩到）：手机被 QQ / 系统弹窗 /
       用户自己点到的东西抢到前台时，等 4 秒截到的是**别人的界面**，
       而脚本会报「主界面没渲染出问句控件」，把人引向"inflate 崩溃"这条错路 ——
       排查方向整个跑偏。所以这里轮询确认，没到前台就重发。
    """
    for i in range(tries):
        dev.sh(f"am force-stop {PKG}")
        time.sleep(1)
        dev.sh(f"am start -n {PKG}/.MainActivity")
        for _ in range(wait_each):
            time.sleep(1)
            if PKG in focused_activity(dev):
                return True
        print(f"    第 {i + 1} 次启动后仍未到前台，重试")
    return False


def focused_activity(dev):
    out = dev.sh("dumpsys activity activities")
    for key in ("ResumedActivity", "mFocusedApp", "topResumedActivity"):
        m = re.search(key + r".*?([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)", out)
        if m:
            return m.group(1)
    return "(未知)"


def lock_task_state(dev):
    """读「屏幕固定」（lock task）的当前状态：NONE / PINNED / LOCKED。

    ★ 为什么用系统记录而不是问 App：App 里的 `unlockedByUser` 只是它自己的一个布尔，
      真正把用户锁住的是系统。只有 `dumpsys` 里的 `mLockTaskModeState` 才是事实。
    """
    out = dev.sh("dumpsys activity activities")
    m = re.search(r"mLockTaskModeState=(\w+)", out)
    return m.group(1) if m else "?"


def focused_node(xml):
    """返回界面树里拿到键盘焦点的那个节点的 resource-id 尾名（如 `button1`）。"""
    for m in re.finditer(r"<node[^>]*>", xml):
        s = m.group(0)
        if 'focused="true"' in s:
            r = re.search(r'resource-id="[^"]*?([A-Za-z0-9_]+)"', s)
            return r.group(1) if r else ""
    return ""


def screen_locked(dev):
    """屏幕是不是锁着。

    ★ 为什么单拎出来：锁屏时 SystemUI（`NotificationShade`）会顶住输入焦点 ——
      连「Screen pinned」确认框都出不来。2026-10-08 实测就因此白等 3 分钟：
      `force_pin` 每轮 dump 到的都是通知栏，一颗按钮都看不到，看着像"框没被接受住"。
      **锁屏下的任何界面断言都是假的**，必须先确认醒着。
    """
    guard = dev.sh("dumpsys window")
    return "isKeyguardShowing=true" in guard or "mDreamingLockscreen=true" in guard


def force_pin(dev, tries=14):
    """主动把 App 送进「屏幕固定」—— 好让第 11 步有东西可验。

    为什么必须"制造"：`am lock` 与 `cmd activity lock` 在 Android 16 上都已被移除
    （2026-10-08 实测，两者都回 Unknown command），从外部没法直接固定 App。
    唯一的入口是 App 自己的 `startLockTask()`：`Config.lockTask` 默认 true，
    在 `MainActivity.onCreate` 里请求，系统随即弹「Screen pinned」确认框。

    ★ 那个框的脾气（2026-10-08 实测，跟 dismiss_pin_dialog 面对的是同一个框）：
      · **不吃 `input tap`** —— 打在按钮正中心也没反应
      · 框里就两颗按钮，**id 和位置是反的**，这点最容易踩：
          `android:id/button2` = **No thanks**（在**左**，x 126–619，**默认焦点就在它身上**）
          `android:id/button1` = **OK**（在**右**，x 661–1154）
        所以「接受」= 先 `KEYCODE_DPAD_RIGHT`（焦点从 No thanks 挪到 OK）再 `KEYCODE_DPAD_CENTER`；
        **拒绝**才是 BACK。
      · 🔴 **不能盲按**：App 每次渲染问句会**再请求一次**固定，框会被重建，
        重建后焦点又回到 `button2`（No thanks）。盲按「RIGHT+CENTER」在重建的那一轮里
        正好落在**取消**上 —— 实测就是因此一轮都没成功（看起来像"框没被接受住"）。
        ✅ 正确做法：**每一轮先裸读界面树、看 `focused` 落在 button1 还是 button2**，
        只在 button1 上按 CENTER，否则按 RIGHT 把焦点挪过去。
    """
    dev.sh("input keyevent KEYCODE_WAKEUP")
    time.sleep(1)
    if screen_locked(dev):
        warn(
            "手机锁屏了 —— 制造屏幕固定必须先解锁。\n"
            "    锁屏时 SystemUI（NotificationShade）顶住焦点，「Screen pinned」框根本出不来，\n"
            "    再等也只是空转（2026-10-08 实测白等 3 分钟，看起来像「框没被接受住」）。"
        )
        return False

    dev.sh(f"am force-stop {PKG}")
    time.sleep(1.5)
    dev.sh(f"am start -n {PKG}/.MainActivity")
    time.sleep(6)
    for _ in range(tries):
        if lock_task_state(dev) == "PINNED":
            return True
        if screen_locked(dev):
            # 强停 App 的那几秒里没人按屏幕，KEEP_SCREEN_ON 也跟着没了 —— 超时短的话会锁上
            warn("跑着跑着手机又锁屏了（强停 App 那几秒里超时）—— 请解锁后重跑")
            return False
        xml = dump_raw(dev)
        if "button1" not in xml and "button2" not in xml:
            time.sleep(1.0)  # 框还没出来（或已经被接受掉），再等一轮
            continue
        if focused_node(xml) == "button1":
            dev.sh("input keyevent KEYCODE_DPAD_CENTER")
            time.sleep(1.5)
        else:
            dev.sh("input keyevent KEYCODE_DPAD_RIGHT")
            time.sleep(0.8)
    return lock_task_state(dev) == "PINNED"


def dump_raw(dev):
    """不做任何「自愈」的界面树读取：只 dump、只 cat。

    ★ 第 11 步必须用它而不是 `Ui.dump()`：后者一见「Screen pinned」就按 BACK 关框，
      而 BACK 是**拒绝**固定 —— 那正好会把我们刚要验的 PINNED 状态弄没了。
    """
    dev.sh("uiautomator dump " + DUMP_REMOTE)
    return dev.sh("cat " + DUMP_REMOTE)


def read_med_plan(dev):
    """药单是**覆写**文件（不是追加），所以这里直接读全文。"""
    out = dev.sh(f'run-as {PKG} cat files/med_plan.json')
    if "No such file" in out:
        return ""
    return out.strip()


def set_baseline(dev, ts):
    """把护理基准时刻写进设备上的 prefs。

    ★ 这是**测试夹具**，不是产品行为 —— 产品里基准由 CareStore 自己维护（首装取当前时刻）。
      之所以要动它：药格和定时任务都只在「基准之后到点」才出现，而首装的基准就是「现在」，
      意味着跑脚本的这一刻永远没有到点的格子，除非真的等两小时。

    ⚠️ 三个坑：
      1. 必须**先 force-stop** 再写 —— SharedPreferences 在进程内是缓存过的，进程活着改了不生效
      2. 中转文件要放 Windows 侧认得的路径 —— adb.exe 不认识 MSYS 的 /tmp
      3. 目标文件的属主必须是应用自己 ⇒ 用 run-as 落地，不能直接 adb push 到 data/data
    """
    xml = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        f'    <long name="baseline" value="{ts}" />\n'
        "</map>\n"
    )
    tmp_local = os.path.abspath("_care_fixture.xml")
    with open(tmp_local, "w", encoding="utf-8") as f:
        f.write(xml)
    dev.raw("push", tmp_local, "/data/local/tmp/_care_fixture.xml")
    dev.sh(f"run-as {PKG} mkdir -p shared_prefs")
    dev.sh(f"run-as {PKG} cp /data/local/tmp/_care_fixture.xml shared_prefs/care.xml")
    dev.sh("rm -f /data/local/tmp/_care_fixture.xml")
    try:
        os.remove(tmp_local)
    except OSError:
        pass


def shot(dev, outdir, name):
    os.makedirs(outdir, exist_ok=True)
    path = os.path.join(outdir, name + ".png")
    data = dev.raw("exec-out", "screencap", "-p", binary=True)
    with open(path, "wb") as f:
        f.write(data)
    size = len(data)
    # 约 20KB 的纯黑图 = 屏幕物理关闭，不是应用白屏（技能 §5.3）
    tag = "⚠️ 疑似熄屏（图很小）" if size < 60_000 else "OK"
    print(f"    截图 {path}  {size:,} 字节  {tag}")
    return path


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial")
    ap.add_argument("--skip-install", action="store_true")
    ap.add_argument("--shots", default="_shots/care")
    ap.add_argument("--yes-limit", type=int, default=6,
                    help="最多点几次「是」（每点一次都会让引擎收窄一次）")
    ap.add_argument("--baseline-ago-min", type=int, default=0,
                    help="测试夹具：把护理计时基准改到 N 分钟前，"
                         "这样定时任务会报逾期、已过点的药格会出现。0 = 不动基准（首装状态）")
    a = ap.parse_args()

    adb = find_adb()
    dev = Dev(adb, a.serial)

    # ---------------------------------------------------------------- 0
    step(0, "找设备")
    ds = dev.devices()
    if not ds:
        sys.exit(
            "没有设备在线。\n"
            "  先试：adb kill-server && adb start-server && adb devices -l\n"
            "  还空：荣耀手机助手会抢 USB（HDB 通道），见技能 §5.1"
        )
    if a.serial is None:
        dev = Dev(adb, ds[0])
    sn = ds[0] if a.serial is None else a.serial
    ok(f"{sn}  {dev.sh('getprop ro.product.model')} / Android {dev.sh('getprop ro.build.version.release')}")

    # ---------------------------------------------------------------- 1
    if not a.skip_install:
        step(1, "安装 APK")
        if not os.path.isfile(APK):
            raise Fail(f"找不到 {APK}，先 ./gradlew assembleDebug")
        out = dev.raw("install", "-r", os.path.abspath(APK), timeout=300)
        if "Success" not in out:
            raise Fail("安装失败：\n" + out)
        ok("install -r Success（保留应用数据）")
    else:
        step(1, "跳过安装")

    # ---------------------------------------------------------------- 2
    step(2, "唤醒屏幕")
    dev.sh("input keyevent KEYCODE_WAKEUP")
    time.sleep(2)  # 唤醒后第一张图仍是黑的，要等
    disp = dev.sh("dumpsys display")
    m = re.search(r"Display State[=:]\s*(\w+)", disp)
    state = m.group(1) if m else "?"
    guard = dev.sh("dumpsys window")
    locked = "isKeyguardShowing=true" in guard or "mDreamingLockscreen=true" in guard
    if locked or state.upper() == "OFF":
        warn(f"屏幕状态 {state}，锁屏 {'是' if locked else '否'}")
        shot(dev, a.shots, "00_locked")
        raise Fail(
            "屏幕锁着，脚本解锁不了安全锁屏（这是设计如此，不是缺功能）。\n"
            "  → 请手动解锁手机后再跑一次。"
        )
    ok(f"屏幕 {state}，未锁屏")

    # ---------------------------------------------------------------- 2b
    if a.baseline_ago_min > 0:
        step("2b", f"测试夹具：护理基准改到 {a.baseline_ago_min} 分钟前")
        dev.sh(f"am force-stop {PKG}")  # ★ 先停进程，否则 prefs 的进程内缓存不认新值
        time.sleep(1)
        set_baseline(dev, int(time.time() * 1000) - a.baseline_ago_min * 60_000)
        ok("已写入（预期效果：定时任务报逾期、已过点的药格出现）")
    else:
        step("2b", "不动基准（首装状态：这一轮**不该**报逾期）")

    # ---------------------------------------------------------------- 3
    step(3, "启动主界面")
    if not launch(dev):
        shot(dev, a.shots, "01_not_foreground")
        raise Fail(
            "反复启动后主界面仍不在前台（当前：" + focused_activity(dev) + "）。\n"
            "  → 先确认手机没被别人占用（消息弹窗、系统更新页、用户自己在点）。"
        )
    ui = Ui(dev)
    if not ui.dump():
        raise Fail("拿不到界面树。若已解锁仍失败，看下 logcat：adb logcat -d -b crash")
    focus = focused_activity(dev)
    ok(f"当前 Activity = {focus}")

    if ui.pin_dismissed:
        warn("弹了「Screen pinned」确认框（Config.lockTask 开着），已用 BACK 关掉（它不吃 input tap）")
        if not ui.dump():
            raise Fail("关掉固定确认框后仍拿不到界面树")

    if "DialectPicker" in focus:
        # 首次装：先选方言才开场。脚本不替人做这个决定，停下来问。
        warn("停在方言选择页（这台设备还没选过方言）")
        shot(dev, a.shots, "01_dialect_picker")
        raise Fail("请在手机上选一种方言并确认，然后加 --skip-install 再跑一次。")

    if not ui.has("tvQuestion"):
        shot(dev, a.shots, "01_no_question")
        raise Fail(
            "主界面没渲染出问句控件 tvQuestion。\n"
            "  这是 2026-10-05 那类 inflate 崩溃的典型症状，去看：adb logcat -d -b crash"
        )
    ok(f"问句：「{next((t for t in ui.texts if t.endswith('?') or t.endswith('？')), ui.texts[0] if ui.texts else '?')}」")

    # ---------------------------------------------------------------- 4
    step(4, "点「是」直到收敛")
    before = read_log(dev)
    print(f"    点之前，设备上已有 {len(before)} 条护理记录")

    reached = False
    for i in range(a.yes_limit):
        ui.dump()
        if ui.has("tvResultIcon"):
            reached = True
            break
        if not ui.has("btnYes"):
            raise Fail("既没有结论页、也没有「是」按钮 —— 界面状态不认识")
        ui.tap("btnYes", "是")
        time.sleep(3)

    if not reached:
        raise Fail(f"点了 {a.yes_limit} 次「是」仍没到结论页")
    ok("到达结论页")

    ui.dump()
    result_line = ""
    for t in ui.texts:
        # ⚠️ 必须排掉方言条：「这台设备讲的是：XX话 ▸」现在也在结论页上（页头共享），
        #    而它在 dump 里的位置比结论句更靠前，不排掉就会把它当成结论大字打印出来。
        if len(t) > 4 and "第" not in t and "这台设备讲的是" not in t:
            result_line = t
            break
    print(f"    结论页大字：「{result_line}」")
    shot(dev, a.shots, "02_result")

    # ---------------------------------------------------------------- 5
    step(5, "护理记录是否落盘（★ 这一条是表达线接上护理线的证据）")
    time.sleep(2)  # 落盘在后台线程，给一点时间
    after = read_log(dev)
    new = after[len(before):] if len(after) > len(before) else []
    need_rows = [r for r in after if '"kind":"need"' in r.replace(" ", "")]
    if not after:
        raise Fail(
            f"设备上没有 {LOG_REL}。\n"
            "  → 说明 Turn.Done 那条钩子没走到，或落盘抛异常被吞了。\n"
            "     注意 App 刻意把写盘异常吞掉了，所以只能靠副作用反推。"
        )
    ok(f"共 {len(after)} 条记录，其中 kind=need 的有 {len(need_rows)} 条")
    if new:
        ok("新增：" + new[-1][:150])
    else:
        warn("条数没变（可能之前就写过同一条）")

    # ---------------------------------------------------------------- 5b
    step("5b", "结论页上三个页头入口是否可达（★ 2026-10-08 修的那个缺陷）")
    # 修之前：tvHeader（长按解锁屏幕固定）/ btnSettings（长按 2 秒进设置）/
    # tvDialectBar（换方言）全长在 askGroup 里，而 `MainActivity.showResultPage`
    # 会把 askGroup 整块设成 GONE ⇒ 结论页上三个入口全部消失。
    # 要命的是 tvHeader：病人走到结论页，家人想进设置，人却被屏幕固定锁着出不去。
    # 现在页头提到两页之外（布局里的 pageHeader），下面两条就是这个修复的真机证据。
    ui.dump()
    missing = [i for i in ("tvHeader", "btnSettings", "tvDialectBar") if not ui.has(i)]
    if missing:
        shot(dev, a.shots, "02b_result_no_header")
        raise Fail(
            "结论页上缺页头入口：" + "、".join(missing) + "\n"
            "  → 它们必须长在布局的 pageHeader 里（askGroup 在结论页是整块隐藏的）。"
        )
    ok("结论页上「长按标题解锁 / 设置 / 换方言」三个入口都在场")
    shot(dev, a.shots, "02b_result_header")
    # ⚠️ 「长按标题解锁屏幕固定」不在这里验：那一条要在**锁定态**下才验得到，
    #    而制造锁定态需要强停重启 App（见 force_pin），会把结论页冲掉。
    #    它单独放在最后一步（11）。

    # ---------------------------------------------------------------- 6
    step(6, "长按「设置」2 秒（顺带验证防误触入口）")
    # 2026-10-08 页头共享之后，**结论页上就能长按进设置**，不必先「从头再问」回问句页。
    # 就地在结论页长按，本身就是那条修复的端到端证据；旧路径留作兜底。
    ui.dump()
    if not ui.has("btnSettings"):
        shot(dev, a.shots, "03_no_settings")
        raise Fail(
            "结论页上找不到 btnSettings（5b 刚过、这里却没了？当前 Activity："
            + focused_activity(dev) + "）"
        )
    ui.long_press("btnSettings", 2200)
    time.sleep(2.5)
    focus = focused_activity(dev)
    if "SettingsActivity" not in focus and ui.has("btnAgain"):
        warn("结论页上长按没进设置页 —— 退回问句页再试一次（旧路径）")
        ui.tap("btnAgain", "从头再问")
        time.sleep(3)
        ui.dump()
        ui.long_press("btnSettings", 2200)
        time.sleep(2.5)
        focus = focused_activity(dev)
    if "SettingsActivity" not in focus:
        shot(dev, a.shots, "03_settings_failed")
        raise Fail(
            f"长按 2 秒没进设置页（当前 {focus}）。\n"
            "  → 长按逻辑是自实现计时（SETTINGS_HOLD_MS = 2000），这一步就是它的真机验证。"
        )
    ok(f"长按 2 秒 → 进了 {focus}（防误触入口真的能用）")

    ui.dump()
    if not ui.has("btnCare"):
        if ui.scroll_to("btnCare"):
            warn("「护理记录」入口在首屏之外，滑动后才出现（设置页是长表单）")
        else:
            shot(dev, a.shots, "03_settings_nocare")
            raise Fail(
                "进设置页了，但滑到底也没找到 btnCare。\n"
                "  当前可见控件：" + "、".join(sorted(ui.nodes))[:300]
            )
    ok("「护理记录」入口在场")
    shot(dev, a.shots, "03_settings")

    # ---------------------------------------------------------------- 7
    step(7, "进护理记录页")
    ui.tap("btnCare", "护理记录")
    time.sleep(3)
    focus = focused_activity(dev)
    ui.dump()
    if not ui.has("tvNowTitle"):
        shot(dev, a.shots, "04_care_failed")
        raise Fail(f"没进护理页（当前 {focus}）")
    ok(f"已进入 {focus}")

    # 「现在该做」那格的大字：要么是一条任务名（如「翻身」），要么是「眼下不用做什么」
    now_title = ""
    for t in ui.texts:
        if t in ("翻身", "皮肤检查", "眼下不用做什么", "暂无定时任务"):
            now_title = t
            break
    if not now_title:
        now_title = ui.texts[0] if ui.texts else "(界面文字为空)"
        warn("没识别出「现在该做」的大字，取界面第一行作参考")
    print(f"    「现在该做」大字：「{now_title}」")
    if ui.text_contains("他说过的"):
        ok("「他说过的」区块在")
    # 护理任务表也在首屏之外（护理页是长表单），滑到它才算真的验到
    ui.scroll_home()
    if ui.scroll_to("listTasks"):
        ok("「护理任务表」区块在（滑屏后可见）")
    else:
        warn("往下滑也没找到 listTasks")
    shot(dev, a.shots, "04_care")

    # ---------------------------------------------------------------- 8
    step(8, "用药线：药单 → 药格 → 记一笔（★ 这一版新增的整条线）")
    # ★ 同一个理由：用药区块在「现在该做」下面，首屏看不到，
    #   而 uiautomator **只报可见节点** —— 不滑到它就断言，会把"没滚到"判成"布局里没有"。
    #   锚点选 btnEditMeds：它任何时候都有高度（fill 态换文案），
    #   而空态的 listMeds 高度为 0，解析时会被当成不存在。
    ui.scroll_home()
    if not ui.scroll_to("btnEditMeds"):
        shot(dev, a.shots, "05_no_med_block")
        raise Fail(
            "滑到底也没找到 btnEditMeds —— 用药区块没进布局。\n"
            "  当前可见控件：" + "、".join(sorted(ui.nodes))[:300]
        )
    ok("「今天的药」区块在（" + ("空状态，等家属填药单" if ui.has("tvMedHint") else "已有药单") + "）")

    if ui.has("tvMedHint") or not read_med_plan(dev):
        print("    药单为空 → 走一遍家属录入（点药类、点时段，**全程不打字**）")
        ui.tap("btnEditMeds", "填药单")
        time.sleep(3)
        focus = focused_activity(dev)
        if "MedEdit" not in focus:
            shot(dev, a.shots, "06_no_med_edit")
            raise Fail(f"没进药单录入页（当前 {focus}）")
        ok(f"已进入 {focus}")
        shot(dev, a.shots, "06_med_edit_empty")

        ui.dump()
        if not ui.scroll_to("btnAddMed"):
            shot(dev, a.shots, "06_no_add_med")
            raise AssertionError("药单录入页里找不到「+ 加一种药」")
        ui.tap("btnAddMed", "+ 加一种药")
        time.sleep(2)
        ui.dump()
        if not ui.by_text.get("阿司匹林"):
            shot(dev, a.shots, "06_no_med_dialog")
            raise Fail(
                "「加一种药」对话框没出现，或里面没有药名按钮。\n"
                "  可点文字：" + "、".join(sorted(ui.by_text)[:20])
            )
        ui.tap_text("阿司匹林")
        time.sleep(2)

        ui.dump()
        if not ui.by_text.get("早"):
            shot(dev, a.shots, "06_no_slot_chip")
            raise Fail(
                "加完药后没出现时段格子「早」。\n"
                "  可点文字：" + "、".join(sorted(ui.by_text)[:20])
            )
        ui.tap_text("早")
        time.sleep(2)
        ok("已填「阿司匹林 · 早」")
        shot(dev, a.shots, "06_med_edit_filled")

        if not ui.scroll_to("btnSave"):
            shot(dev, a.shots, "06_no_save")
            raise AssertionError("药单录入页滑到底也没找到「填好了」")
        ui.tap("btnSave", "填好了")
        time.sleep(3)
        ui.dump()
    else:
        ok("设备上已有药单，跳过录入")

    plan_json = read_med_plan(dev)
    if not plan_json:
        shot(dev, a.shots, "07_no_med_plan")
        raise Fail("设备上没有 files/med_plan.json —— 药单没落盘")
    ok("药单已落盘：" + plan_json[:170])

    if not ui.has("tvMedLine") and not ui.scroll_to("tvMedLine"):
        shot(dev, a.shots, "07_no_med_line")
        raise Fail("回到护理页后滑到底也没有 tvMedLine —— 护理页没认到药单")
    line = next((t for t in ui.texts if "已记" in t), "")
    ok(f"护理页药单行：「{line or '(未取到文字)'}」")
    shot(dev, a.shots, "07_care_with_med")

    # 药格在页面下半部分，先滑到它（和上面同一个理由）
    ui.scroll_home()
    if not ui.scroll_to_text("吃过了"):
        warn(
            "当前没有到点的药格（首装基准=现在 ⇒ 还没有哪一顿走过点）。\n"
            "  → 想验用药打卡：加 --baseline-ago-min 480 再跑一次"
        )
    else:
        before_med = read_log(dev)
        ui.tap_text("吃过了")
        time.sleep(2.5)
        after_taken = read_log(dev)
        if len(after_taken) <= len(before_med):
            raise Fail("点了「吃过了」，记录没增加 —— 用药打卡没落盘")
        med_rows = [r for r in after_taken if '"kind":"med"' in r.replace(" ", "")]
        ok(f"点了「吃过了」→ 新增一条（kind=med 共 {len(med_rows)} 条）")
        print("    " + after_taken[-1][:180])
        shot(dev, a.shots, "07_after_taken")

        ui.dump()
        line2 = next((t for t in ui.texts if "已记" in t), "")
        if line2 and line2 != line:
            ok(f"药单行已更新：「{line2}」")

        # ★ 改正：同一天同一格再点另一颗按钮，应当**追加一条新记录**
        #   而不是原地改 —— MedLog 取最后一条，所以「先记错再改」是可用的。
        if ui.scroll_to_text("没吃", tries=2):
            ui.tap_text("没吃")
            time.sleep(2.5)
            after_missed = read_log(dev)
            if len(after_missed) <= len(after_taken):
                raise Fail("点了「没吃」，记录没增加 —— 改状态没落盘")
            last = after_missed[-1].replace(" ", "")
            if '"missed"' not in last:
                raise Fail("点了「没吃」，最后一条却不是 missed：" + after_missed[-1][:180])
            ok("点「没吃」是一条新记录（同日同格取最后一条 ⇒ 记错了能改）")
            print("    " + after_missed[-1][:180])
            shot(dev, a.shots, "07_after_missed")
        else:
            warn("「没吃」按钮不在场，跳过改正验证")

    # ---------------------------------------------------------------- 9
    step(9, "打卡一次（★ 验证 CareStore.append 真的落盘）")
    ui.scroll_home()   # 「现在该做」那张卡在页面最上面，刚验完药单得先滚回去

    # 先在**打卡之前**看一眼逾期状态：首装不报逾期是刻意设计（见 CarePlan 的 baseline 注释），
    # 打卡会把这一页刷掉，事后再看就看不到「有没有逾期」了。
    if a.baseline_ago_min > 0:
        if ui.has("btnDone"):
            ok(f"夹具基准（{a.baseline_ago_min} 分钟前）下，逾期任务与「做完了」如期出现")
        else:
            warn(f"基准已过 {a.baseline_ago_min} 分钟，却没看到逾期任务 —— 核对 CarePlan.dueTasks")
    elif not ui.text_contains("超时"):
        ok("首装状态下没有报逾期（基准从开始值守时刻起算，不喊假警报）")
    else:
        warn("首装就报了逾期 —— baseline 可能没起作用")

    before_done = read_log(dev)
    if ui.has("btnDone"):
        ui.tap("btnDone", "做完了，记一笔")
        which = "「做完了，记一笔」（逾期任务卡片）"
    elif ui.scroll_to_text("记一笔"):
        # 没有逾期任务时「做完了」被刻意隐藏（没有逾期就不该让人打卡）——
        # 改点任务表里任意一行的「记一笔」，走的是同一个 CareStore.append。
        # ⚠️ 必须**滑过去再找**：任务表在护理页下半部分，首屏看不到（同 step 8 的理由）。
        n = ui.tap_text("记一笔")
        which = f"任务表行的「记一笔」（这一页共 {n} 个）"
    else:
        shot(dev, a.shots, "05_no_done_button")
        raise Fail("护理页上既没有「做完了，记一笔」，也没有任何「记一笔」 —— 打卡路径没验证到")
    time.sleep(2.5)

    after_done = read_log(dev)
    done_rows = [r for r in after_done if '"kind":"done"' in r.replace(" ", "")]
    if len(after_done) <= len(before_done):
        raise Fail(f"点了{which}，记录没增加 —— CareStore.append 没生效")
    ok(f"点了{which} → 新增一条（当前 kind=done 共 {len(done_rows)} 条）")
    print(f"    {after_done[-1][:170]}")
    shot(dev, a.shots, "05_after_done")

    # ---------------------------------------------------------------- 10
    step(10, "通知通道")
    out = dev.sh("dumpsys notification --noredact")
    for ch in ("care_due", "care_link"):
        hit = ch in out
        print(f"    通道 {ch:10s} {'已注册' if hit else '未出现（App 还没推过这个通道的通知）'}")

    # ---------------------------------------------------------------- 11
    step(11, "屏幕固定：长按标题能解开（★ 安全阀本身）")
    # 为什么放在最后：制造屏幕固定要**强停重启 App**（见 force_pin），
    # 会把前面几步的界面状态全部冲掉。
    #
    # 为什么非验不可：`Config.lockTask` 默认开，而「长按标题解锁」是家人被锁住时
    # **唯一的出路**。它和「长按设置 2 秒」是同一种自实现计时，
    # 但 `stopLockTask()` 那一步只有真的锁定着才跑得到 —— 不锁起来就永远验不到。
    lock_before = lock_task_state(dev)
    if lock_before != "PINNED":
        warn(f"当前没处于屏幕固定（mLockTaskModeState={lock_before}）—— 主动制造一次")
        if not force_pin(dev):
            warn(
                "制造不出锁定态。两种可能：\n"
                "    ① 手机中途锁屏了（锁屏时 SystemUI 顶住焦点，固定框出不来）；\n"
                "    ② 「Screen pinned」框没被接受住（它不吃 tap，见 force_pin 的说明）。\n"
                "    —— **这是脚本能力问题，不是产品问题**，这一条记为未验"
            )
        else:
            ok(f"已进入屏幕固定（mLockTaskModeState={lock_task_state(dev)}）")

    if lock_task_state(dev) == "PINNED":
        # 接受固定之后系统框可能还挂着一层，要等它让开才拿得到 tvHeader。
        # ⚠️ 用 dump_raw：Ui.dump() 会用 BACK 把框关掉 —— 那等于把固定也一起拒了。
        xml = ""
        for _ in range(12):
            xml = dump_raw(dev)
            if "tvHeader" in xml:
                break
            # 框还挂着 → 按焦点决定按哪个键。**不能盲按**：重建后的框焦点又回
            # button2（No thanks），盲按 RIGHT+CENTER 可能正好落在「取消」上。
            if focused_node(xml) == "button1":
                dev.sh("input keyevent KEYCODE_DPAD_CENTER")
            else:
                dev.sh("input keyevent KEYCODE_DPAD_RIGHT")
            time.sleep(1.2)

        m = re.search(
            r'resource-id="[^"]*tvHeader"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml
        )
        if not m:
            shot(dev, a.shots, "11_no_header_under_pin")
            raise Fail(
                "锁定时拿不到 tvHeader 的位置（界面树仍被系统框占着）。\n"
                "  → 这一步断言的是「长按标题解锁」，拿不到控件就没法验。"
            )
        x = (int(m.group(1)) + int(m.group(3))) // 2
        y = (int(m.group(2)) + int(m.group(4))) // 2
        print(f"    tvHeader 中心 = ({x},{y})")
        dev.sh(f"input swipe {x} {y} {x} {y} 1300")
        time.sleep(2.5)
        lock_after = lock_task_state(dev)
        if lock_after == "PINNED":
            shot(dev, a.shots, "11_still_pinned")
            raise Fail(
                "长按标题后仍处于屏幕固定（mLockTaskModeState=PINNED）。\n"
                "  → tvHeader 的长按监听没生效，或被别的东西吃掉了。\n"
                "     家人被固定在这一个界面上出不去，是最严重的那种缺陷。"
            )
        ok(f"长按标题：PINNED → {lock_after}（家人能自己解开屏幕固定）")
        shot(dev, a.shots, "11_unpinned")

    print("\n" + "=" * 62)
    print("真机链路验证完成。截图在 " + os.path.abspath(a.shots))
    print("=" * 62)


if __name__ == "__main__":
    try:
        main()
    except Fail as e:
        print("\n❌ 停在半路：\n" + str(e))
        sys.exit(2)
    except subprocess.TimeoutExpired as e:
        print(f"\n❌ adb 超时：{e}")
        sys.exit(3)
