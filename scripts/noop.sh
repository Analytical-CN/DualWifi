#!/usr/bin/env bash
# @behavior: noop
# @reads: none
# @writes: none
# @side-effect: no
# @rollback: noop
# @idempotent: yes
# 空回滚：远端推送等不可逆行为声明此目标，满足注册期约束（规范 §6/§9）。
set -euo pipefail
source "${FRAMEWORK_BOOTSTRAP:?runner 未注入引导}"
emit '{"result":"noop"}'
