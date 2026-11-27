# QPlugin-Velocity

## QMod 协同

代理保留现有地域、白名单和账号关系检查，同时中转 QMod 的 Play 阶段协议。
更新 QPlugin-Velocity、后端 QPlugin 和 QMod 后，可检测当前连接是否响应 QMod 探测，
并由后端通过 QAPI 游戏一次性票据完成快速登录。

- 显式注册 `qmod:hello` / `qmod:reply`，只转发玩家与当前后端之间方向、nonce 和格式匹配的包。
- `qmod:render` 统一中转 HUD 与世界场景；必须先协商 renderVersion=1，仅当前后端可发送，校验序列与速率。
- `/qmodproxy [player]` 查询代理检测结果，权限 `qplugin.qmodstatus`。
- 后端 `/qmodstatus [player]` 查询 Paper 检测结果，权限 `quantum.qmodstatus`（默认 op）。
- 代理不需要新增 Token；游戏挑战/兑换仍使用后端 `API_SECRET` 的服务器节点身份。
- 客户端及后端免密开关均默认关闭。未安装模组或验证失败仍可使用 `/login`。

协议、开关与部署顺序见 [QMod 通信协议](../QMod/docs/qmod-protocol.md)。
Velocity 中转依据 [官方 Plugin Messaging 文档](https://docs.papermc.io/velocity/dev/plugin-messaging/)。

## License

Copyright (c) 2026 Quantum Original contributors.

Unless otherwise noted, the original source code in this project is licensed under the **GNU Lesser General Public License v3.0 only** (`LGPL-3.0-only`). See [LICENSE](LICENSE) for the LGPL terms and [COPYING](COPYING) for the incorporated GNU GPL v3.0 terms.

Third-party dependencies and separately licensed assets retain their respective licenses.
