#!/usr/bin/env bash
# 兼容入口：转发到规范 dev 链入口（chains/dev.chain）。
exec bash "$(dirname "$0")/../release.sh" "$@"
