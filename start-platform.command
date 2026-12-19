#!/bin/zsh
set -eu
cd "$(dirname "$0")"
umask 077
mkdir -p .local

case "$*" in
    "")
        env -u SAYHI_GITHUB_TOKEN mvn -B -ntp -DskipTests -pl sayhi-agent-platform -am package
        exec env -u SAYHI_FEISHU_APP_SECRET -u SAYHI_EVENT_TOKEN -u SAYHI_GITHUB_TOKEN \
            java -jar sayhi-agent-platform/target/sayhi-agent-platform.jar --spring.main.banner-mode=off
        ;;
    --with-hub|"--with-hub --feishu")
        export SAYHI_MODE=managed
        if [ ! -x node_modules/.bin/pi ] && [ -z "${SAYHI_PI_EXECUTABLE:-}" ]; then
            env -u SAYHI_GITHUB_TOKEN npm ci --ignore-scripts --no-audit --no-fund
        fi
        env -u SAYHI_GITHUB_TOKEN mvn -B -ntp -DskipTests package
        if [ -z "${SAYHI_HUB_TOKEN:-}" ]; then
            export SAYHI_HUB_TOKEN="$(openssl rand -hex 32)"
        fi
        if [[ "${2:-}" == --feishu ]]; then
            source deploy/feishu-env.zsh
        fi
        env -u SAYHI_PLATFORM_ADMIN_TOKEN java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar --spring.main.banner-mode=off &
        hub_pid=$!
        trap 'kill -TERM "$hub_pid" 2>/dev/null || true; wait "$hub_pid" 2>/dev/null || true' EXIT
        env -u SAYHI_FEISHU_APP_SECRET -u SAYHI_EVENT_TOKEN -u SAYHI_GITHUB_TOKEN \
            java -jar sayhi-agent-platform/target/sayhi-agent-platform.jar --spring.main.banner-mode=off
        ;;
    *)
        echo "用法 ./start-platform.command [--with-hub [--feishu]]" >&2
        exit 2
        ;;
esac
