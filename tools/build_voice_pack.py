#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""生成「离线语音包」—— 把题库里所有要念的句子 × 9 套音色全部预合成好，打进 APK。

为什么可以这么做（这是整个产品断网可跑的物理基础）：
    这台设备要念的句子**是一个封闭集合** —— 题库是写死在 Kotlin 里的，
    G1–G5 分诊问 5 句 + 具体问题 20 句 + 结论句 21 句 + 兜底句 1 句 = 47 句，
    没有任何一句是运行时临时生成的。
    ⇒ 所以可以「有网时一次录好、之后永久离线播放」。

产物：
    app/src/main/assets/voice/<md5>.mp3     ← 文件名就是 AudioCache 的缓存 key
    app/src/main/assets/voice/pack.json     ← 清单（给人和校验脚本看，App 不读）

🔴 命名规则必须和 Kotlin 侧逐字节一致，否则 App 永远查不到：
    AudioCache.key() 里是 raw = "$text|$voice|%.2f(rate)|$dialect"，取 MD5 十六进制小写。
    本脚本第三处实现同一规则 —— 改一边必须改三边（Kotlin / 本脚本 / 校验脚本）。

⚠️ 文本也要和 Kotlin 侧一致：Speaker.speak() 会先做 flattenIntonation()（句尾「？」→「。」），
   缓存 key 用的是**压平后**的文本。所以这里也必须先压平再算 key。

用法：
    python tools/build_voice_pack.py                 # 全量 9 套（断点续传，已存在的跳过）
    python tools/build_voice_pack.py --only 四川话    # 只跑某几个方言（可逗号分隔，空串=普通话）
    python tools/build_voice_pack.py --dry-run       # 只打印要生成什么，不调 API
"""

import argparse
import concurrent.futures
import hashlib
import json
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from local_secrets import dashscope_key  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BANK = os.path.join(ROOT, "app/src/main/java/com/speakforme/app/core/QuestionBank.kt")
MAIN = os.path.join(ROOT, "app/src/main/java/com/speakforme/app/MainActivity.kt")
OUT = os.path.join(ROOT, "app/src/main/assets/voice")

TTS_URL = "https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer"

# 与 Config.kt 保持一致的三项。改 Config 默认值必须同步改这里。
VOICE = "longanhuan_v3"
RATE = 0.8
SAMPLE_RATE = 16000
FMT = "mp3"

# 9 套：空串 = 不讲方言（对应 Config.dialect == ""，此时不发 instruction）
DIALECTS = ["", "四川话", "广东话", "湖南话", "东北话", "河南话", "陕西话", "山东话", "安徽话"]
LABEL = {"": "普通话"}

MIN_BYTES = 512
WORKERS = 3
RETRIES = 3

_lock = threading.Lock()
_done = [0]


# --------------------------------------------------------------------- 题库解析


def flatten(text: str) -> str:
    """与 Speaker.flattenIntonation() 等价：句尾问号压成句号（PAS 要求平调，不能用升调）。"""
    t = text.rstrip()
    if t.endswith("？"):
        return t[:-1] + "。"
    if t.endswith("?"):
        return t[:-1] + "。"
    return t


def collect_sentences():
    """把「运行时会念出来的每一句」都扫出来，而不是手抄一份 —— 免得改了题库忘了改这里。"""
    bank = open(BANK, encoding="utf-8").read()
    main = open(MAIN, encoding="utf-8").read()

    g = re.findall(r'Question\([^)]*?text\s*=\s*"([^"]+)"', bank, re.S)   # G1–G5 大类分诊
    q2 = re.findall(r'q2\(\s*"[^"]+"\s*,\s*"([^"]+)"', bank)              # 20 个具体问题
    nd = re.findall(r'Need\([^)]*?"[^"]*"\s*,\s*"[^"]*"\s*,\s*"([^"]+)"', bank)  # 21 个结论句
    # 兜底句。两种写法都认：题库里的常量（现在的写法）和直接写在 speak(...) 里的字面量（旧写法）。
    hard = re.findall(r'const val FALLBACK_SPOKEN\s*=\s*"([^"]+)"', bank)
    hard += re.findall(r'speaker\.speak\(\s*"([^"]+)"', main)

    # 同一句只生成一次（去重）
    seen, out = set(), []
    for tag, group in (("分诊问", g), ("具体问", q2), ("结论句", nd), ("兜底句", hard)):
        for t in group:
            f = flatten(t)
            if f and f not in seen:
                seen.add(f)
                out.append((tag, f))
    print(f"题库解析：分诊问 {len(g)} + 具体问 {len(q2)} + 结论句 {len(nd)} + 兜底句 {len(hard)}"
          f" → 去重后 {len(out)} 句")
    if len(out) < 40:
        raise SystemExit(f"❗ 只解析出 {len(out)} 句，明显偏少 —— 题库结构可能改了，先核对正则再跑。")
    return out


# --------------------------------------------------------------------- 合成


def cache_key(text: str, dialect: str) -> str:
    """必须与 Kotlin AudioCache.key() 完全一致。"""
    raw = "%s|%s|%.2f|%s" % (text, VOICE, RATE, dialect)
    return hashlib.md5(raw.encode("utf-8")).hexdigest()


def synth(text: str, dialect: str) -> bytes:
    inp = {
        "text": text,
        "voice": VOICE,
        "format": FMT,
        "sample_rate": SAMPLE_RATE,
        "rate": RATE,
    }
    if dialect:
        # 格式必须严格是「请用<方言>表达。」—— 少一个句号就 400。见 EXPERIMENTS.md §7.4
        inp["instruction"] = "请用%s表达。" % dialect
    body = json.dumps({"model": "cosyvoice-v3-flash", "input": inp}, ensure_ascii=False).encode("utf-8")

    req = urllib.request.Request(
        TTS_URL, data=body,
        headers={"Authorization": "Bearer " + dashscope_key(),
                 "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=60) as r:
        obj = json.loads(r.read().decode("utf-8"))
    url = ((obj.get("output") or {}).get("audio") or {}).get("url")
    if not url:
        raise RuntimeError("响应里没有音频地址：%s" % str(obj)[:200])
    # 🔴 这个地址是 http 的，而 Android 9+ 默认禁明文 HTTP —— App 侧必须改写成 https
    #    才能下载（已实测 https 同样可用、字节一致）。见 Bailian.tts()。
    url = url.replace("http://", "https://", 1)
    with urllib.request.urlopen(url, timeout=90) as a:
        blob = a.read()
    if len(blob) <= MIN_BYTES:
        raise RuntimeError("音频过小：%d 字节" % len(blob))
    return blob


def job(item):
    tag, text, dialect = item
    d = LABEL.get(dialect, dialect)
    path = os.path.join(OUT, cache_key(text, dialect) + "." + FMT)

    if os.path.isfile(path) and os.path.getsize(path) > MIN_BYTES:
        with _lock:
            _done[0] += 1
            print(f"  [{_done[0]:3d}] 跳过(已存在) {d:5s} {text}")
        return path, True

    last = None
    for attempt in range(1, RETRIES + 1):
        try:
            blob = synth(text, dialect)
            with open(path, "wb") as f:
                f.write(blob)
            with _lock:
                _done[0] += 1
                print(f"  [{_done[0]:3d}] OK {len(blob):>7,}B {d:5s} {text}")
            return path, True
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(1.5 * attempt)
    with _lock:
        _done[0] += 1
        print(f"  [{_done[0]:3d}] ❌ 失败 {d:5s} {text}  ← {type(last).__name__}: {last}")
    return path, False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="", help="只跑这些方言（逗号分隔，空串代表普通话）")
    ap.add_argument("--dry-run", action="store_true", help="只打印，不调 API")
    args = ap.parse_args()

    sentences = collect_sentences()
    dialects = DIALECTS
    if args.only:
        want = args.only.split(",")
        dialects = [d for d in DIALECTS if d in want]
        if not dialects:
            raise SystemExit("--only 没匹配到任何方言，可选：" + ",".join(repr(d) for d in DIALECTS))

    tasks = [(tag, text, d) for d in dialects for tag, text in sentences]
    print(f"语音包：{len(sentences)} 句 × {len(dialects)} 套音色 = {len(tasks)} 个文件")
    print(f"输出目录：{OUT}")
    if args.dry_run:
        for tag, text, d in tasks[:10]:
            print(f"  {LABEL.get(d, d):5s} [{tag}] {text}  → {cache_key(text, d)}.{FMT}")
        print(f"  … 其余 {len(tasks) - 10} 个略")
        return 0

    os.makedirs(OUT, exist_ok=True)
    t0 = time.time()
    with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as ex:
        results = list(ex.map(job, tasks))

    ok = sum(1 for _, good in results if good)
    print(f"\n完成：成功 {ok}/{len(tasks)}，用时 {time.time() - t0:.0f}s")

    total = 0
    for f in os.listdir(OUT):
        if f.endswith("." + FMT):
            total += os.path.getsize(os.path.join(OUT, f))
    print(f"包体积：{total / 1048576:.2f} MB（{len([f for f in os.listdir(OUT) if f.endswith('.' + FMT)])} 个文件）")

    # 清单：给人和校验脚本看，App 不读。同时记录「哪一句归哪个 key」，方便对照。
    manifest = {
        "voice": VOICE, "rate": RATE, "sample_rate": SAMPLE_RATE, "format": FMT,
        "tts_model": "cosyvoice-v3-flash",
        "sentences": len(sentences), "dialects": dialects, "files": ok,
        "entries": [
            {"dialect": d, "label": LABEL.get(d, d), "tag": tag, "text": text,
             "key": cache_key(text, d)}
            for d in dialects for tag, text in sentences
        ],
    }
    with open(os.path.join(OUT, "pack.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=1)
    print("清单已写：" + os.path.join(OUT, "pack.json"))

    missing = [t for (t, good) in zip(tasks, results) if not good]
    if missing:
        print(f"\n⚠️ 有 {len(missing)} 个没生成成功，重跑本脚本会自动续传。")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
