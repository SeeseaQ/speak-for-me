#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""读取本地密钥，供 tools/ 下的脚本使用。

★ 密钥**不在项目目录里**（否则会被打进提交用的 ZIP）。
   真身在 F:/hackathon/_secrets/bailian.env，详见同目录 README.md。

查找顺序（先命中先用）:
  1. 环境变量 DASHSCOPE_API_KEY
  2. <项目目录>/../_secrets/bailian.env      ← 默认位置，项目外
  3. <项目目录>/.env                          ← 图省事放这儿的兜底（已在 .gitignore）
  4. %USERPROFILE%/.speak-for-me/secrets.env  ← 万一搬走了

用法:
    from local_secrets import dashscope_key
    key = dashscope_key()        # 读不到会抛 RuntimeError，不静默返回空串

直接运行本文件可以自检（只打印掩码，不打印完整 Key）:
    python tools/local_secrets.py
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

ENV_VAR = "DASHSCOPE_API_KEY"
_OVERRIDE_DIR_ENV = "SPEAKFORME_SECRETS_DIR"

# tools/local_secrets.py  ->  tools/  ->  项目根
PROJECT_ROOT = Path(__file__).resolve().parent.parent


def _candidate_files() -> list[Path]:
    """按优先级列出可能存放 .env 的文件，不判断是否存在。"""
    files: list[Path] = []

    override = os.environ.get(_OVERRIDE_DIR_ENV, "").strip()
    if override:
        files.append(Path(override) / "bailian.env")

    files.append(PROJECT_ROOT.parent / "_secrets" / "bailian.env")
    files.append(PROJECT_ROOT / ".env")

    home = os.environ.get("USERPROFILE") or os.environ.get("HOME") or ""
    if home:
        files.append(Path(home) / ".speak-for-me" / "secrets.env")

    return files


def _parse_env_file(path: Path) -> dict[str, str]:
    """极简 .env 解析：KEY=VALUE，忽略空行与 # 注释，剥掉两侧引号。"""
    out: dict[str, str] = {}
    try:
        text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError):
        return out

    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        name, _, value = line.partition("=")
        name = name.strip()
        value = value.strip().strip('"').strip("'")
        if name:
            out[name] = value
    return out


def get_secret(name: str) -> str:
    """按顺序找某个密钥；找不到抛 RuntimeError（带排查提示）。"""
    value = os.environ.get(name, "").strip()
    if value:
        return value

    tried: list[str] = []
    for path in _candidate_files():
        tried.append(str(path))
        found = _parse_env_file(path).get(name, "").strip()
        if found:
            return found

    raise RuntimeError(
        f"没找到 {name}。已依次查过:\n  " + "\n  ".join(tried) + "\n"
        f"请在 F:/hackathon/_secrets/bailian.env 里写一行 {name}=<你的Key>，"
        f"或设环境变量 {ENV_VAR}。"
    )


def dashscope_key() -> str:
    """阿里云百炼（DashScope）API Key。"""
    return get_secret(ENV_VAR)


# 实测等价（2026-10-07，模型池 262 个连顺序都一样）。
# 差别只在错误信息：公共端点 400 会返回真正的 code/message，专属网关只返回空 {}。
DEFAULT_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1"

# 🔴 专属网关地址**不入库** —— 它带着我们百炼工作区的实例标识
#    （`llm-<随机串>.cn-beijing.maas.aliyuncs.com`）。
#    地址本身不能直接换 Key 调用，但它标识了工作区，公开仓库里没必要留。
#    真值放在 F:/hackathon/_secrets/bailian.env 的 `DASHSCOPE_BASE_URL_GATEWAY=`。
#    队友要跑走网关的脚本（tools/probe_asr.py），跟你要那一行 env 即可。


def _optional(name: str, default: str) -> str:
    try:
        return get_secret(name)
    except RuntimeError:
        return default


def dashscope_base_url() -> str:
    """OpenAI 兼容模式 base_url。默认公共端点（调试时错误信息完整）。"""
    return _optional("DASHSCOPE_BASE_URL", DEFAULT_BASE_URL)


def dashscope_gateway_url() -> str:
    """工作区专属网关 base_url。**只从 secrets 读，没有代码内默认值。**

    ★ 为什么没有默认值：这条地址标识我们的百炼工作区，不该进版本库（见文件头注释）。
      没配时返回空串，调用方自己决定退化成公共端点还是报错。
    """
    return _optional("DASHSCOPE_BASE_URL_GATEWAY", "")


def _mask(secret: str) -> str:
    if len(secret) <= 12:
        return secret[:3] + "***"
    return f"{secret[:8]}...{secret[-4:]}（共 {len(secret)} 字符）"


def _self_check() -> int:
    # Windows 控制台默认 GBK，中文会炸，这里强制 utf-8。
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass

    print(f"项目根目录 : {PROJECT_ROOT}")
    try:
        key = dashscope_key()
    except RuntimeError as exc:
        print(f"[FAIL] {exc}")
        return 1
    print(f"[ OK ] {ENV_VAR} = {_mask(key)}")
    print(f"       base_url    = {dashscope_base_url()}")
    print(f"       gateway_url = {dashscope_gateway_url()}")
    return 0


if __name__ == "__main__":
    raise SystemExit(_self_check())
