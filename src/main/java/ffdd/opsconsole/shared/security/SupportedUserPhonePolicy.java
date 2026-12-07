package ffdd.opsconsole.shared.security;

import java.util.Set;

/** One server-owned allowlist and national-number policy for NexGrid user identities. */
public final class SupportedUserPhonePolicy {
    private static final Set<String> SUPPORTED_COUNTRY_CODES = Set.of("84", "86");
    private static final String VIETNAM_MOBILE_LEADING_DIGITS = "35789";
    private static final int VIETNAM_MOBILE_SEGMENT_SIZE = 100_000_000;

    private SupportedUserPhonePolicy() {
    }

    public static boolean isSupportedCountryCode(String countryCode) {
        return SUPPORTED_COUNTRY_CODES.contains(normalizeCountryCode(countryCode));
    }

    public static boolean isSupportedDestination(String countryCode, String phone) {
        try {
            toE164Digits(countryCode, phone);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    public static String toE164Digits(String countryCode, String phone) {
        String country = normalizeCountryCode(countryCode);
        String subscriber = phone == null ? "" : phone.trim();
        if (!SUPPORTED_COUNTRY_CODES.contains(country) || !subscriber.matches("[0-9]{6,15}")) {
            throw invalidDestination();
        }
        subscriber = normalizeSupportedNationalNumber(country, subscriber);
        String destination = country + subscriber;
        if (!destination.matches("[1-9][0-9]{7,14}")) throw invalidDestination();
        return destination;
    }

    /** Returns the next supported Vietnamese national number, or zero at the end of the pool. */
    public static int nextVietnamMobileNumber(int after) {
        for (int i = 0; i < VIETNAM_MOBILE_LEADING_DIGITS.length(); i++) {
            int start = (VIETNAM_MOBILE_LEADING_DIGITS.charAt(i) - '0') * VIETNAM_MOBILE_SEGMENT_SIZE;
            if (after < start) return start;
            if (after < start + VIETNAM_MOBILE_SEGMENT_SIZE - 1) return after + 1;
        }
        return 0;
    }

    public static int lastNumberInVietnamMobileSegment(int number) {
        return (number / VIETNAM_MOBILE_SEGMENT_SIZE + 1) * VIETNAM_MOBILE_SEGMENT_SIZE - 1;
    }

    public static String displayNumber(String countryCode, String phone) {
        try {
            String country = normalizeCountryCode(countryCode);
            String destination = toE164Digits(country, phone);
            return "+" + country + " " + destination.substring(country.length());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String normalizeCountryCode(String countryCode) {
        String country = countryCode == null ? "" : countryCode.trim().replace(" ", "");
        return country.startsWith("+") ? country.substring(1) : country;
    }

    private static String normalizeSupportedNationalNumber(String country, String subscriber) {
        String normalized = country.equals("84") && subscriber.startsWith("0")
                ? subscriber.substring(1) : subscriber;
        String pattern = switch (country) {
            case "84" -> "[" + VIETNAM_MOBILE_LEADING_DIGITS + "][0-9]{8}";
            case "86" -> "1[3-9][0-9]{9}";
            default -> throw invalidDestination();
        };
        if (!normalized.matches(pattern)) throw invalidDestination();
        return normalized;
    }

    private static IllegalArgumentException invalidDestination() {
        return new IllegalArgumentException("OTP_PHONE_DESTINATION_INVALID");
    }
}
