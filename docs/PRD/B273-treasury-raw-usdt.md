# B273 到期预测和储备进出返回原始 USDT 金额

- `GET /api/admin/treasury/b-domain` 的 `liquidity.runway[]` 新增 `valueUsdt`，与 D3 `GET /api/admin/treasury/maturity-forecast?window=7d` 同一天的 `daily[].totalDueUsdt` 数值一致。到期金额为 3 USDT 时，新字段返回 3。`liquidity.runwayTotalUsdt` 汇总七天的原始金额。
- `GET /api/admin/treasury/liquidity-history` 的 `flowWindows[]` 新增 `inflowUsdt`、`outflowUsdt` 和 `netUsdt`，沿用已确认储备账的汇总口径。净额等于流入减流出，允许负数。流入 12.5 USDT 时，新字段返回 12.5。
- 新增字段都是 JSON 数字，去掉多余的小数末尾零。原有 `valueWan`、`runwayTotalWan`、`inflowWan`、`outflowWan` 和 `netWan` 继续按原规则返回。接口权限、日期窗口和数据来源沿用现有规则。
