@echo off
REM Enable this repository's .githooks (run once per machine).
REM Windows double-click friendly. English output on purpose:
REM cmd.exe uses a legacy code page and would garble non-ASCII text.

cd /d "%~dp0.."

git rev-parse --show-toplevel >nul 2>&1
if errorlevel 1 (
  echo [STOP] Not a git repository. Run this from inside the repo.
  pause
  exit /b 1
)

git config core.hooksPath .githooks
if errorlevel 1 (
  echo [STOP] git config failed. Is Git installed and on PATH?
  pause
  exit /b 1
)

echo [OK] Hooks enabled for this repository.
echo      core.hooksPath = .githooks
echo.
echo      pre-commit    warns when the remote has new commits (never blocks)
echo      post-commit   auto-push after commit (runs the privacy gate first)
echo      post-merge    auto-push after merge
echo.
echo      Skip once : set GIT_SYNC_SKIP=1 ^&^& git commit ...
echo.
pause
