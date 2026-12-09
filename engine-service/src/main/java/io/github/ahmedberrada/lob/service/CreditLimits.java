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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Credit limits across the venue: a member's (RK-008) and its traders' (RK-014). What a member, or a trader of it, has
 * at stake in every instrument together, in currency, may not exceed its limit when a new order is checked. Each
 * instrument reports, on its own thread after every command, what each limited member and trader has at stake there
 * (open orders, parked stops and net position) and its prices; a new order reserves what it could add at those prices
 * before it is queued, against its member's limit and its trader's, both or neither, and gives the reservation back
 * once its instrument has reported. Orders on several instruments at once are so checked against each other, at the
 * prices of the moment; prices that move after the check can still take a member or trader over (RK-008). Thread-safe.
 *
 * <p>A member's account and its traders' accounts share one lock, the member's: a reservation on both is atomic
 * without an order of locks to keep, and members never wait on each other.
 */
final class CreditLimits {

    /** What a command set aside, given back once, when its outcome is known. */
    static final class Reservation {

        static final Reservation NONE = new Reservation(null, null, null, BigDecimal.ZERO);

        private final Member member;
        private final Account memberAccount;
        private final Account traderAccount;
        private final BigDecimal amount;
        private final AtomicBoolean released = new AtomicBoolean();

        private Reservation(Member member, Account memberAccount, Account traderAccount, BigDecimal amount) {
            this.member = member;
            this.memberAccount = memberAccount;
            this.traderAccount = traderAccount;
            this.amount = amount;
        }

        BigDecimal amount() {
            return amount;
        }
    }

    /** One limited member's or trader's account: its limit, what each instrument reported, and what is reserved. */
    private static final class Account {

        private final BigDecimal limit;
        private final Map<String, BigDecimal> reported = new HashMap<>();
        private BigDecimal reportedTotal = BigDecimal.ZERO;
        private BigDecimal reserved = BigDecimal.ZERO;

        Account(BigDecimal limit) {
            this.limit = limit;
        }

        boolean fits(BigDecimal amount) {
            return reportedTotal.add(reserved).add(amount).compareTo(limit) <= 0;
        }

        void report(String symbol, BigDecimal exposure) {
            BigDecimal before = reported.getOrDefault(symbol, BigDecimal.ZERO);
            reported.put(symbol, exposure);
            reportedTotal = reportedTotal.subtract(before).add(exposure);
        }

        BigDecimal exposure() {
            return reportedTotal.add(reserved);
        }
    }

    /**
     * A member with a limit of its own or a limited trader: its account, or null without a limit, and its limited
     * traders' accounts. Its monitor guards them all.
     */
    private static final class Member {

        private final Account account;
        private final Map<Long, Account> traders;

        Member(Account account, Map<Long, Account> traders) {
            this.account = account;
            this.traders = Map.copyOf(traders);
        }
    }

    /** An account instruments report to: whose it is, and where. */
    private record Reported(long memberId, long traderId, Member member, Account account) {
    }

    private final Map<Long, Member> members;
    /** Every account, in a fixed order: an instrument's reported values are kept by this index. */
    private final List<Reported> accounts;
    private final Map<String, InstrumentConfig> instruments;
    /** Each instrument's prices as of its last report: what an order is reckoned at. */
    private final Map<String, Prices> prices = new ConcurrentHashMap<>();
    /** What each instrument last reported for each account, read and written by that instrument's thread only. */
    private final Map<String, long[]> reportedTicks = new ConcurrentHashMap<>();

    /** An instrument's last trade price, best bid and best ask, in ticks; 0 for none. */
    private record Prices(long lastTrade, long bestBid, long bestAsk) {
    }

    /**
     * @param limits      each limited member's credit limit, in the instruments' currency (positive)
     * @param instruments the listed instruments, for their tick sizes
     */
    CreditLimits(Map<Long, BigDecimal> limits, Map<String, InstrumentConfig> instruments) {
        this(limits, Map.of(), instruments);
    }

    /**
     * @param limits       each limited member's credit limit, in the instruments' currency (positive)
     * @param traderLimits for each member, its limited traders' credit limits (positive, for traders other than 0)
     * @param instruments  the listed instruments, for their tick sizes
     */
    CreditLimits(Map<Long, BigDecimal> limits, Map<Long, Map<Long, BigDecimal>> traderLimits,
            Map<String, InstrumentConfig> instruments) {
        Map<Long, Member> members = new HashMap<>();
        List<Reported> accounts = new ArrayList<>();
        java.util.Set<Long> ids = new java.util.TreeSet<>(limits.keySet());
        ids.addAll(traderLimits.keySet());
        for (long memberId : ids) {
            Account account = null;
            if (limits.containsKey(memberId)) {
                account = new Account(positive(limits.get(memberId), "member " + memberId));
            }
            Map<Long, Account> traders = new HashMap<>();
            new java.util.TreeMap<>(traderLimits.getOrDefault(memberId, Map.of())).forEach((traderId, limit) -> {
                if (traderId <= 0) {
                    throw new IllegalArgumentException("a credit limit is for a trader other than 0, not "
                            + traderId + " of member " + memberId + " (RK-014)");
                }
                traders.put(traderId, new Account(positive(limit, "trader " + traderId + " of member " + memberId)));
            });
            if (account == null && traders.isEmpty()) {
                continue;
            }
            Member member = new Member(account, traders);
            members.put(memberId, member);
            if (account != null) {
                accounts.add(new Reported(memberId, 0, member, account));
            }
            new java.util.TreeMap<>(traders).forEach((traderId, trader) ->
                    accounts.add(new Reported(memberId, traderId, member, trader)));
        }
        this.members = Map.copyOf(members);
        this.accounts = List.copyOf(accounts);
        this.instruments = Map.copyOf(instruments);
    }

    private static BigDecimal positive(BigDecimal limit, String whose) {
        if (limit == null || limit.signum() <= 0) {
            throw new IllegalArgumentException("the credit limit of " + whose + " must be positive");
        }
        return limit;
    }

    boolean isEmpty() {
        return accounts.isEmpty();
    }

    /** Like {@link #reserve(String, Command, long, long)} for the member itself, trader 0. */
    Reservation reserve(String symbol, Command command, long memberId) {
        return reserve(symbol, command, memberId, 0);
    }

    /**
     * Sets aside what a new order could put at stake against its member's limit and its trader's, both or neither, or
     * refuses it. The member's limit is checked first (RK-008), then the trader's (RK-014).
     *
     * @throws RequestRefusedException {@code CREDIT_LIMIT} if it does not fit within either limit
     */
    Reservation reserve(String symbol, Command command, long memberId, long traderId) {
        Member member = members.get(memberId);
        if (member == null) {
            return Reservation.NONE;                         // neither the member nor any of its traders is limited
        }
        return reserve(symbol, command, member, member.account, traderId == 0 ? null : member.traders.get(traderId));
    }

    /** Whether a member has traders with a credit limit of their own (RK-014). */
    boolean hasLimitedTraders(long memberId) {
        Member member = members.get(memberId);
        return member != null && !member.traders.isEmpty();
    }

    /**
     * On the instrument's thread, for a replace by trader {@code 0} of an order of one of the member's traders: sets
     * aside what it could add against that trader's limit only, its member's having been reserved at ingress, or
     * refuses it (RK-014). Only the instrument knows the order's trader.
     *
     * @throws RequestRefusedException {@code CREDIT_LIMIT} if it does not fit within the trader's limit
     */
    Reservation reserveForTrader(String symbol, Command command, long memberId, long traderId) {
        Member member = members.get(memberId);
        Account traderAccount = member == null || traderId == 0 ? null : member.traders.get(traderId);
        return reserve(symbol, command, member, null, traderAccount);
    }

    private Reservation reserve(String symbol, Command command, Member member, Account memberAccount,
            Account traderAccount) {
        if (memberAccount == null && traderAccount == null) {
            return Reservation.NONE;
        }
        long ticks = notionalTicks(symbol, command);
        if (ticks == 0) {
            return Reservation.NONE;                         // not a command that adds exposure
        }
        BigDecimal amount = currency(symbol, ticks);
        synchronized (member) {
            if ((memberAccount != null && !memberAccount.fits(amount))
                    || (traderAccount != null && !traderAccount.fits(amount))) {
                throw new RequestRefusedException(Reason.CREDIT_LIMIT, symbol);
            }
            if (memberAccount != null) {
                memberAccount.reserved = memberAccount.reserved.add(amount);
            }
            if (traderAccount != null) {
                traderAccount.reserved = traderAccount.reserved.add(amount);
            }
        }
        return new Reservation(member, memberAccount, traderAccount, amount);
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

    /** Gives a reservation back to both its accounts; again, or for {@link Reservation#NONE}, does nothing. */
    void release(Reservation reservation) {
        if (reservation.member != null && reservation.released.compareAndSet(false, true)) {
            synchronized (reservation.member) {
                if (reservation.memberAccount != null) {
                    reservation.memberAccount.reserved = reservation.memberAccount.reserved.subtract(reservation.amount);
                }
                if (reservation.traderAccount != null) {
                    reservation.traderAccount.reserved = reservation.traderAccount.reserved.subtract(reservation.amount);
                }
            }
        }
    }

    /**
     * On the instrument's thread, after each command: what each limited member and trader now has at stake there.
     * Only what changed reaches the accounts.
     */
    void report(String symbol, JournaledEngine engine) {
        // The displayed best prices: hidden orders left out (PW-006), so that a refusal says nothing of them.
        Prices now = new Prices(engine.lastTradePriceTicks(), engine.book().displayedBestBid().orElse(0),
                engine.book().displayedBestAsk().orElse(0));
        if (!now.equals(prices.get(symbol))) {
            prices.put(symbol, now);
        }
        long[] reported = reportedTicks.computeIfAbsent(symbol, s -> {
            long[] none = new long[accounts.size()];
            Arrays.fill(none, -1);                           // never reported: an exposure is never negative
            return none;
        });
        for (int i = 0; i < reported.length; i++) {
            Reported account = accounts.get(i);
            long ticks = account.traderId == 0 ? engine.exposureTicks(account.memberId)
                    : engine.exposureTicks(account.memberId, account.traderId);
            if (reported[i] != ticks) {
                reported[i] = ticks;
                BigDecimal exposure = currency(symbol, ticks);
                synchronized (account.member) {
                    account.account.report(symbol, exposure);
                }
            }
        }
    }

    /** A member's exposure now, reservations included, or {@code null} if it has no limit of its own. */
    BigDecimal exposure(long memberId) {
        return exposure(memberId, 0);
    }

    /**
     * A trader's exposure now, reservations included, or {@code null} if it has no limit; for trader 0, the member's.
     */
    BigDecimal exposure(long memberId, long traderId) {
        Member member = members.get(memberId);
        Account account = member == null ? null : traderId == 0 ? member.account : member.traders.get(traderId);
        if (account == null) {
            return null;
        }
        synchronized (member) {
            return account.exposure();
        }
    }

    /**
     * What a command could put at stake, in ticks times lots, at the prices the instrument last reported, the best
     * bid and ask being the displayed ones, without hidden orders (PW-006): a refusal must not reveal one. A buy is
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
