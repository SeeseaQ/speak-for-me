#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""ASR 探针 —— 喂一段现成音频，看哪个模型名真的能识别、识别成什么。

存在的理由有两个，都很具体：
  1. `Config.asrModel` 默认写的是 `qwen3-asr-flash`，但百炼 /models 里只列出
     `qwen3-asr-flash-2026-02-10` 这种**带日期**的快照名。如果裸名不可用，
     ASR 会一路返 null → 静默回退按键通道 —— **和方言那个 bug 是同一种失败特征**
     （用户看到的是「功能没生效，但没有任何报错」）。这必须验。
  2. 方案书里把 **Fun-ASR** 写成必勾的核心，但一直没验实际可用的模型 ID。

用法：
    python tools/probe_asr.py --wav "F:/hackathon/_probe_out/四川话_....wav"
    python tools/probe_asr.py --wav xxx.wav --base gateway
    python tools/probe_asr.py --list-models          # 只打印候选模型名
"""

from __future__ import annotations

import argparse
import base64
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from local_secrets import dashscope_gateway_url, dashscope_key  # noqa: E402

BASES = {
    "public": "https://dashscope.aliyuncs.com/compatible-mode/v1",
    # 🔴 网关地址不入库（带工作区实例标识），从 _secrets/bailian.env 读。
    #    没配时这一项为空串 —— 主流程会跳过它，只测公共端点。
    "gateway": dashscope_gateway_url(),
}

# 待测模型名。前两个是「裸名 vs 带日期快照名」的对照。
# ⚠️ 实测（2026-10-07）：后两个在这条「内联 base64 音频」路径上必然 400 ——
#    fun-asr 只吃公网 URL（`url error, please check url！`），
#    qwen-audio 也拒。详见 EXPERIMENTS.md §7.8。
CANDIDATES = [
    "qwen3-asr-flash",                  # ← Config.kt:53 的默认值（裸名）实测可用
    "qwen3-asr-flash-2026-02-10",       # /models 里实际列出的快照名
    "fun-asr-flash-2026-06-15",         # 方案书说的 Fun-ASR：本条路径不通
    "qwen-audio-3.0-asr-flash",         # 本条路径也不通
]


def post(url: str, payload: dict, key: str, timeout: int = 60):
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=data,
        method="POST",
        headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", "replace")
    except Exception as exc:
        return -1, f"{type(exc).__name__}: {exc}"


def body_for(model: str, b64: str) -> dict:
    """完全照抄 Bailian.kt:102-126 的请求体，一个字不改 —— 要测的就是 App 那条路。"""
    return {
        "model": model,
        "stream": False,
        "asr_options": {"language": "zh", "enable_itn": False},
        "messages": [
            {
                "role": "user",
                "content": [
                    {
                        "type": "input_audio",
                        "input_audio": {"data": f"data:audio/wav;base64,{b64}"},
                    }
                ],
            }
        ],
    }


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass

    ap = argparse.ArgumentParser()
    ap.add_argument("--wav", default="")
    ap.add_argument("--base", choices=list(BASES), default="gateway")
    ap.add_argument("--models", default="", help="逗号分隔；留空用内置候选列表")
    ap.add_argument("--out", default="F:/hackathon/_probe_out/asr_result.json")
    args = ap.parse_args()

    if not args.wav:
        print("需要 --wav 指定一段音频。用 probe_dialect_tts.py 生成的 wav 即可。")
        return 2

    wav_path = Path(args.wav)
    if not wav_path.is_file():
        print(f"找不到音频：{wav_path}")
        return 2

    key = dashscope_key()
    base = BASES[args.base]
    blob = wav_path.read_bytes()
    b64 = base64.b64encode(blob).decode("ascii")
    models = [m for m in (args.models.split(",") if args.models else CANDIDATES) if m.strip()]

    print(f"音频    : {wav_path.name}  {len(blob)} bytes → base64 {len(b64)} chars")
    print(f"端点    : {args.base}  {base}")
    print("=" * 92)

    results = []
    for model in models:
        t0 = time.time()
        status, raw = post(f"{base}/chat/completions", body_for(model, b64), key)
        ms = int((time.time() - t0) * 1000)

        text = ""
        err = ""
        try:
            obj = json.loads(raw)
            if status == 200:
                text = (obj.get("choices", [{}])[0].get("message", {}) or {}).get("content", "")
            else:
                code, msg = obj.get("code"), obj.get("message")
                if code or msg:
                    err = f"{code} / {msg}"
                else:
                    # 有些失败不带 code/message（实测 fun-asr 就是），把原始响应打出来
                    err = "原始响应: " + json.dumps(obj, ensure_ascii=False)[:300]
        except json.JSONDecodeError:
            err = raw[:160]

        mark = "✓" if status == 200 else "✗"
        print(f"{mark} {model:<32} http={status:<4} {ms:>5}ms")
        if text:
            print(f"    识别结果：{text}")
        if err:
            print(f"    错误    ：{err}")
        results.append(
            {"model": model, "base": args.base, "http": status, "ms": ms, "text": text, "error": err}
        )

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(
        json.dumps(
            {"wav": wav_path.name, "wav_bytes": len(blob), "results": results},
            ensure_ascii=False,
            indent=2,
        ),
        encoding="utf-8",
    )
    print("=" * 92)
    print(f"结果已存：{out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
