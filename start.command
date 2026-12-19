#!/bin/zsh
set -eu
cd "$(dirname "$0")"
umask 077
feishu=false
for option in "$@"; do
    case "$option" in
        --self) export SPRING_PROFILES_INCLUDE=self ;;
        --feishu) feishu=true ;;
        *) echo "用法 ./start.command [--self] [--feishu]" >&2; exit 2 ;;
    esac
done
mkdir -p .local
if [ ! -x node_modules/.bin/pi ] && [ -z "${SAYHI_PI_EXECUTABLE:-}" ]; then
    env -u SAYHI_GITHUB_TOKEN npm ci --ignore-scripts --no-audit --no-fund
fi
env -u SAYHI_GITHUB_TOKEN mvn -B -ntp -DskipTests -pl sayhi-agent-hub,sayhi-agent-spring-boot-starter -am package
if [[ "$feishu" == true ]]; then
    source deploy/feishu-env.zsh
fi
exec java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar --spring.main.banner-mode=off
