#!/bin/sh
# 双WiFi 守护编译：javac → d8 → files/dualwifi.dex
# 工具链全在 devkit（不在 PATH），用绝对路径。
set -e
DEVKIT=${DEVKIT:-$HOME/Data/devkit}
JH=$DEVKIT/jdk/17
export JAVA_HOME=$JH
export PATH=$JH/bin:$PATH   # d8 脚本内部调 java，必须在 PATH
JAR=$DEVKIT/toolchain/android-sdk/platforms/android-37.2/android.jar
FW=$DEVKIT/tmp/framework-wifi.jar
DIR=$(cd "$(dirname "$0")" && pwd)

# 只清中间产物，不要整目录删：build/ 底下还放着打好的交付包，
# rm -rf build 会连它一起清掉且不会报错。
rm -rf "$DIR/build/classes" "$DIR/build/dex"
mkdir -p "$DIR/build/classes" "$DIR/build/dex"

echo "=== javac ==="
$JH/bin/javac -cp "$FW:$JAR" -d "$DIR/build/classes" "$DIR"/dualwifi-src/dualwifi/*.java "$DIR"/dualwifi-src/tunnel/dualwifi/tunnel/*.java
echo "=== d8 ==="
$DEVKIT/bin/d8 --lib "$JAR" --output "$DIR/build/dex" "$DIR"/build/classes/dualwifi/*.class "$DIR"/build/classes/dualwifi/tunnel/*.class
cp "$DIR/build/dex/classes.dex" "$DIR/files/dualwifi.dex"
echo "=== DEX OK ==="
wc -c "$DIR/files/dualwifi.dex"
