#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
无编译器的 Kotlin 静态自检。

为什么需要它：本机没装 Android SDK，跑不了 `gradle build`，但交付前至少要能回答
"这堆 .kt / 资源 / Manifest 自己是不是自洽的"。它检查八件机器能判的事：

  1. 括号 / 大括号 / 方括号是否平衡（且不在字符串或注释里）
  2. 每个 `package` 声明与它所在的目录路径是否对得上
  3. 代码里每个 `R.<type>.<name>` 引用，在 res/ 里是否真存在
  4. Manifest 里声明的每个组件（activity/service/receiver/provider）是否有对应的类声明
  5. Manifest 里引用的资源（@style / @xml / @mipmap / @string …）是否真存在
  6. ★ ViewBinding 字段名与布局 id 是否对得上
  7. ★ 用了 `style="@style/X"` 的元素，尺寸是否真的有着落
     （自身没写 `android:layout_width/height`、样式里也没有 ⇒ **真机 inflate 必崩**）

它查不出「类型不匹配」「方法签名错」这类只有真编译器能发现的问题 —— 这一点必须写清楚，
免得把「自检通过」当成「能编译」。

用法：python tools/lint_kotlin.py
"""

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java"
TEST_SRC = ROOT / "app/src/test/java"
RES = ROOT / "app/src/main/res"
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"

problems = []
notes = []


def strip_code(src: str) -> str:
    """去掉注释和字符串字面量，只留下真正参与括号配对 / 类名匹配的结构字符。"""
    out = []
    i, n = 0, len(src)
    state = "code"  # code | line_comment | block_comment | str | char | raw_str
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if state == "code":
            if c == "/" and nxt == "/":
                state = "line_comment"; i += 2; continue
            if c == "/" and nxt == "*":
                state = "block_comment"; i += 2; continue
            if c == '"':
                if src[i:i + 3] == '"""':
                    state = "raw_str"; i += 3; continue
                state = "str"; i += 1; continue
            if c == "'":
                state = "char"; i += 1; continue
            out.append(c); i += 1; continue
        if state == "line_comment":
            if c == "\n":
                state = "code"; out.append(c)
            i += 1; continue
        if state == "block_comment":
            if c == "*" and nxt == "/":
                state = "code"; i += 2; continue
            i += 1; continue
        if state == "str":
            if c == "\\":
                i += 2; continue
            if c == '"':
                state = "code"
            i += 1; continue
        if state == "raw_str":
            if src[i:i + 3] == '"""':
                state = "code"; i += 3; continue
            i += 1; continue
        if state == "char":
            if c == "\\":
                i += 2; continue
            if c == "'":
                state = "code"
            i += 1; continue
    return "".join(out)


def code_mask_keep_lines(src: str) -> str:
    """把注释 / 字符串字面量换成空格，**但保留换行** —— 目的是能按行号报错。

    ⚠️ 为什么不直接用 [strip_code]：它把块注释和字符串（连同里面的换行）整个删掉，
       行号会整体前移，报出来的位置是错的。第 9 条检查要精确到行，所以另起一个。
    """
    out = list(src)
    i, n = 0, len(src)
    state = "code"  # code | line_comment | block_comment | str | char | raw_str
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if state == "code":
            if c == "/" and nxt == "/":
                out[i] = out[i + 1] = " "; state = "line_comment"; i += 2; continue
            if c == "/" and nxt == "*":
                out[i] = out[i + 1] = " "; state = "block_comment"; i += 2; continue
            if src[i:i + 3] == '"""':
                out[i] = out[i + 1] = out[i + 2] = " "; state = "raw_str"; i += 3; continue
            if c == '"':
                out[i] = " "; state = "str"; i += 1; continue
            if c == "'":
                out[i] = " "; state = "char"; i += 1; continue
            i += 1; continue
        # 以下都进了注释 / 字符串：逐字换成空格，但 🔴 换行必须留着，否则行号漂移
        if c != "\n":
            out[i] = " "
        if state == "line_comment":
            if c == "\n":
                state = "code"
            i += 1; continue
        if state == "block_comment":
            if c == "*" and nxt == "/":
                out[i] = out[i + 1] = " "; state = "code"; i += 2; continue
            i += 1; continue
        if state == "raw_str":
            if src[i:i + 3] == '"""':
                out[i] = out[i + 1] = out[i + 2] = " "; state = "code"; i += 3; continue
            i += 1; continue
        if state == "str":
            if c == "\\":
                if i + 1 < n:
                    out[i + 1] = " "
                i += 2; continue
            if c == '"':
                state = "code"
            i += 1; continue
        if state == "char":
            if c == "\\":
                if i + 1 < n:
                    out[i + 1] = " "
                i += 2; continue
            if c == "'":
                state = "code"
            i += 1; continue
    return "".join(out)


def check_balance(path: Path, src: str):
    code = strip_code(src)
    pairs = {")": "(", "]": "[", "}": "{"}
    stack = []
    line = 1
    for ch in code:
        if ch == "\n":
            line += 1
        elif ch in "([{":
            stack.append((ch, line))
        elif ch in ")]}":
            if not stack:
                problems.append("%s:%d 多出一个 '%s'" % (path.name, line, ch))
                return
            op, ol = stack.pop()
            if op != pairs[ch]:
                problems.append("%s:%d '%s' 与第 %d 行的 '%s' 不匹配"
                                % (path.name, line, ch, ol, op))
                return
    if stack:
        op, ol = stack[-1]
        problems.append("%s 有 %d 个括号没闭合，最外层是第 %d 行的 '%s'"
                        % (path.name, len(stack), ol, op))


def check_block_comments(path: Path, src: str):
    """Kotlin 的块注释**可以嵌套** —— 而上面 strip_code / check_balance 的状态机不嵌套。

    ★ 这中间的差额就是本检查存在的唯一理由。实测踩坑（2026-10-07）：

      在 KDoc 里写了 ``（`assets/voice/*.mp3`，随 APK 发布）`` ——
      `voice/` 后面那个 ``/*`` 被 Kotlin 词法器当成**内层注释的开始**，
      于是本该收尾的那一行 `*/` 只关掉了内层，外层 KDoc 一路吃到文件末尾：

          e: AudioCache.kt:194:1 Unclosed comment

      更糟的是**上面那两条检查全都查不出来**：strip_code 在第一个 `*/` 就退出注释状态了，
      于是 `/*` 和 `*/` 数量上看着完全平衡，括号也平衡。
      ⇒ 所以「注释里写路径通配符」这件事，只有真编译器会报错，必须单独扫一遍。

    顺手把另一种写法也标出来：块注释里出现 ``/*``（就是上面这个坑的触发条件本身）。
    """
    i, n, line = 0, len(src), 1
    stack = []            # 未闭合的块注释起始行
    nested = []           # 块注释「内部」又出现 /* 的位置（嵌套起点）
    stray = []            # 没有对应 /* 的 */
    while i < n:
        c = src[i]
        if c == "\n":
            line += 1
            i += 1
            continue
        # 行注释：只在「不在块注释里」时才是注释
        if not stack and c == "/" and src[i:i + 2] == "//":
            j = src.find("\n", i)
            i = j if j >= 0 else n
            continue
        if src[i:i + 2] == "/*":
            if stack:
                nested.append(line)
            stack.append(line)
            i += 2
            continue
        if src[i:i + 2] == "*/":
            if stack:
                stack.pop()
            else:
                stray.append(line)
            i += 2
            continue
        # 字符串：跳过，免得把字符串里的 /* 当成注释
        if src[i:i + 3] == '"""':
            j = src.find('"""', i + 3)
            if j < 0:
                problems.append("%s:%d 三引号字符串没有收尾" % (path.name, line))
                return
            line += src.count("\n", i, j)
            i = j + 3
            continue
        if c == '"':
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\":
                    i += 2
                    continue
                if src[i] == "\n":
                    line += 1
                i += 1
            i += 1
            continue
        i += 1

    for ln in nested:
        problems.append("%s:%d 块注释里又出现了 '/*'（Kotlin 块注释可嵌套，"
                        "这一行会开一层新注释，把后面的 */ 吃掉）" % (path.name, ln))
    for ln in stack:
        problems.append("%s:%d 的 '/*' 没有闭合（Kotlin 块注释可嵌套，"
                        "很可能是上面某行注释里写了 /* ）" % (path.name, ln))
    for ln in stray:
        problems.append("%s:%d 多出一个 '*/'" % (path.name, ln))


def check_package(path: Path, src: str):
    m = re.search(r'^\s*package\s+([\w.]+)', src, re.M)
    if not m:
        problems.append("%s 没有 package 声明" % path.name)
        return
    pkg = m.group(1)
    expected = "/".join(pkg.split("."))
    if expected not in str(path).replace("\\", "/"):
        problems.append("%s 的 package '%s' 与目录对不上" % (path.name, pkg))


def collect_defined_resources():
    """把 res/ 里真实存在的资源名收成一个 (type, name) 集合。"""
    defined = set()

    # 文件名即资源名的目录
    for rtype, folders in [
        ("layout", ["layout"]),
        ("drawable", ["drawable"]),
        ("mipmap", ["mipmap", "mipmap-anydpi-v26", "mipmap-hdpi", "mipmap-xhdpi"]),
        ("xml", ["xml"]),
        ("anim", ["anim"]),
        ("raw", ["raw"]),
    ]:
        for folder in folders:
            d = RES / folder
            if not d.is_dir():
                continue
            for p in d.iterdir():
                if p.is_file():
                    defined.add((rtype, p.stem))

    # values/ 里的 string / color / style / dimens 要从内容里抠
    values = RES / "values"
    if values.is_dir():
        for p in values.glob("*.xml"):
            text = p.read_text(encoding="utf-8")
            for kind in ("string", "color", "style", "dimen", "integer", "bool", "array"):
                for m in re.finditer(r'<%s\s+name="([^"]+)"' % kind, text):
                    defined.add((kind, m.group(1)))
    # id 来自布局 / menu 里的 @+id/xxx，以及 <item name="xxx" type="id">
    for p in RES.rglob("*.xml"):
        text = p.read_text(encoding="utf-8")
        for m in re.finditer(r'@\+id/(\w+)', text):
            defined.add(("id", m.group(1)))
        for m in re.finditer(r'<item\s+name="(\w+)"\s+type="id"', text):
            defined.add(("id", m.group(1)))
    return defined


def to_camel(s: str) -> str:
    parts = s.split("_")
    return parts[0] + "".join(p[:1].upper() + p[1:] for p in parts[1:])


def to_snake(name: str) -> str:
    return re.sub(r"(?<!^)(?=[A-Z])", "_", name).lower()


def check_view_binding(kt_files):
    """
    ViewBinding 字段名 ↔ 布局 id 的对应关系。

    这是最容易踩、也最贵的坑：布局里写 `@+id/btnSaid`、代码里写 `b.btnSay`
    —— 一个字母之差，编译期直接失败，而且报错位置在生成代码里，看不懂。
    本机没有编译器，所以用这个检查提前兜住。

    规则：ActivityMainBinding → activity_main.xml；字段名 = id 名的 camelCase。
    """
    layout_ids = {}
    layout_dir = RES / "layout"
    if layout_dir.is_dir():
        for p in layout_dir.glob("*.xml"):
            text = p.read_text(encoding="utf-8")
            layout_ids[p.stem] = {to_camel(m) for m in re.findall(r'@\+id/(\w+)', text)}

    found_any = False
    for f in kt_files:
        code = strip_code(f.read_text(encoding="utf-8"))
        # 找绑定变量：private lateinit var b: ActivityMainBinding
        for m in re.finditer(
                r'(?:private\s+)?(?:lateinit\s+)?var\s+(\w+)\s*:\s*(\w+)Binding\b', code):
            var, prefix = m.group(1), m.group(2)
            layout = to_snake(prefix)
            if layout not in layout_ids:
                problems.append("%s：用了 %sBinding，但没有对应的 layout/%s.xml"
                                % (f.name, prefix, layout))
                continue
            found_any = True
            ids = layout_ids[layout]
            # ViewBinding 生成的绑定类总是带 root / getRoot —— 指向根布局，不需要布局里声明 id
            ids = ids | {"root", "getRoot"}
            # 该文件里 var.<field> 的访问（排除方法调用）
            for fm in re.finditer(r'\b%s\.(\w+)' % re.escape(var), code):
                field = fm.group(1)
                if field not in ids:
                    problems.append(
                        "%s：%s.%s 在 layout/%s.xml 里找不到对应的 id"
                        % (f.name, var, field, layout))
    if found_any:
        notes.append("ViewBinding 字段与布局 id 逐一核对（%d 个布局）" % len(layout_ids))


def collect_styles():
    """把 values/*.xml 里的 <style> 收成 {名字: {item 名: 值}} + {名字: 父样式}。"""
    styles, parents = {}, {}
    values = RES / "values"
    if not values.is_dir():
        return styles, parents
    for p in values.glob("*.xml"):
        text = p.read_text(encoding="utf-8")
        for m in re.finditer(r'<style\s+([^>]*)>(.*?)</style>', text, re.S):
            head, body = m.group(1), m.group(2)
            nm = re.search(r'name="([^"]+)"', head)
            if not nm:
                continue
            name = nm.group(1)
            items = dict(re.findall(r'<item\s+name="([^"]+)"\s*>([^<]*)</item>', body))
            styles.setdefault(name, {}).update(items)
            pm = re.search(r'parent="([^"]+)"', head)
            if pm:
                parents[name] = pm.group(1)
    return styles, parents


# resolve() 的三态返回值：找得到 / 明确没有 / 判断不了（父样式不在本工程里）
UNKNOWN = object()


def check_style_layout_params():
    """
    ★ `style="@style/X"` 的元素，尺寸必须真的有着落。

    layout 参数（layout_width / layout_height）是**父容器在 inflate 时**通过
    `generateLayoutParams(attrs)` 取的，放在 style 里不保证被解析到。一旦两边都没有，
    真机运行时抛 `You must supply a layout_width attribute` —— 而编译、Lint、
    单元测试**全都查不出来**（2026-10-05 荣耀 BVL-AN16 上实测崩过）。

    所以这条检查是有价值的：它是唯一能在交付前拦住它的东西。
    """
    styles, parents = collect_styles()
    if not styles:
        return

    def resolve(name, key, seen=None):
        seen = seen if seen is not None else set()
        if name in seen:
            return None
        seen.add(name)
        if key in styles.get(name, {}):
            return styles[name][key]
        par = parents.get(name)
        if par is None and "." in name:
            par = name.rsplit(".", 1)[0]  # A.B 隐含继承 A
        if par:
            par = par.split("/")[-1]
            if par in styles:
                return resolve(par, key, seen)
            return UNKNOWN  # 父样式不在本工程（如 Theme.AppCompat）→ 不妄下结论
        return None

    layout_dir = RES / "layout"
    refs = 0
    for p in sorted(layout_dir.glob("*.xml")):
        text = re.sub(r'<!--.*?-->', '', p.read_text(encoding="utf-8"), flags=re.S)
        for m in re.finditer(r'<(\w+)([^>]*)>', text):
            tag, attrs = m.group(1), m.group(2)
            sm = re.search(r'style="@style/([^"]+)"', attrs)
            if not sm:
                continue
            refs += 1
            style_name = sm.group(1)
            line = text[:m.start()].count("\n") + 1
            for attr in ("layout_width", "layout_height"):
                if ("android:%s=" % attr) in attrs:
                    continue  # 自身写了，没问题
                got = resolve(style_name, "android:" + attr)
                if got is UNKNOWN:
                    continue
                if got is None:
                    problems.append(
                        "%s:%d <%s> 用了 style=\"@style/%s\"，但自身没写 android:%s、"
                        "样式里也没有 —— 真机 inflate 会崩"
                        % (p.name, line, tag, style_name, attr))
    notes.append("style 尺寸兜底检查（%d 处 style 引用 / %d 个样式）"
                 % (refs, len(styles)))


def check_channel_writes(main_kt):
    """第 9 条：改「老人用哪几路回答」不许绕过 Config.setChannels。

    🔴 为什么必须拦（2026-10-10 真机前自查抓到的真事）：
       `Config.inputMode` 与 `Config.channels` 描述的是同一件事，两个都会被 save() 写盘，
       而 load() 是**以能力位 K_CH_VOICE / K_CH_FACE 为准**的。
       SettingsActivity 原来写的是 `Config.inputMode = if (...) BOTH else TOUCH_ONLY`，
       于是家属在设置页关掉「也听老人应一声」时只改到旧布尔（K_VOICE_ANSWER），
       能力位仍是 true ⇒ **重启后麦克风自己又开回来，还会去申请录音权限**。
       更狠的是它还会把家属选的摄像头通道一起抹掉。

       这类「两个字段脱节」单测抓不到（Config 依赖 Context，JVM 测试里没有 Robolectric），
       只能在这里拦。见 EXPERIMENTS.md §13。
    """
    hits = 0
    for f in main_kt:
        if f.name == "Config.kt":
            continue  # 定义处自己当然要写这两个字段
        masked = code_mask_keep_lines(f.read_text(encoding="utf-8"))
        for m in re.finditer(r'\bConfig\.(inputMode|channels)\s*=(?!=)', masked):
            line = masked[:m.start()].count("\n") + 1
            problems.append(
                "%s:%d 直接给 Config.%s 赋值 —— 必须走 "
                "Config.setChannels(Config.channels.copy(...))，"
                "否则能力位与 inputMode 脱节（重启后会被旧值覆盖）"
                % (f.name, line, m.group(1)))
            hits += 1
    if not hits:
        notes.append("通道能力（inputMode / channels）全部经 Config.setChannels 改写")


def main():
    main_kt = sorted(SRC.rglob("*.kt"))
    test_kt = sorted(TEST_SRC.rglob("*.kt"))
    all_kt = main_kt + test_kt
    if not all_kt:
        sys.exit("没找到任何 .kt 文件")

    print("检查 %d 个 Kotlin 源文件（main %d + test %d）\n"
          % (len(all_kt), len(main_kt), len(test_kt)))

    # ---- 1 & 2：括号平衡 + 包名 ----
    # ⚠️ check_balance 用的 strip_code **不识别嵌套块注释**，所以它看不见
    #    「注释里写了 /* 导致整个文件被吃掉」这一类问题 —— 那是 check_block_comments 的活（第 8 条）。
    for f in all_kt:
        src = f.read_text(encoding="utf-8")
        check_balance(f, src)
        if f in main_kt:
            check_package(f, src)

    defined = collect_defined_resources()

    # ---- 3：代码里的 R.* 引用 ----
    # ⚠️ 必须排除 `android.R.*`：那是**系统框架**的资源，不在本项目的 R 里。
    #    早先的正则 `\bR\.(\w+)\.(\w+)` 会把 `android.R.layout.simple_spinner_item`
    #    也匹配进来（`android.R.layout…` 里含 `R.layout`），于是 SettingsActivity
    #    一用系统布局就报两条假错误。加个前置断言把「前面还有 . 或标识符」的情况挡掉。
    used = set()
    for f in all_kt:
        code = strip_code(f.read_text(encoding="utf-8"))
        used |= set(re.findall(r'(?<![\w.])R\.(\w+)\.(\w+)', code))
    android_refs = set()
    for f in all_kt:
        code = strip_code(f.read_text(encoding="utf-8"))
        android_refs |= set(re.findall(r'\bandroid\.R\.(\w+)\.(\w+)', code))
    missing = sorted(u for u in used if u not in defined)
    for rtype, name in missing:
        problems.append("代码引用了不存在的资源：R.%s.%s" % (rtype, name))
    if not missing:
        notes.append("代码里 R.* 引用 %d 处，全部能对上" % len(used))
    if android_refs:
        notes.append("另有 %d 处 android.R.*（系统框架资源，不在本项目 R 里，已排除）"
                     % len(android_refs))

    # ---- 4 & 5：Manifest ----
    if not MANIFEST.exists():
        problems.append("找不到 AndroidManifest.xml")
    else:
        mtext = MANIFEST.read_text(encoding="utf-8")

        # 4. 组件类
        # ⚠️ 必须按「类声明」找，不能按文件名找 —— 一个 .kt 里可以声明多个类
        #    （BootReceiver 就写在 BedsideService.kt 里）。第一版按文件名找，
        #    结果把 BootReceiver 误报成"缺文件"。
        declared = set()
        for f in main_kt:
            code = strip_code(f.read_text(encoding="utf-8"))
            for m in re.finditer(r'\b(?:class|object|interface)\s+(\w+)', code):
                declared.add(m.group(1))

        for tag in ("activity", "service", "receiver", "provider"):
            for m in re.finditer(r'<%s\s+android:name="([^"]+)"' % tag, mtext):
                name = m.group(1)
                if name.startswith(("androidx.", "android.", "android.support.")):
                    continue  # 框架自带的（如 FileProvider），不用我们写
                cls = name.split(".")[-1]
                if cls not in declared:
                    problems.append("Manifest 声明了 %s %s，但代码里找不到类 %s"
                                    % (tag, name, cls))
        notes.append("Manifest 组件类声明齐全（共 %d 个自定义类）" % len(declared))

        # 4b. LAUNCHER 入口
        if "android.intent.category.LAUNCHER" not in mtext:
            problems.append("AndroidManifest 里没有 LAUNCHER activity —— 装上去点不开")
        else:
            notes.append("AndroidManifest 有 LAUNCHER 入口")

        # 5. Manifest 引用的资源
        bad = []
        for rtype, name in set(re.findall(r'@(\w+)/(\w+)', mtext)):
            if rtype in ("android", "id", "string"):  # @string/app_name 单独查
                pass
            if (rtype, name) not in defined:
                bad.append("@%s/%s" % (rtype, name))
        for b in sorted(bad):
            problems.append("Manifest 引用了不存在的资源：%s" % b)
        if not bad:
            notes.append("Manifest 资源引用全部能对上")

        for perm in ("RECORD_AUDIO", "FOREGROUND_SERVICE", "INTERNET"):
            if perm not in mtext:
                notes.append("⚠️ Manifest 缺少权限 %s" % perm)

    # ---- 6：ViewBinding 字段 ↔ 布局 id ----
    check_view_binding(main_kt)

    # ---- 7：style 是否兜住了 layout 尺寸 ----
    check_style_layout_params()

    # ---- 8：块注释嵌套平衡 ----
    # 加这一条的原因见 check_block_comments 的 docstring：Kotlin 块注释可嵌套，
    # 而第 1/2 条用的状态机不嵌套，于是「注释里写 /* 」这类错误会**一路漏到真编译器**。
    # 实测就是这么漏掉一次（AudioCache.kt:194 Unclosed comment）。
    comment_bad = len(problems)
    for f in all_kt:
        check_block_comments(f, f.read_text(encoding="utf-8"))
    if len(problems) == comment_bad:
        notes.append("所有文件的块注释嵌套都平衡（%d 个）" % len(all_kt))

    # ---- 9：通道能力不许绕过 setChannels ----
    # 加这一条的原因见 check_channel_writes 的 docstring：能力位与 inputMode
    # 一旦脱节，现象是「家属明明关掉了，重启后又自己开回来」—— 单测抓不到。
    check_channel_writes(main_kt)

    print("—" * 62)
    for n in notes:
        print("  · " + n)
    print()
    if problems:
        print("❌ 发现 %d 个问题：" % len(problems))
        for p in problems:
            print("   " + p)
        print("\n⚠️ 注意：这只查了括号 / 包名 / 资源引用 / 组件声明 / 块注释嵌套 / 通道写入路径 —— "
              "类型错误、方法签名错这类问题它查不出来，最终仍需真机编译验证。")
        sys.exit(1)
    print("✅ 静态自检通过（括号平衡 / 包名匹配 / 资源引用 / 组件声明 / 块注释嵌套 / 通道写入路径）")
    print("⚠️ 但「自检通过」不等于「能编译」—— 类型和签名错误只有真编译器能发现。")


if __name__ == "__main__":
    main()
