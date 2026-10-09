#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""方言 TTS 探针 —— 验证「系统音色 + 方言指令」哪条路走得通。

脚本只回答一个**能被机器判定**的问题：请求被服务端接受还是拒绝。
至于音频里到底有没有四川味，机器判不了 —— 脚本会把 wav 存下来，由人来听。

输出目录：F:/hackathon/_probe_out/（项目外，不会被打进提交 ZIP）

用法：
    python tools/probe_dialect_tts.py
    python tools/probe_dialect_tts.py --text "是不是身上难受。"
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from local_secrets import dashscope_key  # noqa: E402

TTS_URL = "https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer"
OUT_DIR = Path("F:/hackathon/_probe_out")

# 官方严格格式：句号结尾、不带别的修饰
STRICT = "请用四川话表达。"
# App 现在的拼法（Bailian.kt:177-179）：指令后面又粘了一串语气要求
APP_NOW = "请用四川话表达，用平缓陈述的语气念出来，不要用疑问语调"

# (标签, model, voice, instruction)
CORE_MATRIX = [
    ("A-对照-无指令",      "cosyvoice-v3-flash", "longanhuan_v3", ""),
    ("B-官方严格格式",     "cosyvoice-v3-flash", "longanhuan_v3", STRICT),
    ("C-App现在的拼法",    "cosyvoice-v3-flash", "longanhuan_v3", APP_NOW),
    ("D-默认音色longanyang", "cosyvoice-v3-flash", "longanyang",   STRICT),
    ("E-换v2模型",         "cosyvoice-v2",       "longanhuan_v3", STRICT),
]

# 方言全扫：固定「cosyvoice-v3-flash + longanhuan_v3 + 严格格式」，只换方言名。
# 前 8 个是官方长名单里据说支持的；后 2 个是**预期做不到**的对照组 ——
# 如果它俩真的失败，就拿到了「客家话/潮汕话是硬限制」的实测证据。
DIALECTS_OK = ["广东话", "东北话", "河南话", "湖南话", "陕西话", "山东话", "四川话", "安徽话"]
DIALECTS_NO = ["客家话", "潮汕话"]

DIALECT_MATRIX = [
    (f"{d}", "cosyvoice-v3-flash", "longanhuan_v3", f"请用{d}表达。")
    for d in DIALECTS_OK
] + [
    (f"{d}(预期不可行)", "cosyvoice-v3-flash", "longanhuan_v3", f"请用{d}表达。")
    for d in DIALECTS_NO
]

# 扩展扫描（2026-10-10 新增）：官方 CosyVoice v3 系列的方言长名单里、
# §7.3 那一轮**没有覆盖**的 10 个。
#
# 动机：官方文档（help.aliyun.com/zh/model-studio/voice-cloning-user-guide）给出的
# cosyvoice-v3-flash 方言名单是 17 种（含普通话），而我们实测只做了 8 种 ——
# 剩下 10 个从没试过，却一直按「只有 8 个」对外讲。
#
# ⚠️ 官方那一栏挂在**声音复刻音色**上，我们走的是**系统音色 + 指令**。
#    两者是不是同一套限制，**只有实测能回答** —— §7.3 里湖南话/安徽话
#    就不在官方列表里，却拿到了 200。所以要试，不要照抄文档。
DIALECTS_EXTRA = [
    "甘肃话", "贵州话", "湖北话", "江西话", "闽南话",
    "宁夏话", "山西话", "上海话", "天津话", "云南话",
]

DIALECT_EXTRA_MATRIX = [
    (f"{d}", "cosyvoice-v3-flash", "longanhuan_v3", f"请用{d}表达。")
    for d in DIALECTS_EXTRA
]

# 方言**专用音色**（2026-10-10 新增）：官方音色列表「方言」分类下的 6 个音色，
# 音色本身就是方言母语者录的。
#
# 🔴 这是和上面完全不同的**第二条路**：
#    §7.3 那条路的机制是「普通话音色 + 方言指令」（让模型改口音）；
#    这里不需要指令 —— 音色自带方言（官方标注 Instruct：**不支持**，
#    所以必须**不带 instruction** 发请求，带了反而可能被拒）。
#
# 为什么要验：官方列表里 `longanmin_v3` 是**闽南话**，
# 而 `longanhuan_v3` + `请用闽南话表达。` 实测 400（见 --mode extra 那轮）
# ⇒「闽南话做不到」这个结论**可能只是选错了音色**。
DIALECT_NATIVE_VOICES = [
    ("粤语女-龙嘉欣",   "longjiaxin_v3"),
    ("粤语女-龙嘉怡",   "longjiayi_v3"),
    ("粤语男-龙安粤",   "longanyue_v3"),
    ("东北男-龙老铁",   "longlaotie_v3"),
    ("陕西男-龙陕哥",   "longshange_v3"),
    ("闽南女-龙安闽",   "longanmin_v3"),
]

# ⚠️ instruction 一律为空 —— 这些音色官方标注 Instruct 不支持。
DIALECT_NATIVE_MATRIX = [
    (tag, "cosyvoice-v3-flash", voice, "")
    for tag, voice in DIALECT_NATIVE_VOICES
]

# 指令写法规范化测试。
# 动机：设置页 hint 写的是「例：请用四川话表达」——**没有句号**。
# 如果用户照着 hint 填就必然被拒，那 App 必须在发请求前做规范化。
# 同时验证 take(100) 截断会不会把指令切坏。
_LONG = "请用四川话表达。" * 12  # 96 字，接近上限
_OVER = "请用四川话表达。" * 20  # 160 字，超过 take(100) 的截断线

NORM_MATRIX = [
    ("N1-带句号(基准)",   "cosyvoice-v3-flash", "longanhuan_v3", "请用四川话表达。"),
    ("N2-无句号",         "cosyvoice-v3-flash", "longanhuan_v3", "请用四川话表达"),
    ("N3-方言名+句号",    "cosyvoice-v3-flash", "longanhuan_v3", "请用四川话。"),
    ("N4-只有方言名",     "cosyvoice-v3-flash", "longanhuan_v3", "四川话"),
    ("N5-感叹号",         "cosyvoice-v3-flash", "longanhuan_v3", "请用四川话表达！"),
    ("N6-带空格",         "cosyvoice-v3-flash", "longanhuan_v3", " 请用 四川话 表达。 "),
    ("N7-长96字",         "cosyvoice-v3-flash", "longanhuan_v3", _LONG),
    ("N8-超长160字",      "cosyvoice-v3-flash", "longanhuan_v3", _OVER),
]


def post_json(url: str, payload: dict, key: str, timeout: int = 40):
    """返回 (http_status, 解析后的 body 或原始文本)。"""
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=data,
        method="POST",
        headers={
            "Authorization": f"Bearer {key}",
            "Content-Type": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
            status = resp.status
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", "replace")
    except Exception as exc:  # 网络层
        return -1, f"{type(exc).__name__}: {exc}"

    try:
        return status, json.loads(raw)
    except json.JSONDecodeError:
        return status, raw


def brief(body) -> str:
    """把响应压成一行；成功了就报 request_id。"""
    if isinstance(body, str):
        return body.strip().replace("\n", " ")[:220]
    code = body.get("code") or body.get("error", {}).get("code") if isinstance(body, dict) else None
    msg = body.get("message") or body.get("error", {}).get("message") if isinstance(body, dict) else None
    rid = body.get("request_id", "") if isinstance(body, dict) else ""
    if code or msg:
        return f"code={code} message={str(msg)[:180]}"
    return f"ok request_id={rid}"


def audio_url(body) -> str:
    if not isinstance(body, dict):
        return ""
    return (body.get("output") or {}).get("audio", {}).get("url", "") or ""


def download(url: str, dest: Path) -> bytes:
    with urllib.request.urlopen(url, timeout=60) as resp:
        blob = resp.read()
    dest.write_bytes(blob)
    return blob


def wav_seconds(blob: bytes) -> float:
    """从 WAV 头算时长。

    ⚠️ 服务端返回的是**流式 WAV**：RIFF 块和 data 块的长度字段都是占位符
       0x7FFFFFFF（见实测），照着读会算出 67108 秒这种离谱数字。
       所以这里做一次钳制：长度字段大于实际剩余字节就按实际算。
    """
    if len(blob) < 44 or blob[:4] != b"RIFF":
        return 0.0
    import struct

    byte_rate = struct.unpack_from("<I", blob, 28)[0]
    if not byte_rate:
        return 0.0
    declared = struct.unpack_from("<I", blob, 40)[0]
    remaining = len(blob) - 44
    data_size = declared if 0 < declared <= remaining else remaining
    return data_size / byte_rate


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass

    ap = argparse.ArgumentParser()
    ap.add_argument("--text", default="是不是身上难受。")
    ap.add_argument("--rate", type=float, default=0.8)
    ap.add_argument(
        "--mode",
        choices=["core", "dialects", "norm", "extra", "native"],
        default="core",
        help="core=5 组核心对照；dialects=方言全扫；norm=指令写法规范化（句号/空格/长度）；"
             "extra=官方名单里没覆盖的 10 个方言；native=方言专用音色（不带指令）",
    )
    args = ap.parse_args()

    matrix = {
        "core": CORE_MATRIX,
        "dialects": DIALECT_MATRIX,
        "norm": NORM_MATRIX,
        "extra": DIALECT_EXTRA_MATRIX,
        "native": DIALECT_NATIVE_MATRIX,
    }[args.mode]

    key = dashscope_key()
    OUT_DIR.mkdir(parents=True, exist_ok=True)

    print(f"文本      : {args.text}（{len(args.text)} 字）")
    print(f"输出目录  : {OUT_DIR}")
    print("=" * 96)

    rows = []
    for tag, model, voice, instruction in matrix:
        inp = {
            "text": args.text,
            "voice": voice,
            "format": "wav",
            "sample_rate": 16000,
            "rate": args.rate,
        }
        if instruction:
            inp["instruction"] = instruction[:100]

        t0 = time.time()
        status, body = post_json(TTS_URL, {"model": model, "input": inp}, key)
        ms = int((time.time() - t0) * 1000)

        url = audio_url(body)
        size = dur = 0
        digest = ""
        saved = "-"
        if status == 200 and url:
            try:
                dest = OUT_DIR / f"{tag.replace('/', '_')}_{model}_{voice}.wav"
                blob = download(url, dest)
                size = len(blob)
                dur = wav_seconds(blob)
                digest = hashlib.sha256(blob).hexdigest()[:12]
                saved = dest.name
            except Exception as exc:
                saved = f"下载失败 {type(exc).__name__}"

        rows.append((tag, model, voice, status, ms, size, dur, digest, saved, brief(body)))
        print(f"[{tag}]")
        print(f"  model={model} voice={voice} instruction={instruction[:40] or '(无)'}")
        print(f"  http={status} {ms}ms  {brief(body)}")
        if saved != "-":
            print(f"  音频={saved}  {size} bytes  {dur:.2f}s  sha256:{digest}")
        print()

    print("=" * 96)
    print("结论要看两件事：")
    print("  1) http 200 = 这条组合被服务端接受；4xx = 规则不接受（App 会静默回退）")
    print("  2) 生成的 wav 要人来听 —— 机器只能报字节数，听不出四川味")
    print(f"  wav 已存到 {OUT_DIR}，直接双击播放")
    print()
    print("  A/B/C 三个的 sha256 若两两相同，说明 instruction 被忽略了；")
    print("  若不同，说明指令确实改变了输出波形（但『有方言』仍需耳朵确认）。")

    print()
    print("汇总：")
    for tag, model, voice, status, ms, size, dur, digest, saved, note in rows:
        flag = "✓" if status == 200 else "✗"
        print(f"  {flag} {tag:<22} http={status:<4} {ms:>5}ms  {size:>7} B  {digest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
