package ffdd.opsconsole.finance.facade;

import ffdd.opsconsole.common.boundary.DomainFacade;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/** Internal evidence only. The caller authorizes all IDs and owns the repeatable-read snapshot. */
public interface SupportFundsReadFacade extends DomainFacade {
    Snapshot readCurrent(Collection<Long> customerIds);
    default NetSnapshot readNetContributions(Collection<Long> customerIds) {
        return readNetContributions(customerIds, () -> {});
    }
    NetSnapshot readNetContributions(Collection<Long> customerIds, Runnable batchRead);
    NetSnapshot readNetContributions(Collection<Long> customerIds, Runnable batchRead, PerformanceCapture performance);

    /** Only the background reader uses this directory. Peer IDs never enter a published scope. */
    record SourceRevision(long customerId,String channel,String revision) { }
    record Peer(long customerId,long relatedId) { }
    record Directory(List<SourceRevision> revisions,List<Peer> peers) { }
    Directory samplingDirectory();

    /** Optional observation of a single interval from the same verified read. */
    record PerformanceCapture(Instant from,Instant to,Consumer<ConfirmedWithdrawal> withdrawals,
            Consumer<ConfirmedDepositCorrection> depositCorrections,Consumer<WithdrawalReference> withdrawalReferences,
            Runnable readFailed) {
        public PerformanceCapture(Instant from,Instant to,Consumer<ConfirmedWithdrawal> withdrawals,
                Consumer<ConfirmedDepositCorrection> depositCorrections,Runnable readFailed) {
            this(from,to,withdrawals,depositCorrections,ignored -> {},readFailed);
        }
        public boolean contains(Instant at) {return !at.isBefore(from) && at.isBefore(to);}
    }
    record WithdrawalReference(String withdrawalNo,long customerId,String rail,String state,Instant requestedAt,
                               Instant effectiveAt,BigDecimal requestedUsdt,BigDecimal feeUsdt,
                               BigDecimal networkFeeUsdt,BigDecimal receivedUsdt) {
        public WithdrawalReference(String withdrawalNo,long customerId,String rail,String state,Instant requestedAt,
                                   Instant effectiveAt,BigDecimal requestedUsdt) {
            this(withdrawalNo,customerId,rail,state,requestedAt,effectiveAt,requestedUsdt,null,null,null);
        }
    }
    record ConfirmedWithdrawal(String withdrawalNo,long customerId,String rail,Instant requestedAt,Instant completedAt,
            BigDecimal walletDebitUsdt,BigDecimal feeUsdt,BigDecimal networkFeeUsdt,BigDecimal receivedUsdt,
            BigDecimal receivedVnd,String evidenceKey,String settlementEventId) { }
    record ConfirmedDepositCorrection(String operationNo,long customerId,String originalFactId,
            String phase,Instant effectiveAt,BigDecimal signedUsdt) { }

    record NetSnapshot(List<NetCustomer> customers,List<ContributionOrigin> origins,List<ContributionChange> changes) {
        public NetSnapshot {customers=List.copyOf(customers);origins=List.copyOf(origins);changes=List.copyOf(changes);}
    }
    record NetCustomer(long customerId,EvidenceState state,List<String> reasons,BigDecimal usdt,BigDecimal nex) {
        public NetCustomer {reasons=List.copyOf(reasons);}
    }
    record ContributionOrigin(String contributionId,long customerId,String paymentFactId,LocalDateTime formedAt,
                              String businessZone,int fractionalSecondDigits,String sourceReference) {}
    record ContributionChange(String contributionId,long originCustomerId,String currency,BigDecimal amount,
                              LocalDateTime succeededAt,String businessZone,int fractionalSecondDigits,String sourceReference) {}

    enum ReadState { READY, PARTIAL, UNKNOWN, FAILED }
    enum EvidenceState { READY, UNKNOWN }
    enum WithdrawalState { SUCCESS, PROCESSING, NOT_SUCCESSFUL, HELD, RECOVERY, UNKNOWN }
    /** The withdrawal source has no historical environment or event ownership certificate. */
    enum CoverageState { UNKNOWN }
    enum Reason {
        WALLET_MISSING, WALLET_READ_FAILED, WALLET_IDENTITY_UNVERIFIED,
        USDT_BALANCE_UNVERIFIED, NEX_BALANCE_UNVERIFIED, SOURCE_OBSERVATION_UNVERIFIED,
        WITHDRAWAL_READ_FAILED, UNKNOWN_WITHDRAWAL_STATUS, WITHDRAWAL_PRINCIPAL_UNVERIFIED,
        WITHDRAWAL_SETTLEMENT_UNVERIFIED, WITHDRAWAL_TIME_UNVERIFIED
    }

    record Snapshot(List<Long> customerIds,WalletRead wallets,WithdrawalRead withdrawals,String businessZone) {
        public Snapshot {customerIds=List.copyOf(customerIds);}
    }
    /** One evidence row for every requested customer. A missing wallet retains null amounts. */
    record WalletRead(List<WalletEvidence> rows,ReadState state,List<Reason> reasons,LocalDateTime evaluatedDbAt) {
        public WalletRead {rows=List.copyOf(rows);reasons=List.copyOf(reasons);}
    }
    record WalletEvidence(long customerId,Long walletId,Long version,BigDecimal usdtAvailable,
            BigDecimal nexAvailable,LocalDateTime updatedAt,EvidenceState state,List<Reason> reasons) {
        public WalletEvidence {reasons=List.copyOf(reasons);}
    }
    /** Successful raw row observation is not complete history, production environment, or saved group attribution. */
    record WithdrawalRead(List<WithdrawalEvidence> rows,ReadState state,List<Reason> reasons,
            LocalDateTime evaluatedDbAt,CoverageState historicalEnvironmentStatus,CoverageState eventOwnershipStatus) {
        public WithdrawalRead {rows=List.copyOf(rows);reasons=List.copyOf(reasons);}
    }
    /** Raw principal/actual fee/net stay in their source currency; no address, chain transaction, or person data. */
    record WithdrawalEvidence(long withdrawalId,long customerId,String currency,BigDecimal principal,
            BigDecimal actualFee,BigDecimal net,String status,String canonicalStatus,WithdrawalState state,
            LocalDateTime completedAt,LocalDateTime updatedAt,List<Reason> reasons) {
        public WithdrawalEvidence {reasons=List.copyOf(reasons);}
    }
}
