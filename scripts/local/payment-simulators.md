# 本机 Cregis 和 AllPay 验收

这两个脚本配合本机 Java 17 后端、隔离 MySQL 和 Redis 使用。需要 Python 3.10+、OpenSSL 1.1.1+ 和 JDK 的 `keytool`。资金、充值扫码和链上确认都是本机模拟，Java 仍走原有验签、查单、审批、回调及记账流程。模拟端从命令行单独启动，绑定 `127.0.0.1`，要求显式开启本地开关，拒绝识别到的公共 TEST、生产和 Jenkins 环境。用合成用户、隔离库和新生成的签名材料。各脚本的订单状态随进程退出清除，验证中保持模拟端运行。

下文示例使用 Bash。Windows 用 PowerShell 的 `$env:变量名 = "值"` 设置相同环境变量，程序用 `python`、`openssl.exe` 和 `keytool.exe`。在仓库外建临时目录，设为 `PAY_SIM_DIR`。把 `JAVA_PORT` 设为隔离 Java 后端端口，例如 `8110`，Java 也只监听 `127.0.0.1`。脚本只往该端口的固定回调路径发送消息。

把模拟进程和 Java 分开启动。模拟进程保持默认或本机开发环境。Java 的数据库、Redis、存储、网关和 RPC 均指向本机，保持公共 TEST 开关关闭。Cregis 新打款在隔离 Java 的 `prod` 应用配置下验收，以启动真实执行器。AllPay 新打款使用独立的 `dev` 隔离 Java。两个配置都给 Java 加 `--server.address=127.0.0.1`，使用本机临时凭据。

## Cregis 打款及 BSC 确认

```bash
NEXION_LOCAL_PAYMENT_SIMULATOR=1 python3 scripts/local/cregis_payout_simulator.py \
  --runtime-dir "$PAY_SIM_DIR" --port 18441 --java-port "$JAVA_PORT"
```

启动后打印 `baseUrl`、`callbackBaseUrl`、`rpcUrl`、`erc20RpcUrl`、`certificate` 和 `settings`。Windows 可通过 `--openssl <路径>` 指向 Git 自带的 OpenSSL。把 `certificate` 的值赋给 `CREGIS_CERT`，用本机临时密码 `PAY_SIM_TRUST_PASSWORD` 导入信任库。

```bash
keytool -importcert -noprompt -alias local-cregis -storetype PKCS12 \
  -keystore "$PAY_SIM_DIR/local-trust.p12" -storepass "$PAY_SIM_TRUST_PASSWORD" \
  -file "$CREGIS_CERT"
```

给隔离 Java 传 `-Djavax.net.ssl.trustStore` 和 `-Djavax.net.ssl.trustStorePassword`。以下变量也设在 Java 的启动进程中。

| 变量 | 值 |
| --- | --- |
| `NEXION_CREGIS_MODE` | `PROVIDER` |
| `NEXION_CREGIS_BASE_URL` | `baseUrl` |
| `NEXION_CREGIS_CALLBACK_BASE_URL` | `callbackBaseUrl` |
| `NEXION_CREGIS_PROJECT_ID`、`NEXION_CREGIS_API_KEY` | 临时 `settings` 中的 `projectId`、`apiKey` |
| `NEXION_CREGIS_PAYOUT_ENABLED`、`NEXION_CREGIS_CALLBACK_SOURCE_IPS` | `true`、`127.0.0.1` |
| `NEXION_CREGIS_BSC_RPC_URL`、`NEXION_CREGIS_BSC_REVIEW_RECEIPT_RPC_URL`、`NEXION_CREGIS_BSC_REFUND_ARCHIVE_RPC_URL` | 都填 `rpcUrl` |

在隔离库准备可走 BEP20 的提现，按现有 D5、Cregis 出款开关及 D2 审核流程放行。模拟端的 `GET /control/payouts` 返回当轮 `third_party_id`、CID 和 create、query 次数。控制 API 用 `settings` 中的 `controlToken` 作 Bearer 凭据。以下以 `CREGIS_BASE`、`CREGIS_CERT`、`CREGIS_CONTROL` 和 `PAYOUT_KEY` 保存对应值。

```bash
curl --cacert "$CREGIS_CERT" -H "Authorization: Bearer $CREGIS_CONTROL" \
  "$CREGIS_BASE/control/payouts"
curl --cacert "$CREGIS_CERT" -H "Authorization: Bearer $CREGIS_CONTROL" \
  -H 'Content-Type: application/json' \
  -d "{\"key\":\"$PAYOUT_KEY\",\"status\":2}" "$CREGIS_BASE/control/callback"
```

`POST /control/callback` 可传状态 2（签名拒绝）、4（审核拒绝）、6（成功）和 7（失败），同时更新独立查询结果并向 Java 发送签名回执。状态 6 带交易哈希，BSC RPC 提供模拟转账证据，默认 32 次确认，也可传 `confirmations`。传 `{"key":"打款键","replay":true}` 重发最近一次同状态回执。关单后可按同一打款键发送迟到回执。

如果要验证创建响应丢失，在 D2 放行前向 `POST /control/payouts` 传 `{"key":"打款键","dropCreateResponse":true}`。首次 create 已生成 CID，再断开响应。用签名回执找回 CID，核对控制端只见一次 create。普通失败自动退回后，用 D2 「重新打款」再放行，找到新轮的 `third_party_id`，给新轮发送成功回执。

## Cregis 钱包 USDT 入金

沿用本机 Cregis 配置，在隔离 Java 中将 `NEXION_CREGIS_DEPOSIT_ENABLED` 和 `NEXION_CREGIS_DEPOSIT_CREDIT_ENABLED` 设为 `true`。验 ERC20 时，再把 `NEXION_CREGIS_ERC20_DEPOSIT_ENABLED` 设为 `true`，将 `NEXION_CREGIS_ETHEREUM_RPC_URL` 和 `NEXION_CREGIS_ETHEREUM_HISTORY_RPC_URL` 都设为 `erc20RpcUrl`。BEP20 和 ERC20 使用同一项目地址池，各有独立链高及代币精度。原路退款验收使用 BEP20 和上节打款配置。

等地址池生成地址。用 `GET /control/chain` 查看 `addressCount`，再给相应链增加足够的区块，让候选地址的创建区块达到 Java 配置的确认门槛。以下以 BEP20 和默认确认门槛为例。

```bash
curl --cacert "$CREGIS_CERT" -H "Authorization: Bearer $CREGIS_CONTROL" \
  -H 'Content-Type: application/json' -d '{"network":"BEP20","blocks":32}' "$CREGIS_BASE/control/chain"
```

用 App 登录态访问 `GET /api/deposits/address?network=BEP20` 获取钱包地址，存为 `DEPOSIT_ADDRESS`。先在模拟端建立转账，再用返回的整数 `cid` 发送签名回调。

```bash
curl --cacert "$CREGIS_CERT" -H "Authorization: Bearer $CREGIS_CONTROL" \
  -H 'Content-Type: application/json' -d "{\"address\":\"$DEPOSIT_ADDRESS\",\"amount\":\"12.345678\"}" \
  "$CREGIS_BASE/control/deposits"
curl --cacert "$CREGIS_CERT" -H "Authorization: Bearer $CREGIS_CONTROL" \
  -H 'Content-Type: application/json' -d "{\"cid\":$DEPOSIT_CID,\"status\":1}" \
  "$CREGIS_BASE/control/deposit-callback"
```

控制接口统一使用 Bearer 令牌。新转账默认使用 BEP20、下一块和 32 次确认，`trade`、`proof` 默认 `valid`。可在创建时传 `network`、`sender` 或 `blockHeight`，用旧区块验收分配前的转账。

| 操作 | 控制接口和请求内容 |
| --- | --- |
| 只改查单结果 | `POST /control/deposits` 传 `{"cid":<整数>,"trade":"absent"}`。支持 `absent`、`mismatched`、`ambiguous`、`valid`。`mismatched` 返回与回调不同的 CID，`ambiguous` 返回同一转账的两条记录。 |
| 只改链上证明 | 同一接口传 `proof`。`absent` 返回空回执，`mismatched` 返回其他金额，`unavailable` 模拟节点不可用，`valid` 恢复证明。 |
| 控制确认数 | 创建时传 `confirmations: 1`，等待后给同一 CID 传 `confirmations: 15`。增加确认只推进链高，原交易区块和哈希固定。同链的其它转账也会随之获得更多确认。 |
| 模拟扫描独立发现 | 在创建或更新时传 `scan: true`。链扫描可按代币、区块范围和目标地址取得这条转账。默认 `false`，便于只验收到回调后的处理。 |
| 发供应商失败通知或重放 | `POST /control/deposit-callback` 传 `{"cid":<整数>,"status":2}` 或 `{"cid":<整数>,"replay":true}`。状态 1 表示供应商成功，仍需 Java 独立查单和核实链上证据。 |
| 读独立核对次数 | `GET /control/deposits` 按 CID 查 `queryRequests` 和 `proofRequests`，同时读取交易哈希、区块及当前确认数。 |

只验收定时入金回调时，可调大 Java 的 `NEXION_CREGIS_FULL_RECONCILE_MS`。供应商历史对账也能通过 `/api/v1/trade/page` 按区块时间发现入金记录。需要让链先发现时，创建转账后暂缓发送回调，等业务记录出现扫描结果再继续。

## AllPay 收款和银行卡打款

隔离 `dev` Java 的 AllPay 打款固定使用测试商户号 `300900002`。收款也可以使用这个号。Java 设置 `NEXION_ALLPAY_TEST_MERCHANT_ONLY=true` 时，收款必须使用这个号。该开关为 `false`（默认）时，收款可以使用其他本机模拟用的九位商户号。

模拟进程和隔离 Java 在同一通道使用相同的商户号和临时签名密钥。收款和打款分别生成临时密钥，控制令牌独立生成，至少 24 位 URL 安全字符。

```text
NEXION_LOCAL_PAYMENT_SIMULATOR=1
NEXION_LOCAL_PAYMENT_CONTROL_TOKEN=<临时控制令牌>
NEXION_ALLPAY_MERCHANT_ID=300900002
NEXION_ALLPAY_PAY_IN_KEY=<本机收款签名密钥>
NEXION_ALLPAY_PAYOUT_MERCHANT_ID=300900002
NEXION_ALLPAY_PAYOUT_KEY=<本机打款签名密钥>
```

用只在隔离 Java 进程里信任的证书接管现有的 AllPay HTTPS 出站请求。证书需带 `DNS:payment.allapay.com` 的 SAN。下列命令把证书、私钥和信任库写在仓库外。信任库密码仅用于本次运行。

```bash
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj '/CN=payment.allapay.com' \
  -addext 'subjectAltName=DNS:payment.allapay.com' \
  -keyout "$PAY_SIM_DIR/allpay.key" -out "$PAY_SIM_DIR/allpay.pem"
keytool -importcert -noprompt -alias local-allpay -storetype PKCS12 \
  -keystore "$PAY_SIM_DIR/local-trust.p12" -storepass "$PAY_SIM_TRUST_PASSWORD" \
  -file "$PAY_SIM_DIR/allpay.pem"
python3 scripts/local/allpay_simulator.py --port 18376 --java-port "$JAVA_PORT" \
  --cert "$PAY_SIM_DIR/allpay.pem" --key "$PAY_SIM_DIR/allpay.key"
```

同一信任库可以保存两张证书，Java 仍各用其隔离环境启动。仅为本次隔离 Java 启动增加下列 JVM 选项，放在 `-jar` 前。

```text
-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=18376
-Djavax.net.ssl.trustStore=<临时目录>/local-trust.p12
-Djavax.net.ssl.trustStorePassword=<临时密码>
```

Java 的 `NEXION_ALLPAY_PAY_IN_ENABLED`、`NEXION_ALLPAY_PAYOUT_ENABLED` 设为 `true`。把 `NEXION_ALLPAY_CALLBACK_URL` 设为 `https://127.0.0.1/openapi/v1/payments/allpay/pay-in/callback`，把 `NEXION_ALLPAY_PAYOUT_CALLBACK_URL` 设为 `https://127.0.0.1/openapi/v1/payments/allpay/payout/callback`。通知的实际发送目标由模拟端的 `--java-port` 决定。无需改系统 hosts、系统证书或全局代理。

开启 D7 银行卡提现后，用 App 登录，在 `GET /api/withdrawals/bank/config` 确认 `enabled=true` 和 `policy.providerReady=true`，再用 `POST /api/withdrawals/bank/quotes` 报价。若返回 `BANK_WITHDRAWAL_CHANNEL_UNAVAILABLE`，先检查 Java 与模拟端的打款商户号及密钥是否按上文设置，再检查 Java 的 `dev` 配置和通知地址。

| 动作 | 本机控制接口 |
| --- | --- |
| 查模拟端看到的订单和渠道单号 | `GET http://127.0.0.1:18376/orders` |
| 提现失败或成功 | `POST /orders/payout/<提现单号>/status`，传 `{"status":"failed","notify":true}` 或 `{"status":"paid","notify":true}` |
| 仅改原单查询结果 | 同一 POST 把 `notify` 改为 `false` |
| 银行卡付款到账 | `POST /orders/pay-in/<付款意图号>/status`，传 `{"status":"paid","notify":true}` |
| 查看单笔模拟状态 | `GET /orders/payout/<提现单号>` 或 `GET /orders/pay-in/<付款意图号>` |

每条请求都带 `Authorization: Bearer <临时控制令牌>`。D1 走正常下单和支付意图接口，到账由上述控制命令触发。模拟返回的付款链接只是占位。收到签名到账通知后在 D1 查回原单。D2 新提交的银行卡打款由 Java 原单查询核实，首轮查询通常在约三分钟后。已自动退款并关单的提现，再发送 `paid` 模拟迟到回执，从渠道详情读回冲突。对照主单、钱包和流水确认单次退回和后续状态。

运行结束后关闭两个模拟进程及各自的隔离环境。保留必要验收结果，按本机规则清理临时凭据和信任库。
