package io.github.ahmedberrada.lob.service;

import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MarketOrder;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.StopOrder;
import io.github.ahmedberrada.lob.journal.JournaledEngine;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A member's credit limit across the venue (RK-008): what it has at stake in every instrument together, in currency,
 * may not exceed its limit. Each instrument reports, on its own thread after every command, what each limited member
 * has at stake there (its open orders, parked stops and net position, RK-008); a new order reserves its own notional
 * before it is queued, and gives the reservation back once its instrument has reported. Orders on several
 * instruments at once can so never take a member over its limit together: at worst one is refused that a moment
 * later would have fitted. Thread-safe.
 */
final class CreditLimits {

    /** What a command set aside, given back when its outcome is known. */
    record Reservation(long memberId, BigDecimal amount) {

        static final Reservation NONE = new Reservation(0, BigDecimal.ZERO);
    }

    /** One member's account: its limit, what each instrument reported, and what is reserved. */
    private static final class Account {

        private final BigDecimal limit;
        private final Map<String, BigDecimal> reported = new HashMap<>();
        private BigDecimal reportedTotal = BigDecimal.ZERO;
        private BigDecimal reserved = BigDecimal.ZERO;

        Account(BigDecimal limit) {
            this.limit = limit;
        }

        synchronized boolean reserve(BigDecimal amount) {
            if (reportedTotal.add(reserved).add(amount).compareTo(limit) > 0) {
                return false;
            }
            reserved = reserved.add(amount);
            return true;
        }

        synchronized void release(BigDecimal amount) {
            reserved = reserved.subtract(amount);
        }

        synchronized void report(String symbol, BigDecimal exposure) {
            BigDecimal before = reported.getOrDefault(symbol, BigDecimal.ZERO);
            reported.put(symbol, exposure);
            reportedTotal = reportedTotal.subtract(before).add(exposure);
        }

        synchronized BigDecimal exposure() {
            return reportedTotal.add(reserved);
        }
    }

    private final Map<Long, Account> accounts;
    private final Map<String, InstrumentConfig> instruments;
    private final Map<String, Long> lastTradeTicks = new ConcurrentHashMap<>();

    /**
     * @param limits      each limited member's credit limit, in the instruments' currency (positive)
     * @param instruments the listed instruments, for their tick sizes
     */
    CreditLimits(Map<Long, BigDecimal> limits, Map<String, InstrumentConfig> instruments) {
        Map<Long, Account> accounts = new HashMap<>();
        limits.forEach((member, limit) -> {
            if (limit == null || limit.signum() <= 0) {
                throw new IllegalArgumentException("the credit limit of member " + member + " must be positive");
            }
            accounts.put(member, new Account(limit));
        });
        this.accounts = Map.copyOf(accounts);
        this.instruments = Map.copyOf(instruments);
    }

    boolean isEmpty() {
        return accounts.isEmpty();
    }

    /**
     * Sets aside what a new order of a limited member could put at stake, or refuses it.
     *
     * @throws RequestRefusedException {@code CREDIT_LIMIT} if it does not fit within the member's limit
     */
    Reservation reserve(String symbol, Command command, long memberId) {
        Account account = accounts.get(memberId);
        long ticks = account == null ? 0 : notionalTicks(symbol, command);
        if (ticks == 0) {
            return Reservation.NONE;                         // no limit, or not a command that adds exposure
        }
        BigDecimal amount = currency(symbol, ticks);
        if (!account.reserve(amount)) {
            throw new RequestRefusedException(Reason.CREDIT_LIMIT, symbol);
        }
        return new Reservation(memberId, amount);
    }

    void release(Reservation reservation) {
        if (reservation.amount().signum() != 0) {
            accounts.get(reservation.memberId()).release(reservation.amount());
        }
    }

    /** On the instrument's thread, after each command: what each limited member now has at stake there. */
    void report(String symbol, JournaledEngine engine) {
        lastTradeTicks.put(symbol, engine.lastTradePriceTicks());
        accounts.forEach((member, account) -> account.report(symbol, currency(symbol, engine.exposureTicks(member))));
    }

    /** A member's exposure now, reservations included, or {@code null} if it has no limit. */
    BigDecimal exposure(long memberId) {
        Account account = accounts.get(memberId);
        return account == null ? null : account.exposure();
    }

    /**
     * The most a command could put at stake, in ticks times lots: a limit order or a replace at its price, a stop at
     * its limit or else its stop price, a market order at the last trade price, or before any trade the instrument's
     * highest price; 0 for a command that adds none (a cancel, a mass cancel).
     */
    private long notionalTicks(String symbol, Command command) {
        return switch (command) {
            case LimitOrder order -> times(order.priceTicks(), order.quantity());
            case ReplaceOrder replace -> times(replace.priceTicks(), replace.quantity());
            case StopOrder stop -> times(stop.limitPriceTicks() != 0 ? stop.limitPriceTicks() : stop.stopPriceTicks(),
                    stop.quantity());
            case MarketOrder market -> {
                long last = lastTradeTicks.getOrDefault(symbol, 0L);
                yield times(last != 0 ? last : instruments.get(symbol).instrument().maxPriceTicks(), market.quantity());
            }
            default -> 0;
        };
    }

    /** Saturating; 0 for a price or quantity that is not positive, which the engine rejects. */
    private static long times(long priceTicks, long quantity) {
        if (priceTicks <= 0 || quantity <= 0) {
            return 0;
        }
        long product = priceTicks * quantity;
        return Math.multiplyHigh(priceTicks, quantity) != 0 || product < 0 ? Long.MAX_VALUE : product;
    }

    private BigDecimal currency(String symbol, long ticks) {
        return instruments.get(symbol).tickSize().multiply(BigDecimal.valueOf(ticks));
    }
}
