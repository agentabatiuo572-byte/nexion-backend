# Direct purchase payment contract (17/18)

> **精简摘要（2026-12-06）**：原 154 行（31.7 KB），完整原文归档于 git `c3bf18336`（`git show c3bf18336:docs/direct-purchase-payment-contract.md`）。

The existing purchase endpoints remain WALLET commands protected by the payment PIN. External purchases use POST /api/app/purchase-payment-quotes, POST /api/app/purchase-payment-intents and authentica
The server binds owner, kind, original payload, method/network, business pricing, fee version and expiry. An intent permanently binds the original command key and quote. Unknown HDPay creation can onl
An explicit HDPAY payment time must not precede the original intent's created_at; retain that original paidAt and use PAYMENT_BEFORE_ALLOCATION review when it does, blocking both automatic delivery an

## Ordinary order USDT wallet top-up (B84)

`NEXION_ORDER_USDT_TOPUP_ENABLED` is off by default. With it enabled, the App policy at `GET /api/app/purchase-payment-policy` includes `orderPayUsdtRoute: "WALLET_TOPUP"`. BEP20 a
Ordinary `ORDER_PAY` quotes and new intents using BEP20 or ERC20 then return HTTP 409 `ORDER_USDT_USE_TOPUP` after the existing business-intent, ownership, quote-use and idempotenc
`GET /api/app/orders/{orderNo}/usdt-topup?network=BEP20` is an authenticated owner read. It returns `state` (`PENDING`, `PAID`, `CLOSED`), `canonicalStatus`, `payable`, `deadlineAt
