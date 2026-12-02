# BUG-632 C1 用户详情风险案件读取状态

`GET /api/admin/users/profiles/{userKey}/360` 的 `risk.casesSourceStatus` 由案件查询决定。风险评分继续使用 `risk.sourceStatus` 表示自身读取状态。

- `READY` 表示案件查询成功。`risk.openCaseCount` 是最近 20 条中状态为非 `FINALIZED` 的案件数，结果可以是 0。
- `UNAVAILABLE` 表示案件查询失败或未返回记录列表。`risk.openCaseCount` 为 `null`，风险标记也不提供未关闭案件数。
- `HIDDEN` 用于只能看到风险档的客服，风险案件列表、计数和标记继续隐藏。原本无权读取整个风险区的角色继续省略 `risk`。

验收覆盖案件读取失败而评分成功、成功且零条、成功且有未关闭案件、评分单独失败，以及客服的风险案件权限。
