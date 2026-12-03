package io.github.ahmedberrada.lob.marketdata.transparency;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * An instrument's large-in-scale thresholds (RTS 1 art. 15, Annex II Table 4): from each minimum value of a trade, in
 * the instrument's currency, the deferral it may have (TT-004). The thresholds are those of the instrument's band of
 * average daily turnover, as the operator configures them: the venue does not compute the turnover.
 *
 * @param tiers lowest threshold first; the thresholds strictly increasing, and the deferrals with them; empty for an
 *              instrument whose trades are all published at once
 */
public record LargeInScale(List<Tier> tiers) {

    /** No deferral: every trade is published at once. */
    public static final LargeInScale NONE = new LargeInScale(List.of());

    /**
     * A trade worth at least {@code minimumValue} (price times quantity) may be deferred by {@code deferral}.
     *
     * @param minimumValue the minimum qualifying size, positive
     */
    public record Tier(BigDecimal minimumValue, Deferral deferral) {
        public Tier {
            Objects.requireNonNull(minimumValue, "minimumValue");
            Objects.requireNonNull(deferral, "deferral");
            if (minimumValue.signum() <= 0) {
                throw new IllegalArgumentException("a large-in-scale threshold must be positive: " + minimumValue);
            }
        }
    }

    public LargeInScale {
        Objects.requireNonNull(tiers, "tiers");
        tiers = List.copyOf(tiers);
        for (int i = 1; i < tiers.size(); i++) {
            Tier lower = tiers.get(i - 1);
            Tier higher = tiers.get(i);
            if (higher.minimumValue().compareTo(lower.minimumValue()) <= 0) {
                throw new IllegalArgumentException("large-in-scale thresholds must increase: "
                        + lower.minimumValue().toPlainString() + " then " + higher.minimumValue().toPlainString());
            }
            if (higher.deferral().compareTo(lower.deferral()) <= 0) {
                throw new IllegalArgumentException("a higher large-in-scale threshold must defer longer: "
                        + lower.deferral() + " then " + higher.deferral());
            }
        }
    }

    /** Tiers from {@code minimum:deferral} pairs, e.g. {@code 400000:MINUTES_60,800000:MINUTES_120}. */
    public static LargeInScale parse(String text) {
        List<Tier> tiers = new ArrayList<>();
        for (String pair : text.split(",")) {
            String[] parts = pair.trim().split(":");
            if (parts.length != 2) {
                throw new IllegalArgumentException("a large-in-scale tier is <minimum>:<deferral>: " + pair.trim());
            }
            try {
                tiers.add(new Tier(new BigDecimal(parts[0].trim()), Deferral.valueOf(parts[1].trim())));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("not a large-in-scale threshold: " + parts[0].trim(), e);
            }
        }
        return new LargeInScale(tiers);
    }

    /**
     * The deferral a trade of this value may have: the longest of the thresholds it reaches, or empty if it is
     * below them all (TT-004). A value equal to a threshold reaches it.
     */
    public Optional<Deferral> deferral(BigDecimal value) {
        for (int i = tiers.size() - 1; i >= 0; i--) {
            if (value.compareTo(tiers.get(i).minimumValue()) >= 0) {
                return Optional.of(tiers.get(i).deferral());
            }
        }
        return Optional.empty();
    }
}
