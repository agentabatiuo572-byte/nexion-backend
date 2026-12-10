# B276–B281 后端接口与业务规则

## B276 iOS 系统导航

`GET /api/config/platform` 返回 `featureFlags.iosNativeChrome`。缺失配置时按开启处理。iOS 26 以上原生 App 可按 `false` 回到网页导航。切换后公开配置版本更新，并走现有配置失效通知。

超管可通过现有 `PUT /api/admin/platform/config` 以 `kind=flag`、`flagKey=platform.app.iosNativeChromeEnabled`、`expectedValue`、`value` 和理由切换 `on/off`，使用现有幂等键和审计。A3 和 A5 页面上的控件需要页面方案确认。

## B277 单条通知删除

`DELETE /api/notifications/{notificationId}` 软删除本人普通通知。列表返回布尔 `deletable`，删除已读或未读通知后重新查询列表和计数。重复删除成功，越权或找不到返回 404，非法编号返回 400。critical 和四类收益汇总均受保护，删除返回 409。

真人通知删除和 `notification.deleted` 事件同事务提交，事件含通知编号、类别和优先级。机器人通知使用独立通知库及删除时间。旧版 `swipe_conversion` 请求继续处理。I3 页面左滑用途文案需要页面方案确认。

## B278 行情通知默认关闭

没有偏好记录时，两个偏好入口和机器人均返回 `market: false`。部分更新首次建行且省略行情时按关闭写入。群发和 Nova 的行情类别按关闭筛选无偏好用户，critical 仍走既有规则。

前向迁移更新两张表的列默认值，并一次性关闭现有真人及机器人行情偏好。重跑迁移保留用户随后主动开启的值。其余列保持原值。

## B279 D3 到期合计和覆盖天数

`reserve.waterLevel` 增加 `dueUsdt7d` 和 `coverDaysComputable`。`maturity-forecast.cumulativeUsdt` 与 `b-domain.liquidity.dueUsdt7d` 按同一窗口和类别，以原金额累加后舍入两位。逐日显示和 `runwayTotalUsdt` 继续按逐日已展示金额读取。

`coverDaysComputable` 以实际计算时的日均到期额是否大于零判断，覆盖天数原字段继续照常返回。

## B280 USDT 转盘奖档每日库存

新建真钱奖档时缺少 `dailyStock` 或值为 null，返回 `WHEEL_TIER_DAILY_STOCK_REQUIRED`。显式 0 仍为不限。检查覆盖直接新建、审批预览和批准后执行，非真钱奖档和修改奖档沿用原规则。

## B281 待命池会话清空

用户侧清空接受 `agent:standby-pool`，与会话列表的归属键一致。沿用本人归属校验、会话版本校验、命令回执和用户侧清空水位。客服仍可查看原历史，之后的消息继续可见。
