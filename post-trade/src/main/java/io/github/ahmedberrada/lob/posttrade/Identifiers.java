package io.github.ahmedberrada.lob.posttrade;

import java.math.BigInteger;

/**
 * Checks the identifiers a transaction report carries (TR-002): a malformed one is refused, never sent on to the
 * regulator to be rejected there.
 */
final class Identifiers {

    private Identifiers() {
    }

    /**
     * An LEI (ISO 17442): 18 letters or digits and two check digits from 02 to 98 (ISO 7064 MOD 97-10), the whole a
     * multiple of 97 plus 1.
     */
    static boolean isLei(String value) {
        if (value == null || !value.matches("[0-9A-Z]{18}[0-9]{2}")) {
            return false;
        }
        int check = Integer.parseInt(value.substring(18));
        return check >= 2 && check <= 98
                && new BigInteger(digits(value)).mod(BigInteger.valueOf(97)).intValue() == 1;
    }

    /** An ISIN (ISO 6166): a country code, nine letters or digits and a Luhn check digit over their digits. */
    static boolean isIsin(String value) {
        if (value == null || !value.matches("[A-Z]{2}[0-9A-Z]{9}[0-9]")) {
            return false;
        }
        String digits = digits(value.substring(0, 11));
        int sum = 0;
        boolean twice = true;                      // from the right, the digit next to the check digit is doubled
        for (int i = digits.length() - 1; i >= 0; i--) {
            int digit = digits.charAt(i) - '0';
            if (twice) {
                digit *= 2;
                digit = digit > 9 ? digit - 9 : digit;
            }
            sum += digit;
            twice = !twice;
        }
        return (10 - sum % 10) % 10 == value.charAt(11) - '0';
    }

    /** A market identifier code (ISO 10383): four letters or digits. */
    static boolean isMic(String value) {
        return value != null && value.matches("[0-9A-Z]{4}");
    }

    /** A currency (ISO 4217): three letters. */
    static boolean isCurrency(String value) {
        return value != null && value.matches("[A-Z]{3}");
    }

    /** Letters as two digits each (A = 10 … Z = 35), digits as themselves. */
    private static String digits(String value) {
        StringBuilder digits = new StringBuilder();
        for (char c : value.toCharArray()) {
            digits.append(Character.isDigit(c) ? String.valueOf(c) : Integer.toString(c - 'A' + 10));
        }
        return digits.toString();
    }
}
