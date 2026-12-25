#!/usr/bin/env bash
# @behavior: rollback-deploy
# @reads: device
# @writes: none
# @side-effect: yes
# @rollback: noop
# @idempotent: yes
# 设备侧热安装由 KernelSU 异步收尾，无法原子撤销；本行为回滚本地版本与提交状态。
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_STATE_DIR
bash "$(dirname "$0")/rollback-commit.sh" >/dev/null
common_emit '{"result":"ok","device":"not-reverted"}'
