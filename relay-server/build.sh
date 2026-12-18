#!/bin/sh
# 编译多路径隧道服务端（纯 Java，无第三方依赖）。
# 产物：build/relay-server/dualwifi-relay.jar
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
JH=${JAVA_HOME:-${DEVKIT:-$HOME/Data/devkit}/jdk/17}
[ -x "$JH/bin/javac" ] || JH=$(dirname "$(dirname "$(command -v javac)")")
OUT="$ROOT/build/relay-server"
rm -rf "$OUT/classes"
mkdir -p "$OUT/classes"
"$JH/bin/javac" -d "$OUT/classes" "$ROOT"/dualwifi-src/tunnel/dualwifi/tunnel/*.java
"$JH/bin/jar" cfe "$OUT/dualwifi-relay.jar" dualwifi.tunnel.TunnelServer -C "$OUT/classes" .
printf '%s\n' "$OUT/dualwifi-relay.jar"
