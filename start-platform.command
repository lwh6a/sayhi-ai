#!/bin/zsh
set -eu
cd "$(dirname "$0")"
umask 077
mkdir -p .local

case "${1:-}" in
    "")
        mvn -B -ntp -DskipTests -pl sayhi-agent-platform -am package
        exec java -jar sayhi-agent-platform/target/sayhi-agent-platform.jar --spring.main.banner-mode=off
        ;;
    --with-hub)
        if [ ! -x node_modules/.bin/pi ] && [ -z "${SAYHI_PI_EXECUTABLE:-}" ]; then
            npm ci --ignore-scripts --no-audit --no-fund
        fi
        mvn -B -ntp -DskipTests package
        java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar --spring.main.banner-mode=off &
        hub_pid=$!
        trap 'kill -TERM "$hub_pid" 2>/dev/null || true; wait "$hub_pid" 2>/dev/null || true' EXIT
        java -jar sayhi-agent-platform/target/sayhi-agent-platform.jar --spring.main.banner-mode=off
        ;;
    *)
        echo "用法 ./start-platform.command [--with-hub]" >&2
        exit 2
        ;;
esac
