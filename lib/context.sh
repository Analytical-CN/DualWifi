#!/usr/bin/env bash
# 工程上下文适配：框架注入 FRAMEWORK_* → 行为脚本内部 CTX_*。
# 行为脚本 source 本文件，不自行解析参数、不自行读版本（规范 §5.3）。
source "${FRAMEWORK_BOOTSTRAP:?runner 未注入 FRAMEWORK_BOOTSTRAP}"
. "$(dirname "${BASH_SOURCE[0]}")/common.sh"

CTX_BASE=${FRAMEWORK_PROJECT:?runner 未注入 FRAMEWORK_PROJECT}
CTX_CONFIG=$CTX_BASE/config/project.env
CTX_ADAPTER=$CTX_BASE/adapters/version.py
CTX_CHANNEL=${FRAMEWORK_CHANNEL:?runner 未注入 FRAMEWORK_CHANNEL}
CTX_VERSION=${FRAMEWORK_VERSION:?runner 未注入 FRAMEWORK_VERSION}
CTX_VERSION_CODE=$(python3 -c 'import sys;print(int(sys.argv[1].split("-")[0].split(".")[1])+100)' "$CTX_VERSION")
CTX_STATE_DIR=$CTX_BASE/build/.fingerprint
CTX_LOG=$CTX_STATE_DIR/behavior.log
CTX_TOKEN_FILE=$(common_config TOKEN_FILE)
mkdir -p "$CTX_STATE_DIR"
export CTX_BASE CTX_CONFIG CTX_ADAPTER CTX_CHANNEL CTX_VERSION CTX_VERSION_CODE CTX_STATE_DIR CTX_LOG CTX_TOKEN_FILE
