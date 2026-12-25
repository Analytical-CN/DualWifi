#!/usr/bin/env bash
# 兼容入口：转发到规范 release 链入口（chains/release.chain）。
exec bash "$(dirname "$0")/../publish.sh" "$@"
