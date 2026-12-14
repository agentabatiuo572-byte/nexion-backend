package ffdd.opsconsole.growth.gift;

import ffdd.opsconsole.finance.application.FinanceSensitiveDataCipher;
import ffdd.opsconsole.shared.exception.BizException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class GiftCodes {
    private static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    private final SecureRandom random = new SecureRandom();
    private final FinanceSensitiveDataCipher cipher;

    record Generated(byte[] digest, String encrypted, String masked) {}

    Generated issue(long batch, long serial) {
        StringBuilder value = new StringBuilder(24);
        for (int i = 0; i < 24; i++) value.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        String code = value.toString();
        return new Generated(digest(code), cipher.encrypt(code, context(batch, serial)),
                code.substring(0, 4) + "****************" + code.substring(20));
    }

    String reveal(long batch, long serial, String encrypted) {
        if (encrypted == null || !encrypted.startsWith("v2:"))
            throw new BizException(503, "GIFT_CODE_CIPHERTEXT_INVALID");
        return cipher.decrypt(encrypted, context(batch, serial));
    }

    private String context(long batch, long serial) {
        return "gift-code:" + batch + ":" + serial;
    }

    static byte[] lookup(String raw) {
        if (raw == null) return null;
        String compact = raw.replaceAll("(?U)[\\s-]", "");
        if (!compact.matches("[A-Za-z0-9]{24}")) return null;
        String code = compact.toUpperCase(Locale.ROOT);
        return code.chars().allMatch(c -> ALPHABET.indexOf(c) >= 0) ? digest(code) : null;
    }

    static byte[] request(String key) {
        if (key == null || key.isBlank() || key.length() > 128)
            throw new BizException(422, "GIFT_CODE_REQUEST_KEY_INVALID");
        return digest(key);
    }

    static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }
}
