package ffdd.opsconsole.content.dto;

import ffdd.opsconsole.content.domain.SupportLeaderboard;
import ffdd.opsconsole.content.domain.SupportLeaderboard.Board;
import ffdd.opsconsole.content.domain.SupportLeaderboard.Scope;
import ffdd.opsconsole.content.domain.SupportPerformance;
import ffdd.opsconsole.shared.config.BusinessCalendar;
import ffdd.opsconsole.shared.exception.BizException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Raw public resource parameters; a legal query is not a grant of access. */
public record SupportLeaderboardQuery(String board, String month, String currency, String scope, String groupId,
                                     String keyword, String pageNum,
                                     String pageSize, String expectedVersion, DateRange range, boolean rangeContract,
                                     boolean includeFirstPaymentBreakdown) {
    public static final Set<String> PARAMETERS = Set.of("board","month","currency","scope","groupId","keyword",
        "pageNum","pageSize","expectedVersion");
    public static final String CONTRACT_PARAMETER = "leaderboardContract";
    public static final String RANGE_CONTRACT = "RANGE_V1";
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;

    public static SupportLeaderboardQuery fromParameters(Map<String,List<String>> parameters) {
        return fromParameters(parameters, false);
    }

    public static SupportLeaderboardQuery fromParameters(Map<String,List<String>> parameters, boolean performance) {
        Objects.requireNonNull(parameters);
        for (var e : parameters.entrySet()) {
            if (!(PARAMETERS.contains(e.getKey()) || performance
                    && Set.of(CONTRACT_PARAMETER, "from", "to", "includeFirstPaymentBreakdown").contains(e.getKey())) || e.getValue() == null
                    || e.getValue().size() != 1 || e.getValue().get(0) == null) throw invalid();
        }
        String breakdown = raw(parameters, "includeFirstPaymentBreakdown");
        if (breakdown != null && !"true".equals(breakdown) && !"false".equals(breakdown)) throw invalid();
        String contract = raw(parameters, CONTRACT_PARAMETER);
        if (contract != null && !RANGE_CONTRACT.equals(contract))
            throw new BizException(422, "SUPPORT_LEADERBOARD_CONTRACT_UNSUPPORTED");
        String from = raw(parameters, "from"), to = raw(parameters, "to");
        DateRange range = null;
        if (from != null || to != null) {
            if (contract == null) throw new BizException(422, "SUPPORT_LEADERBOARD_RANGE_CONTRACT_REQUIRED");
            if (raw(parameters, "month") != null) throw rangeInvalid();
            range = new DateRange(date(from), date(to));
            long days = ChronoUnit.DAYS.between(range.from(), range.to());
            if (days < 0) throw rangeInvalid();
            if (days >= 92) throw new BizException(422, "SUPPORT_LEADERBOARD_RANGE_TOO_LONG");
        }
        return new SupportLeaderboardQuery(raw(parameters,"board"),raw(parameters,"month"),raw(parameters,"currency"),
            raw(parameters,"scope"),raw(parameters,"groupId"),raw(parameters,"keyword"),
            raw(parameters,"pageNum"),raw(parameters,"pageSize"),raw(parameters,"expectedVersion"),range,contract != null,
                Boolean.parseBoolean(breakdown));
    }
    /** Policy and now are server supplied. Covered months are verified source availability, not a client assertion. */
    public Normalized normalize(Instant now, Set<YearMonth> serverCoveredMonths, Set<String> serverCurrencies,
                                String serverDefaultCurrency, Map<Scope,Set<Long>> serverAllowedScopes) {
        Objects.requireNonNull(now); Objects.requireNonNull(serverCoveredMonths); Objects.requireNonNull(serverCurrencies);
        Objects.requireNonNull(serverAllowedScopes);
        if (!serverCurrencies.contains(serverDefaultCurrency)) throw new IllegalArgumentException("Server currency policy required");
        Board b = enumeration(board, Board.class, Board.netContribution);
        if(b==Board.deposit || b==Board.purchase)b=Board.netContribution;
        Scope s = enumeration(scope, Scope.class, Scope.all);
        Set<Long> serverApprovedGroups = serverAllowedScopes.get(s);
        if (serverApprovedGroups == null || s != Scope.all && serverApprovedGroups.isEmpty())
            throw new BizException(403,"SUPPORT_LEADERBOARD_SCOPE_DENIED");
        if (s == Scope.all && !serverApprovedGroups.isEmpty() || s == Scope.ownGroup && serverApprovedGroups.size() != 1
                || serverApprovedGroups.stream().anyMatch(id -> id == null || id <= 0 || id > MAX_SAFE_INTEGER))
            throw new IllegalArgumentException("Server scope policy invalid");
        Long g = groupId == null ? null : number(groupId,0);
        if (g != null && (g < 1 || g > MAX_SAFE_INTEGER)) throw invalid();
        if (s == Scope.all && g != null) throw invalid();
        if (g != null && !serverApprovedGroups.contains(g)) throw new BizException(403,"SUPPORT_LEADERBOARD_SCOPE_DENIED");
        var calendar = BusinessCalendar.legacy();
        LocalDate today = calendar.dateAt(now);
        YearMonth current = YearMonth.from(today);
        YearMonth selected = null;
        if (range != null) {
            if (b == Board.customers) throw new BizException(422, "SUPPORT_LEADERBOARD_CUSTOMERS_RANGE_UNSUPPORTED");
            if (range.from().isBefore(calendar.dateAt(SupportPerformance.HISTORY_START)) || range.to().isAfter(today))
                throw new BizException(422, "SUPPORT_LEADERBOARD_RANGE_OUT_OF_BOUNDS");
        }
        else if (b == Board.customers) { if (month != null) throw invalid(); }
        else {
            if (month == null) selected = current;
            else {
                if (!month.matches("[1-9][0-9]{3}-(0[1-9]|1[0-2])")) throw invalid();
                try { selected = YearMonth.parse(month); } catch (DateTimeException ex) { throw invalid(); }
            }
            if (selected.isAfter(current) || !serverCoveredMonths.contains(selected))
                throw new BizException(422,"SUPPORT_LEADERBOARD_MONTH_UNAVAILABLE");
        }
        String unit = currency == null ? serverDefaultCurrency : currency;
        if (!unit.matches("[A-Z][A-Z0-9]{1,15}") || !serverCurrencies.contains(unit))
            throw new BizException(422,"SUPPORT_LEADERBOARD_CURRENCY_INVALID");
        if (keyword != null && (keyword.length() > 200 || keyword.codePoints().anyMatch(Character::isISOControl))) throw invalid();
        long page = number(pageNum,1), size = number(pageSize,20);
        if (page < 1 || page > MAX_SAFE_INTEGER || size < 1 || size > 100 || page > Long.MAX_VALUE / size) throw invalid();
        if (expectedVersion != null && !SupportLeaderboard.validVersion(expectedVersion)) throw invalid();
        if (page > 1 && expectedVersion == null) throw new BizException(422,"SUPPORT_LEADERBOARD_VERSION_REQUIRED");
        return new Normalized(b,selected,b == Board.customers ? current : selected,unit,s,g,
            keyword == null || keyword.isBlank() ? null : keyword.strip(),page,(int)size,expectedVersion,range,rangeContract,includeFirstPaymentBreakdown);
    }
    public record Normalized(Board board, YearMonth rankMonth, YearMonth referenceMonth, String currency,
                             Scope scope, Long groupId, String keyword, long pageNum, int pageSize, String expectedVersion,
                             DateRange range, boolean rangeContract, boolean includeFirstPaymentBreakdown) { }
    public record DateRange(LocalDate from, LocalDate to) { }

    private static LocalDate date(String value) {
        if (value == null || !value.matches("[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}")) throw rangeInvalid();
        try { return LocalDate.parse(value); } catch (DateTimeException ex) { throw rangeInvalid(); }
    }

    private static BizException rangeInvalid() { return new BizException(422,"SUPPORT_LEADERBOARD_RANGE_INVALID"); }
    private static String raw(Map<String,List<String>> p,String name) {return p.containsKey(name) ? p.get(name).get(0) : null;}
    private static long number(String raw,long fallback) {
        if (raw == null) return fallback;
        if (!raw.matches("[0-9]+")) throw invalid();
        try { return Long.parseLong(raw); } catch (NumberFormatException ex) { throw invalid(); }
    }
    private static <E extends Enum<E>> E enumeration(String raw,Class<E> type,E fallback) {
        if (raw == null) return fallback;
        try { return Enum.valueOf(type,raw); } catch (IllegalArgumentException ex) { throw invalid(); }
    }
    private static BizException invalid() { return new BizException(422,"SUPPORT_LEADERBOARD_QUERY_INVALID"); }
}
