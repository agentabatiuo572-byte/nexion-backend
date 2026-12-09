# B272 G4 App 展示创世节点

G4 参数列表、审批和 A2 审计使用同一个显示名「App 展示创世节点」。参数说明为「控制 App 是否展示创世节点入口：关闭时 App 上看不到创世节点，市场暂未开放时入口显示『即将上线』」。

- 开关对应 `market.genesis.ops.showcase_enabled`，默认关闭，沿用 `finprod_g4_write` 权限。
- `GET /api/genesis/state` 继续通过 `showcaseEnabled` 返回开关状态。App 和 Lite 在关闭时隐藏创世节点入口。开启且市场未开放时显示不可点击的「即将上线」，市场开放后展示正常入口。现有持仓照常可查看。
- 市场开放、熔断与购买资格仍由各自的服务端规则决定。
