#!/bin/sh
# 启动多路径隧道服务端。首次运行会先用 build.sh 编译。
# 用法：sh relay-server/run.sh --port 9000 --token <你的令牌> [--bind 0.0.0.0]
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
JAR="$ROOT/build/relay-server/dualwifi-relay.jar"
if [ ! -s "$JAR" ]; then
  sh "$ROOT/relay-server/build.sh" >/dev/null
fi
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  JAVA="$JAVA_HOME/bin/java"
elif [ -x "${DEVKIT:-$HOME/Data/devkit}/jdk/17/bin/java" ]; then
  JAVA="${DEVKIT:-$HOME/Data/devkit}/jdk/17/bin/java"
else
  JAVA=java
fi
exec "$JAVA" -jar "$JAR" "$@"
