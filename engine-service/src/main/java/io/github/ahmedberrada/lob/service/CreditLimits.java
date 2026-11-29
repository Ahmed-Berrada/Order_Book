package io.github.ahmedberrada.lob.service;

import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MarketOrder;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.StopOrder;
import io.github.ahmedberrada.lob.journal.JournaledEngine;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A member's credit limit across the venue (RK-008): what it has at stake in every instrument together, in currency,
 * may not exceed its limit when a new order is checked. Each instrument reports, on its own thread after every
 * command, what each limited member has at stake there (its open orders, parked stops and net position) and its
 * prices; a new order reserves what it could add at those prices before it is queued, and gives the reservation back
 * once its instrument has reported. Orders on several instruments at once are so checked against each other, at the
 * prices of the moment; prices that move after the check can still take a member over (RK-008). Thread-safe.
 */
final class CreditLimits {

    /** What a command set aside, given back once, when its outcome is known. */
    static final class Reservation {

        static final Reservation NONE = new Reservation(0, BigDecimal.ZERO);

        private final long memberId;
        private final BigDecimal amount;
        private final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();

        Reservation(long memberId, BigDecimal amount) {
            this.memberId = memberId;
            this.amount = amount;
        }

        BigDecimal amount() {
            return amount;
        }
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
    /** Each instrument's prices as of its last report: what an order is reckoned at. */
    private final Map<String, Prices> prices = new ConcurrentHashMap<>();
    /** What each instrument last reported for each member, read and written by that instrument's thread only. */
    private final Map<String, Map<Long, Long>> reportedTicks = new ConcurrentHashMap<>();

    /** An instrument's last trade price, best bid and best ask, in ticks; 0 for none. */
    private record Prices(long lastTrade, long bestBid, long bestAsk) {
    }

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

    /**
     * Whether a command's outcome is known, so that its reservation may go: it was processed (and its instrument has
     * reported), or refused before it was. An unknown outcome, a failed write, keeps it: the command may be in the
     * journal, and its instrument has halted and reports no more.
     */
    static boolean knownOutcome(Throwable failure) {
        Throwable cause = failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null
                ? failure.getCause() : failure;
        return cause == null || cause instanceof RequestRefusedException;
    }

    /** Gives a reservation back; again, or for {@link Reservation#NONE}, does nothing. */
    void release(Reservation reservation) {
        if (reservation.amount.signum() != 0 && reservation.released.compareAndSet(false, true)) {
            accounts.get(reservation.memberId).release(reservation.amount);
        }
    }

    /**
     * On the instrument's thread, after each command: what each limited member now has at stake there. Only what
     * changed reaches the members' accounts.
     */
    void report(String symbol, JournaledEngine engine) {
        Prices now = new Prices(engine.lastTradePriceTicks(), engine.book().bestBid().orElse(0),
                engine.book().bestAsk().orElse(0));
        if (!now.equals(prices.get(symbol))) {
            prices.put(symbol, now);
        }
        Map<Long, Long> reported = reportedTicks.computeIfAbsent(symbol, s -> new HashMap<>());
        accounts.forEach((member, account) -> {
            long ticks = engine.exposureTicks(member);
            Long before = reported.put(member, ticks);
            if (before == null || before != ticks) {
                account.report(symbol, currency(symbol, ticks));
            }
        });
    }

    /** A member's exposure now, reservations included, or {@code null} if it has no limit. */
    BigDecimal exposure(long memberId) {
        Account account = accounts.get(memberId);
        return account == null ? null : account.exposure();
    }

    /**
     * What a command could put at stake, in ticks times lots, at the prices the instrument last reported. A buy is
     * reckoned at its price: it trades at that or lower. A sell is reckoned at its price or the best bid if higher:
     * it trades at the bids, and its position then counts at the trade price. A replace, whose side the service does
     * not know, is reckoned as a sell. A stop counts at its limit or its stop price, whichever is higher. A market
     * order counts at the best opposite price or the last trade price, whichever is higher, or before either the
     * instrument's highest price. A cancel or a mass cancel adds nothing.
     */
    private long notionalTicks(String symbol, Command command) {
        Prices at = prices.getOrDefault(symbol, new Prices(0, 0, 0));
        return switch (command) {
            case LimitOrder order -> times(order.side() == Side.BUY ? order.priceTicks()
                    : Math.max(order.priceTicks(), at.bestBid()), order.quantity());
            case ReplaceOrder replace -> times(Math.max(replace.priceTicks(), at.bestBid()), replace.quantity());
            case StopOrder stop -> times(Math.max(stop.limitPriceTicks(), stop.stopPriceTicks()), stop.quantity());
            case MarketOrder market -> {
                long price = Math.max(at.lastTrade(), market.side() == Side.BUY ? at.bestAsk() : at.bestBid());
                yield times(price != 0 ? price : instruments.get(symbol).instrument().maxPriceTicks(),
                        market.quantity());
            }
            default -> 0;
        };
    }

    /** Saturating; 0 for a price or quantity that is not positive, which the engine rejects. */
    private static long times(long priceTicks, long quantity) {
        if (priceTicks <= 0 || quantity <= 0) {
            return 0;
        }
        try {
            return Math.multiplyExact(priceTicks, quantity);
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    private BigDecimal currency(String symbol, long ticks) {
        return instruments.get(symbol).tickSize().multiply(BigDecimal.valueOf(ticks));
    }
}
