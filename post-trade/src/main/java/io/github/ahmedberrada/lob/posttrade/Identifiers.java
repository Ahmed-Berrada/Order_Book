package io.github.ahmedberrada.lob.posttrade;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Set;

/**
 * Checks the identifiers a transaction report carries (TR-002, TR-005): a malformed one is refused, never sent on to
 * the regulator to be rejected there.
 */
final class Identifiers {

    private static final Set<String> COUNTRIES = Set.of(Locale.getISOCountries());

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

    /** A country (ISO 3166-1 alpha-2), as the JDK knows them: two capital letters naming an assigned country. */
    static boolean isCountry(String value) {
        return value != null && value.matches("[A-Z]{2}") && COUNTRIES.contains(value);
    }

    /**
     * A {@code CONCAT} code (RTS 22 art. 6(4)): the person's nationality ({@link #isCountry}), birth date
     * {@code YYYYMMDD}, then the first five letters of the first name and of the surname, each padded at its end
     * with {@code #} if shorter; 20 characters. Capital letters only: the person's member removes prefixes, accents
     * and punctuation before giving it (TR-005).
     */
    static boolean isConcat(String value) {
        if (value == null || !value.matches("[A-Z]{2}[0-9]{8}[A-Z#]{10}") || !isCountry(value.substring(0, 2))
                || !value.substring(10, 15).matches("[A-Z]+#*") || !value.substring(15).matches("[A-Z]+#*")) {
            return false;
        }
        try {
            LocalDate.parse(value.substring(2, 10), DateTimeFormatter.BASIC_ISO_DATE);       // strict: a real date
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * A national identifier ({@code NIDN}) or passport number ({@code CCPT}) of a person (RTS 22 art. 6): capital
     * letters and digits, 1 to 35 (TR-005).
     */
    static boolean isNationalId(String value) {
        return value != null && value.matches("[A-Z0-9]{1,35}");
    }

    /** An algorithm's code (RTS 22 fields 57 and 59): capital letters and digits, 1 to 50 (TR-005). */
    static boolean isAlgo(String value) {
        return value != null && value.matches("[A-Z0-9]{1,50}");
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
