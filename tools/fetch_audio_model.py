#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""下载「他自己的一套声音」要用的 YAMNet 嵌入模型到 assets/。

★ 这个模型是干什么的：
   把一小段声音（哼、啊、咳、叹气……）变成 **1024 个数字**。
   这串数字是 YAMNet 在 AudioSet（200 万段真人标注的日常声音）上学出来的表示 ——
   **同一种声音的两次，数字挨得近；两种不同的声音，数字离得远。**
   于是"认得出老人自己的那一声哼"这件事，就变成了在这串数字上量距离。

   为什么不用识别（ASR）来做这件事：
     ASR 的输出是**词**。一声哼里没有词，它认不出来，只会返回空。
     可"这是不是他刚才说的那个意思"这件事，根本不需要有词 —— 需要的是"像不像"。

   ⇒ 这就是 MeowTalk（猫语翻译 App，2000 万下载）第三层用的同一个东西。

⚠️ 模型**不进版本库**（12.9 MB 的第三方二进制）：
   官方地址随时能下，没必要让仓库历史永久变大。
   队友 clone 后跑一次：python tools/fetch_audio_model.py

🔴 但**构建时**它必须已经在 assets 里，否则 APK 缺模型，
   症状是「一点开这套声音功能就报错」，且**编译期完全看不出来**。
   ⇒ 所以带 --check，给构建前自检用。

用法:
    python tools/fetch_audio_model.py            # 幂等：已有就跳过
    python tools/fetch_audio_model.py --check    # 只检查，缺了以非 0 退出
    python tools/fetch_audio_model.py --force    # 重下
"""

from __future__ import annotations

import argparse
import hashlib
import sys
import urllib.request
from pathlib import Path

# tools/fetch_audio_model.py  ->  tools/  ->  项目根
PROJECT_ROOT = Path(__file__).resolve().parent.parent

ASSETS_DIR = PROJECT_ROOT / "app" / "src" / "main" / "assets"

# ── 模型来源 ────────────────────────────────────────────────────────────
# MediaPipe 官方 audio embedder 用的 YAMNet 嵌入模型（带 TFLite metadata）。
# ⚠️ 与 tasks-audio:0.10.15 配套 —— 版本别乱换，metadata 格式对不上会加载失败。
#
# 🔴 名字里那个 `_metadata` 不是装饰：
#    AudioEmbedder 要求模型自带 AudioProperties（采样率等）与张量元信息，
#    少了它 createFromFile 会直接抛异常。
#    另一个常见的 `yamnet.tflite`（分类版）**不能**用在这里 —— 它输出的是 521 类得分，
#    不是我们要的嵌入向量。
MODEL_NAME = "yamnet_embedding.tflite"
MODEL_URL = "https://storage.googleapis.com/mediapipe-assets/yamnet_embedding_metadata.tflite"

# 🔴 实测（2026-10-10）：12,900,058 字节（约 12.3 MiB / 12.9 MB）。
#    md5 = cb8bd06f5c67dea6052571b612a7eeea
#    这个 md5 是官方那个文件本身的哈希，**已核对**，可以直接卡死 ——
#    比"大小在某个区间里"严格得多，能真的发现下到一半或下错文件。
EXPECTED_MD5 = "cb8bd06f5c67dea6052571b612a7eeea"
EXPECTED_MIN_BYTES = 11_000_000
EXPECTED_MAX_BYTES = 15_000_000


def model_path() -> Path:
    return ASSETS_DIR / MODEL_NAME


def looks_complete(p: Path) -> bool:
    """粗检：存在、大小在合理区间、且真的是个 TFLite flatbuffer。

    ★ 判据是 `TFL3` 这个魔数，它在文件**偏移 4** 处（前 4 字节是 flatbuffer 的
      根表偏移量，不是魔数）。
      ⚠️ 别写成 `head[:4] == b"TFL3"` —— 那会把一个完好的模型判成损坏。
         （面部那边的 `.task` 踩过一模一样的坑：它有 4 个前导零字节。）
    """
    if not p.is_file():
        return False
    size = p.stat().st_size
    if not (EXPECTED_MIN_BYTES <= size <= EXPECTED_MAX_BYTES):
        return False
    with p.open("rb") as f:
        head = f.read(16)
    return b"TFL3" in head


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
        print(f"[跳过] 声音模型已就位：{target.relative_to(PROJECT_ROOT)}  ({size/1024/1024:.1f} MB)")
        return 0

    ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    # 先下到 .part 再改名 —— 中途断了不会留下一个"看着像真的"的半截文件
    tmp = target.with_suffix(target.suffix + ".part")

    print(f"[下载] {MODEL_URL}")
    try:
        with urllib.request.urlopen(MODEL_URL, timeout=180) as resp:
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
        print("  ⚠️ 这个地址（storage.googleapis.com）实测**直连可用**，一般不用代理。")
        print("     如果直连不通，开代理再跑一次；或手动下载后放到：")
        print(f"     {target}")
        if tmp.exists():
            tmp.unlink(missing_ok=True)
        return 1

    if not looks_complete(tmp):
        size = tmp.stat().st_size if tmp.exists() else 0
        print(f"[失败] 下下来的文件不对劲（{size} 字节，找不到 TFL3 魔数）—— 可能是错误页面。")
        print(f"     临时文件留在 {tmp}，请检查后重试。")
        return 1

    got = hashlib.md5(tmp.read_bytes()).hexdigest()
    if got != EXPECTED_MD5:
        print(f"[失败] md5 对不上（官方镜像可能更新了）。")
        print(f"     期望 {EXPECTED_MD5}")
        print(f"     实际 {got}")
        print("     若确认是新版本，核对无误后更新本脚本里的 EXPECTED_MD5 与体积区间。")
        tmp.unlink(missing_ok=True)
        return 1

    tmp.replace(target)
    print(f"[完成] {target.relative_to(PROJECT_ROOT)}  ({target.stat().st_size/1024/1024:.1f} MB)")
    print(f"       md5 = {got}")
    return 0


def check() -> int:
    """构建前自检：模型在不在、像不像完整的。"""
    target = model_path()
    if looks_complete(target):
        print(f"[OK] 声音模型就位：{target.relative_to(PROJECT_ROOT)}"
              f"  ({target.stat().st_size/1024/1024:.1f} MB)")
        return 0
    print(f"[缺] 声音模型不在或损坏：{target.relative_to(PROJECT_ROOT)}")
    print("     跑 python tools/fetch_audio_model.py 拉一次。")
    print("     ⚠️ 不拉也能编译，但打出来的 APK 一用「他自己的声音」就报错 —— 编译期看不出来。")
    return 1


def main() -> int:
    ap = argparse.ArgumentParser(description="下载 YAMNet 嵌入模型到 assets/")
    ap.add_argument("--force", action="store_true", help="已有也重下")
    ap.add_argument("--check", action="store_true", help="只检查，不下载")
    args = ap.parse_args()

    if args.check:
        return check()
    return download(force=args.force)


if __name__ == "__main__":
    sys.exit(main())
