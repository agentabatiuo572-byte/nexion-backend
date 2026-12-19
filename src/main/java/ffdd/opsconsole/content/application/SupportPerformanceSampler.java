package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.domain.SupportPerformance;
import ffdd.opsconsole.content.domain.SupportPerformance.ObservedDeposit;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper;
import ffdd.opsconsole.content.mapper.SupportLeaderboardMapper;
import ffdd.opsconsole.finance.facade.SupportDirectPurchaseFactsFacade;
import ffdd.opsconsole.finance.facade.FinanceSupportPaymentFactsFacade;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.ConfirmedDepositCorrection;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.ConfirmedWithdrawal;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.PerformanceCapture;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.WithdrawalReference;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Publishes B80 observations collected inside the existing analytics source transaction. */
@Service
public class SupportPerformanceSampler {
    private static final Logger log = LoggerFactory.getLogger(SupportPerformanceSampler.class);
    @Value("${nexion.support.performance.enabled:false}")
    private boolean enabled;
    private final SupportPerformanceCache cache;
    private final SupportDirectPurchaseFactsFacade directPurchases;
    private final SupportPerformanceHistoryMapper history;
    private final SupportPerformanceFirstPaymentService firstPayments;
    private final FinanceSupportPaymentFactsFacade paymentsEvidence;
    private final SupportLeaderboardMapper leaderboard;

    public SupportPerformanceSampler(SupportPerformanceCache cache, SupportDirectPurchaseFactsFacade directPurchases,
            SupportPerformanceHistoryMapper history, SupportPerformanceFirstPaymentService firstPayments,
            FinanceSupportPaymentFactsFacade paymentsEvidence, SupportLeaderboardMapper leaderboard) {
        this.cache = cache;
        this.directPurchases = directPurchases;
        this.history = history;
        this.firstPayments = firstPayments;
        this.paymentsEvidence = paymentsEvidence;
        this.leaderboard = leaderboard;
    }

    Capture prepare(Instant asOf, Collection<Long> subjects, SupportPaymentFacts.Snapshot payments) {
        if (!enabled || asOf.isBefore(SupportPerformance.HISTORY_START)) return null;
        try {
            var directory = SupportPerformance.fromAnalytics(asOf, SupportPerformance.sourceVersion(asOf, subjects));
            if (directory.months().isEmpty()) return new Capture(directory, List.of(),
                    new SupportDirectPurchaseFactsFacade.Snapshot(List.of(), List.of()), List.of());
            var storageZone = ZoneId.of(payments.businessZone());
            var depositFacts = payments.facts().stream()
                    .filter(fact -> fact.kind() == SupportPaymentFacts.Kind.DEPOSIT && SupportPerformance.CURRENCY.equals(fact.currency()))
                    .filter(fact -> SupportPerformance.contains(directory.historyStart(), asOf, fact.succeededAt().atZone(storageZone).toInstant()))
                    .toList();
            var bankAmounts = paymentsEvidence.bankTopupOriginalAmounts(depositFacts);
            var deposits = depositFacts.stream()
                    .map(fact -> new ObservedDeposit(fact.factId(), fact.customerId(), fact.ledgerId(), fact.source(),
                            fact.sourceBusinessId(), fact.succeededAt().atZone(storageZone).toInstant(),
                            fact.amount(), fact.historicalEnvironmentStatus(), bankAmounts.get(fact.ledgerId())))
                    .toList();
            var purchases = directPurchases.readDirectPurchases(subjects);
            return new Capture(directory, deposits, purchases,
                    paymentsEvidence.walletReferences(subjects, directory.historyStart(), asOf));
        } catch (RuntimeException failure) {
            cache.markRefreshFailed(asOf);
            log.warn("Support performance v2 observation unavailable type={}", failure.getClass().getSimpleName());
            return null;
        }
    }

    SupportPerformanceCache.DaySnapshot freeze(Capture capture, SupportAnalyticsFactSnapshot source) {
        var payments = source.payments();
        if (capture.withdrawalReadFailed || sourceFailed(payments)) {
            cache.markRefreshFailed(capture.directory.asOf());
            log.warn("Support performance payment source read failed, previous generation retained");
            return null;
        }
        try {
            var directory = capture.directory;
            var historyReader = cache.historyReader(history, directory.asOf());
            var queues = history.initialQueues().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                    SupportPerformanceHistoryMapper.InitialQueue::customerId, row -> row));
            var attributions = SupportPerformanceDepositAttribution.resolve(source, capture.deposits, capture.depositCorrections, queues);
            var chainTopups = paymentsEvidence.chainTopupEvidence(source.payments().facts().stream()
                    .filter(fact -> attributions.verifiedOriginals().containsKey(fact.factId())).toList());
            var events = SupportPerformanceAggregation.events(source.payments(), capture.deposits,
                    capture.depositCorrections, capture.withdrawals, capture.withdrawalReferences, capture.purchases.facts(),
                    capture.purchases.refunds(), capture.references, directory.historyStart(), directory.asOf(), attributions, historyReader, chainTopups);
            var proof = firstHistoryProof(capture, source);
            var firstSource = firstPayments.select(proof.overview(), capture.purchases, directory.asOf());
            // M6 compares the booked first payment with the original, pre-recovery observations.
            var legacyFirst = proof.restored().isEmpty() ? firstSource
                    : firstPayments.select(payments, capture.purchases, directory.asOf());
            var first = SupportPerformanceAggregation.firstPayments(firstSource, historyReader, queues);
            var bindings = history.bindingHistory(LocalDateTime.ofInstant(directory.asOf(), ZoneOffset.UTC)).stream()
                    .map(row -> new SupportPerformance.Binding(row.customerId(), new SupportPerformance.EventAttribution(
                            row.groupId() == null ? SupportPerformance.AttributionState.AGENT_WITHOUT_GROUP
                                    : SupportPerformance.AttributionState.ASSIGNED, row.agentId(), row.groupId()),
                            row.startsAt().toInstant(ZoneOffset.UTC),
                            row.endsAt() == null ? null : row.endsAt().toInstant(ZoneOffset.UTC), row.source())).toList();
            var reviews = history.channelReviews(LocalDateTime.ofInstant(directory.asOf(), ZoneOffset.UTC));
            var verifiedFirstCustomers = firstSource.coveredCustomers();
            var unverifiedFirstBirth = earliestUnverifiedBirth(source.subjects(), verifiedFirstCustomers);
            var eligible = new java.util.HashMap<String, java.util.Set<String>>();
            boolean unmatchedDeposit = payments.customerCoverage().stream().anyMatch(row ->
                    (row.source() == SupportPaymentFacts.Source.DEPOSIT_ORDER || row.source() == SupportPaymentFacts.Source.VIETQR
                            || row.source() == SupportPaymentFacts.Source.HDPAY)
                    && row.reasons().contains("MISSING_AUTHORITATIVE_SOURCE"));
            var eventsByMonth = events.stream().collect(java.util.stream.Collectors.groupingBy(event ->
                    ffdd.opsconsole.shared.config.BusinessCalendar.legacy().month(event.effectiveAt()).toString()));
            var months = new ArrayList<SupportPerformance.Month>();
            var subtotals = new ArrayList<SupportPerformance.MonthlySubtotal>();
            for (var month : directory.months()) {
                var monthEvents = eventsByMonth.getOrDefault(month.month(), List.of());
                var ready = new java.util.HashSet<String>();
                months.add(coverage(month, monthEvents, first, reviews, capture, unverifiedFirstBirth, ready, payments.issues(), unmatchedDeposit));
                eligible.put(month.month(), java.util.Set.copyOf(ready));
                subtotals.addAll(cache.monthlySubtotals(month, monthEvents));
            }
            var snapshot = new SupportPerformance.Snapshot(directory.definitionVersion(), directory.sourceVersion(),
                    directory.historyStart(), directory.asOf(), SupportPerformance.Generation.READY, months, events,
                    capture.purchases.issues(), subtotals, bindings, first, verifiedFirstCustomers, null,
                    bookedPerformance(capture, source, legacyFirst, proof, historyReader));
            return new SupportPerformanceCache.DaySnapshot(snapshot, SupportPerformanceCache.RankEvidence.capture(leaderboard), java.util.Map.copyOf(eligible));
        } catch (RuntimeException failure) {
            cache.markRefreshFailed(capture.directory.asOf());
            log.warn("Support performance v2 generation failed type={}", failure.getClass().getSimpleName());
            return null;
        }
    }

    private SupportPerformance.BookedPerformance bookedPerformance(Capture capture, SupportAnalyticsFactSnapshot source,
            SupportPerformanceFirstPaymentService.Snapshot legacyFirst, FirstHistoryProof proof,
            java.util.function.Function<List<SupportPerformanceHistoryMapper.Point>,
                    java.util.Map<String, List<SupportPerformanceHistoryMapper.Evidence>>> historyReader) {
        var payments = source.payments();
        var directory = capture.directory;
        var booked = proof.booked();
        var zone = ZoneId.of(payments.businessZone());
        var settled = new java.util.LinkedHashMap<String, SupportPaymentFacts.Fact>();
        payments.facts().forEach(fact -> settled.put(fact.factId(), fact));
        for (var deposit : booked.deposits()) {
            String id = "DEPOSIT:" + deposit.ledgerId();
            var proved = settled.get(id);
            if (proved != null && proved.customerId() == deposit.customerId()
                    && proved.amount().compareTo(deposit.amount()) == 0) continue;
            var at = LocalDateTime.ofInstant(deposit.at(), zone);
            settled.put(id, new SupportPaymentFacts.Fact(id, SupportPaymentFacts.Kind.DEPOSIT, deposit.source(),
                    List.of(), deposit.customerId(), deposit.ledgerId(), deposit.businessNo(), null, null, null,
                    SupportPerformance.CURRENCY, deposit.amount(), at, "nx_wallet_ledger.created_at", 0, null, at, null,
                    null, SupportPaymentFacts.Status.UNKNOWN));
        }
        var bookedFacts = List.copyOf(settled.values());
        var restored = proof.restored();
        var firstHistory = proof.bookedHistory();
        var observedPayments = new SupportPaymentFacts.Snapshot(bookedFacts, payments.issues(), payments.coverage(),
                payments.businessZone(), payments.evaluatedAt(), firstHistory, payments.customerCoverage(), payments.excludedRows());
        var deposits = bookedFacts.stream().filter(fact -> fact.kind() == SupportPaymentFacts.Kind.DEPOSIT
                        && SupportPerformance.CURRENCY.equals(fact.currency())
                        && SupportPerformanceAggregation.depositChannel(fact.source(), fact.sourceBusinessId()) != null
                        && SupportPerformance.contains(directory.historyStart(), directory.asOf(), fact.succeededAt().atZone(zone).toInstant()))
                .toList();
        var bankAmounts = paymentsEvidence.bankTopupOriginalAmounts(deposits);
        var observedDeposits = deposits.stream().map(fact -> new ObservedDeposit(fact.factId(), fact.customerId(),
                fact.ledgerId(), fact.source(), fact.sourceBusinessId(), fact.succeededAt().atZone(zone).toInstant(),
                fact.amount(), fact.historicalEnvironmentStatus(), bankAmounts.get(fact.ledgerId()))).toList();
        var corrections = new java.util.LinkedHashMap<String, ConfirmedDepositCorrection>();
        booked.corrections().forEach(correction -> corrections.put(correction.operationNo(), correction));
        capture.depositCorrections.forEach(correction -> corrections.put(correction.operationNo(), correction));
        var bookedCorrections = List.copyOf(corrections.values());
        var attributions = SupportPerformanceDepositAttribution.resolve(source, observedDeposits, bookedCorrections);
        var chainTopups = paymentsEvidence.chainTopupEvidence(bookedFacts.stream()
                .filter(fact -> fact.kind() == SupportPaymentFacts.Kind.DEPOSIT
                        && "CHAIN_TOPUP".equals(SupportPerformanceAggregation.depositChannel(fact.source(), fact.sourceBusinessId())))
                .toList());
        var purchases = new java.util.LinkedHashMap<String, SupportDirectPurchaseFactsFacade.Fact>();
        var purchaseGaps = new ArrayList<SupportDirectPurchaseFactsFacade.Issue>();
        for (var order : booked.purchases()) {
            var purchase = order.payment();
            if (purchase.paidAt() == null) {
                purchaseGaps.add(new SupportDirectPurchaseFactsFacade.Issue(purchase.intentNo(), purchase.customerId(),
                        "MISSING_PAYMENT_TIME", purchase.paymentMethod(), null));
                continue;
            }
            var previous = purchases.putIfAbsent(purchase.orderNo(), purchase);
            if (previous != null && !previous.equals(purchase)) {
                throw new BizException(503, "SUPPORT_PERFORMANCE_BOOKED_ORDER_CONFLICT");
            }
        }
        capture.purchases.facts().forEach(proved -> purchases.put(proved.orderNo(), proved));
        var purchaseFacts = List.copyOf(purchases.values());
        var bookedEvents = SupportPerformanceAggregation.events(observedPayments, observedDeposits, bookedCorrections,
                capture.withdrawals, capture.withdrawalReferences, purchaseFacts, capture.purchases.refunds(),
                capture.references, directory.historyStart(), directory.asOf(), attributions, historyReader, chainTopups, true);
        // Wallet conversions affect first-payment order only. Never replay them as an inflow.
        restored.forEach(settled::putIfAbsent);
        var firstPaymentHistory = new SupportPaymentFacts.Snapshot(List.copyOf(settled.values()), payments.issues(),
                payments.coverage(), payments.businessZone(), payments.evaluatedAt(), firstHistory);
        var bookedFirstSource = firstPayments.select(firstPaymentHistory,
                new SupportDirectPurchaseFactsFacade.Snapshot(purchaseFacts, purchaseGaps),
                directory.asOf(), directory.historyStart());
        var firstEvidence = SupportPerformanceAggregation.firstPayments(bookedFirstSource, historyReader);
        var oldFirst = legacyFirst.observedFirst();
        var resolvedAt = bookedEvents.stream().filter(event -> event.kind() == SupportPerformance.Kind.INFLOW)
                .collect(java.util.stream.Collectors.toMap(SupportPerformance.Event::id, SupportPerformance.Event::attribution));
        var bookedFirstEvidence = firstEvidence.stream().map(first -> {
            String eventId = "DEVICE_PURCHASE".equals(first.kind()) ? "DIRECT_PURCHASE:" + first.orderNo() : first.factId();
            var assignment = resolvedAt.getOrDefault(eventId, first.attribution());
            var previous = oldFirst.get(first.customerId());
            // A newly visible payment earlier than the proven history invalidates the old lifetime result.
            boolean knownDirectPurchase = "DEVICE_PURCHASE".equals(first.kind()) && purchases.containsKey(first.orderNo());
            var original = restored.get(first.factId());
            boolean verified = first.confirmed() && (knownDirectPurchase
                    || original != null && original.customerId() == first.customerId() || previous != null
                    && first.factId().equals(previous.factId()) && first.at().equals(previous.paidAt()));
            return new SupportPerformance.FirstPayment(first.customerId(), first.factId(), first.orderNo(), first.kind(),
                    first.channel(), first.currency(), first.amount(), first.at(), assignment, verified);
        }).toList();
        var withdrawalIds = bookedEvents.stream().filter(event -> event.kind() == SupportPerformance.Kind.WITHDRAWAL)
                .map(SupportPerformance.Event::businessNo).collect(java.util.stream.Collectors.toSet());
        var incompleteAmountsAt = capture.withdrawalReferences.stream()
                .filter(reference -> "CONFIRMED".equals(reference.state())
                        && reference.requestedUsdt() == null && reference.effectiveAt() != null
                        && !withdrawalIds.contains(reference.withdrawalNo()))
                .map(WithdrawalReference::effectiveAt).toList();
        boolean unknownAmountTime = !purchaseGaps.isEmpty() || capture.withdrawalReferences.stream()
                .anyMatch(reference -> "CONFIRMED".equals(reference.state()) && reference.effectiveAt() == null);
        return new SupportPerformance.BookedPerformance(bookedEvents, SupportPerformanceAggregation.byMonth(directory.months(), bookedEvents),
                bookedFirstEvidence, bookedFirstSource.activity(), incompleteAmountsAt, unknownAmountTime);
    }

    private record FirstHistoryProof(FinanceSupportPaymentFactsFacade.BookedPayments booked,
            List<SupportPaymentFacts.FirstHistory> bookedHistory, java.util.Map<String, SupportPaymentFacts.Fact> restored,
            SupportPaymentFacts.Snapshot overview) { }

    private FirstHistoryProof firstHistoryProof(Capture capture, SupportAnalyticsFactSnapshot source) {
        var payments = source.payments();
        var directory = capture.directory;
        var booked = paymentsEvidence.readBookedPayments(source.subjects(), directory.historyStart(), directory.asOf());
        var directOrders = new java.util.HashMap<String, FinanceSupportPaymentFactsFacade.BookedPurchase>();
        var duplicates = new java.util.HashSet<String>();
        for (var purchase : booked.purchases()) {
            var id = "nx_order:" + purchase.orderId();
            if (directOrders.putIfAbsent(id, purchase) != null) duplicates.add(id);
        }
        var provedTrials = capture.purchases.facts().stream().filter(p -> "TRIAL_CONVERT".equals(p.purchaseKind()))
                .collect(java.util.stream.Collectors.toMap(SupportDirectPurchaseFactsFacade.Fact::orderNo, p -> p));
        var restored = restoredTrials(payments, directOrders, provedTrials);
        var directProofs = capture.purchases.facts().stream().collect(java.util.stream.Collectors.groupingBy(
                SupportDirectPurchaseFactsFacade.Fact::orderNo));
        // Resolve a reason only if every affected order has proof, including mixed wallet/direct histories.
        record Gap(Long customer, String reason) { }
        var resolved = new java.util.HashMap<Gap, Boolean>();
        var unverified = new java.util.HashSet<Long>();
        for (var issue : payments.issues()) {
            if (!isTrialGap(issue.reason())) continue;
            boolean matched = issue.customerId() != null && covered(issue, directOrders, provedTrials, restored);
            resolved.merge(new Gap(issue.customerId(), issue.reason()), matched, Boolean::logicalAnd);
            if (!matched) continue;
            // M1 cannot substitute a booked payment for an independently verified direct purchase.
            if ("BROKEN_SOURCE_LINK".equals(issue.reason())) {
                if (directProofs.containsKey(restored.get(issue.sourceId()).orderNo())) unverified.add(issue.customerId());
            } else {
                var original = directOrders.get(issue.sourceId());
                var order = original.payment();
                var proofs = directProofs.getOrDefault(order.orderNo(), List.of());
                boolean sameKind = switch (issue.source()) {
                    case WALLET_ORDER -> "ORDER_PAY".equals(order.purchaseKind());
                    case TRADE_IN -> "TRADE_IN".equals(order.purchaseKind()) || "CAPACITY_REPLACE".equals(order.purchaseKind());
                    case CAPACITY_KEEP -> "CAPACITY_KEEP".equals(order.purchaseKind());
                    case TRIAL_CONVERT -> "TRIAL_CONVERT".equals(order.purchaseKind());
                    default -> false;
                };
                if (issue.source() != SupportPaymentFacts.Source.TRIAL_CONVERT && !original.deliveredDirect()
                        || duplicates.contains(issue.sourceId()) || proofs.size() != 1 || !sameKind
                        || !order.purchaseKind().equals(proofs.get(0).purchaseKind()) || !samePurchase(order, proofs.get(0))) {
                    unverified.add(issue.customerId());
                }
            }
        }
        if (!restored.isEmpty()) {
            for (var fact : payments.facts()) {
                var wallet = restored.get(fact.factId());
                if (wallet != null) unverified.add(wallet.customerId());
            }
        }
        var firstHistory = new ArrayList<SupportPaymentFacts.FirstHistory>(payments.firstHistory().size());
        var overviewHistory = new ArrayList<SupportPaymentFacts.FirstHistory>(payments.firstHistory().size());
        var recovered = new java.util.HashSet<Long>();
        for (var customer : payments.firstHistory()) {
            var reasons = customer.reasons().stream().filter(reason -> resolved.containsKey(new Gap(null, reason))
                    || !resolved.getOrDefault(new Gap(customer.customerId(), reason), false)).toList();
            var row = reasons.size() == customer.reasons().size() ? customer
                    : new SupportPaymentFacts.FirstHistory(customer.customerId(),
                            reasons.isEmpty() ? SupportPaymentFacts.Status.READY : SupportPaymentFacts.Status.UNKNOWN, reasons);
            firstHistory.add(row);
            boolean verified = customer.status() == SupportPaymentFacts.Status.UNKNOWN
                    && row.status() == SupportPaymentFacts.Status.READY && !unverified.contains(customer.customerId());
            if (verified) recovered.add(customer.customerId());
            overviewHistory.add(verified ? row : customer);
        }
        if (recovered.isEmpty()) return new FirstHistoryProof(booked, firstHistory, restored, payments);
        // Restore only the original payer's wallet conversion for lifetime ordering, never as an inflow.
        var facts = payments.facts();
        if (!restored.isEmpty()) {
            facts = new ArrayList<>(facts);
            for (var fact : restored.values()) {
                if (recovered.contains(fact.customerId())) facts.add(fact);
            }
        }
        var overview = new SupportPaymentFacts.Snapshot(facts, payments.issues(), payments.coverage(),
                payments.businessZone(), payments.evaluatedAt(), overviewHistory, payments.customerCoverage(), payments.excludedRows());
        return new FirstHistoryProof(booked, firstHistory, restored, overview);
    }

    private static boolean sourceFailed(SupportPaymentFacts.Snapshot payments) {
        return payments.issues().stream().anyMatch(issue -> issue.reason().endsWith("SOURCE_READ_FAILED"))
                || payments.firstHistory().stream().flatMap(customer -> customer.reasons().stream())
                        .anyMatch(reason -> reason.endsWith("SOURCE_READ_FAILED"));
    }

    private static boolean isTrialGap(String reason) {
        return "MISSING_SETTLEMENT_LEDGER".equals(reason) || "MISSING_SOURCE_ID".equals(reason)
                || "BROKEN_SOURCE_LINK".equals(reason);
    }

    private static boolean covered(SupportPaymentFacts.Issue issue,
            java.util.Map<String, FinanceSupportPaymentFactsFacade.BookedPurchase> orders,
            java.util.Map<String, SupportDirectPurchaseFactsFacade.Fact> provedTrials,
            java.util.Map<String, SupportPaymentFacts.Fact> restored) {
        if (issue.sourceId() == null) return false;
        if ("BROKEN_SOURCE_LINK".equals(issue.reason())) {
            var fact = restored.get(issue.sourceId());
            return issue.source() == SupportPaymentFacts.Source.TRIAL_CONVERT
                    && fact != null && fact.customerId() == issue.customerId();
        }
        var order = orders.get(issue.sourceId());
        if (order == null || order.payment().customerId() != issue.customerId()) return false;
        if (issue.source() != SupportPaymentFacts.Source.TRIAL_CONVERT) {
            return "MISSING_SETTLEMENT_LEDGER".equals(issue.reason())
                    && (issue.source() == SupportPaymentFacts.Source.WALLET_ORDER
                    || issue.source() == SupportPaymentFacts.Source.TRADE_IN
                    || issue.source() == SupportPaymentFacts.Source.CAPACITY_KEEP);
        }
        var booked = order.payment();
        var proved = provedTrials.get(booked.orderNo());
        return order.deliveredTrial() && proved != null && samePurchase(booked, proved);
    }

    private static boolean samePurchase(SupportDirectPurchaseFactsFacade.Fact booked,
            SupportDirectPurchaseFactsFacade.Fact proved) {
        return booked.customerId() == proved.customerId() && booked.intentNo().equals(proved.intentNo())
                && booked.paymentMethod().equals(proved.paymentMethod())
                && booked.businessAmountUsdt().compareTo(proved.businessAmountUsdt()) == 0
                && proved.paidAt().equals(booked.paidAt());
    }

    private java.util.Map<String, SupportPaymentFacts.Fact> restoredTrials(SupportPaymentFacts.Snapshot payments,
            java.util.Map<String, FinanceSupportPaymentFactsFacade.BookedPurchase> orders,
            java.util.Map<String, SupportDirectPurchaseFactsFacade.Fact> provedTrials) {
        var broken = new java.util.HashMap<String, Long>();
        for (var issue : payments.issues()) {
            if (issue.source() == SupportPaymentFacts.Source.TRIAL_CONVERT && "BROKEN_SOURCE_LINK".equals(issue.reason())
                    && issue.customerId() != null && issue.sourceId() != null && issue.sourceId().startsWith("PURCHASE:")) {
                broken.put(issue.sourceId(), issue.customerId());
            }
        }
        if (broken.isEmpty()) return java.util.Map.of();
        var checked = paymentsEvidence.readTrialPurchaserHistory(new java.util.HashSet<>(broken.values()));
        if (sourceFailed(checked)) throw new BizException(503, "SUPPORT_PERFORMANCE_TRIAL_SOURCE_READ_FAILED");
        var eligible = checked.firstHistory().stream().filter(row -> row.status() == SupportPaymentFacts.Status.READY
                || !row.reasons().isEmpty() && row.reasons().stream().allMatch(SupportPerformanceSampler::isTrialGap))
                .map(SupportPaymentFacts.FirstHistory::customerId).collect(java.util.stream.Collectors.toSet());
        for (var issue : checked.issues()) {
            if (!isTrialGap(issue.reason())) continue;
            if (issue.customerId() == null) return java.util.Map.of();
            if (!covered(issue, orders, provedTrials, java.util.Map.of())) eligible.remove(issue.customerId());
        }
        return checked.facts().stream().filter(f -> f.source() == SupportPaymentFacts.Source.TRIAL_CONVERT
                && eligible.contains(f.customerId()) && Long.valueOf(f.customerId()).equals(broken.get(f.factId())))
                .collect(java.util.stream.Collectors.toMap(SupportPaymentFacts.Fact::factId, f -> f));
    }

    private Instant earliestUnverifiedBirth(Collection<Long> subjects, java.util.Set<Long> verified) {
        var unresolved = subjects.stream().filter(id -> !verified.contains(id)).toList();
        LocalDateTime earliest = null;
        for (int start = 0; start < unresolved.size(); start += 200) {
            LocalDateTime birth = history.earliestCustomerBirth(
                    unresolved.subList(start, Math.min(start + 200, unresolved.size())));
            if (birth == null) return Instant.MIN;
            if (earliest == null || birth.isBefore(earliest)) earliest = birth;
        }
        return earliest == null ? null : earliest.atZone(ffdd.opsconsole.shared.config.StorageTime.ZONE).toInstant();
    }

    private static SupportPerformance.Month coverage(SupportPerformance.Month month, List<SupportPerformance.Event> events,
            List<SupportPerformance.FirstPayment> first,
            List<SupportPerformanceHistoryMapper.ChannelReview> reviews, Capture capture, Instant unverifiedFirstBirth,
            java.util.Set<String> eligible, List<SupportPaymentFacts.Issue> paymentIssues, boolean unmatchedDeposit) {
        var channels = new java.util.LinkedHashMap<String, SupportPerformance.ChannelCoverage>();
        var options = new ArrayList<>(SupportPerformance.INFLOW_CHANNELS);
        options.addAll(SupportPerformance.WITHDRAWAL_CHANNELS);
        var monthReasons = EnumSet.noneOf(SupportPerformance.Reason.class);
        var existing = reviews.stream().filter(review -> month.month().equals(review.month())
                && month.to().equals(review.toUtc().toInstant(ZoneOffset.UTC)))
                .map(SupportPerformanceHistoryMapper.ChannelReview::channel).collect(java.util.stream.Collectors.toSet());
        var correctionIds = events.stream().filter(event -> event.kind() == SupportPerformance.Kind.CORRECTION)
                .map(SupportPerformance.Event::id).collect(java.util.stream.Collectors.toSet());
        boolean missingCorrection = capture.depositCorrections.stream().anyMatch(correction ->
                month.contains(correction.effectiveAt()) && !correctionIds.contains("CORRECTION:" + correction.operationNo()));
        for (String channel : options) {
            boolean withdrawal = SupportPerformance.WITHDRAWAL_CHANNELS.contains(channel);
            var verified = events.stream().filter(event -> channel.equals(event.channel())
                    && (withdrawal ? event.kind() == SupportPerformance.Kind.WITHDRAWAL
                                   : event.kind() == SupportPerformance.Kind.INFLOW || event.kind() == SupportPerformance.Kind.CORRECTION))
                    .sorted(java.util.Comparator.comparing(SupportPerformance.Event::id)).toList();
            var details = new StringBuilder(month.month()).append('|').append(channel)
                    .append('|').append(month.from()).append('|').append(month.to());
            for (var event : verified) details.append('\n').append(event.id()).append('|').append(event.customerId())
                    .append('|').append(event.effectiveAt()).append('|').append(event.deltaUsdt().stripTrailingZeros().toPlainString());
            String digest = SupportPerformance.digest(details.toString());
            var reasons = EnumSet.noneOf(SupportPerformance.Reason.class);
            if (verified.stream().anyMatch(event -> event.attribution().state() == SupportPerformance.AttributionState.UNKNOWN)) {
                reasons.add(SupportPerformance.Reason.ATTRIBUTION_UNKNOWN);
            }
            if ("CHAIN_TOPUP".equals(channel) || "VN_BANK_TOPUP".equals(channel)) {
                var published = verified.stream().filter(event -> event.kind() == SupportPerformance.Kind.INFLOW)
                        .map(SupportPerformance.Event::id).collect(java.util.stream.Collectors.toSet());
                // A rejected source has no reliable payment date. Do not certify an empty range for its channel.
                boolean rejected = paymentIssues.stream().anyMatch(issue -> "CHAIN_TOPUP".equals(channel)
                        ? issue.source() == SupportPaymentFacts.Source.DEPOSIT_ORDER
                        : issue.source() == SupportPaymentFacts.Source.VIETQR || issue.source() == SupportPaymentFacts.Source.HDPAY);
                if (unmatchedDeposit || missingCorrection || rejected || capture.deposits.stream().anyMatch(deposit -> month.contains(deposit.creditedAt())
                        && channel.equals(SupportPerformanceAggregation.depositChannel(deposit.source(), deposit.sourceBusinessId()))
                        && !published.contains(deposit.factId()))) {
                    reasons.add(SupportPerformance.Reason.SOURCE_INCOMPLETE);
                }
            }
            if (channel.endsWith("DIRECT_PURCHASE")) {
                for (var issue : capture.purchases.issues()) {
                    if (issue.paymentMethod() != null && ("HDPAY_BANK".equals(issue.paymentMethod())
                            != "VN_BANK_DIRECT_PURCHASE".equals(channel))) continue;
                    if ("EXTERNAL_REFUND_UNVERIFIED".equals(issue.reason())) {
                        if (issue.paidAt() == null || issue.paidAt().isBefore(month.to())) {
                            reasons.add(SupportPerformance.Reason.EXTERNAL_REFUND_UNVERIFIED);
                        }
                    } else if (issue.paidAt() == null || month.contains(issue.paidAt())) {
                        reasons.add("MISSING_PAYMENT_TIME".equals(issue.reason())
                                ? SupportPerformance.Reason.PAYMENT_TIME_UNVERIFIED
                                : SupportPerformance.Reason.SOURCE_INCOMPLETE);
                    }
                }
            } else if (withdrawal && capture.withdrawalReferences.stream().anyMatch(reference -> reference.effectiveAt() == null)) {
                reasons.add(SupportPerformance.Reason.WITHDRAWAL_TIME_UNVERIFIED);
            }
            if (withdrawal && events.stream().anyMatch(event -> channel.equals(event.channel())
                    && event.settlementUnknown())) {
                reasons.add(SupportPerformance.Reason.WITHDRAWAL_SETTLEMENT_UNVERIFIED);
            }
            boolean attested = reviews.stream().anyMatch(review -> month.month().equals(review.month())
                    && channel.equals(review.channel()) && digest.equals(review.evidenceDigest())
                    && month.from().equals(review.fromUtc().toInstant(ZoneOffset.UTC))
                    && month.to().equals(review.toUtc().toInstant(ZoneOffset.UTC)));
            if (reasons.isEmpty() && !existing.contains(channel)) eligible.add(channel);
            if (!attested) reasons.add(SupportPerformance.Reason.SOURCE_INCOMPLETE);
            var status = reasons.isEmpty() ? SupportPerformance.Coverage.COMPLETE : verified.isEmpty()
                    ? SupportPerformance.Coverage.UNKNOWN : SupportPerformance.Coverage.PARTIAL;
            var amount = verified.stream().map(event -> withdrawal ? event.amountUsdt() : event.deltaUsdt())
                    .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
            channels.put(channel, new SupportPerformance.ChannelCoverage(status, List.copyOf(reasons),
                    verified.isEmpty() && !attested ? null : amount, verified.size(), digest));
            monthReasons.addAll(reasons);
        }
        var status = monthReasons.isEmpty() ? SupportPerformance.Coverage.COMPLETE : channels.values().stream()
                .anyMatch(channel -> channel.status() != SupportPerformance.Coverage.UNKNOWN)
                ? SupportPerformance.Coverage.PARTIAL : SupportPerformance.Coverage.UNKNOWN;
        var firstInMonth = first.stream().filter(payment -> month.contains(payment.at())).toList();
        String firstDigest = SupportPerformance.digest(firstInMonth.toString());
        boolean firstReady = (unverifiedFirstBirth == null || !unverifiedFirstBirth.isBefore(month.to()))
                && firstInMonth.stream().allMatch(payment -> payment.confirmed()
                        && payment.attribution().state() != SupportPerformance.AttributionState.UNKNOWN);
        boolean firstComplete = firstReady && reviews.stream().anyMatch(review -> "FIRST_PAYMENT_HISTORY".equals(review.channel())
                        && month.month().equals(review.month()) && firstDigest.equals(review.evidenceDigest())
                        && month.from().equals(review.fromUtc().toInstant(ZoneOffset.UTC))
                        && month.to().equals(review.toUtc().toInstant(ZoneOffset.UTC)));
        if (firstReady && !existing.contains("FIRST_PAYMENT_HISTORY")) eligible.add("FIRST_PAYMENT_HISTORY");
        return new SupportPerformance.Month(month.month(), month.from(), month.to(), month.businessZone(),
                status, List.copyOf(monthReasons), channels, firstComplete);
    }

    void publish(SupportPerformanceCache.DaySnapshot publication) {
        try {
            long begin = System.nanoTime();
            boolean published = cache.publish(publication.snapshot(), publication.evidence(), publication.eligible());
            log.info("Support performance publication published={} asOf={} publishMs={} events={} firstReady={} withdrawals={} unsettled={}",
                    published, publication.snapshot().asOf(), (System.nanoTime() - begin) / 1_000_000,
                    publication.snapshot().events().size(), publication.snapshot().firstHistoryReady().size(),
                    publication.snapshot().events().stream().filter(e -> e.kind() == SupportPerformance.Kind.WITHDRAWAL).count(),
                    publication.snapshot().events().stream().filter(SupportPerformance.Event::settlementUnknown).count());
        } catch (BizException failure) {
            cache.markRefreshFailed(publication.snapshot().asOf());
            log.warn("Support performance v2 publication unavailable reason={}", failure.getMessage());
        } catch (RuntimeException failure) {
            cache.markRefreshFailed(publication.snapshot().asOf());
            log.warn("Support performance v2 publication failed type={}", failure.getClass().getSimpleName());
        }
    }

    void markSourceFailed(Instant asOf) {
        if (enabled && !asOf.isBefore(SupportPerformance.HISTORY_START)) cache.markRefreshFailed(asOf);
    }

    record Cash(Instant from,List<ConfirmedWithdrawal> withdrawals,List<ConfirmedDepositCorrection> corrections,
                List<WithdrawalReference> references) { }

    static final class Capture {
        private final SupportPerformance.Snapshot directory;
        private final List<ConfirmedWithdrawal> withdrawals = new ArrayList<>();
        private final List<WithdrawalReference> withdrawalReferences = new ArrayList<>();
        private final List<ObservedDeposit> deposits;
        private final SupportDirectPurchaseFactsFacade.Snapshot purchases;
        private final List<FinanceSupportPaymentFactsFacade.WalletReference> references;
        private final List<ConfirmedDepositCorrection> depositCorrections = new ArrayList<>();
        private boolean withdrawalReadFailed;

        Capture(SupportPerformance.Snapshot directory, List<ObservedDeposit> deposits,
                SupportDirectPurchaseFactsFacade.Snapshot purchases, List<FinanceSupportPaymentFactsFacade.WalletReference> references) {
            this.directory = directory;
            this.deposits = deposits;
            this.purchases = purchases;
            this.references = references;
        }

        void retain(Cash old,java.util.Set<Long> unchanged) {
            old.withdrawals().stream().filter(row->unchanged.contains(row.customerId())).forEach(withdrawals::add);
            old.corrections().stream().filter(row->unchanged.contains(row.customerId())).forEach(depositCorrections::add);
            old.references().stream().filter(row->unchanged.contains(row.customerId())).forEach(withdrawalReferences::add);
        }

        Cash cash() {
            if (withdrawalReadFailed || directory.months().isEmpty()) return null;
            return new Cash(directory.historyStart(),List.copyOf(withdrawals),List.copyOf(depositCorrections),
                    List.copyOf(withdrawalReferences));
        }

        PerformanceCapture cashScope() {
            var months = directory.months();
            if (months.isEmpty()) return null;
            return new PerformanceCapture(directory.historyStart(), directory.asOf(), withdrawals::add,
                    depositCorrections::add, withdrawalReferences::add, () -> withdrawalReadFailed = true);
        }
    }
}
