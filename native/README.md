# native/ · TUN 接管所用的 hev-socks5-tunnel

“接管所选应用（TUN，无需 VPN）”的包内原生组件是第三方 MIT 项目
[hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) 的 Android arm64 独立可执行文件：

- 上游版本：2.21.0（`hev-socks5-tunnel @ f07a24852ef48b90173d2621633e798db0365e75`）
- 子模块：hev-socks5-core `6a9b0040`、hev-task-system `9d9ecaed`、yaml `0c82efd1`、lwip `8115cd61`
- 产物：`files/hev-socks5-tunnel`（~250 KB，arm64 静态工具链之外的 NDK 动态可执行，Android 10+）
- 许可：MIT（完整文本及各子模块许可见 `files/hev-socks5-tunnel.LICENSE`，随模块包分发）

## 它在模块里的角色

root 守护把 `files/hev-socks5-tunnel` 作为普通进程拉起：它自己打开 `/dev/net/tun` 创建 `dualwifi_tun`，
在用户态用 lwIP 把捕获到的 IPv4 TCP/UDP 会话转换成 SOCKS5 请求，连到 `127.0.0.1:<隧道本地端口>`（模块的
多路径隧道本地代理）。守护只负责写配置、按所选应用的 uid 加策略路由和清理；不修改 hev 源码。

## 重建（可选）

仓库已提交编译好的二进制（CI 没有 NDK）。需要升级或重编时：

```sh
sh native/build-hev.sh
```

脚本按上面钉住的五个 commit 从 GitHub 下载源码（需网络 + curl + Android NDK；默认使用 devkit 的 NDK 27），
用 `ndk-build APP_ABI=arm64-v8a` 生成并覆盖 `files/hev-socks5-tunnel`。生成的二进制与许可证一起进入模块 zip。
