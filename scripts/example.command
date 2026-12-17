#!/bin/zsh
set -eu
umask 077
cd "$(dirname "$0")/.."
mkdir -p .local/client
unzip -oq sayhi-agent-hub/target/sayhi-agent-hub.jar 'BOOT-INF/lib/*' -d .local/client
exec java -cp '.local/client/BOOT-INF/lib/*:sayhi-agent-spring-boot-starter/target/classes' examples/ReviewClient.java "$@"
