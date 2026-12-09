# B271 用户详情登录记录读取状态

适用于用户详情 `GET /api/admin/users/profiles/{userKey}/360` 和客服完整资料 `GET /api/admin/content/support-workbench/customers/{customerId}/full-profile`。客服入口继续按现有客户归属和登录安全权限校验。

| 登录记录读取结果 | 顶层 `sessions` | 顶层 `sessionsStatus` |
| --- | --- | --- |
| 读取成功，有登录记录 | 按现有规则排序并脱敏的登录记录 | `READY` |
| 读取成功，查到 0 条 | `[]` | `READY` |
| 读取失败 | `[]` | `FAILED` |
| 角色无权查看登录安全 | 省略 | 省略 |

普通客服即使能查看分配给自己的客户，也只收到现有权限允许的资料。机器人资料沿用独立投影，两个字段均省略。

PC 用户详情在 `sessionsStatus=FAILED` 时显示「登录记录加载失败」，可点击「重试」重新读取。登录记录查询成功且为 0 条时显示「暂无登录记录」。

在线登录设备使用 B265 独立查询的全量在线数。`summary.onlineSessionCountStatus=READY` 时显示 `summary.onlineSessionCount`，包括 `0`。`summary.onlineSessionCountStatus=FAILED` 时显示在线数加载失败。登录记录查询结果不影响该显示。只有旧版本回包缺少 `summary.onlineSessionCount` 字段时才显示「—」。
