#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""下载面部通道要用的 MediaPipe 模型到 assets/。

★ 为什么模型不直接进版本库：
   6.2 MB 的二进制，塞进 git 会让仓库历史**永久**变大 ——
   就算以后删掉，它也还在历史里。队友 clone 一次多 6 MB，clone 十次还是多 6 MB
   （与他们 clone 次数无关，但每次都得下），而下载脚本只有 4 KB。
   语音包（assets/voice/）不一样：那是我们自己用 CosyVoice 合成出来的，
   没有别的地方能拿到，**只能**进仓库。

⚠️ 但**构建时**它必须已经在 assets 里，否则打出来的 APK 缺模型，
   症状是「面部通道一开就崩」，而且编译期完全看不出来。
   ⇒ 所以本脚本带 --check 模式，给构建前的自检用：
        python tools/fetch_face_model.py --check     # 只在，不下载
        python tools/fetch_face_model.py             # 缺了就下
        python tools/fetch_face_model.py --force     # 重下

用法:
    python tools/fetch_face_model.py            # 幂等：已有就跳过
    python tools/fetch_face_model.py --check    # 只检查，缺了以非 0 退出
"""

from __future__ import annotations

import argparse
import hashlib
import sys
import urllib.request
from pathlib import Path

# tools/fetch_face_model.py  ->  tools/  ->  项目根
PROJECT_ROOT = Path(__file__).resolve().parent.parent

ASSETS_DIR = PROJECT_ROOT / "app" / "src" / "main" / "assets"

# ── 模型来源 ────────────────────────────────────────────────────────────
# MediaPipe 官方模型库（float16 标准版）。与 tasks-vision:0.10.15 配套。
MODEL_NAME = "face_landmarker.task"
MODEL_URL = (
    "https://storage.googleapis.com/mediapipe-models/face_landmarker/"
    "face_landmarker/float16/1/face_landmarker.task"
)

# 大小在 URL 里查不到官方 md5，但**大小与结构**是稳定的，
# 拿来做「至少下全了」的粗检 —— 比不检强，比编一个假 md5 诚实。
# ⚠️ 实测（2026-10-09）float16/1 版是 3,758,596 字节（约 3.6 MB），
#    不是文档里常提的 6.2 MB —— 那是别的变体。别按错的数字去卡。
EXPECTED_MIN_BYTES = 3_000_000
EXPECTED_MAX_BYTES = 9_000_000


def model_path() -> Path:
    return ASSETS_DIR / MODEL_NAME


def looks_complete(p: Path) -> bool:
    """粗检：存在、大小在合理区间、且真的是个 zip 包（.task 内是 tflite + 元数据）。

    🔴 坑（2026-10-09 实测踩到）：
       `.task` 文件开头有 **4 个前导零字节**，之后才是 zip 的 `PK\\x03\\x04`。
       所以**不能**拿 `b[:4] == b"PK\\x03\\x04"` 去判 —— 那会把一个完好的模型判成损坏。
       正确做法是在前若干字节里**找** PK 签名。
    """
    if not p.is_file():
        return False
    size = p.stat().st_size
    if not (EXPECTED_MIN_BYTES <= size <= EXPECTED_MAX_BYTES):
        return False
    with p.open("rb") as f:
        head = f.read(16)
    return b"PK\x03\x04" in head


def _progress(done: int, total: int) -> None:
    if total <= 0:
        print(f"\r  已下载 {done/1024/1024:.1f} MB", end="", flush=True)
        return
    pct = done * 100 // total
    print(f"\r  {pct:3d}%  {done/1024/1024:5.1f} / {total/1024/1024:.1f} MB", end="", flush=True)


def download(force: bool = False) -> int:
    target = model_path()

    if looks_complete(target) and not force:
        size = target.stat().st_size
        print(f"[跳过] 模型已就位：{target.relative_to(PROJECT_ROOT)}  ({size/1024/1024:.1f} MB)")
        return 0

    ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    # 先下到 .part 再改名 —— 中途断了不会留下一个"看着像真的"的半截文件
    tmp = target.with_suffix(target.suffix + ".part")

    print(f"[下载] {MODEL_URL}")
    try:
        with urllib.request.urlopen(MODEL_URL, timeout=60) as resp:
            total = int(resp.headers.get("Content-Length") or 0)
            sha = hashlib.md5()
            done = 0
            with tmp.open("wb") as f:
                while True:
                    chunk = resp.read(256 * 1024)
                    if not chunk:
                        break
                    f.write(chunk)
                    sha.update(chunk)
                    done += len(chunk)
                    _progress(done, total)
        print()
    except Exception as e:  # noqa: BLE001 —— 网络原因五花八门，这里统一报出来
        print(f"\n[失败] 下载出错：{e}")
        print("  ⚠️ 常见原因：需要代理。本机 Clash 的 mixed-port 是 7897，")
        print("     如果直连不通，先开代理再跑一次；或手动下载后放到：")
        print(f"     {target}")
        if tmp.exists():
            tmp.unlink(missing_ok=True)
        return 1

    if not looks_complete(tmp):
        size = tmp.stat().st_size if tmp.exists() else 0
        print(f"[失败] 下下来的文件不对劲（{size} 字节，魔数不符）—— 可能是错误页面。")
        print(f"     临时文件留在 {tmp}，请检查后重试。")
        return 1

    tmp.replace(target)
    print(f"[完成] {target.relative_to(PROJECT_ROOT)}  ({target.stat().st_size/1024/1024:.1f} MB)")
    print(f"       md5 = {hashlib.md5(target.read_bytes()).hexdigest()}")
    return 0


def check() -> int:
    """构建前自检：模型在不在、像不像完整的。"""
    target = model_path()
    if looks_complete(target):
        print(f"[OK] 面部模型就位：{target.relative_to(PROJECT_ROOT)}"
              f"  ({target.stat().st_size/1024/1024:.1f} MB)")
        return 0
    print(f"[缺] 面部模型不在或损坏：{target.relative_to(PROJECT_ROOT)}")
    print("     跑 python tools/fetch_face_model.py 拉一次。")
    print("     ⚠️ 不拉也能编译，但打出来的 APK 开到面部通道会崩 —— 编译期看不出来。")
    return 1


def main() -> int:
    ap = argparse.ArgumentParser(description="下载 MediaPipe 面部模型到 assets/")
    ap.add_argument("--force", action="store_true", help="已有也重下")
    ap.add_argument("--check", action="store_true", help="只检查，不下载")
    args = ap.parse_args()

    if args.check:
        return check()
    return download(force=args.force)


if __name__ == "__main__":
    sys.exit(main())
