# B205–B207 银行卡提现与订单付款通道

## 银行卡提现

- `GET /api/admin/finance/payout-vnd/channel` 读取独立的运营值 `enabled` 与版本 `version`，需要 `finance_d7_read`。原 D7 配置继续提供 HDPay 就绪状态和提现参数，另返回 `operatorEnabled` 和 `operatorVersion`。运营配置读取失败时，D7 配置内只返回 `operatorReadStatus=READ_FAILED`。
- `PATCH /api/admin/finance/payout-vnd/channel` 立即关闭通道。提供 `enabled=false`、`expectedValue=true`、`expectedVersion`、理由及 `Idempotency-Key`，需要 `finance_d7_channel_toggle`。关闭操作写入审计，可按 `FINANCE:D7:CHANNEL_OPERATOR_UPDATE` 和原键查询结果。
- 开放通道通过 `POST /api/admin/platform/audit/operations` 创建 A2 工单。使用 `sourceDomain=D7`、`obj=current`、`target={domain:"D",type:"payout_vnd_channel",id:"current"}`，及 `command={domain:"D",op:"d7_payout_vnd_channel_enable",params:{values:{enabled:true,expectedValue:false,expectedVersion}}}`。外层提交 `action=开放银行卡提现`、`type=fund` 和理由，并在请求头提供幂等键。发起需要通道启停与 A2 提案两项权限。批准人必须是另一位超管，并同时具有 A2 批准与通道启停权限。可以通过原请求的 A2 指令回执找回提案和批准结论。
- 提案及批准都核对原值和独立版本。批准时检查兑付覆盖率。开关版本或原值已变、覆盖率确认低于红线时，工单拒绝并释放审批锁。覆盖率暂时无法读取时，工单保持待审、记录 `D7_TREASURY_COVERAGE_UNAVAILABLE`，可用新的批准请求键重试。供应商尚未就绪时也可以批准开放，实际报价和派发仍需服务就绪。
- 关闭时，新报价和已有有效报价的首次提交返回 `409 BANK_WITHDRAWAL_CHANNEL_UNAVAILABLE`。App 配置返回同一原因和 `enabled=false`。D7 或 D6 配置读取失败时返回 `BANK_WITHDRAWAL_CONFIG_UNAVAILABLE`。旧报价可查看、可放弃，已受理请求可用原键重放。READY 单保持预留，D2 可继续审核和退回。开放后按正常派发规则继续；已经进入 DISPATCHING、PENDING 或人工核对的订单，按原号对账、结算或退款。

## 银行卡订单付款

- `GET /api/admin/finance/purchase-payment-policy?section=operator` 单独返回 `enabled`、`version`，需要 `finance_d1_read`。原管理端政策仍提供真实费用，银行卡行另给 `operatorEnabled`、`operatorVersion` 或读取失败状态。
- `PATCH /api/admin/finance/purchase-payment-policy?section=operator` 启停银行卡付款，需要 `finance_d1_channel_manage`。两种操作均提供 `enabled`、`expectedValue`、`expectedVersion`、理由和 `Idempotency-Key`，立即生效并写入审计。用 `D1:PURCHASE_BANK_CHANNEL_UPDATE` 和原键查回操作结果。
- 关闭后，仍开放业务的新报价和有效报价的首次建单返回 `503 PURCHASE_PAYMENT_FEES_NOT_CONFIGURED`。关闭前取得的报价同样受首次建单检查。已退役的保留旧机购机的新报价沿用 `409 CAPACITY_REPLACEMENT_PURCHASE_RETIRED`。已有在途意图和原键重放优先，已建单继续付款和到账。
- 订单银行卡运营开关或汇率配置读取失败时，用户付款政策、可用试用付款方式、新报价和首次建单返回 `503 PURCHASE_PAYMENT_BANK_READ_FAILED`。首次建单仍按原报价金额和费率，查询恢复后可继续。确认关闭、确定未配置和真实汇率不可用分别沿用原业务码。原键重放优先读取已有业务单。
- 用户端银行卡付款同时要求运营已开、费用已配置、当前收款服务就绪和 D6 汇率有效。确认关闭或确认未就绪时，订单付款政策返回 `HDPAY_BANK.configured=false`，试用付款方式保留余额等其他可用方式。

## 配置迁移

`20261203_b205_b206_bank_channel_operator.sql` 为缺失的设置初始化 `enabled=true`、`version=1`。重跑保留已有开关值及版本。每个开关单独存放，费用修改使用原有配置与版本，迁移前取得的报价沿用原快照校验。
