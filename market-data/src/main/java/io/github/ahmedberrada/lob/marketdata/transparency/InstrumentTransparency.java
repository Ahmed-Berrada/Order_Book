package io.github.ahmedberrada.lob.marketdata.transparency;

import java.util.Objects;

/**
 * What the venue publishes an instrument's trades with (TT-001, TT-004).
 *
 * @param symbol       the listed instrument
 * @param isin         its ISIN (ISO 6166), check digit checked; {@code null} if the venue has none, and the symbol
 *                     identifies the instrument instead, which RTS 1 does not accept (TT-001)
 * @param currency     the currency of its prices (ISO 4217: three capital letters)
 * @param largeInScale its large-in-scale thresholds, in that currency
 */
public record InstrumentTransparency(String symbol, String isin, String currency, LargeInScale largeInScale) {

    /** The currency of an instrument for which nothing is configured. */
    public static final String DEFAULT_CURRENCY = "EUR";

    public InstrumentTransparency {
        Objects.requireNonNull(symbol, "symbol");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(largeInScale, "largeInScale");
        if (isin != null && !isIsin(isin)) {
            throw new IllegalArgumentException("not an ISIN (ISO 6166, with its check digit): " + isin + " for "
                    + symbol);
        }
        if (!currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("not a currency (ISO 4217): " + currency + " for " + symbol);
        }
    }

    /** An instrument for which nothing is configured: no ISIN, the default currency, every trade at once. */
    public static InstrumentTransparency unconfigured(String symbol) {
        return new InstrumentTransparency(symbol, null, DEFAULT_CURRENCY, LargeInScale.NONE);
    }

    /** An ISIN: a country code, nine letters or digits and a Luhn check digit over their digits (ISO 6166). */
    static boolean isIsin(String value) {
        if (!value.matches("[A-Z]{2}[0-9A-Z]{9}[0-9]")) {
            return false;
        }
        StringBuilder digits = new StringBuilder();
        for (char c : value.substring(0, 11).toCharArray()) {
            digits.append(Character.digit(c, 36));
        }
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
}
