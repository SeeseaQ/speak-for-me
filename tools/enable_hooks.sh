#!/bin/sh
# 每台机器跑一次：让本仓库用 .githooks/ 里的钩子。
#
# 为什么需要这一步：git 的 core.hooksPath 是**本地配置**，不会跟着 clone 走。
# 钩子文件本身在仓库里（.githooks/），但"要不要用它"得每台机器自己点一次头。
#
#   ./tools/enable_hooks.sh          （Git Bash / macOS / Linux）
#   tools\enable_hooks.bat           （Windows 双击也行）

set -e

ROOT=$(git rev-parse --show-toplevel 2>/dev/null) || {
  echo "[STOP] 这里不是 git 仓库，请在仓库里运行。" >&2
  exit 1
}
cd "$ROOT"

git config core.hooksPath .githooks
chmod +x .githooks/* 2>/dev/null || true

echo "[OK] 已启用本仓库的 .githooks"
echo "     core.hooksPath = $(git config core.hooksPath)"
echo "     生效的钩子     = $(ls .githooks | tr '\n' ' ')"
echo ""
echo "     pre-commit   提交前提醒远端有没有别人的新提交（只提醒，不阻止）"
echo "     post-commit  提交后自动推送（先过隐私闸）"
echo "     post-merge   合并后自动推送"
echo ""
echo "     临时不要自动推送：GIT_SYNC_SKIP=1 git commit ..."
