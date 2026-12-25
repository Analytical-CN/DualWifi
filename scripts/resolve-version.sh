#!/usr/bin/env bash
# @behavior: resolve-version
# @reads: none
# @writes: version
# @side-effect: no
# @idempotent: yes
# 版本由 runner 计算并经 FRAMEWORK_VERSION 注入，脚本不自行解析（规范 §5.3）。
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_VERSION CTX_VERSION_CODE CTX_CHANNEL
common_emit "{\"version\":\"$CTX_VERSION\",\"code\":\"$CTX_VERSION_CODE\",\"channel\":\"$CTX_CHANNEL\"}"
