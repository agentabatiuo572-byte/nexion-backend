package ffdd.opsconsole.finance.application;

import ffdd.opsconsole.finance.cregis.CregisCallbackVerifier;
import ffdd.opsconsole.finance.cregis.CregisGateway;
import ffdd.opsconsole.finance.cregis.CregisNetwork;
import ffdd.opsconsole.finance.cregis.CregisGatewayRouter;
import ffdd.opsconsole.finance.cregis.CregisProperties;
import ffdd.opsconsole.finance.cregis.CregisSigner;
import ffdd.opsconsole.finance.mapper.WithdrawalPayoutMapper;
import ffdd.opsconsole.shared.api.ApiResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;

@Service
@RequiredArgsConstructor
public class WithdrawalPayoutCallbackService {
    private final WithdrawalPayoutMapper mapper;
    private final CregisProperties properties;
    private final CregisSigner signer;
    private final WithdrawalPayoutFinalizer finalizer;
    private final CregisGatewayRouter router;
    private final Clock clock;

    public ApiResult<Map<String, Object>> receive(Map<String, Object> callback, String sourceIp) {
        if (properties.getMode() != CregisProperties.Mode.PROVIDER) {
            return ApiResult.fail(503, "CREGIS_PROVIDER_CALLBACK_DISABLED");
        }
        if (!properties.allowsCallbackSourceIp(sourceIp)) {
            return ApiResult.fail(401, "CREGIS_CALLBACK_INVALID_SOURCE_IP");
        }
        String providerKey = text(callback == null ? null : callback.get("third_party_id"));
        if (providerKey == null) return ApiResult.fail(422, "CREGIS_CALLBACK_SCHEMA_INVALID");
        WithdrawalPayoutMapper.PayoutRow row = mapper.payoutByProviderKey(providerKey);
        if (row == null || !java.util.Set.of("USDT-BEP20","USDT-ERC20","USDT-TRC20").contains(row.chain())
                || (row.payoutSource() != null && !"provider".equals(row.payoutSource()))) {
            return ApiResult.fail(404, "CREGIS_PAYOUT_NOT_FOUND");
        }
        Long cid = row.providerCid();
        if (cid == null && ("PROCESSING".equals(row.status()) || row.orphanedProviderPayout())
                && callback.get("cid") instanceof Number number) cid = number.longValue();
        if (cid == null) return ApiResult.fail(404,"CREGIS_PAYOUT_NOT_FOUND");
        CregisCallbackVerifier verifier = new CregisCallbackVerifier(
                signer, properties.getProjectId(), properties.getApiKey(), clock, Duration.ofMinutes(5));
        CregisCallbackVerifier.Verification verification = verifier.verifyPayout(callback,
                new CregisCallbackVerifier.ExpectedPayout(cid, row.providerIdempotencyKey(),
                        row.targetAddress(), row.netReceive(), CregisNetwork.fromNetwork(row.chain().substring(5))));
        if (!verification.valid()) return ApiResult.fail(401, "CREGIS_CALLBACK_" + verification.reason());

        int providerStatus = ((Number) callback.get("status")).intValue();
        String txid = text(callback.get("txid"));
        if(txid!=null)txid=CregisNetwork.fromNetwork(row.chain().substring(5)).normalizeTxid(txid);
        String payloadHash = callbackHash(callback);
        String eventNo = "CREGIS-CB-" + payloadHash.substring(0, 48);
        LocalDateTime now = LocalDateTime.now(clock);
        finalizer.recordVerifiedCallback(row, cid, providerStatus, txid, eventNo, payloadHash, now);
        String resultStatus = processOne(new WithdrawalPayoutMapper.CallbackInboxRow(
                eventNo, row.withdrawalNo(), cid, providerStatus, txid, payloadHash), now);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("withdrawalNo", row.withdrawalNo());
        response.put("status", resultStatus);
        response.put("source", "provider");
        response.put("callbackVerified", true);
        return ApiResult.ok(response);
    }

    @Scheduled(fixedDelayString = "${nexion.finance.withdrawal-payout-callback-poll-ms:30000}")
    public void recoverInbox() {
        LocalDateTime now = LocalDateTime.now(clock);
        for (var event : mapper.claimableCallbackInbox(now, 50)) processOne(event, now);
    }

    private String processOne(WithdrawalPayoutMapper.CallbackInboxRow event, LocalDateTime now) {
        if (mapper.claimCallbackInbox(event.eventNo(), now, now.plusMinutes(2)) != 1) return "ACCEPTED";
        try {
            WithdrawalPayoutMapper.PayoutRow row = mapper.payout(event.withdrawalNo());
            CregisGateway.PayoutOrder queried = null;
            if (row != null && ("PROCESSING".equals(row.status()) || row.orphanedProviderPayout())
                    && (row.providerCid() == null || row.providerCid().equals(event.providerCid()))) {
                // A signed callback can recover a lost create response only after an independent query
                // binds CID to the original business key, recipient and exact net amount. Never resend create.
                queried = queryOriginalPayout(row, event.providerCid());
                if (!finalizer.recoverProviderSubmission(row,queried))
                    throw new IllegalStateException("CREGIS_PAYOUT_RECOVERY_CONFLICT");
                row = mapper.payout(event.withdrawalNo());
            }
            if (row == null || row.providerCid() == null || !row.providerCid().equals(event.providerCid())
                    || !"provider".equals(row.payoutSource())) {
                throw new IllegalStateException("CREGIS_PAYOUT_SNAPSHOT_MISSING");
            }
            int code = event.providerStatus();
            CregisGateway.PayoutStatus payoutStatus = CregisGateway.PayoutStatus.fromProviderCode(code);
            String result;
            if ("REFUNDED".equals(row.status())) {
                if (payoutStatus == CregisGateway.PayoutStatus.SUCCEEDED
                        || payoutStatus == CregisGateway.PayoutStatus.FAILED || event.txid() != null) {
                    finalizer.recordClosedProviderConflict(row, event);
                    return "CLOSED_RECEIPT_CONFLICT";
                }
                if (!(code == 2 || code == 3 || code == 4)) {
                    throw new IllegalStateException("CREGIS_CALLBACK_TERMINAL_CONFLICT");
                }
                // The original refund already verified the result independently. A matching signed callback just acknowledges it.
                finalizer.acknowledgeClosedProviderFailure(row, event, payoutStatus);
                result = "FAILED";
            } else if (code == 0 || code == 1 || code == 5) {
                finalizer.providerProgress(row, event.providerCid(), event.eventNo(), event.payloadHash(), code, event.txid());
                result = "PROVIDER_PROGRESS";
            } else if (code == 7 || (event.txid() != null && code != 6)
                    || (code != 6 && finalizer.protectsProviderReservation(row, event.providerCid()))) {
                finalizer.holdAmbiguousCallback(row, event.providerCid(), event.eventNo(),
                        event.payloadHash(), code, event.txid());
                result = "TX_ORPHANED";
            } else if (code == 6) {
                if (queried == null) queried = queryOriginalPayout(row, event.providerCid());
                if (queried.status() != CregisGateway.PayoutStatus.SUCCEEDED
                        || queried.txid() == null || !CregisNetwork.fromNetwork(row.chain().substring(5)).normalizeTxid(queried.txid())
                                .equals(CregisNetwork.fromNetwork(row.chain().substring(5)).normalizeTxid(event.txid()))) {
                    int queryCode = queried.status().providerCode();
                    if (queried.txid() == null && (queryCode == 0 || queryCode == 1 || queryCode == 5))
                        throw new IllegalStateException("CREGIS_SUCCESS_NOT_CONFIRMED_BY_QUERY");
                    result = holdQueryConflict(row, event, queried);
                } else {
                    // Canonical chain evidence is still required to settle a matching provider success.
                    finalizer.providerProgress(row, event.providerCid(), event.eventNo(), event.payloadHash(), code, event.txid());
                    result = "CHAIN_CONFIRMATION_PENDING";
                }
            } else {
                if (queried == null) queried = queryOriginalPayout(row, event.providerCid());
                if (queried.txid() != null || queried.status() == CregisGateway.PayoutStatus.FAILED) {
                    result = holdQueryConflict(row, event, queried);
                } else {
                    if (queried.status().providerCode() != code)
                        throw new IllegalStateException("CREGIS_FAILURE_NOT_CONFIRMED_PRE_BROADCAST");
                    terminalOrReplay(row, event, "FAILED", null, "CREGIS_" + payoutStatus.name());
                    result = "FAILED";
                }
            }
            mapper.finishCallbackInbox(event.eventNo(), LocalDateTime.now(clock));
            return result;
        } catch (RuntimeException failure) {
            mapper.retryCallbackInbox(event.eventNo(), safeError(failure), LocalDateTime.now(clock));
            return "ACCEPTED";
        }
    }

    private CregisGateway.PayoutOrder queryOriginalPayout(WithdrawalPayoutMapper.PayoutRow row, long providerCid) {
        return router.provider().queryPayout(new CregisGateway.PayoutQuery(providerCid, row.providerIdempotencyKey(),
                row.targetAddress(), row.netReceive(), CregisNetwork.fromNetwork(row.chain().substring(5)).currency()));
    }

    private String holdQueryConflict(WithdrawalPayoutMapper.PayoutRow row, WithdrawalPayoutMapper.CallbackInboxRow event,
                                     CregisGateway.PayoutOrder queried) {
        finalizer.recordProviderQueryEvidence(row, queried);
        finalizer.holdAmbiguousCallback(row, event.providerCid(), event.eventNo(), event.payloadHash(),
                event.providerStatus(), event.txid());
        return "TX_ORPHANED";
    }

    private void terminalOrReplay(WithdrawalPayoutMapper.PayoutRow row,
                                  WithdrawalPayoutMapper.CallbackInboxRow event,
                                  String status, String txid, String failureReason) {
        if ("CONFIRMED".equals(row.status()) || "FAILED".equals(row.status())) {
            if (!status.equals(row.status())) throw new IllegalStateException("CREGIS_CALLBACK_TERMINAL_CONFLICT");
            finalizer.providerProgress(row, event.providerCid(), event.eventNo(), event.payloadHash(),
                    event.providerStatus(), txid);
            return;
        }
        if (!finalizer.terminal(row, event.providerCid(), "provider", event.eventNo(), event.payloadHash(),
                status, txid, failureReason)) {
            throw new IllegalStateException("CREGIS_CALLBACK_STATE_CONFLICT");
        }
    }

    private String safeError(RuntimeException failure) {
        String value = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        return value.length() <= 120 ? value : value.substring(0, 120);
    }

    private String callbackHash(Map<String, Object> callback) {
        String material = String.join("|",
                String.valueOf(callback.get("pid")), String.valueOf(callback.get("cid")),
                String.valueOf(callback.get("third_party_id")), String.valueOf(callback.get("status")),
                String.valueOf(callback.get("nonce")), String.valueOf(callback.get("timestamp")),
                String.valueOf(callback.get("txid")), String.valueOf(callback.get("sign")));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", impossible);
        }
    }

    private String text(Object value) {
        return value instanceof String text && !text.isBlank() ? text.trim() : null;
    }
}
