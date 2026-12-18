#!/bin/sh
# 重新编译随模块分发的 hev-socks5-tunnel（Android arm64，MIT 许可）并覆盖 files/hev-socks5-tunnel。
# 只在要升级/重编 TUN 转发组件时需要；普通构建（build.sh）不依赖它，仓库已提交编译好的二进制。
# 需要：网络、curl、tar、Android NDK（默认取 devkit 的 NDK 27）。
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
NDK=${ANDROID_NDK_HOME:-$HOME/Data/devkit/toolchain/android-sdk/ndk/27.1.12297006}
OUT=${BUILD:-$ROOT/build/hev-native}
HEV_SHA=f07a24852ef48b90173d2621633e798db0365e75
CORE_SHA=6a9b0040b9bde1a342ddfb6860b1ec08aea36e54
TASK_SHA=9d9ecaeda89b063111def23cce37c4737a5c177d
YAML_SHA=0c82efd10dc67b9e7f159d2c7f5d1dc3c1b5bc11
LWIP_SHA=8115cd6150ab32500db3d4d8bd8ad7ec6648534c

[ -x "$NDK/ndk-build" ] || { echo "ndk-build not found: $NDK/ndk-build" >&2; exit 1; }
rm -rf "$OUT"
mkdir -p "$OUT/src"
fetch() {
  repo=$1; sha=$2; dest=$3
  mkdir -p "$dest"
  curl -fsSL --max-time 120 "https://codeload.github.com/heiher/$repo/tar.gz/$sha" \
    | tar -xz -C "$dest" --strip-components=1
}
fetch hev-socks5-tunnel "$HEV_SHA" "$OUT/src"
fetch hev-socks5-core "$CORE_SHA" "$OUT/src/src/core"
fetch hev-task-system "$TASK_SHA" "$OUT/src/third-part/hev-task-system"
fetch yaml "$YAML_SHA" "$OUT/src/third-part/yaml"
fetch lwip "$LWIP_SHA" "$OUT/src/third-part/lwip"

(cd "$OUT/src" && "$NDK/ndk-build" -j4 NDK_PROJECT_PATH=. APP_BUILD_SCRIPT=./Android.mk \
  NDK_APPLICATION_MK=./Application.mk APP_ABI=arm64-v8a >/dev/null)
cp -f "$OUT/src/libs/arm64-v8a/hev-socks5-tunnel-bin" "$ROOT/files/hev-socks5-tunnel"
chmod 755 "$ROOT/files/hev-socks5-tunnel"
echo "$ROOT/files/hev-socks5-tunnel"
