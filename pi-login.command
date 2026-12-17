#!/bin/zsh
set -eu
cd "$(dirname "$0")"
umask 077
if [ ! -x node_modules/.bin/pi ] && [ -z "${SAYHI_PI_EXECUTABLE:-}" ]; then
    npm ci --ignore-scripts --no-audit --no-fund
fi
echo '在 Pi 里执行 /login 和 /model，选择模型后用 /quit 退出。SayHi AI 默认沿用 Pi 的模型。'
exec "${SAYHI_PI_EXECUTABLE:-./node_modules/.bin/pi}" --no-session --no-approve --no-extensions --no-mcp --no-context-files --no-skills
