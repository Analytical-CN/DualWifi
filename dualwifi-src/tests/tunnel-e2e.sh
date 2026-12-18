#!/bin/sh
# 本机回环端到端验证：编译纯 Java 隧道类 + 测试，启动临时服务端，跑 TCP/UDP 用例。
# 只用 127.0.0.1 与临时令牌；不读取任何用户配置。
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
DEVKIT=${DEVKIT:-$HOME/Data/devkit}
JDK=${JDK:-$DEVKIT/jdk/17}
OUT="$ROOT/build/tunnel-test"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/test-classes"
"$JDK/bin/javac" -d "$OUT/classes" "$ROOT"/dualwifi-src/tunnel/dualwifi/tunnel/*.java
"$JDK/bin/javac" -cp "$OUT/classes" -d "$OUT/test-classes" "$ROOT/dualwifi-src/tests/TunnelE2ETest.java"
exec "$JDK/bin/java" -cp "$OUT/classes:$OUT/test-classes" TunnelE2ETest
