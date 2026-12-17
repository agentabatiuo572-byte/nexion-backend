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
        if (capture.withdrawalReadFailed
                || payments.issues().stream().anyMatch(issue -> issue.reason().endsWith("SOURCE_READ_FAILED"))
                || payments.firstHistory().stream().flatMap(customer -> customer.reasons().stream())
                        .anyMatch(reason -> reason.endsWith("SOURCE_READ_FAILED"))) {
            cache.markRefreshFailed(capture.directory.asOf());
            log.warn("Support performance payment source read failed, previous generation retained");
            return null;
        }
        try {
            var directory = capture.directory;
            var historyReader = cache.historyReader(history, directory.asOf());
            var attributions = SupportPerformanceDepositAttribution.resolve(source, capture.deposits, capture.depositCorrections);
            var chainTopups = paymentsEvidence.chainTopupEvidence(source.payments().facts().stream()
                    .filter(fact -> attributions.verifiedOriginals().containsKey(fact.factId())).toList());
            var events = SupportPerformanceAggregation.events(source.payments(), capture.deposits,
                    capture.depositCorrections, capture.withdrawals, capture.withdrawalReferences, capture.purchases.facts(),
                    capture.purchases.refunds(), capture.references, directory.historyStart(), directory.asOf(), attributions, historyReader, chainTopups);
            var firstSource = firstPayments.select(source.payments(), capture.purchases, directory.asOf());
            var first = SupportPerformanceAggregation.firstPayments(firstSource, historyReader);
            var bindings = history.bindingHistory(LocalDateTime.ofInstant(directory.asOf(), ZoneOffset.UTC)).stream()
                    .map(row -> new SupportPerformance.Binding(row.customerId(), new SupportPerformance.EventAttribution(
                            row.groupId() == null ? SupportPerformance.AttributionState.AGENT_WITHOUT_GROUP
                                    : SupportPerformance.AttributionState.ASSIGNED, row.agentId(), row.groupId()),
                            row.startsAt().toInstant(ZoneOffset.UTC),
                            row.endsAt() == null ? null : row.endsAt().toInstant(ZoneOffset.UTC), row.source())).toList();
            var reviews = history.channelReviews(LocalDateTime.ofInstant(directory.asOf(), ZoneOffset.UTC));
            var verifiedFirstCustomers = firstSource.coveredCustomers();
            var unverifiedFirstBirth = reviews.stream().anyMatch(review -> "FIRST_PAYMENT_HISTORY".equals(review.channel()))
                    ? earliestUnverifiedBirth(source.subjects(), verifiedFirstCustomers) : null;
            var eventsByMonth = events.stream().collect(java.util.stream.Collectors.groupingBy(event ->
                    ffdd.opsconsole.shared.config.BusinessCalendar.legacy().month(event.effectiveAt()).toString()));
            var months = new ArrayList<SupportPerformance.Month>();
            var subtotals = new ArrayList<SupportPerformance.MonthlySubtotal>();
            for (var month : directory.months()) {
                var monthEvents = eventsByMonth.getOrDefault(month.month(), List.of());
                months.add(coverage(month, monthEvents, first, reviews, capture, unverifiedFirstBirth));
                subtotals.addAll(cache.monthlySubtotals(month, monthEvents));
            }
            var snapshot = new SupportPerformance.Snapshot(directory.definitionVersion(), directory.sourceVersion(),
                    directory.historyStart(), directory.asOf(), SupportPerformance.Generation.READY, months, events,
                    capture.purchases.issues(), subtotals, bindings, first, verifiedFirstCustomers, null,
                    bookedPerformance(capture, source, firstSource, historyReader));
            return new SupportPerformanceCache.DaySnapshot(snapshot, SupportPerformanceCache.RankEvidence.capture(leaderboard));
        } catch (RuntimeException failure) {
            cache.markRefreshFailed(capture.directory.asOf());
            log.warn("Support performance v2 generation failed type={}", failure.getClass().getSimpleName());
            return null;
        }
    }

    private SupportPerformance.BookedPerformance bookedPerformance(Capture capture, SupportAnalyticsFactSnapshot source,
            SupportPerformanceFirstPaymentService.Snapshot legacyFirst,
            java.util.function.Function<List<SupportPerformanceHistoryMapper.Point>,
                    java.util.Map<String, List<SupportPerformanceHistoryMapper.Evidence>>> historyReader) {
        var payments = source.payments();
        var directory = capture.directory;
        var booked = paymentsEvidence.readBookedPayments(source.subjects(), directory.historyStart(), directory.asOf());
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
        var directOrders = booked.purchases().stream().collect(java.util.stream.Collectors.toMap(
                purchase -> "nx_order:" + purchase.orderId(), purchase -> purchase.payment().customerId(), (first, second) -> first));
        var accountedOrders = new java.util.HashSet<Long>();
        var missingLedgers = new java.util.HashSet<Long>();
        for (var issue : payments.issues()) {
            if (!"MISSING_SETTLEMENT_LEDGER".equals(issue.reason())) continue;
            boolean walletOrder = issue.source() == SupportPaymentFacts.Source.WALLET_ORDER
                    || issue.source() == SupportPaymentFacts.Source.TRADE_IN
                    || issue.source() == SupportPaymentFacts.Source.CAPACITY_KEEP;
            if (walletOrder && issue.customerId() != null && issue.customerId().equals(directOrders.get(issue.sourceId()))) {
                accountedOrders.add(issue.customerId());
            } else {
                missingLedgers.add(issue.customerId());
            }
        }
        var firstHistory = payments.firstHistory().stream().map(customer -> {
            if (!accountedOrders.contains(customer.customerId()) || missingLedgers.contains(customer.customerId())
                    || missingLedgers.contains(null)) return customer;
            // The bound external payment record establishes that this order has no wallet debit.
            var reasons = customer.reasons().stream().filter(reason -> !"MISSING_SETTLEMENT_LEDGER".equals(reason)).toList();
            return new SupportPaymentFacts.FirstHistory(customer.customerId(),
                    reasons.isEmpty() ? SupportPaymentFacts.Status.READY : SupportPaymentFacts.Status.UNKNOWN, reasons);
        }).toList();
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
        var bookedFirstSource = firstPayments.select(observedPayments,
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
            boolean verified = first.confirmed() && (knownDirectPurchase || previous != null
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
            List<SupportPerformanceHistoryMapper.ChannelReview> reviews, Capture capture, Instant unverifiedFirstBirth) {
        var channels = new java.util.LinkedHashMap<String, SupportPerformance.ChannelCoverage>();
        var options = new ArrayList<>(SupportPerformance.INFLOW_CHANNELS);
        options.addAll(SupportPerformance.WITHDRAWAL_CHANNELS);
        var monthReasons = EnumSet.noneOf(SupportPerformance.Reason.class);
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
                if (capture.deposits.stream().anyMatch(deposit -> month.contains(deposit.creditedAt())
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
        boolean firstComplete = (unverifiedFirstBirth == null || !unverifiedFirstBirth.isBefore(month.to()))
                && firstInMonth.stream().allMatch(payment -> payment.confirmed()
                        && payment.attribution().state() != SupportPerformance.AttributionState.UNKNOWN)
                && reviews.stream().anyMatch(review -> "FIRST_PAYMENT_HISTORY".equals(review.channel())
                        && month.month().equals(review.month()) && firstDigest.equals(review.evidenceDigest())
                        && month.from().equals(review.fromUtc().toInstant(ZoneOffset.UTC))
                        && month.to().equals(review.toUtc().toInstant(ZoneOffset.UTC)));
        return new SupportPerformance.Month(month.month(), month.from(), month.to(), month.businessZone(),
                status, List.copyOf(monthReasons), channels, firstComplete);
    }

    void publish(SupportPerformanceCache.DaySnapshot publication) {
        try {
            cache.publish(publication.snapshot(), publication.evidence());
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
