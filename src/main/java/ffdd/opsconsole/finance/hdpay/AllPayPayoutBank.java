package ffdd.opsconsole.finance.hdpay;

import ffdd.opsconsole.shared.exception.BizException;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

public record AllPayPayoutBank(String code, String name) {
    public static final List<AllPayPayoutBank> OPTIONS = List.of(
        new AllPayPayoutBank("VCB", "Vietcombank"),
        new AllPayPayoutBank("CTG", "VietinBank"),
        new AllPayPayoutBank("BIDV", "BIDV"),
        new AllPayPayoutBank("AGR", "Agribank"),
        new AllPayPayoutBank("TCB", "Techcombank"),
        new AllPayPayoutBank("MB", "MB Bank"),
        new AllPayPayoutBank("ACB", "ACB"),
        new AllPayPayoutBank("VPB", "VPBank"),
        new AllPayPayoutBank("STB", "Sacombank"),
        new AllPayPayoutBank("TPB", "TPBank"),
        new AllPayPayoutBank("HDB", "HDBank"),
        new AllPayPayoutBank("VIB", "VIB"),
        new AllPayPayoutBank("SHB", "SHB"),
        new AllPayPayoutBank("MSB", "MSB"),
        new AllPayPayoutBank("SEAB", "SeABank"),
        new AllPayPayoutBank("OCB", "OCB"),
        new AllPayPayoutBank("EIB", "Eximbank"),
        new AllPayPayoutBank("LVB", "LPBank"),
        new AllPayPayoutBank("NAB", "Nam A Bank"),
        new AllPayPayoutBank("BAB", "Bac A Bank"),
        new AllPayPayoutBank("ABB", "ABBANK"),
        new AllPayPayoutBank("VCAPB", "BVBank"),
        new AllPayPayoutBank("NCB", "NCB"),
        new AllPayPayoutBank("KLB", "KienlongBank"),
        new AllPayPayoutBank("VAB", "VietABank"),
        new AllPayPayoutBank("VIETB", "Vietbank"),
        new AllPayPayoutBank("PGB", "PGBank"),
        new AllPayPayoutBank("SGB", "Saigonbank"),
        new AllPayPayoutBank("SCB", "SCB"),
        new AllPayPayoutBank("BVB", "BaoViet Bank"),
        new AllPayPayoutBank("GPB", "GP Bank"),
        new AllPayPayoutBank("OJB", "OceanBank"),
        new AllPayPayoutBank("DAB", "DongA Bank"),
        new AllPayPayoutBank("YOLO", "VPDirect"),
        new AllPayPayoutBank("SHBVN", "Shinhan Bank"),
        new AllPayPayoutBank("WOO", "Woori Bank"),
        new AllPayPayoutBank("UOB", "UOB"),
        new AllPayPayoutBank("HLB", "Hong Leong Bank"),
        new AllPayPayoutBank("CIMB", "CIMB"),
        new AllPayPayoutBank("PBVN", "Public Bank"),
        new AllPayPayoutBank("IVB", "Indovina Bank"),
        new AllPayPayoutBank("VRB", "VRB")
    );
    private static final Map<String, AllPayPayoutBank> BY_CODE = OPTIONS.stream()
            .collect(Collectors.toUnmodifiableMap(AllPayPayoutBank::code, Function.identity()));

    public static boolean supported(String code) {
        return code != null && BY_CODE.containsKey(code);
    }

    /** Codes accepted for existing bindings before the AllPay catalog was available. */
    public static String fromStoredCode(String code) {
        return switch (code == null ? "" : code) {
            case "VTB" -> "CTG";
            case "AGB" -> "AGR";
            case "SACB" -> "STB";
            default -> code;
        };
    }

    public static String nameOf(String code) {
        return supported(code) ? BY_CODE.get(code).name() : null;
    }

    public static String requireCode(String code) {
        if (!supported(code)) throw new BizException(422, "BANK_CODE_INVALID");
        return code;
    }

    public static String normalizeHolder(String raw) {
        if (raw == null) return "";
        return Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replace('đ', 'd').replace('Đ', 'D')
                .toUpperCase(Locale.ROOT).replaceAll("(?U)\\s+", " ").strip();
    }

    public static boolean validHolder(String holder) {
        return holder.matches("[A-Z ]{2,100}");
    }
}
