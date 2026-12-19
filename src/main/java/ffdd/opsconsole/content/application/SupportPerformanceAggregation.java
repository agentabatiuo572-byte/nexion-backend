package ffdd.opsconsole.content.application;

import ffdd.opsconsole.content.domain.SupportPerformance;
import ffdd.opsconsole.content.domain.SupportPerformance.*;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper.Evidence;
import ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper.Point;
import ffdd.opsconsole.finance.facade.SupportDirectPurchaseFactsFacade.Fact;
import ffdd.opsconsole.finance.facade.SupportDirectPurchaseFactsFacade.Refund;
import ffdd.opsconsole.finance.facade.FinanceSupportPaymentFactsFacade.WalletReference;
import ffdd.opsconsole.finance.facade.FinanceSupportPaymentFactsFacade.ChainTopupEvidence;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.ConfirmedDepositCorrection;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.ConfirmedWithdrawal;
import ffdd.opsconsole.finance.facade.SupportFundsReadFacade.WithdrawalReference;
import ffdd.opsconsole.finance.facade.SupportPaymentFacts;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

/** Establishes one set of verified events for reports, rankings and exports. */
public final class SupportPerformanceAggregation {
    private static final EventAttribution UNKNOWN = new EventAttribution(AttributionState.UNKNOWN, null, null);

    private SupportPerformanceAggregation() { }

    static List<Event> events(SupportPaymentFacts.Snapshot payments,
            List<ObservedDeposit> deposits, List<ConfirmedDepositCorrection> corrections,
            List<ConfirmedWithdrawal> withdrawals, List<WithdrawalReference> withdrawalReferences,
            List<Fact> purchases, List<Refund> refunds, List<WalletReference> walletReferences, Instant from, Instant to,
            SupportPerformanceDepositAttribution.Result attribution,
            java.util.function.Function<List<Point>, Map<String, List<Evidence>>> history,
            Map<Long, ChainTopupEvidence> chainTopups) {
        return events(payments, deposits, corrections, withdrawals, withdrawalReferences, purchases, refunds,
                walletReferences, from, to, attribution, history, chainTopups, false);
    }

    static List<Event> events(SupportPaymentFacts.Snapshot payments,
            List<ObservedDeposit> deposits, List<ConfirmedDepositCorrection> corrections,
            List<ConfirmedWithdrawal> withdrawals, List<WithdrawalReference> withdrawalReferences,
            List<Fact> purchases, List<Refund> refunds, List<WalletReference> walletReferences, Instant from, Instant to,
            SupportPerformanceDepositAttribution.Result attribution,
            java.util.function.Function<List<Point>, Map<String, List<Evidence>>> history,
            Map<Long, ChainTopupEvidence> chainTopups, boolean booked) {
        var reversedOriginals = corrections.stream().filter(correction -> "REVERSE".equals(correction.phase())
                        && Objects.equals(attribution.verifiedOriginals().get(correction.originalFactId()), correction.customerId()))
                .map(ConfirmedDepositCorrection::originalFactId).collect(Collectors.toSet());
        var originals = new HashMap<String, SupportPaymentFacts.Fact>();
        for (var fact : payments.facts()) {
            if (fact.kind() == SupportPaymentFacts.Kind.DEPOSIT && SupportPerformance.CURRENCY.equals(fact.currency())
                    && (booked || Objects.equals(attribution.verifiedOriginals().get(fact.factId()), fact.customerId()))
                    && depositChannel(fact) != null) {
                if (!booked && fact.source() == SupportPaymentFacts.Source.DEPOSIT_ORDER) {
                    var chain = chainTopups.get(fact.ledgerId());
                    boolean credited = chain != null && switch (chain.status()) {
                        case "CREDITED", "REORG_INVESTIGATING", "PROVIDER_CONFLICT_HOLD" -> true;
                        case "REORG_REVERSED" -> reversedOriginals.contains(fact.factId());
                        default -> false;
                    };
                    if (!credited) continue;
                }
                originals.put(fact.factId(), fact);
            }
        }
        var zone = ZoneId.of(payments.businessZone());
        var purchaseOrders = purchases.stream().map(Fact::orderNo).collect(Collectors.toSet());
        var references = payments.facts().stream().filter(f -> SupportPerformance.CURRENCY.equals(f.currency())
                && (f.kind() == SupportPaymentFacts.Kind.DEVICE_PURCHASE_REFUND
                    || f.kind() == SupportPaymentFacts.Kind.DEVICE_PURCHASE && !purchaseOrders.contains(f.orderNo()))
                && SupportPerformance.contains(from, to, f.succeededAt().atZone(zone).toInstant())).toList();
        Map<String, List<Evidence>> historical = history(originals.values(), zone,
                withdrawals, withdrawalReferences, purchases, references, walletReferences, history);
        Map<String, Event> events = new LinkedHashMap<>();
        for (var deposit : deposits) {
            var original = originals.get(deposit.factId());
            if (original == null || original.customerId() != deposit.customerId()) continue;
            var assigned = depositAttribution(booked && original.sourceIds().isEmpty() ? null : attribution.events().get(deposit.factId()),
                    historical.get(deposit.factId()), booked);
            var chain = chainTopups.get(original.ledgerId());
            events.putIfAbsent(deposit.factId(), new Event(deposit.factId(), deposit.customerId(), assigned,
                    archivedInterval(assigned, historical.get(deposit.factId())),
                    Kind.INFLOW, depositChannel(original), chain == null ? null : chain.network(), false, deposit.sourceBusinessId(), null, null,
                    deposit.creditedAt(), deposit.creditedAt(), "CREDITED", deposit.creditedUsdt(),
                    deposit.creditedUsdt(), null, null, null, chain == null ? null : chain.fee(), null,
                    deposit.creditedUsdt(), deposit.receivedVnd()));
        }
        for (var correction : corrections) {
            var original = originals.get(correction.originalFactId());
            boolean identified = original != null && original.customerId() == correction.customerId();
            if (!identified && !booked) continue;
            var assigned = identified ? depositAttribution(booked && original.sourceIds().isEmpty() ? null
                            : attribution.events().get(correction.operationNo()),
                    historical.get(correction.originalFactId()), booked) : UNKNOWN;
            var chain = identified ? chainTopups.get(original.ledgerId()) : null;
            String id = "CORRECTION:" + correction.operationNo();
            events.putIfAbsent(id, new Event(id, correction.customerId(), assigned,
                    archivedInterval(assigned, historical.get(correction.originalFactId())),
                    Kind.CORRECTION, identified ? depositChannel(original) : "CHAIN_TOPUP",
                    chain == null ? null : chain.network(), false, correction.operationNo(),
                    identified ? original.sourceBusinessId() : null, correction.originalFactId(),
                    correction.effectiveAt(), correction.effectiveAt(), correction.phase(),
                    correction.signedUsdt().abs(), correction.signedUsdt(), null, null, null, null, null, null, null));
        }
        for (var withdrawal : withdrawals) {
            String network = withdrawalNetwork(withdrawal.rail());
            String channel = "BANK-VND".equals(withdrawal.rail()) ? "VN_BANK" : network;
            if (channel == null) continue;
            String id = withdrawalKey(withdrawal);
            Evidence evidence = unique(historical.get(id));
            var assigned = attribution(evidence, attribution.initialQueues().get(withdrawal.customerId()), withdrawal.completedAt());
            events.putIfAbsent(id, new Event(id, withdrawal.customerId(), assigned, interval(assigned, evidence),
                    Kind.WITHDRAWAL, channel, network, false, withdrawal.withdrawalNo(), null, null,
                    withdrawal.requestedAt(), withdrawal.completedAt(), "CONFIRMED", withdrawal.walletDebitUsdt(),
                    withdrawal.walletDebitUsdt().negate(), null, null, withdrawal.feeUsdt(), null,
                    withdrawal.networkFeeUsdt(), withdrawal.receivedUsdt(), withdrawal.receivedVnd()));
        }
        for (var reference : withdrawalReferences) {
            if (reference.effectiveAt() == null || events.containsKey("WITHDRAWAL:" + reference.withdrawalNo())) continue;
            String network = withdrawalNetwork(reference.rail());
            String channel = "BANK-VND".equals(reference.rail()) ? "VN_BANK" : network;
            if (channel == null) continue;
            String id = "WITHDRAWAL_REFERENCE:" + reference.withdrawalNo();
            Evidence evidence = unique(historical.get(id));
            var assigned = attribution(evidence, attribution.initialQueues().get(reference.customerId()), reference.effectiveAt());
            if (booked && "CONFIRMED".equals(reference.state()) && reference.requestedUsdt() != null) {
                String withdrawalId = "WITHDRAWAL:" + reference.withdrawalNo();
                // The order gross is the reserved wallet debit, including fees.
                events.putIfAbsent(withdrawalId, new Event(withdrawalId, reference.customerId(), assigned, interval(assigned, evidence),
                        Kind.WITHDRAWAL, channel, network, false, reference.withdrawalNo(), null, null,
                        reference.requestedAt(), reference.effectiveAt(), reference.state(), reference.requestedUsdt(),
                        reference.requestedUsdt().negate(), null, null, reference.feeUsdt(), null,
                        reference.networkFeeUsdt(), reference.receivedUsdt(), null));
                continue;
            }
            events.putIfAbsent(id, new Event(id, reference.customerId(), assigned, interval(assigned, evidence),
                    Kind.WITHDRAWAL_REFERENCE, channel, network, false, reference.withdrawalNo(), null, null,
                    reference.requestedAt(), reference.effectiveAt(), reference.state(), reference.requestedUsdt(),
                    BigDecimal.ZERO, null, null, null, null, null, null, null));
        }
        for (var purchase : purchases) {
            String network = switch (purchase.paymentMethod()) {
                case "CREGIS_USDT_BSC" -> "BEP20";
                case "CREGIS_USDT_ERC20" -> "ERC20";
                case "CREGIS_USDT_TRC20" -> "TRC20";
                default -> null;
            };
            String channel = "HDPAY_BANK".equals(purchase.paymentMethod()) ? "VN_BANK_DIRECT_PURCHASE"
                    : network == null ? null : "CHAIN_DIRECT_PURCHASE";
            if (channel == null) continue;
            String id = purchaseKey(purchase);
            Evidence evidence = unique(historical.get(id));
            var assigned = attribution(evidence, attribution.initialQueues().get(purchase.customerId()), purchase.paidAt());
            events.putIfAbsent(id, new Event(id, purchase.customerId(), assigned, interval(assigned, evidence),
                    Kind.INFLOW, channel, network, true, purchase.orderNo(), null, null,
                    purchase.paidAt(), purchase.paidAt(), "DELIVERED", purchase.businessAmountUsdt(),
                    purchase.businessAmountUsdt(), purchase.roundingAdjustmentUsdt(), purchase.totalUsdt(), null,
                    purchase.channelFeeUsdt(), network == null ? null : purchase.networkFeeUsdt(), null, purchase.paidVnd()));
        }
        for (var refund : refunds) {
            var original = events.get("DIRECT_PURCHASE:" + refund.orderNo());
            if (original == null || original.customerId() != refund.customerId()
                    || !SupportPerformance.contains(from, to, refund.confirmedAt())) continue;
            String id = "DIRECT_REFUND:" + refund.intentNo();
            events.putIfAbsent(id, new Event(id, refund.customerId(), original.attribution(), original.bindingPeriod(),
                    Kind.CORRECTION, original.channel(), original.network(), false, refund.intentNo(), original.businessNo(),
                    original.id(), refund.confirmedAt(), refund.confirmedAt(), "EXTERNAL_REFUND_CONFIRMED",
                    refund.businessAmountUsdt(), refund.businessAmountUsdt().negate(), null, null, null, null, null,
                    null, "VND".equals(refund.currency()) ? refund.originalCurrencyAmount() : null));
        }
        for (var reference : references) {
            boolean purchase = reference.kind() == SupportPaymentFacts.Kind.DEVICE_PURCHASE;
            Instant at = reference.succeededAt().atZone(zone).toInstant();
            var evidence = unique(historical.get(reference.factId()));
            var assigned = attribution(evidence);
            events.putIfAbsent(reference.factId(), new Event(reference.factId(), reference.customerId(), assigned,
                    interval(assigned, evidence), Kind.REFERENCE, null, null, purchase, reference.sourceBusinessId(),
                    purchase ? null : reference.orderNo(), reference.originalFactId(), at, at,
                    purchase ? "DEVICE_PURCHASE" : "REFUND", reference.amount(), BigDecimal.ZERO,
                    null, null, null, null, null, null, null));
        }
        for (var reference : walletReferences) {
            String id = "WALLET_REFERENCE:" + reference.ledgerId();
            var evidence = unique(historical.get(id));
            var assigned = attribution(evidence);
            events.putIfAbsent(id, new Event(id, reference.customerId(), assigned, interval(assigned, evidence),
                    Kind.REFERENCE, null, null, false, reference.businessNo(), null, null, reference.at(), reference.at(),
                    reference.kind(), reference.amount(), BigDecimal.ZERO, null, null, null, null, null, null, null));
        }
        return events.values().stream().filter(event -> SupportPerformance.contains(from, to, event.effectiveAt()))
                .sorted(Comparator.comparing(Event::effectiveAt).thenComparing(Event::id)).toList();
    }

    private static String withdrawalNetwork(String rail) {
        return switch (rail) {
            case "USDT-TRC20" -> "TRC20";
            case "USDT-BEP20" -> "BEP20";
            case "USDT-ERC20" -> "ERC20";
            default -> null;
        };
    }

    private static String depositChannel(SupportPaymentFacts.Fact fact) {
        return depositChannel(fact.source(), fact.sourceBusinessId());
    }

    static String depositChannel(SupportPaymentFacts.Source source, String businessId) {
        return switch (source) {
            case DEPOSIT_ORDER -> businessId.matches("CR-[0-9]+") ? "CHAIN_TOPUP" : null;
            case VIETQR, HDPAY -> "VN_BANK_TOPUP";
            default -> null;
        };
    }

    private static String withdrawalKey(ConfirmedWithdrawal withdrawal) {
        return "WITHDRAWAL:" + withdrawal.withdrawalNo();
    }

    private static String purchaseKey(Fact purchase) { return "DIRECT_PURCHASE:" + purchase.orderNo(); }

    private static Map<String, List<Evidence>> history(Collection<SupportPaymentFacts.Fact> deposits,
            ZoneId paymentZone, List<ConfirmedWithdrawal> withdrawals, List<WithdrawalReference> withdrawalReferences,
            List<Fact> purchases, List<SupportPaymentFacts.Fact> references, List<WalletReference> walletReferences,
            java.util.function.Function<List<Point>, Map<String, List<Evidence>>> reader) {
        var points = new LinkedHashMap<String, Point>();
        for (var deposit : deposits) {
            String id = deposit.factId();
            points.putIfAbsent(id, new Point(id, deposit.customerId(), utc(deposit.succeededAt().atZone(paymentZone).toInstant())));
        }
        for (var withdrawal : withdrawals) {
            String id = withdrawalKey(withdrawal);
            points.putIfAbsent(id, new Point(id, withdrawal.customerId(), utc(withdrawal.completedAt())));
        }
        for (var reference : withdrawalReferences) {
            if (reference.effectiveAt() != null) {
                String id = "WITHDRAWAL_REFERENCE:" + reference.withdrawalNo();
                points.putIfAbsent(id, new Point(id, reference.customerId(), utc(reference.effectiveAt())));
            }
        }
        for (var reference : references) {
            points.putIfAbsent(reference.factId(), new Point(reference.factId(), reference.customerId(),
                    utc(reference.succeededAt().atZone(paymentZone).toInstant())));
        }
        for (var reference : walletReferences) {
            String id = "WALLET_REFERENCE:" + reference.ledgerId();
            points.putIfAbsent(id, new Point(id, reference.customerId(), utc(reference.at())));
        }
        for (var purchase : purchases) {
            String id = purchaseKey(purchase);
            points.putIfAbsent(id, new Point(id, purchase.customerId(), utc(purchase.paidAt())));
        }
        return reader.apply(List.copyOf(points.values()));
    }

    static List<FirstPayment> firstPayments(SupportPerformanceFirstPaymentService.Snapshot first,
            java.util.function.Function<List<Point>, Map<String, List<Evidence>>> reader) {
        return firstPayments(first, reader, Map.of());
    }

    static List<FirstPayment> firstPayments(SupportPerformanceFirstPaymentService.Snapshot first,
            java.util.function.Function<List<Point>, Map<String, List<Evidence>>> reader,
            Map<Long, ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper.InitialQueue> queues) {
        var payments = first.observedFirst().values().stream().sorted(Comparator
                .comparingLong(SupportPerformanceFirstPaymentService.ObservedPayment::customerId)).toList();
        var points = payments.stream().map(payment -> new Point(payment.factId(), payment.customerId(),
                utc(payment.paidAt()))).toList();
        var history = reader.apply(points);
        var ready = first.coveredCustomers();
        return payments.stream().map(payment -> {
            String channel = switch (payment.source()) {
                case "DEPOSIT_ORDER" -> payment.evidenceId().matches("CR-[0-9]+") ? "CHAIN_TOPUP" : null;
                case "VIETQR", "HDPAY" -> "VN_BANK_TOPUP";
                case "CREGIS_USDT_BSC", "CREGIS_USDT_ERC20", "CREGIS_USDT_TRC20" -> "CHAIN_DIRECT_PURCHASE";
                case "HDPAY_BANK" -> "VN_BANK_DIRECT_PURCHASE";
                default -> null;
            };
            return new FirstPayment(payment.customerId(), payment.factId(), payment.orderNo(), payment.kind().name(),
                    channel, payment.currency(), payment.amount(), payment.paidAt(),
                    attribution(unique(history.get(payment.factId())), queues.get(payment.customerId()), payment.paidAt()),
                    ready.contains(payment.customerId()));
        }).toList();
    }

    private static LocalDateTime utc(Instant at) { return LocalDateTime.ofInstant(at, ZoneOffset.UTC); }

    private static Evidence unique(List<Evidence> rows) {
        return rows != null && rows.size() == 1 ? rows.get(0) : null;
    }

    private static EventAttribution normalized(EventAttribution value) {
        return value == null ? UNKNOWN : value;
    }

    private static EventAttribution depositAttribution(EventAttribution archived, List<Evidence> history, boolean booked) {
        if (booked && (archived == null || archived.state() == AttributionState.UNKNOWN)) {
            return attribution(unique(history));
        }
        return normalized(archived);
    }

    private static EventAttribution attribution(Evidence row,
            ffdd.opsconsole.content.mapper.SupportPerformanceHistoryMapper.InitialQueue queue, Instant at) {
        if (row != null && !row.boundaryUncertain() && row.bindingId() == null && row.routeId() == null
                && queue != null && queue.contains(at)) {
            return new EventAttribution(AttributionState.UNASSIGNED, null, null);
        }
        return attribution(row);
    }

    private static EventAttribution attribution(Evidence row) {
        if (row == null || row.boundaryUncertain()) return UNKNOWN;
        if (row.bindingId() == null) {
            if (row.routeId() == null) return UNKNOWN;
            return new EventAttribution(AttributionState.UNASSIGNED, null, null);
        }
        if (row.qualificationId() == null || !"ENABLED".equals(row.qualificationState())) return UNKNOWN;
        if (row.membershipId() == null || (row.routeId() != null && !Objects.equals(row.routeGroupId(), row.groupId()))) {
            return new EventAttribution(AttributionState.UNKNOWN, row.agentId(), null);
        }
        return new EventAttribution(row.groupId() == null ? AttributionState.AGENT_WITHOUT_GROUP : AttributionState.ASSIGNED,
                row.agentId(), row.groupId());
    }

    private static BindingPeriod interval(EventAttribution assigned, Evidence row) {
        if (assigned.agentId() == null || assigned.state() == AttributionState.UNKNOWN || row == null
                || row.bindingFrom() == null || row.groupFrom() == null) return null;
        var from = row.bindingFrom().isAfter(row.groupFrom()) ? row.bindingFrom() : row.groupFrom();
        var to = row.bindingTo();
        if (to == null || row.groupTo() != null && row.groupTo().isBefore(to)) to = row.groupTo();
        return new BindingPeriod(from.toInstant(ZoneOffset.UTC), to == null ? null : to.toInstant(ZoneOffset.UTC));
    }

    private static BindingPeriod archivedInterval(EventAttribution assigned, List<Evidence> rows) {
        Evidence evidence = unique(rows);
        return assigned.equals(attribution(evidence)) ? interval(assigned, evidence) : null;
    }

    static List<MonthlySubtotal> byMonth(List<Month> months, List<Event> events) {
        var result = new ArrayList<MonthlySubtotal>();
        for (Month month : months) {
            var groups = events.stream().filter(event -> month.contains(event.effectiveAt()))
                    .collect(Collectors.groupingBy(event -> subtotalAttribution(event.attribution()), LinkedHashMap::new, Collectors.toList()));
            groups.forEach((attribution, rows) -> result.add(subtotal(month.month(), attribution, rows)));
        }
        return List.copyOf(result);
    }

    public static EventAttribution subtotalAttribution(EventAttribution attribution) {
        return attribution.state() == AttributionState.UNKNOWN ? UNKNOWN : attribution;
    }

    public static MonthlySubtotal subtotal(String month, EventAttribution attribution, List<Event> events) {
        Map<String, BigDecimal> inflows = new LinkedHashMap<>();
        Map<String, BigDecimal> corrections = new LinkedHashMap<>();
        Map<String, WithdrawalSubtotal> withdrawals = new LinkedHashMap<>();
        BigDecimal performance = BigDecimal.ZERO;
        for (Event event : events) {
            switch (event.kind()) {
                case INFLOW -> inflows.merge(event.channel(), event.deltaUsdt(), BigDecimal::add);
                case CORRECTION -> {
                    inflows.merge(event.channel(), event.deltaUsdt(), BigDecimal::add);
                    corrections.merge(event.channel(), event.deltaUsdt(), BigDecimal::add);
                }
                case WITHDRAWAL -> withdrawals.merge(event.channel(), new WithdrawalSubtotal(event.amountUsdt(),
                        event.feeUsdt(), event.receivedUsdt(), event.vnd()), SupportPerformanceAggregation::add);
                case WITHDRAWAL_REFERENCE, REFERENCE -> { }
            }
            performance = performance.add(event.deltaUsdt());
        }
        return new MonthlySubtotal(month, attribution, Map.copyOf(inflows), Map.copyOf(corrections),
                Map.copyOf(withdrawals), performance);
    }

    private static WithdrawalSubtotal add(WithdrawalSubtotal left, WithdrawalSubtotal right) {
        return new WithdrawalSubtotal(left.walletDebitedUsdt().add(right.walletDebitedUsdt()),
                addIfKnown(left.feeUsdt(), right.feeUsdt()), addIfKnown(left.receivedUsdt(), right.receivedUsdt()),
                addIfKnown(left.receivedVnd(), right.receivedVnd()));
    }

    private static BigDecimal addIfKnown(BigDecimal left, BigDecimal right) {
        return left == null || right == null ? null : left.add(right);
    }
}
