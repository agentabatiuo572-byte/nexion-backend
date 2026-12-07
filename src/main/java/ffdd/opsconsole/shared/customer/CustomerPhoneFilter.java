package ffdd.opsconsole.shared.customer;

import ffdd.opsconsole.shared.exception.BizException;
import java.util.regex.Pattern;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

public record CustomerPhoneFilter(Long id, String digits, boolean keyword, String legacyName) {
    public static final String PERMISSION = "user_phone_full_read";
    private static final String ATTRIBUTE = CustomerPhoneFilter.class.getName();
    private static final Pattern USER_NO = Pattern.compile("[Uu][0-9]+");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+");
    private static final Pattern PHONE = Pattern.compile("[+0-9 -]+");

    public static boolean canReadFull() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.isAuthenticated()
                && authentication.getAuthorities().stream().anyMatch(a -> PERMISSION.equals(a.getAuthority()));
    }

    public static CustomerPhoneFilter current() {
        var request = RequestContextHolder.getRequestAttributes();
        return request == null ? null
                : (CustomerPhoneFilter) request.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
    }

    public static void bindKeyword(String keyword) {
        bind(keyword, true);
    }

    static void bind(String input, boolean legacyKeyword) {
        if (input == null || input.isBlank()) return;
        String value = input.strip();
        boolean full = canReadFull();
        boolean userNo = USER_NO.matcher(value).matches();
        boolean numeric = NUMBER.matcher(value).matches();
        boolean phone = PHONE.matcher(value).matches() && value.chars().anyMatch(Character::isDigit);
        if (legacyKeyword && !userNo && !(full && phone)) return;
        if (value.length() > 32 || !(userNo || numeric || phone)) throw invalid();

        CustomerPhoneFilter filter;
        if (userNo || numeric) {
            filter = new CustomerPhoneFilter(exactId(userNo ? value.substring(1) : value),
                    !userNo && full && value.length() >= 4 && value.length() <= 15 ? value : null,
                    legacyKeyword, legacyKeyword && numeric ? value : null);
        } else {
            String digits = value.replaceAll("[+ -]", "");
            if (digits.length() < 4 || digits.length() > 15) throw invalid();
            filter = new CustomerPhoneFilter(null, full ? digits : null, legacyKeyword, null);
        }
        var request = RequestContextHolder.getRequestAttributes();
        if (request != null) request.setAttribute(ATTRIBUTE, filter, RequestAttributes.SCOPE_REQUEST);
    }

    private static Long exactId(String value) {
        try {
            return Long.valueOf(value.replaceFirst("^0+(?!$)", ""));
        } catch (NumberFormatException ignored) {
            // A syntactically valid code outside the database ID range matches no account.
            return null;
        }
    }

    private static BizException invalid() {
        return new BizException(400, "CUSTOMER_FILTER_INVALID");
    }
}
