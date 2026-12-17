#!/bin/zsh
set -eu
cd "$(dirname "$0")"
umask 077
mkdir -p .local
if [ ! -x node_modules/.bin/pi ] && [ -z "${SAYHI_PI_EXECUTABLE:-}" ]; then
    npm ci --ignore-scripts --no-audit --no-fund
fi
mvn -B -ntp -DskipTests -pl sayhi-agent-hub,sayhi-agent-spring-boot-starter -am package
exec java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar --spring.main.banner-mode=off
