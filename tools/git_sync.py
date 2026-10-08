#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""git_sync.py —— 多人协作的远端同步闸

为什么需要它
------------
两个人同时改一个仓，最容易出的不是"写不出来"，是这两类事故：

  ① **很久没看远端** —— 各写各的，等到要合并那天才发现改的是同一批文件。
     冲突本身不可怕，可怕的是它在你最没时间处理的那天才出现。
  ② **顺手把不该出去的东西推上去** —— 密钥、本机绝对路径、临时文件。
     `git commit` 是本地动作，推错了才真的收不回来。

所以把这两件事固化成两条命令：

    check   开工前：远端有没有别人的新提交（落后了就说清楚差多少）
    push    收工后：**先过隐私闸，再推**

设计上刻意不做的事
------------------
  · **不自动产生 merge commit** —— 合并要人批准（codedev-workflow 的原则）。
    落后时只做 `--ff-only`（快进，不产生新提交），不能快进就停下报告。
  · **不 force push**，任何情况下都不。
  · **不给没有 upstream 的分支自动建远端分支** —— 免得手滑往远端撒一堆临时分支。
  · **不因为检查不出来就假装检查过** —— 闸门跑不起来时要么停，要么明说"跳过"。

逃生门
------
    GIT_SYNC_SKIP=1     hook 直接放行（批量 rebase / 改写历史时用）
    --skip-gate         这次推送不过隐私闸（明确知道自己在干什么时才用）

退出码（与 codedev-workflow 其他脚本一致）
    0 = 正常      3 = 被拦住（有必须先处理的事）      2 = 用法或环境错误
"""

from __future__ import annotations

import argparse
import json
import os
import sqlite3
import subprocess
import sys
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

OK, WARN, STOP, INFO = "[OK]", "[WARN]", "[STOP]", "[..]"

ROOT: Path | None = None


# ---------------------------------------------------------------------- 基础

def say(msg: str = "") -> None:
    print(msg, flush=True)


def die(msg: str, code: int = 2) -> "NoReturn":  # noqa: F821
    say(f"{STOP} {msg}")
    raise SystemExit(code)


def git(args, cwd: Path | None = None, timeout: int = 120):
    """统一走 core.quotepath=false —— 否则中文文件名会被转义成 \\xxx 看不清。"""
    cmd = ["git", "-c", "core.quotepath=false"] + [str(a) for a in args]
    return subprocess.run(
        cmd, cwd=str(cwd or ROOT), capture_output=True,
        text=True, encoding="utf-8", errors="replace", timeout=timeout,
    )


def g(args, cwd: Path | None = None, timeout: int = 120) -> str:
    return git(args, cwd, timeout).stdout.strip()


def find_root() -> Path:
    p = subprocess.run(
        ["git", "rev-parse", "--show-toplevel"], capture_output=True,
        text=True, encoding="utf-8", errors="replace",
    )
    if p.returncode != 0:
        die("当前目录不是 git 仓库（`git rev-parse --show-toplevel` 失败）")
    return Path(p.stdout.strip())


def current_branch() -> str:
    return g(["rev-parse", "--abbrev-ref", "HEAD"])


def upstream_of(branch: str) -> str | None:
    """返回 `origin/main` 这样的 upstream；没设 upstream 返回 None。"""
    p = git(["rev-parse", "--abbrev-ref", "--symbolic-full-name", f"{branch}@{{u}}"])
    if p.returncode != 0:
        return None
    up = p.stdout.strip()
    return up or None


def remote_of(upstream: str) -> str:
    return upstream.split("/", 1)[0]


def dirty_count() -> int:
    return len([x for x in g(["status", "--porcelain"]).splitlines() if x.strip()])


# ------------------------------------------------------------------ Harness 档

def harness_db() -> Path | None:
    """codedev-workflow 的项目库位置。找不到就当没装过插件（默认放行）。"""
    local = os.environ.get("LOCALAPPDATA")
    cands = []
    if local:
        cands.append(Path(local) / "Codex" / "codedev-workflow" / "project-harness.db")
    cands.append(Path.home() / "AppData" / "Local" / "Codex" / "codedev-workflow" / "project-harness.db")
    cands.append(Path.home() / ".local" / "share" / "codedev-workflow" / "project-harness.db")
    for c in cands:
        if c.is_file():
            return c
    return None


def project_setting(root: Path, column: str, default: str) -> str:
    """读项目级开关（remote_push / profile）。读不到一律返回默认值。

    ★ 为什么读它：`remote_push=blocked` 是用户下过的明令（"这个仓不许推远端"）。
      自动化脚本如果不认这条，就等于把用户的明令悄悄作废了。
    """
    db = harness_db()
    if not db:
        return default
    try:
        con = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
        try:
            rows = con.execute(f"SELECT root_path, {column} FROM projects").fetchall()
        finally:
            con.close()
    except Exception:
        return default
    want = os.path.normcase(os.path.normpath(str(root)))
    for root_path, value in rows:
        if not root_path:
            continue
        if os.path.normcase(os.path.normpath(str(root_path))) == want:
            return (value or default) or default
    return default


# -------------------------------------------------------------------- 隐私闸

GATE_REL = Path("scripts") / "preflight_gate.py"


def find_gate() -> Path | None:
    """找 codedev-workflow 的隐私闸。找不到 ⇒ 队友机器上没装这个插件，属正常。"""
    cands = []
    env_root = os.environ.get("CODEBUDDY_PLUGIN_ROOT", "").strip()
    if env_root:
        cands.append(Path(env_root) / GATE_REL)
    home = Path.home()
    cands += [
        home / "plugins" / "codedev-workflow" / GATE_REL,
        home / ".workbuddy" / "skills" / "codedev-workflow" / GATE_REL,
        home / ".workbuddy" / "plugins" / "codedev-workflow" / GATE_REL,
    ]
    for c in cands:
        try:
            if c.is_file():
                return c
        except OSError:
            continue
    return None


def run_gate(gate: Path, root: Path):
    """返回 (exit_code, 摘要行, 阻断详情行列表)。"""
    try:
        p = subprocess.run(
            [sys.executable, str(gate), "--project-root", str(root)],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=180,
        )
    except Exception as exc:                                   # noqa: BLE001
        return None, f"闸门执行异常：{exc}", []

    try:
        data = json.loads(p.stdout.strip().splitlines()[-1])
    except Exception:                                          # noqa: BLE001
        return p.returncode, f"闸门返回非 JSON（退出码 {p.returncode}）", []

    summary = data.get("summary", {})
    head = (f"档位 {data.get('profile')}｜扫 {data.get('files_scanned')} 文件"
            f"｜P0={summary.get('P0', 0)} P1={summary.get('P1', 0)} P2={summary.get('P2', 0)}")
    details = []
    for f in data.get("findings", [])[:8]:
        loc = f.get("path", "?")
        if f.get("line"):
            loc += f":{f['line']}"
        details.append(f"{loc} — {f.get('title') or f.get('hint') or f.get('id', '')}")
    return p.returncode, head, details


# ---------------------------------------------------------------------- 命令

def cmd_status(_args) -> int:
    branch = current_branch()
    up = upstream_of(branch)
    say(f"仓库   {ROOT}")
    say(f"分支   {branch}")
    say(f"远端   {g(['remote', 'get-url', 'origin']) or '(无 origin)'}")
    say(f"上游   {up or '(未设置 upstream)'}")
    say(f"身份   {g(['config', 'user.name'])} <{g(['config', 'user.email'])}>")
    say(f"未提交 {dirty_count()} 个文件")
    say(f"远端推送开关  {project_setting(ROOT, 'remote_push', 'allowed')}")
    say(f"闸门档位      {project_setting(ROOT, 'profile', 'standard')}")
    say(f"隐私闸        {find_gate() or '(本机未装 codedev-workflow)'}")
    return 0


def cmd_check(args) -> int:
    """开工前：远端有没有别人的新提交。"""
    branch = current_branch()
    up = upstream_of(branch)

    if not up:
        if not args.quiet:
            say(f"{WARN} 分支 `{branch}` 没有 upstream，无法比较远端。")
            say("     首次推送： git push -u origin " + branch)
        return 0

    if args.fetch:
        p = git(["fetch", remote_of(up), "--quiet"], timeout=45)
        if p.returncode != 0:
            if not args.quiet:
                say(f"{WARN} fetch 失败（断网或认证问题？）—— 下面的数字是**上次同步时**的快照，可能过期。")
                say(f"     {p.stderr.strip().splitlines()[0] if p.stderr.strip() else ''}")
        elif args.pull:
            pass

    lr = g(["rev-list", "--left-right", "--count", f"{up}...HEAD"])
    if not lr:
        if not args.quiet:
            say(f"{WARN} 读不到与 {up} 的差异（可能是全新的远端分支）")
        return 0
    behind, ahead = (int(x) for x in lr.split())

    if args.pull and behind:
        p = git(["merge", "--ff-only", up], timeout=60)
        if p.returncode == 0:
            say(f"{OK} 已快进到 {up}（无合并提交产生）")
            behind = 0
        else:
            say(f"{STOP} 不能快进合并（本地和远端都改过同一处）。")
            say("     → 需要人工处理：git pull --rebase  或  git merge " + up)
            say("     → 合并属于「要人批准」的动作，脚本不替你做。")
            return 3

    if behind == 0 and ahead == 0:
        if not args.quiet:
            say(f"{OK} 与 {up} 一致（没有别人的新提交）")
        return 0

    if behind:
        say(f"{STOP} 远端有 {behind} 个你还没有的提交（本地领先 {ahead} 个）。")
        say(f"     → 先把远端拿下来再继续：python tools/git_sync.py check --pull")
        say(f"     → 或看一眼别人改了什么：git log {up} --oneline -{behind} --not HEAD")
        return 3

    if not args.quiet:
        say(f"{OK} 远端没有新提交（本地领先 {ahead} 个，等提交后推送）")
    return 0


def cmd_push(args) -> int:
    """收工后：先过闸门，再推。"""
    branch = current_branch()
    up = upstream_of(branch)
    tag = "hook " if args.auto else ""

    if not up:
        say(f"{INFO} {tag}分支 `{branch}` 没有 upstream，跳过自动推送。")
        say(f"     要开始跟踪远端，先手动跑一次： git push -u origin {branch}")
        return 0

    if project_setting(ROOT, "remote_push", "allowed") == "blocked":
        say(f"{STOP} {tag}这个项目在 Harness 里设了 remote_push=blocked（代码不出本机）。")
        say("     → 确实要推的话先用网页/命令解除，脚本不替你解除明令。")
        return 3

    remote = remote_of(up)

    # 推之前先确认远端状态。**fetch 失败不能当成"我是最新的"** ——
    # 那正是最危险的状态：你以为推上去的是最新，其实远端已经往前走了。
    fp = git(["fetch", remote, "--quiet"], timeout=45)
    if fp.returncode != 0:
        say(f"{STOP} {tag}无法确认远端状态（fetch 失败），本次不推。")
        say("     → 断网或认证问题。网络恢复后重新提交，或手动 git push。")
        return 3

    lr = g(["rev-list", "--left-right", "--count", f"{up}...HEAD"])
    if lr:
        behind = int(lr.split()[0])
        if behind:
            say(f"{STOP} {tag}远端有 {behind} 个新提交，先合并再推（本次不推）。")
            say("     → python tools/git_sync.py check --pull")
            return 3

    # 隐私闸：能跑就以它为准
    if args.skip_gate:
        say(f"{WARN} {tag}按 --skip-gate 跳过了隐私闸。")
    else:
        gate = find_gate()
        if gate is None:
            say(f"{WARN} {tag}本机没装 codedev-workflow，跳过隐私闸（.gitignore 兜底仍在）。")
        else:
            code, head, details = run_gate(gate, ROOT)
            if code == 3:
                say(f"{STOP} {tag}隐私闸拦住这次推送：{head}")
                for d in details:
                    say(f"       · {d}")
                say("     → 先按提示修掉再提交；确认无害可用 --skip-gate。")
                return 3
            if code != 0:
                say(f"{STOP} {tag}隐私闸没跑成功（{head}）—— 检查没做完，不推。")
                say("     → 修好闸门，或用 --skip-gate 明确跳过。")
                return 3
            say(f"{OK} {tag}隐私闸通过：{head}")

    p = git(["push", remote, f"HEAD:{branch}"], timeout=300)
    if p.returncode != 0:
        blob = (p.stderr or "") + (p.stdout or "")
        err = blob.strip().splitlines()
        say(f"{STOP} {tag}推送失败：{err[-1] if err else '未知原因'}")
        low = blob.lower()
        if "non-fast-forward" in low or "rejected" in low or "fetch first" in low:
            say("     → 远端有你没有的历史（常见于 amend / rebase 之后）。")
            say("       没改写历史：python tools/git_sync.py check --pull")
            say(f"       确实改写过了：git push --force-with-lease {remote} {branch}")
        return 3

    say(f"{OK} {tag}已推送到 {up}（{g(['rev-parse', '--short', 'HEAD'])}）")
    return 0


def cmd_sync(args) -> int:
    """一键：先 check --pull，通过再 push。"""
    rc = cmd_check(argparse.Namespace(fetch=True, pull=True, quiet=False))
    if rc != 0:
        return rc
    return cmd_push(argparse.Namespace(auto=False, skip_gate=args.skip_gate))


# ----------------------------------------------------------------------- 入口

def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="多人协作的远端同步闸（检查远端 / 安全推送）")
    sub = p.add_subparsers(dest="cmd", required=True)

    sub.add_parser("status", help="只报告：分支 / 远端 / 身份 / 开关")

    c = sub.add_parser("check", help="开工前：远端有没有别人的新提交")
    c.add_argument("--pull", action="store_true", help="落后时做 --ff-only 快进（不产生合并提交）")
    c.add_argument("--quiet", action="store_true", help="无问题时不出声（hook 用）")
    c.add_argument("--no-fetch", dest="fetch", action="store_false", help="不联网，只比本地已知的远端引用")
    c.set_defaults(fetch=True)

    u = sub.add_parser("push", help="收工后：过隐私闸再推")
    u.add_argument("--auto", action="store_true", help="来自 hook：输出更简短")
    u.add_argument("--skip-gate", action="store_true", help="跳过隐私闸（明确知道自己在干什么时才用）")

    s = sub.add_parser("sync", help="一键：拉远端（可快进时）+ 过闸 + 推")
    s.add_argument("--skip-gate", action="store_true")

    return p


def main(argv=None) -> int:
    global ROOT
    args = build_parser().parse_args(argv)

    if os.environ.get("GIT_SYNC_SKIP"):
        say(f"{INFO} GIT_SYNC_SKIP 已设置，跳过。")
        return 0

    ROOT = find_root()
    return {"status": cmd_status, "check": cmd_check,
            "push": cmd_push, "sync": cmd_sync}[args.cmd](args)


if __name__ == "__main__":
    raise SystemExit(main())
