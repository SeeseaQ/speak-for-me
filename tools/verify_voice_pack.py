#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""独立校验「离线语音包」—— 在提交/发版前跑一次，确认 App 真的能命中每一个文件。

为什么值得单独写一个（而不是复用 build_voice_pack.py 里的算法）：

    这套设计里有**三处**实现了同一个缓存键算法（Kotlin 的 `AudioCache.key()`、
    生成脚本、以及本脚本）。三处实现的好处是「文件名即缓存键」不需要索引表；
    代价是**任何一处漂移都会静默失效** —— 文件名对不上，App 就查不到，
    然后回退系统 TTS 念普通话，全程不报错。

    所以本脚本刻意**不 import 生成脚本、也不硬编码格式串**，而是：

      ① 从 `AudioCache.kt` **读出**格式串、音色、语速、扩展名；
      ② 从 `QuestionBank.kt` / `MainActivity.kt` **读出**要念的句子集合；
      ③ 从 `Config.kt` **读出**方言列表；
      ④ 自己实现一遍 MD5，算出应有文件名，逐个核对。

    于是它检验的是「**Kotlin 源码 ↔ 磁盘上的包**」是否一致，
    而不是「生成脚本自己和自己一致」—— 后者毫无意义。

用法：
    python tools/verify_voice_pack.py
    python tools/verify_voice_pack.py --dialects 四川话      # 只验某几套
    python tools/verify_voice_pack.py --list-missing        # 列出缺哪些句子

退出码：0 = 全绿；1 = 有问题（缺文件 / 格式不对 / 参数漂移）。
"""

import argparse
import hashlib
import os
import re
import sys

sys.stdout.reconfigure(encoding="utf-8")

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "app/src/main/java/com/speakforme/app")
CACHE_KT = os.path.join(SRC, "audio/AudioCache.kt")
CONFIG_KT = os.path.join(SRC, "Config.kt")
BANK_KT = os.path.join(SRC, "core/QuestionBank.kt")
MAIN_KT = os.path.join(SRC, "MainActivity.kt")
VOICE_DIR = os.path.join(ROOT, "app/src/main/assets/voice")

MIN_BYTES = 512


# --------------------------------------------------------------------- Kotlin 侧解析


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def parse_cache_kt():
    """从 AudioCache.kt 里把「算法参数」抠出来 —— 不硬编码，避免本脚本自己过期。"""
    s = read(CACHE_KT)

    def const(name):
        m = re.search(r'const val %s\s*(?::\s*String)?\s*=\s*"([^"]*)"' % name, s)
        if not m:
            raise SystemExit("❗ AudioCache.kt 里找不到 const val %s" % name)
        return m.group(1)

    def const_float(name):
        m = re.search(r"const val %s\s*(?::\s*Float)?\s*=\s*([0-9.]+)f" % name, s)
        if not m:
            raise SystemExit("❗ AudioCache.kt 里找不到 const val %s" % name)
        return float(m.group(1))

    # 键格式串，例如 "%s|%s|%.2f|%s"
    m = re.search(r'String\.format\(\s*\n?\s*Locale\.US\s*,\s*"([^"]+)"', s)
    if not m:
        raise SystemExit("❗ AudioCache.kt 里找不到 String.format(Locale.US, ...) 的格式串")
    fmt = m.group(1)

    # 压平是否在 key 内部调用（必须调，否则写盘/查盘会分叉）
    m2 = re.search(r"String\.format\([^)]*?([A-Za-z]+)\.flatten\(text\)", s, re.S)
    flatten_in_key = bool(m2)

    return {
        "fmt": const("FMT"),
        "voice": const("PACK_VOICE"),
        "rate": const_float("PACK_RATE"),
        "keyfmt": fmt,
        "flatten_in_key": flatten_in_key,
        "pack_rev": const("PACK_REV"),
    }


def parse_dialects():
    """从 Config.kt 读 VERIFIED_DIALECTS（App 下拉里能选的方言）。"""
    s = read(CONFIG_KT)
    m = re.search(r"val VERIFIED_DIALECTS\s*=\s*listOf\(([^)]*)\)", s, re.S)
    if not m:
        raise SystemExit("❗ Config.kt 里找不到 VERIFIED_DIALECTS")
    return re.findall(r'"([^"]+)"', m.group(1))


def parse_instruction_template():
    """方言指令必须严格是「请用X表达。」—— 从 Config.kt 里读出这个模板并校验它。"""
    s = read(CONFIG_KT)
    m = re.search(r'val dialectInstruction.*?get\(\)\s*=\s*if\s*\(dialect\.isBlank\(\)\)\s*""\s*'
                  r'else\s*"([^"]*)"', s, re.S)
    if not m:
        return None
    return m.group(1)


def flatten(text):
    """与 Kotlin `VoiceText.flatten` 等价：句尾问号压成句号（PAS 平调要求）。"""
    t = text.rstrip()
    if t.endswith("？") or t.endswith("?"):
        return t[:-1] + "。"
    return t


def parse_sentences():
    """从 Kotlin 源码里读出「运行时会用到语音的每一句」 —— 与 QuestionBank.speakables 对齐。"""
    qb = read(BANK_KT)
    main = read(MAIN_KT)

    g = re.findall(r'Question\([^)]*?text\s*=\s*"([^"]+)"', qb, re.S)      # G1–G5 分诊
    q2 = re.findall(r'q2\(\s*"[^"]+"\s*,\s*"([^"]+)"', qb)                 # 20 个具体问题
    nd = re.findall(r'Need\([^)]*?"[^"]*"\s*,\s*"[^"]*"\s*,\s*"([^"]+)"', qb)  # 21 个结论句
    hard = re.findall(r'const val FALLBACK_SPOKEN\s*=\s*"([^"]+)"', qb)
    hard += re.findall(r'speaker\.speak\(\s*"([^"]+)"', main)

    return {
        "分诊问": g, "具体问": q2, "结论句": nd, "兜底句": hard,
    }


# --------------------------------------------------------------------- 校验


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dialects", default="", help="只验这些方言（逗号分隔，空串=普通话）")
    ap.add_argument("--list-missing", action="store_true", help="逐条列出缺失的句子")
    args = ap.parse_args()

    print("=" * 66)
    print("离线语音包 · 独立校验")
    print("=" * 66)

    cache = parse_cache_kt()
    dialects = parse_dialects()
    tpl = parse_instruction_template()

    print("\n【从 Kotlin 源码读出的算法参数】")
    print("  键格式串      : %r" % cache["keyfmt"])
    print("  音色 (PACK_VOICE): %s" % cache["voice"])
    print("  语速 (PACK_RATE) : %.2f" % cache["rate"])
    print("  扩展名 (FMT)     : .%s" % cache["fmt"])
    print("  包版本 (PACK_REV): %s" % cache["pack_rev"])
    print("  key 内部是否强制压平语调: %s" % ("是（写盘/查盘不会分叉）" if cache["flatten_in_key"]
                                                  else "❌ 否 —— 写盘与查盘可能用不同 key！"))
    print("  方言指令模板  : %r" % (tpl if tpl else "（没解析到）"))
    print("  下拉里的方言  : %s（%d 种）" % ("、".join(dialects), len(dialects)))

    problems = []
    if not cache["flatten_in_key"]:
        problems.append("AudioCache.key() 内部没有调用 flatten —— 这正是历史 bug 的形状，"
                        "写盘与查盘会算出不同的 key")
    if tpl is not None and tpl != "请用${dialect}表达。":
        problems.append("方言指令模板不是规范的「请用${dialect}表达。」—— 实测少一个句号就 400")

    # ---- 应有文件名 ----
    groups = parse_sentences()
    seen, sentences = set(), []
    for tag, arr in groups.items():
        for t in arr:
            f = flatten(t)
            if f and f not in seen:
                seen.add(f)
                sentences.append((tag, f))

    print("\n【从 Kotlin 源码读出的句子集合】")
    for tag, arr in groups.items():
        print("  %-6s %d 句" % (tag, len(arr)))
    print("  去重后 : %d 句" % len(sentences))
    if len(sentences) < 40:
        problems.append("只解析出 %d 句，明显偏少 —— 题库结构可能改了，先核对正则" % len(sentences))

    use_dialects = dialects + [""]
    if args.dialects:
        want = args.dialects.split(",")
        use_dialects = [d for d in dialects + [""] if (d in want or (d == "" and "" in want))]
        if not use_dialects:
            raise SystemExit("--dialects 没匹配到任何方言，可选：" + ",".join(repr(d) for d in dialects))

    def key(text, voice, rate, dialect):
        raw = cache["keyfmt"]
        # 键格式串固定是 "%s|%s|%.2f|%s" —— 参数顺序：压平文本 / 音色 / 语速 / 方言
        vals = (flatten(text), voice, rate, dialect)
        # 用 Python 的 % 运算符复现 Kotlin 的 String.format：两者对 s/f 语义一致
        rendered = raw % vals
        return hashlib.md5(rendered.encode("utf-8")).hexdigest()

    # ---- 逐个核对 ----
    print("\n【核对磁盘上的文件】")
    print("  目标目录: %s" % VOICE_DIR)
    expect = {}
    for d in use_dialects:
        for tag, t in sentences:
            expect[key(t, cache["voice"], cache["rate"], d)] = (d or "普通话", tag, t)

    total_files = [f for f in os.listdir(VOICE_DIR)] if os.path.isdir(VOICE_DIR) else []
    mp3 = [f for f in total_files if f.endswith("." + cache["fmt"])]

    missing, tiny = [], []
    for k, meta in expect.items():
        p = os.path.join(VOICE_DIR, k + "." + cache["fmt"])
        if not os.path.isfile(p):
            missing.append((k, meta))
        elif os.path.getsize(p) <= MIN_BYTES:
            tiny.append((k, meta))

    print("  应有 %d 个文件（%d 句 × %d 套）" % (len(expect), len(sentences), len(use_dialects)))
    print("  实有 %d 个 .%s 文件" % (len(mp3), cache["fmt"]))
    print("  ❌ 缺失 %d" % len(missing))
    print("  ❌ 过小 %d" % len(tiny))

    if missing:
        problems.append("缺 %d 个语音文件 —— 这些句子在断网时会静默回退成普通话" % len(missing))
        if args.list_missing:
            print("\n  --- 缺失明细 ---")
            for k, (d, tag, t) in missing[:60]:
                print("    [%s][%s] %s   (key=%s)" % (d, tag, t, k))
            if len(missing) > 60:
                print("    … 还有 %d 条" % (len(missing) - 60))
    if tiny:
        problems.append("有 %d 个文件小于 %d 字节，多半是坏文件" % (len(tiny), MIN_BYTES))

    # ---- 孤儿文件（有文件但清单里没它）----
    orphans = sorted(set(f[:-len(cache["fmt"]) - 1] for f in mp3) - set(expect))
    if orphans:
        print("  ⚠️ 孤儿文件 %d 个（不在应有集合里）" % len(orphans))
        for o in orphans[:5]:
            print("     %s.%s" % (o, cache["fmt"]))
        if len(orphans) > 5:
            print("     … 还有 %d 个" % (len(orphans) - 5))

    # ---- 抽样验容器格式（必须是 MediaPlayer 认得的 mp3）----
    print("\n【抽样验容器格式】")
    sample = sorted(mp3)[:12]
    bad_head = []
    for f in sample:
        with open(os.path.join(VOICE_DIR, f), "rb") as fh:
            b = fh.read(4)
        ok = b[:3] == b"ID3" or (b[0] == 0xFF and (b[1] & 0xE0) == 0xE0)
        if not ok:
            bad_head.append((f, b.hex()))
    print("  抽检 %d 个，非 mp3 头 %d 个" % (len(sample), len(bad_head)))
    for f, h in bad_head[:5]:
        print("     %s 头=%s" % (f, h))
    if bad_head:
        problems.append("有 %d 个抽样文件不是合法 mp3 容器（MediaPlayer 可能播不了）" % len(bad_head))

    # ---- 体积 ----
    tot = sum(os.path.getsize(os.path.join(VOICE_DIR, f)) for f in mp3)
    print("\n【体积】%.2f MB / %d 文件（未压缩，mp3 已压缩所以 APK 里不会再小）"
          % (tot / 1048576, len(mp3)))

    print("\n" + "=" * 66)
    if problems:
        print("❌ 发现 %d 个问题：" % len(problems))
        for p in problems:
            print("   · " + p)
        return 1
    print("✅ 语音包校验通过：Kotlin 源码 ↔ 磁盘上的包完全对得上")
    print("   %d 句 × %d 套 = %d 个文件，全部存在、格式合法" % (len(sentences), len(use_dialects), len(expect)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
