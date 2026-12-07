package ffdd.opsconsole.auth.application;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import ffdd.opsconsole.auth.facade.PaymentAuthorizationFacade;
import ffdd.opsconsole.auth.mapper.PaymentPasswordMapper;
import ffdd.opsconsole.platform.facade.PlatformConfigFacade;
import ffdd.opsconsole.shared.api.ApiResult;
import ffdd.opsconsole.shared.exception.BizException;
import ffdd.opsconsole.shared.audit.AuditLogService;
import ffdd.opsconsole.shared.audit.AuditLogWriteRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** All PIN verification attempts commit separately from the purchase transaction. */
@Service
public class AppPaymentPasswordService implements PaymentAuthorizationFacade {
    private static final Set<String> PURCHASE_KINDS = Set.of("order-pay", "trial-convert", "trade-in",
            "capacity-replace", "capacity-keep");
    private static final String CHANGE_VERIFICATION_KIND = "change-verify";
    private static final String CHANGE_PROOF_INVALID = "PAYMENT_PASSWORD_CHANGE_PROOF_INVALID_OR_EXPIRED";
    private static final String ATTEMPT_ALREADY_USED = "PAYMENT_PASSWORD_ATTEMPT_ALREADY_USED";
    private static final String ATTEMPT_NO_FORMAT = "[A-Za-z0-9:_-]{8,128}";
    private final PaymentPasswordMapper repo;
    private final ObjectMapper json;
    private final Clock clock;
    private final UserOtpDeliveryService delivery;
    private final PlatformConfigFacade configs;
    private final AuditLogService audit;
    private final TransactionTemplate transaction, independent, nested;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
    @SuppressWarnings("ArchitectureConfigField") // Bound explicitly by the constructor's @Value parameters.
    private final String pepper, pepperVersion;
    @SuppressWarnings("ArchitectureConfigField") // Bound explicitly by the constructor's @Value parameters.
    private final int maxAttempts, windowSeconds, lockSeconds;

    public AppPaymentPasswordService(PaymentPasswordMapper repo, ObjectMapper json, Clock clock,
            UserOtpDeliveryService delivery, PlatformConfigFacade configs, AuditLogService audit,PlatformTransactionManager manager,
            @Value("${nexion.auth.payment-password.pepper:}") String pepper,
            @Value("${nexion.auth.payment-password.pepper-version:v1}") String pepperVersion,
            @Value("${nexion.auth.payment-password.max-attempts:5}") int maxAttempts,
            @Value("${nexion.auth.payment-password.window-seconds:900}") int windowSeconds,
            @Value("${nexion.auth.payment-password.lock-seconds:900}") int lockSeconds) {
        this.repo=repo; this.json=json; this.clock=clock; this.delivery=delivery; this.configs=configs; this.audit=audit;
        this.pepper=pepper; this.pepperVersion=pepperVersion;
        this.maxAttempts=maxAttempts; this.windowSeconds=windowSeconds; this.lockSeconds=lockSeconds;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        nested = new TransactionTemplate(manager);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    public record State(boolean configured, long credentialVersion, Instant lockedUntil,
                        int remainingAttempts, Instant serverTime) {}
    public record Setup(String newPassword, String confirmPassword) {
        @Override public String toString() { return "Setup[REDACTED]"; }
    }
    public record Change(String currentPassword, String newPassword, String confirmPassword,
                         Long expectedCredentialVersion, String attemptNo, String changeProof) {
        public Change(String currentPassword, String newPassword, String confirmPassword,
                      Long expectedCredentialVersion, String attemptNo) {
            this(currentPassword,newPassword,confirmPassword,expectedCredentialVersion,attemptNo,null);
        }
        @Override public String toString() { return "Change[REDACTED]"; }
    }
    public record ChangeVerification(String currentPassword, Long expectedCredentialVersion, String attemptNo) {
        @Override public String toString() { return "ChangeVerification[REDACTED]"; }
    }
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ChangeVerificationReceipt(String proofHash) {}
    public record Reset(String resetProof, String newPassword, String confirmPassword,
                        Long expectedCredentialVersion) {
        @Override public String toString() { return "Reset[REDACTED]"; }
    }

    public State state(long userId) {
        requireAvailable();
        return stateOf(userId, repo.credential(userId, false));
    }

    private State stateOf(long userId, Map<String,Object> credential) {
        Policy policy=policy();
        Instant now=clock.instant();
        if (credential==null) return new State(false,0,null,policy.maxAttempts(),now);
        Instant until=PaymentPasswordMapper.instant(credential.get("locked_until"));
        if (until!=null && !until.isAfter(now)) return new State(credential.get("password_hash")!=null,
                PaymentPasswordMapper.number(credential,"credential_version"),null,policy.maxAttempts(),now);
        Instant since=now.minusSeconds(policy.windowSeconds());
        int errors=repo.failureCount(userId,since.toEpochMilli());
        return new State(credential.get("password_hash")!=null,
                PaymentPasswordMapper.number(credential,"credential_version"),until,
                until==null ? Math.max(0,policy.maxAttempts()-errors) : 0,now);
    }

    public ApiResult<Map<String,Object>> setup(long userId, String key, Setup request) {
        requireAvailable();
        if (request==null) throw new BizException(422,"PAYMENT_PASSWORD_REQUIRED");
        requireNew(request.newPassword(),request.confirmPassword());
        return command(userId,"setup",key,Map.of("operation","setup"),null,() -> {
            Map<String,Object> current=repo.credential(userId,true);
            if (current.get("password_hash")!=null) throw new BizException(409,"PAYMENT_PASSWORD_ALREADY_CONFIGURED");
            Map<String,Object> user=repo.user(userId,true);
            if (user==null) throw new BizException(401,"USER_AUTH_REQUIRED");
            String phone=verifiedPhone(userId,user);
            writePassword(userId,request.newPassword(),phone);
            auditMutation(userId,"USER_PAYMENT_PASSWORD_SETUP");
            return mutation(userId,key);
        });
    }

    public ApiResult<Map<String,Object>> change(long userId, String key, Change request) {
        requireAvailable();
        if (request==null) throw new BizException(422,"PAYMENT_PASSWORD_REQUIRED");
        requireNew(request.newPassword(),request.confirmPassword());
        return command(userId,"change",key,Map.of("operation","change",
                "version",request.expectedCredentialVersion()==null ? -1 : request.expectedCredentialVersion()),
                new Authorization(request.currentPassword(),request.expectedCredentialVersion(),request.attemptNo()),() -> {
            if (request.newPassword().equals(request.currentPassword()))
                throw new BizException(422,"PAYMENT_PASSWORD_NEW_MUST_DIFFER");
            return changePassword(userId,key,request.newPassword());
        });
    }

    public ApiResult<?> changeVerify(long userId,String sessionId,ChangeVerification request) {
        requireAvailable();
        String sessionHash=hash(sessionId);
        Authorization authorization=request==null ? null : new Authorization(
                request.currentPassword(),request.expectedCredentialVersion(),request.attemptNo());
        return independent.execute(tx -> {
            ApiResult<State> verification=verify(userId,CHANGE_VERIFICATION_KIND,sessionHash,authorization);
            boolean firstVerification=verification.getCode()==0;
            if (!firstVerification && !ATTEMPT_ALREADY_USED.equals(verification.getMessage())) return verification;
            State state=verification.getData();
            long now=clock.millis();
            String attemptNo=authorization.attemptNo();
            long version=state.credentialVersion();
            long expiresAt=now+600_000;
            String priorProofHash=null;
            if (!firstVerification) {
                Map<String,Object> attempt=repo.attempt(userId,attemptNo);
                if (!attemptNo.equals(attempt.get("attempt_no"))) return verification;
                ChangeVerificationReceipt prior=decode(String.valueOf(attempt.get("state_json")),ChangeVerificationReceipt.class);
                if (prior==null || prior.proofHash()==null) return verification;
                if (state.lockedUntil()!=null) return ApiResult.fail(429,"PAYMENT_PASSWORD_LOCKED",state);
                priorProofHash=prior.proofHash();
                Long activeExpiry=repo.activeChangeProofExpiry(userId,sessionHash,priorProofHash,version,now);
                if (activeExpiry==null) return verification;
                Map<String,Object> credential=repo.credential(userId,true);
                if (!pepperVersion.equals(credential.get("pepper_version")))
                    return ApiResult.fail(503,"PAYMENT_PASSWORD_UNAVAILABLE",state);
                if (!encoder.matches(secret(authorization.paymentPassword()),String.valueOf(credential.get("password_hash")))) {
                    // Close recovery for this attempt while keeping its issued proof usable.
                    repo.finishAttempt(userId,attemptNo,0,"{}");
                    return verification;
                }
                expiresAt=activeExpiry;
            }

            String proof=UUID.randomUUID().toString()+UUID.randomUUID();
            String proofHash=hash(proof);
            if (firstVerification) {
                repo.writeChangeProof(userId,sessionHash,proofHash,version,expiresAt);
            } else if (repo.replaceChangeProof(userId,sessionHash,priorProofHash,proofHash,version,expiresAt,clock.millis())!=1) {
                return verification;
            }
            repo.finishAttempt(userId,attemptNo,0,encode(new ChangeVerificationReceipt(proofHash)));
            return ApiResult.ok(Map.of("changeProof",proof,"expiresAt",Instant.ofEpochMilli(expiresAt)));
        });
    }

    public ApiResult<Map<String,Object>> change(long userId,String sessionId,String key,Change request) {
        if (request==null || request.changeProof()==null) return change(userId,key,request);
        requireAvailable();
        if (request.currentPassword()!=null || request.changeProof().isBlank() || request.changeProof().length()>128
                || request.expectedCredentialVersion()==null)
            return ApiResult.fail(422,CHANGE_PROOF_INVALID);
        requireNew(request.newPassword(),request.confirmPassword());
        if (request.attemptNo()==null) throw new BizException(422,"PAYMENT_PASSWORD_REQUIRED");
        if (!request.attemptNo().matches(ATTEMPT_NO_FORMAT)) throw new BizException(422,"PAYMENT_PASSWORD_INVALID");
        String sessionHash=hash(sessionId);
        String proofHash=hash(request.changeProof());
        long version=request.expectedCredentialVersion();
        List<Object> summary=List.of("change-proof",sessionHash,proofHash,version,request.attemptNo(),
                secret("change-proof|"+userId+"|"+key+"|"+request.newPassword()));
        return command(userId,"change",key,summary,null,() -> {
            Map<String,Object> credential=repo.credential(userId,true);
            Instant now=clock.instant();
            if (credential==null || credential.get("password_hash")==null
                    || PaymentPasswordMapper.number(credential,"credential_version")!=version
                    || repo.consumeChangeProof(userId,sessionHash,proofHash,version,now.toEpochMilli())!=1)
                return ApiResult.fail(422,CHANGE_PROOF_INVALID);
            State state=stateOf(userId,credential);
            if (state.lockedUntil()!=null) return ApiResult.fail(429,"PAYMENT_PASSWORD_LOCKED",Map.of(
                    "configured",state.configured(),"credentialVersion",state.credentialVersion(),
                    "lockedUntil",state.lockedUntil(),"remainingAttempts",state.remainingAttempts(),
                    "serverTime",state.serverTime()));
            if (!pepperVersion.equals(credential.get("pepper_version")))
                throw new BizException(503,"PAYMENT_PASSWORD_UNAVAILABLE");
            if (encoder.matches(secret(request.newPassword()),String.valueOf(credential.get("password_hash"))))
                throw new BizException(422,"PAYMENT_PASSWORD_NEW_MUST_DIFFER");
            return changePassword(userId,key,request.newPassword());
        });
    }

    private ApiResult<Map<String,Object>> changePassword(long userId,String key,String newPassword) {
        Map<String,Object> user=repo.user(userId,true);
        if (user==null) throw new BizException(401,"USER_AUTH_REQUIRED");
        writePassword(userId,newPassword,verifiedPhone(userId,user));
        auditMutation(userId,"USER_PAYMENT_PASSWORD_CHANGED");
        return mutation(userId,key);
    }

    private ApiResult<Map<String,Object>> mutation(long userId,String key) {
        return ApiResult.ok(Map.of("commandKey",key,"status","SUCCEEDED","state",state(userId)));
    }

    private void writePassword(long userId,String password,String phoneHash) {
        repo.clearAttemptFailures(userId);
        repo.credentialUnlockAudit(userId,clock.millis());
        repo.closeSecurityRecords(userId,clock.millis());
        repo.writePassword(userId,encoder.encode(secret(password)),pepperVersion,clock.millis(),phoneHash);
    }

    @Override public <T> ApiResult<T> execute(Long userId,String kind,String key,Object summary,
                                             Authorization authorization,Supplier<ApiResult<T>> action) {
        if (!PURCHASE_KINDS.contains(kind)) throw new IllegalArgumentException("Unknown purchase command kind");
        return command(userId,kind,key,summary,authorization,action);
    }

    @Override public <T> ApiResult<T> execute(Long userId,String kind,String key,Object summary,
            Authorization authorization,Supplier<ApiResult<T>> existingSuccess,Supplier<ApiResult<T>> action) {
        if (!PURCHASE_KINDS.contains(kind)) throw new IllegalArgumentException("Unknown purchase command kind");
        return command(userId,kind,key,summary,authorization,existingSuccess,action);
    }

    @Override
    public <T> ApiResult<T> executeWithAdmission(Long userId, String kind, String key, Object summary,
            Authorization authorization, Supplier<Runnable> prepareAdmission, Supplier<ApiResult<T>> action) {
        return command(userId, kind, key, summary, authorization, () -> null, prepareAdmission, action);
    }

    private <T> ApiResult<T> command(long userId,String kind,String key,Object summary,
                                    Authorization authorization,Supplier<ApiResult<T>> action) {
        return command(userId,kind,key,summary,authorization,() -> null,action);
    }

    private <T> ApiResult<T> command(long userId, String kind, String key, Object summary,
            Authorization authorization, Supplier<ApiResult<T>> existingSuccess, Supplier<ApiResult<T>> action) {
        return command(userId, kind, key, summary, authorization, existingSuccess, null, action);
    }

    @SuppressWarnings("unchecked")
    private <T> ApiResult<T> command(long userId, String kind, String key, Object summary,
            Authorization authorization, Supplier<ApiResult<T>> existingSuccess,
            Supplier<Runnable> prepareAdmission, Supplier<ApiResult<T>> action) {
        requireKey(key);
        String digest=hash(String.valueOf(summary));
        String requestedTrialProductNo = "trial-convert".equals(kind) && summary instanceof Map<?, ?> request
                ? trialProductNo(request.get("productNo")) : null;
        boolean proofChange="change".equals(kind) && authorization==null;
        independent.executeWithoutResult(tx -> {
            String legacyScope=legacyScope(userId,kind);
            Map<String,Object> legacy=legacyScope==null ? null : repo.legacy(legacyScope,key);
            if ("capacity-replace".equals(kind) && legacy==null && repo.command(userId,kind,key,false)==null) {
                throw new BizException(409,"CAPACITY_REPLACEMENT_PURCHASE_RETIRED");
            }
            if (!proofChange) repo.ensure(userId);
            repo.insertCommand(userId,kind,key,digest,clock.millis());
            if (legacy!=null && "SUCCEEDED".equals(legacy.get("status")) && legacy.get("response_json")!=null) {
                if (!digest.equals(legacy.get("request_hash"))) throw new BizException(409,"PAYMENT_COMMAND_INPUT_CHANGED");
                ApiResult<?> receipt=decode(String.valueOf(legacy.get("response_json")),ApiResult.class);
                repo.importCommand(userId,kind,key,receipt.getCode()==0 ? "SUCCEEDED" : "REJECTED",String.valueOf(legacy.get("response_json")));
            }
        });
        return transaction.execute(tx -> {
            Map<String,Object> row=repo.command(userId,kind,key,false);
            if (!digest.equals(row.get("request_hash"))) throw new BizException(409,"PAYMENT_COMMAND_INPUT_CHANGED");
            if (row.get("response_json")!=null) return (ApiResult<T>) readCommandReceipt(userId, kind, key, row.get("response_json"));
            ApiResult<T> existing=existingSuccess.get();
            if (existing!=null && existing.getCode()==0) {
                repo.finishCommand(userId,kind,key,"SUCCEEDED",encode(existing),clock.millis());
                return existing;
            }
            if (prepareAdmission == null) requireAvailable();
            boolean needsVerification = !"setup".equals(kind) && !"reset".equals(kind) && !proofChange;
            if (needsVerification) {
                ApiResult<State> verification;
                try {
                    verification = independent.execute(v -> {
                        Runnable accept = null;
                        if (prepareAdmission != null) {
                            // Keep the credential-to-buyer lock order used by purchase settlement.
                            repo.credential(userId, true);
                            accept = prepareAdmission.get();
                            requireAvailable();
                        }
                        ApiResult<State> result = verify(userId, kind, key, authorization);
                        // Admission outlives settlement rollback. Keep the buyer lock through PIN verification.
                        if (accept != null && result.getCode() == 0) accept.run();
                        return result;
                    });
                } catch (BizException rejection) {
                    if (prepareAdmission == null || rejection.getCode() >= 500) throw rejection;
                    return finish(userId, kind, key, null, requestedTrialProductNo,
                            ApiResult.fail(rejection.getCode(), rejection.getMessage(), (T) rejection.errorData()));
                }
                if (verification.getCode() != 0) return (ApiResult<T>) (ApiResult<?>) verification;
            }
            try {
                if (needsVerification) {
                    Map<String, Object> credential = repo.credential(userId, true);
                    if (PaymentPasswordMapper.number(credential, "credential_version") != authorization.credentialVersion()) {
                        ApiResult<T> conflict = (ApiResult<T>) (ApiResult<?>) ApiResult.fail(
                                409, "PAYMENT_PASSWORD_VERSION_CONFLICT", stateOf(userId, credential));
                        return prepareAdmission == null ? conflict
                                : finish(userId, kind, key, authorization, requestedTrialProductNo, conflict);
                    }
                } else {
                    repo.credential(userId, true);
                }
                ApiResult<T> result = nested.execute(savepoint -> {
                    ApiResult<T> response=action.get();
                    if (response.getCode()!=0) savepoint.setRollbackOnly();
                    return response;
                });
                return finish(userId, kind, key, authorization, requestedTrialProductNo, result);
            } catch (BizException rejection) {
                return finish(userId, kind, key, authorization, requestedTrialProductNo,
                        ApiResult.fail(rejection.getCode(), rejection.getMessage(),
                                prepareAdmission == null ? null : (T) rejection.errorData()));
            }
        });
    }

    @SuppressWarnings("unchecked")
    private <T> ApiResult<T> finish(long userId, String kind, String key, Authorization authorization,
                                   String requestedTrialProductNo, ApiResult<T> result) {
        if (result.getCode() != 0 && authorization != null && authorization.attemptNo() != null) {
            repo.rejectBusiness(userId, authorization.attemptNo());
        }
        if ("trial-convert".equals(kind)) {
            result = (ApiResult<T>) trialBalanceReceipt(userId, key, result, requestedTrialProductNo);
        }
        repo.finishCommand(userId, kind, key, result.getCode() == 0 ? "SUCCEEDED" : "REJECTED", encode(result), clock.millis());
        return result;
    }

    private ApiResult<?> readCommandReceipt(long userId, String kind, String key, Object receiptJson) {
        ApiResult<?> receipt = decode(String.valueOf(receiptJson), ApiResult.class);
        return "trial-convert".equals(kind) ? trialBalanceReceipt(userId, key, receipt, null) : receipt;
    }

    @SuppressWarnings("unchecked")
    private ApiResult<?> trialBalanceReceipt(long userId, String key, ApiResult<?> receipt, String requestedProductNo) {
        Object payload = receipt.getData();
        if (payload != null && !(payload instanceof Map<?, ?>) && !(payload instanceof State)) return receipt;
        Map<String, Object> data = payload instanceof Map<?, ?> fields
                ? new LinkedHashMap<>((Map<String, Object>) fields) : new LinkedHashMap<>();
        String productField = trialBalanceProductField(receipt);
        if (data.get("claimNo") != null && trialProductNo(data.get(productField)) != null) return receipt;

        var snapshot = repo.trialBalanceSubmission(userId, key);
        if (snapshot != null) data.putIfAbsent("claimNo", snapshot.claimNo());
        if (trialProductNo(data.get(productField)) == null) {
            String productNo = snapshot == null ? null : trialProductNo(snapshot.productNo());
            if (productNo == null) productNo = requestedProductNo;
            if (productNo != null) data.put(productField, productNo);
        }
        if (data.isEmpty()) return receipt;

        if (payload instanceof State state) data.putAll(json.convertValue(state, Map.class));
        return new ApiResult<>(receipt.getCode(), receipt.getMessage(), data);
    }

    private static String trialBalanceProductField(ApiResult<?> receipt) {
        // These responses already carry the blocking purchase, including its own productNo.
        return "TRIAL_BALANCE_SUBMISSION_IN_PROGRESS".equals(receipt.getMessage())
                || "TRIAL_EXTERNAL_PAYMENT_IN_PROGRESS".equals(receipt.getMessage())
                ? "requestedProductNo" : "productNo";
    }

    private static String trialProductNo(Object value) {
        return value instanceof String productNo && productNo.matches("[A-Za-z0-9._-]{1,64}") ? productNo : null;
    }

    private void putTrialBalanceIdentity(Map<String, Object> result, String kind, ApiResult<?> receipt) {
        if (!"trial-convert".equals(kind)) return;
        Map<?, ?> data = receipt.getData() instanceof Map<?, ?> fields ? fields : Map.of();
        result.put("claimNo", data.get("claimNo"));
        result.put("paymentMethod", "WALLET");
        String productNo = trialProductNo(data.get(trialBalanceProductField(receipt)));
        if (productNo != null) result.put("productNo", productNo);
    }

    private ApiResult<State> verify(long userId,String kind,String key,Authorization authorization) {
        if (authorization==null || authorization.paymentPassword()==null || authorization.credentialVersion()==null
                || authorization.attemptNo()==null) return ApiResult.fail(422,"PAYMENT_PASSWORD_REQUIRED",state(userId));
        if (!authorization.paymentPassword().matches("[0-9]{6}") || !authorization.attemptNo().matches(ATTEMPT_NO_FORMAT))
            return ApiResult.fail(422,"PAYMENT_PASSWORD_INVALID",state(userId));
        Map<String,Object> current=repo.credential(userId,true);
        if (CHANGE_VERIFICATION_KIND.equals(kind)) {
            if (current==null || current.get("password_hash")==null)
                return ApiResult.fail(409,"PAYMENT_PASSWORD_NOT_CONFIGURED",stateOf(userId,current));
            if (PaymentPasswordMapper.number(current,"credential_version")!=authorization.credentialVersion())
                return ApiResult.fail(409,"PAYMENT_PASSWORD_VERSION_CONFLICT",stateOf(userId,current));
        }
        String binding=hash(kind+"|"+key+"|"+authorization.credentialVersion());
        Map<String,Object> prior=repo.attempt(userId,authorization.attemptNo());
        if (prior!=null) {
            if (!binding.equals(prior.get("binding_hash"))) return ApiResult.fail(409,"PAYMENT_PASSWORD_ATTEMPT_CONFLICT",stateOf(userId,current));
            int code=((Number)prior.get("result_code")).intValue();
            return code==0 ? ApiResult.fail(409,ATTEMPT_ALREADY_USED,stateOf(userId,current))
                    : ApiResult.fail(code,code==429 ? "PAYMENT_PASSWORD_LOCKED" : String.valueOf(prior.get("result_message")),decode(String.valueOf(prior.get("state_json")),State.class));
        }
        State before=stateOf(userId,current);
        if (!before.configured()) return ApiResult.fail(409,"PAYMENT_PASSWORD_NOT_CONFIGURED",before);
        if (before.lockedUntil()!=null) return ApiResult.fail(429,"PAYMENT_PASSWORD_LOCKED",before);
        if (before.credentialVersion()!=authorization.credentialVersion()) return ApiResult.fail(409,"PAYMENT_PASSWORD_VERSION_CONFLICT",before);
        if (!pepperVersion.equals(current.get("pepper_version"))) return ApiResult.fail(503,"PAYMENT_PASSWORD_UNAVAILABLE",before);
        Policy policy=policy();
        Instant now=clock.instant();
        if (current.get("locked_until")!=null) {
            repo.clearFailures(userId,now.toEpochMilli());
            repo.clearAttemptFailures(userId);
        }
        boolean correct=encoder.matches(secret(authorization.paymentPassword()),String.valueOf(current.get("password_hash")));
        int code=correct ? 0 : 422;
        String message=correct ? "VERIFIED" : "PAYMENT_PASSWORD_INCORRECT";
        if (correct) {
            repo.clearFailures(userId,now.toEpochMilli());
            repo.clearAttemptFailures(userId);
        }
        String purpose="change".equals(kind) || CHANGE_VERIFICATION_KIND.equals(kind) ? "CHANGE" : "PAYMENT";
        repo.insertAttempt(userId,authorization.attemptNo(),binding,code,message,now.toEpochMilli(),purpose);
        State after=stateOf(userId,repo.credential(userId,false));
        if (!correct && after.remainingAttempts()==0) {
            long until=now.plusSeconds(policy.lockSeconds()).toEpochMilli();
            repo.lockCredential(userId,until);
            repo.closeSecurityRecords(userId,clock.millis());
            repo.insertSecurityRecord("PINLOCK-"+UUID.randomUUID().toString().replace("-",""),userId,now.toEpochMilli(),until,policy.maxAttempts(),policy.windowSeconds()/60);
            after=stateOf(userId,repo.credential(userId,false));
            code=429; message="PAYMENT_PASSWORD_LOCKED";
        }
        if (!correct || !CHANGE_VERIFICATION_KIND.equals(kind))
            repo.finishAttempt(userId,authorization.attemptNo(),code,encode(after));
        return new ApiResult<>(code,message,after);
    }

    public Map<String,Object> query(long userId,String kind,String key) {
        requireKey(key);
        if (!PURCHASE_KINDS.contains(kind) && !Set.of("setup","change","reset").contains(kind))
            throw new BizException(422,"PAYMENT_COMMAND_KIND_INVALID");
        try {
            return independent.execute(tx -> {
                Map<String,Object> row=repo.command(userId,kind,key,true);
                if (row==null || "READY".equals(row.get("status"))) {
                    String scope=legacyScope(userId,kind);
                    Map<String,Object> legacy=scope==null ? null : repo.legacy(scope,key);
                    if (legacy!=null) {
                        String legacyStatus=String.valueOf(legacy.get("status"));
                        if ("SUCCEEDED".equals(legacyStatus) && legacy.get("response_json")!=null) {
                            ApiResult<?> receipt = readCommandReceipt(userId, kind, key, legacy.get("response_json"));
                            Map<String,Object> result=new LinkedHashMap<>();
                            result.put("kind",kind); result.put("commandKey",key);
                            result.put("status",receipt.getCode()==0 ? "SUCCEEDED" : "REJECTED");
                            result.put("canResumeSameKey",false); result.put("receipt",receipt.getData());
                            result.put("message",receipt.getMessage()); result.put("code",receipt.getCode());
                            putTrialBalanceIdentity(result, kind, receipt);
                            return result;
                        }
                        if (Set.of("UNKNOWN","PROCESSING").contains(legacyStatus))
                            return Map.of("kind",kind,"commandKey",key,"status","PROCESSING".equals(legacyStatus) ? "PROCESSING" : "INDETERMINATE","canResumeSameKey",false);
                        if ("SUCCEEDED".equals(legacyStatus))
                            return Map.of("kind",kind,"commandKey",key,"status","INDETERMINATE","canResumeSameKey",false);
                    }
                }
                if (row==null || "READY".equals(row.get("status"))) {
                    if ("trial-convert".equals(kind)) {
                        String claim = repo.trialBalanceClaim(userId, key);
                        return Map.of("kind", kind, "commandKey", key, "status", claim == null ? "NOT_SEEN" : "PROCESSING",
                                "canResumeSameKey", true, "paymentMethod", "WALLET",
                                "claimNo", claim == null ? repo.currentTrialClaim(userId).orElse("") : claim);
                    }
                    return Map.of("kind",kind,"commandKey",key,"status","NOT_SEEN","canResumeSameKey",true);
                }
                ApiResult<?> response = readCommandReceipt(userId, kind, key, row.get("response_json"));
                Map<String,Object> result=new LinkedHashMap<>();
                result.put("kind",kind); result.put("commandKey",key); result.put("status",row.get("status"));
                result.put("canResumeSameKey",false); result.put("code",response.getCode());
                putTrialBalanceIdentity(result, kind, response);
                result.put("message",response.getMessage()); result.put("receipt",response.getData());
                if (response.getData() instanceof Map<?,?> data && data.containsKey("state")) result.put("state",data.get("state"));
                return result;
            });
        } catch (PessimisticLockingFailureException busy) {
            if ("trial-convert".equals(kind)) {
                return Map.of("kind", kind, "commandKey", key, "status", "PROCESSING", "canResumeSameKey", false,
                        "paymentMethod", "WALLET", "claimNo", java.util.Objects.toString(repo.trialBalanceClaim(userId, key), ""));
            }
            return Map.of("kind",kind,"commandKey",key,"status","PROCESSING","canResumeSameKey",false);
        } catch (ReceiptInvalidException invalid) {
            return Map.of("kind",kind,"commandKey",key,"status","INDETERMINATE","canResumeSameKey",false);
        }
    }

    private String legacyScope(long userId,String kind) {
        String operation=switch(kind) {
            case "order-pay" -> "ORDER_PAYMENT";
            case "trial-convert" -> "TRIAL_CONVERT:PRODUCTION";
            case "trade-in" -> "E3_TRADEIN_SUBMIT";
            case "capacity-replace" -> "E3_CAPACITY_REPLACE";
            case "capacity-keep" -> "E3_CAPACITY_KEEP";
            default -> null;
        };
        return operation==null ? null : "APP:"+operation+":USER:"+userId;
    }

    public Map<String,Object> securityCommand(long userId,String key) {
        requireKey(key);
        Map<String,Object> row=repo.securityCommand(userId,key);
        return row==null ? Map.of("commandKey",key,"status","NOT_SEEN","canResumeSameKey",true)
                : query(userId,String.valueOf(row.get("kind")),key);
    }

    public void recordVerifiedPhone(long userId,String country,String phone) {
        repo.recordPhone(userId,phoneHash(country,phone),clock.millis());
    }
    /** Only the existing current-password + old/new OTP change chain may transfer a PIN recovery channel. */
    public void transferVerifiedPhone(long userId,String country,String phone) {
        recordVerifiedPhone(userId,country,phone);
        repo.transferPhone(userId,phoneHash(country,phone));
    }
    private String verifiedPhone(long userId,Map<String,Object> user) {
        if (user.get("country_code")==null || user.get("phone")==null) return null;
        String digest=phoneHash(String.valueOf(user.get("country_code")),String.valueOf(user.get("phone")));
        Map<String,Object> verified=repo.verifiedPhone(userId);
        return verified!=null && digest.equals(verified.get("phone_hash")) ? digest : null;
    }

    public Map<String,Object> resetChallenge(long userId,String sessionId) {
        requireAvailable();
        return independent.execute(tx -> {
            repo.ensure(userId);
            Map<String,Object> credential=repo.credential(userId,true),user=recoveryUser(userId,credential);
            AppOtpPolicy policy=AppOtpPolicy.load(configs);
            Instant now=clock.instant();
            int recent=repo.countResetSince(userId,now.minusSeconds(policy.cooldownSeconds()).toEpochMilli());
            int daily=repo.countResetSince(userId,now.minusSeconds(86400).toEpochMilli());
            if (recent>0 || daily>=policy.max24h()) throw new BizException(429,"PAYMENT_PASSWORD_RESET_RATE_LIMITED");
            String country=String.valueOf(user.get("country_code")),phone=String.valueOf(user.get("phone"));
            if (!delivery.available(country)) throw new BizException(503,"PAYMENT_PASSWORD_RECOVERY_UNAVAILABLE");
            String challenge="PINRESET-"+UUID.randomUUID().toString().replace("-","");
            String code=delivery.verificationCode(country);
            Instant expires=now.plusSeconds(policy.ttlMinutes()*60L);
            repo.expireResets(userId,now.toEpochMilli());
            repo.insertReset(challenge,userId,hash(sessionId),String.valueOf(credential.get("recovery_phone_hash")),PaymentPasswordMapper.number(credential,"credential_version"),encoder.encode(secret(code)),expires.toEpochMilli(),now.toEpochMilli());
            delivery.deliver(country,phone,challenge,code,policy.ttlMinutes(), Objects.toString(user.get("language"),"en"));
            return Map.of("challengeNo",challenge,"phoneMasked","****"+phone.substring(Math.max(0,phone.length()-4)),"resendAfterSec",policy.cooldownSeconds(),"expiresAt",expires);
        });
    }

    public ApiResult<Map<String,Object>> resetVerify(long userId,String sessionId,String challenge,String code) {
        requireAvailable();
        if (challenge==null || !challenge.matches("PINRESET-[a-f0-9]{32}") || code==null || !code.matches("[0-9]{6}"))
            throw new BizException(422,"PAYMENT_PASSWORD_RESET_CODE_INVALID");
        return independent.execute(tx -> {
            Map<String,Object> credential=repo.credential(userId,true);
            recoveryUser(userId,credential);
            Map<String,Object> row=repo.resetChallenge(userId,challenge);
            Instant now=clock.instant();
            if (row==null || !hash(sessionId).equals(row.get("session_hash")) || row.get("consumed_at")!=null
                    || row.get("verified_at")!=null || !PaymentPasswordMapper.instant(row.get("expires_at")).isAfter(now)
                    || !credential.get("recovery_phone_hash").equals(row.get("phone_hash"))
                    || PaymentPasswordMapper.number(credential,"credential_version")!=PaymentPasswordMapper.number(row,"credential_version")
                    || PaymentPasswordMapper.number(row,"attempt_count")>=AppOtpPolicy.load(configs).maxVerifyAttempts())
                return ApiResult.fail(422,"PAYMENT_PASSWORD_RESET_CODE_INVALID_OR_EXPIRED");
            repo.incrementReset(challenge);
            if (!encoder.matches(secret(code),String.valueOf(row.get("code_hash"))))
                return ApiResult.fail(422,"PAYMENT_PASSWORD_RESET_CODE_INVALID_OR_EXPIRED");
            String proof=UUID.randomUUID().toString()+UUID.randomUUID();
            Instant expires=now.plusSeconds(300);
            repo.verifyReset(challenge,now.toEpochMilli(),hash(proof),expires.toEpochMilli());
            return ApiResult.ok(Map.of("resetProof",proof,"expiresAt",expires));
        });
    }

    public ApiResult<Map<String,Object>> reset(long userId,String sessionId,String key,Reset request) {
        requireAvailable();
        if (request==null || request.resetProof()==null || request.resetProof().length()>128) throw new BizException(422,"PAYMENT_PASSWORD_RESET_PROOF_REQUIRED");
        requireNew(request.newPassword(),request.confirmPassword());
        return command(userId,"reset",key,Map.of("operation","reset","version",request.expectedCredentialVersion()==null ? -1 : request.expectedCredentialVersion()),null,() -> {
            Map<String,Object> credential=repo.credential(userId,true);
            recoveryUser(userId,credential);
            if (request.expectedCredentialVersion()==null || PaymentPasswordMapper.number(credential,"credential_version")!=request.expectedCredentialVersion()) throw new BizException(409,"PAYMENT_PASSWORD_VERSION_CONFLICT");
            Map<String,Object> proof=repo.resetProof(userId,hash(request.resetProof()));
            Instant now=clock.instant();
            if (proof==null || proof.get("consumed_at")!=null || !hash(sessionId).equals(proof.get("session_hash"))
                    || !PaymentPasswordMapper.instant(proof.get("proof_expires_at")).isAfter(now)
                    || !credential.get("recovery_phone_hash").equals(proof.get("phone_hash"))
                    || PaymentPasswordMapper.number(credential,"credential_version")!=PaymentPasswordMapper.number(proof,"credential_version")) throw new BizException(422,"PAYMENT_PASSWORD_RESET_PROOF_INVALID_OR_EXPIRED");
            repo.consumeReset(String.valueOf(proof.get("challenge_no")),now.toEpochMilli());
            writePassword(userId,request.newPassword(),String.valueOf(credential.get("recovery_phone_hash")));
            auditMutation(userId,"USER_PAYMENT_PASSWORD_RESET");
            return mutation(userId,key);
        });
    }

    private Map<String,Object> recoveryUser(long userId,Map<String,Object> credential) {
        Map<String,Object> user=repo.user(userId,true);
        String verified=user==null ? null : verifiedPhone(userId,user);
        if (credential==null || credential.get("password_hash")==null || verified==null
                || !verified.equals(credential.get("recovery_phone_hash"))) throw new BizException(422,"PAYMENT_PASSWORD_RECOVERY_UNAVAILABLE");
        return user;
    }

    private void auditMutation(long userId,String action) {
        audit.recordRequiredForTrustedActor(AuditLogWriteRequest.builder().action(action)
                .resourceType("USER_PAYMENT_PASSWORD").resourceId(String.valueOf(userId)).userId(userId)
                .actorId(userId).actorType("USER").actorUsername("user:"+userId).riskLevel("HIGH").result("SUCCESS")
                .detail(Map.of("credentialVersion",state(userId).credentialVersion())).build());
    }

    private record Policy(int maxAttempts,int windowSeconds,int lockSeconds) {}
    private Policy policy() {
        Map<String,Object> row=repo.policy(false);
        if(row==null) throw new BizException(503,"PAYMENT_PASSWORD_POLICY_UNAVAILABLE");
        Policy policy=new Policy(((Number)row.get("max_attempts")).intValue(),((Number)row.get("window_minutes")).intValue()*60,((Number)row.get("lock_minutes")).intValue()*60);
        if(policy.maxAttempts()<1||policy.maxAttempts()>20||policy.windowSeconds()<60||policy.windowSeconds()>86400
                ||policy.lockSeconds()<60||policy.lockSeconds()>86400) throw new BizException(503,"PAYMENT_PASSWORD_POLICY_UNAVAILABLE");
        return policy;
    }
    private void requireAvailable() {
        if (pepper==null || pepper.isBlank() || pepper.getBytes(StandardCharsets.UTF_8).length<32 || pepperVersion==null
                || !pepperVersion.matches("[A-Za-z0-9_-]{1,32}") || maxAttempts<1 || maxAttempts>20
                || windowSeconds<60 || lockSeconds<60) throw new BizException(503,"PAYMENT_PASSWORD_UNAVAILABLE");
    }
    private void requireKey(String key) {
        if (key==null || !key.matches("[A-Za-z0-9:_-]{8,128}")) throw new BizException(422,"PAYMENT_COMMAND_KEY_INVALID");
    }
    public static void requireNew(String password,String confirmation) {
        if (password==null || !password.matches("[0-9]{6}")) throw new BizException(422,"PAYMENT_PASSWORD_INVALID");
        if (!password.equals(confirmation)) throw new BizException(422,"PAYMENT_PASSWORD_CONFIRM_MISMATCH");
        boolean identical=true,ascending=true,descending=true;
        for (int i=1;i<6;i++) {
            identical &= password.charAt(i)==password.charAt(0);
            ascending &= password.charAt(i)-password.charAt(i-1)==1;
            descending &= password.charAt(i)-password.charAt(i-1)==-1;
        }
        if (identical || ascending || descending) throw new BizException(422,"PAYMENT_PASSWORD_TOO_SIMPLE");
    }
    private String secret(String password) {
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(password.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.GeneralSecurityException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String phoneHash(String country,String phone) { return hash(country.replace("+","")+"|"+phone); }
    private static String hash(String value) {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("PAYMENT_COMMAND_SERIALIZATION_FAILED",invalid); }
    }
    private <T> T decode(String value,Class<T> type) {
        try { return json.readValue(value,type); }
        catch (JsonProcessingException invalid) { throw new ReceiptInvalidException(invalid); }
    }
    private static final class ReceiptInvalidException extends IllegalStateException {
        ReceiptInvalidException(JsonProcessingException cause) { super("PAYMENT_COMMAND_RECEIPT_INVALID",cause); }
    }
}
