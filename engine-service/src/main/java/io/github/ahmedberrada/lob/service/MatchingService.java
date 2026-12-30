package io.github.ahmedberrada.lob.service;

import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.TradingPhase;
import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.JournaledEngine;
import io.github.ahmedberrada.lob.journal.RecoveryReport;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Entry point to the matching engines of all listed instruments (ADR-0004). Thread-safe: any thread
 * may call it. Each command is routed to the single writer thread of its instrument.
 *
 * <p>Every method returns a future and never blocks. Refusals (OE-001, OE-005 to OE-007) complete the
 * future exceptionally with a {@link RequestRefusedException}.
 */
public final class MatchingService implements AutoCloseable {

    private final Map<String, InstrumentConfig> instruments;
    private final Map<String, SymbolWorker> workers;
    private final List<EventListener> listeners;
    private final Map<String, RecoveryReport> recoveries;
    private final Throttles throttles;
    private final CommandObserver observer;
    /** For each member, the symbols it may not enter orders in (RK-007). */
    private final Map<Long, java.util.Set<String>> restricted;
    /** Each limited member's exposure across the venue (RK-008). */
    private final CreditLimits credit;

    private MatchingService(Map<String, InstrumentConfig> instruments, Map<String, SymbolWorker> workers,
            Map<String, RecoveryReport> recoveries, List<EventListener> listeners, Throttles throttles,
            CommandObserver observer, Map<Long, java.util.Set<String>> restricted, CreditLimits credit) {
        this.restricted = restricted;
        this.credit = credit;
        this.listeners = listeners;
        this.throttles = throttles;
        this.observer = observer;
        this.instruments = Collections.unmodifiableMap(instruments);
        this.workers = workers;
        this.recoveries = Collections.unmodifiableMap(recoveries);
    }

    /**
     * Recovers every instrument from its journal under {@code dataDirectory/<symbol>} and starts its
     * writer thread. If any instrument fails to recover, those already started are stopped again.
     *
     * @param queueCapacity commands each instrument can hold before refusing with {@code OVERLOADED}
     */
    public static MatchingService start(Path dataDirectory, List<InstrumentConfig> instruments,
            JournalOptions options, TimeSource timeSource, int queueCapacity) throws IOException {
        return start(dataDirectory, instruments, options, timeSource, queueCapacity, CommandObserver.NONE);
    }

    /** Like {@link #start(Path, List, JournalOptions, TimeSource, int)}, telling an observer how long each command took. */
    public static MatchingService start(Path dataDirectory, List<InstrumentConfig> instruments,
            JournalOptions options, TimeSource timeSource, int queueCapacity, CommandObserver observer)
            throws IOException {
        return start(dataDirectory, instruments, options, timeSource, queueCapacity, observer, IngressLimits.NONE);
    }

    /**
     * Like {@link #start(Path, List, JournalOptions, TimeSource, int, CommandObserver)}, throttling members' messages
     * (OE-008, OE-009) by the time of {@code timeSource}.
     */
    public static MatchingService start(Path dataDirectory, List<InstrumentConfig> instruments,
            JournalOptions options, TimeSource timeSource, int queueCapacity, CommandObserver observer,
            IngressLimits limits) throws IOException {
        return start(dataDirectory, instruments, options, timeSource, queueCapacity, observer, limits, Map.of());
    }

    /**
     * Like {@link #start(Path, List, JournalOptions, TimeSource, int, CommandObserver, IngressLimits)}, some members
     * with limits of their own (OE-010).
     */
    public static MatchingService start(Path dataDirectory, List<InstrumentConfig> instruments,
            JournalOptions options, TimeSource timeSource, int queueCapacity, CommandObserver observer,
            IngressLimits limits, Map<Long, IngressLimits> memberLimits) throws IOException {
        return start(dataDirectory, instruments, options, timeSource, queueCapacity, observer, limits, memberLimits,
                Map.of());
    }

    /**
     * Like {@link #start(Path, List, JournalOptions, TimeSource, int, CommandObserver, IngressLimits, Map)}, some
     * members restricted from entering orders in some instruments (RK-007).
     *
     * @param restricted for each member, the symbols it may not enter orders in; each must be listed
     */
    public static MatchingService start(Path dataDirectory, List<InstrumentConfig> instruments,
            JournalOptions options, TimeSource timeSource, int queueCapacity, CommandObserver observer,
            IngressLimits limits, Map<Long, IngressLimits> memberLimits, Map<Long, java.util.Set<String>> restricted)
            throws IOException {
        return start(dataDirectory, instruments, options, timeSource, queueCapacity, observer, limits, memberLimits,
                restricted, Map.of());
    }

    /**
     * Like {@link #start(Path, List, JournalOptions, TimeSource, int, CommandObserver, IngressLimits, Map, Map)},
     * some members with a credit limit across the venue (RK-008).
     *
     * @param creditLimits each limited member's limit, in the instruments' currency; each must be positive
     */
    public static MatchingService start(Path dataDirectory, List<InstrumentConfig> instruments,
            JournalOptions options, TimeSource timeSource, int queueCapacity, CommandObserver observer,
            IngressLimits limits, Map<Long, IngressLimits> memberLimits, Map<Long, java.util.Set<String>> restricted,
            Map<Long, java.math.BigDecimal> creditLimits) throws IOException {
        return start(dataDirectory, instruments, options, timeSource, queueCapacity, observer, limits, memberLimits,
                restricted, creditLimits, Map.of());
    }

    /**
     * Like {@link #start(Path, List, JournalOptions, TimeSource, int, CommandObserver, IngressLimits, Map, Map, Map)},
     * some traders with a credit limit of their own across the venue, checked after their member's (RK-014).
     *
     * @param traderCreditLimits for each member, its limited traders' limits; each trader other than 0, each limit
     *                           positive
     */
    public static MatchingService start(Path dataDirectory, List<InstrumentConfig> instruments,
            JournalOptions options, TimeSource timeSource, int queueCapacity, CommandObserver observer,
            IngressLimits limits, Map<Long, IngressLimits> memberLimits, Map<Long, java.util.Set<String>> restricted,
            Map<Long, java.math.BigDecimal> creditLimits, Map<Long, Map<Long, java.math.BigDecimal>> traderCreditLimits)
            throws IOException {
        return start(dataDirectory, instruments, options, timeSource, queueCapacity, observer, limits, memberLimits,
                restricted, creditLimits, traderCreditLimits, Map.of());
    }

    /**
     * Like {@link #start(Path, List, JournalOptions, TimeSource, int, CommandObserver, IngressLimits, Map, Map, Map,
     * Map)}, some traders with throttles of their own, applied in addition to their member's (OE-011).
     *
     * @param traderLimits for each member, the throttles of its traders that have their own; each trader other than 0
     */
    public static MatchingService start(Path dataDirectory, List<InstrumentConfig> instruments,
            JournalOptions options, TimeSource timeSource, int queueCapacity, CommandObserver observer,
            IngressLimits limits, Map<Long, IngressLimits> memberLimits, Map<Long, java.util.Set<String>> restricted,
            Map<Long, java.math.BigDecimal> creditLimits, Map<Long, Map<Long, java.math.BigDecimal>> traderCreditLimits,
            Map<Long, Map<Long, IngressLimits>> traderLimits) throws IOException {
        Objects.requireNonNull(dataDirectory, "dataDirectory");
        Objects.requireNonNull(observer, "observer");
        Objects.requireNonNull(limits, "limits");
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("queueCapacity must be positive: " + queueCapacity);
        }
        Map<String, InstrumentConfig> bySymbol = new LinkedHashMap<>();
        for (InstrumentConfig config : instruments) {
            if (bySymbol.putIfAbsent(config.symbol(), config) != null) {
                throw new IllegalArgumentException("duplicate instrument: " + config.symbol());
            }
        }
        Map<Long, java.util.Set<String>> copy = new java.util.HashMap<>();
        restricted.forEach((member, symbols) -> {
            for (String symbol : symbols) {
                if (!bySymbol.containsKey(symbol)) {
                    throw new IllegalArgumentException("member " + member + " is restricted from " + symbol
                            + ", which is not listed (RK-007)");
                }
            }
            copy.put(member, java.util.Set.copyOf(symbols));
        });
        CreditLimits credit = new CreditLimits(creditLimits, traderCreditLimits, bySymbol);
        Map<String, SymbolWorker> workers = new LinkedHashMap<>();
        Map<String, RecoveryReport> recoveries = new LinkedHashMap<>();
        List<EventListener> listeners = new CopyOnWriteArrayList<>();
        Throttles throttles = new Throttles(limits, memberLimits, traderLimits, timeSource);
        listeners.add(throttles);                   // counts trades for OE-009, after they are durable
        try {
            for (InstrumentConfig config : bySymbol.values()) {
                JournaledEngine engine = JournaledEngine.open(
                        dataDirectory.resolve(config.symbol()), config.instrument(), options, timeSource);
                recoveries.put(config.symbol(), engine.recovery());
                if (!credit.isEmpty()) {
                    credit.report(config.symbol(), engine);      // positions and orders recovered (RK-008)
                }
                workers.put(config.symbol(), new SymbolWorker(engine, queueCapacity, listeners, observer,
                        credit.isEmpty() ? null : credit, config));
            }
        } catch (IOException | RuntimeException e) {
            IOException closeFailure = closeAll(workers.values());
            if (closeFailure != null) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
        return new MatchingService(bySymbol, workers, recoveries, listeners, throttles, observer, copy, credit);
    }

    /** Journals and processes a command for an instrument (OE-003, OE-004). */
    public CompletableFuture<EventBatch> submit(String symbol, Command command) {
        return submit(symbol, command, null);
    }

    /**
     * Like {@link #submit(String, Command)}, attaching a context that {@link EventListener}s receive with
     * the command's events, for example which session sent it.
     */
    public CompletableFuture<EventBatch> submit(String symbol, Command command, Object context) {
        return submit(symbol, command, 0, context);
    }

    /**
     * Like {@link #submit(String, Command, Object)}, on behalf of a member: the member's limits and the venue's
     * throttles apply, and the journal records who sent the command (MB-001, RK-002, OE-008, OE-009).
     */
    public CompletableFuture<EventBatch> submit(String symbol, Command command, long memberId, Object context) {
        return submit(symbol, command, memberId, 0, context);
    }

    /**
     * Like {@link #submit(String, Command, long, Object)}, on behalf of a trader of a member (MB-005): the trader's
     * limits apply after the member's (RK-010), and the journal records the trader with the command. Trader 0 is the
     * member itself. Restrictions, credit and throttles stay the member's (RK-007, RK-008, OE-008 to OE-010); a trader's
     * own credit limit and throttles apply after its member's (RK-014, OE-011).
     *
     * @throws IllegalArgumentException if the member or trader ID is negative, or a trader other than 0 is named
     *                                  for member 0
     */
    public CompletableFuture<EventBatch> submit(String symbol, Command command, long memberId, long traderId,
            Object context) {
        Objects.requireNonNull(command, "command");
        if (memberId < 0) {
            throw new IllegalArgumentException("member ID must not be negative: " + memberId);
        }
        if (traderId < 0 || (memberId == 0 && traderId != 0)) {
            throw new IllegalArgumentException("invalid trader " + traderId + " of member " + memberId);
        }
        return withWorker(symbol, worker -> {
            if (entersOrder(command) && restricted.getOrDefault(memberId, java.util.Set.of()).contains(symbol)) {
                return CompletableFuture.failedFuture(new RequestRefusedException(Reason.RESTRICTED, symbol));
            }
            if (command instanceof io.github.ahmedberrada.lob.core.LimitOrder order && hiddenAsRequired(order)
                    && !instruments.get(symbol).isLargeInScale(order.priceTicks(), order.quantity())) {
                return CompletableFuture.failedFuture(new RequestRefusedException(Reason.NOT_LARGE_IN_SCALE, symbol));
            }
            CreditLimits.Reservation reservation;
            try {
                reservation = credit.reserve(symbol, command, memberId, traderId);
            } catch (RequestRefusedException e) {
                return CompletableFuture.failedFuture(e);
            }
            RequestRefusedException refusal = throttles.check(symbol, command, memberId, traderId);
            if (refusal != null) {
                credit.release(reservation);
                try {
                    observer.throttled(symbol, memberId, refusal.reason());
                } catch (RuntimeException e) {
                    // a metric must not change the answer (CommandObserver)
                }
                return CompletableFuture.failedFuture(refusal);
            }
            CompletableFuture<EventBatch> result = worker.submit(command, memberId, traderId, context, reservation);
            // Read once: the instrument may refuse a replace while this thread is still here, and its message is given
            // back either here or when it is answered, never twice.
            boolean givenBack = result.isCompletedExceptionally();
            if (givenBack) {
                throttles.release(symbol, command, memberId, traderId);  // refused before the queue: not a message
            }
            if (command instanceof ReplaceOrder) {
                // Its instrument may refuse it with the credit limit of the order's trader (RK-014), or as a hidden order
                // no longer large in scale (PW-003), before journaling it: answered once what it counted is given back,
                // so that the member's next message finds it.
                CompletableFuture<EventBatch> answered = new CompletableFuture<>();
                result.whenComplete((batch, failure) -> {
                    if (failure != null && CreditLimits.knownOutcome(failure)) {
                        credit.release(reservation);
                    }
                    if (!givenBack && unwrap(failure) instanceof RequestRefusedException refused
                            && (refused.reason() == Reason.CREDIT_LIMIT
                                    || refused.reason() == Reason.NOT_LARGE_IN_SCALE)) {
                        throttles.release(symbol, command, memberId, traderId);  // never journaled: not a message
                    }
                    if (failure != null) {
                        answered.completeExceptionally(failure);
                    } else {
                        answered.complete(batch);
                    }
                });
                return answered;
            }
            if (reservation != CreditLimits.Reservation.NONE) {
                result.whenComplete((batch, failure) -> {
                    // Given back already if processed; here if refused before it was. Not if its outcome is unknown.
                    if (CreditLimits.knownOutcome(failure)) {
                        credit.release(reservation);
                    }
                });
            }
            return result;
        });
    }

    private static Throwable unwrap(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    /** A member's exposure across the venue, reservations included, or null if it has no credit limit (RK-008). */
    java.math.BigDecimal creditExposure(long memberId) {
        return credit.exposure(memberId);
    }

    /** A trader's exposure across the venue, reservations included, or null if it has no credit limit (RK-014). */
    java.math.BigDecimal creditExposure(long memberId, long traderId) {
        return credit.exposure(memberId, traderId);
    }

    /** Registers a listener for the events of every instrument, from the next command on. */
    public void addListener(EventListener listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /** The best {@code depth} levels of each side of an instrument's book, iceberg peaks only (IC-002). */
    public CompletableFuture<BookSnapshot> book(String symbol, int depth) {
        if (depth < 0) {
            throw new IllegalArgumentException("depth must not be negative: " + depth);
        }
        return withWorker(symbol, worker -> worker.book(depth));
    }

    /** The trading phase of an instrument (TP-001). */
    public CompletableFuture<TradingPhase> phase(String symbol) {
        return book(symbol, 0).thenApply(BookSnapshot::phase);
    }

    /**
     * The complete state of an instrument and the last command it reflects. Together with an
     * {@link EventListener} registered beforehand, it lets a consumer rebuild the book without a gap.
     */
    public CompletableFuture<InstrumentState> state(String symbol) {
        return withWorker(symbol, SymbolWorker::state);
    }

    /** Remaining quantity of a resting order, or 0 if the order is not resting. */
    public CompletableFuture<Long> restingQuantity(String symbol, long orderId) {
        return withWorker(symbol, worker -> worker.restingQuantity(orderId));
    }

    /**
     * Remaining quantity of a resting order as a member or one of its traders may see it (AC-017): the order's, if it
     * belongs to that member and, for a trader other than 0, to that trader (MB-003, MB-007); otherwise 0, as for an
     * order that is not resting, so that nobody learns of another's order. Member 0, the operator, sees every order;
     * a negative member, nobody's. Decided on the instrument's thread, with the order's owner as it is then.
     */
    public CompletableFuture<Long> restingQuantity(String symbol, long orderId, long memberId, long traderId) {
        return withWorker(symbol, worker -> worker.restingQuantity(orderId, memberId, traderId));
    }

    /**
     * Whether a limit order asks for the waiver in a form the engine accepts (PW-001): hidden, a time in force that
     * rests, no display quantity, a positive price and quantity. Only such an order is held to the threshold before
     * the instrument (PW-002); any other is rejected by the engine with its own reason, as the FIX rules of engagement
     * list it, so that the cheaper checks come first.
     */
    private static boolean hiddenAsRequired(io.github.ahmedberrada.lob.core.LimitOrder order) {
        return order.hidden() && order.timeInForce().rests() && order.displayQuantity() == 0
                && order.priceTicks() > 0 && order.quantity() > 0;
    }

    /** The listed instrument with this symbol, if any. */
    public Optional<InstrumentConfig> instrument(String symbol) {
        return Optional.ofNullable(instruments.get(symbol));
    }

    /** All listed instruments, in configuration order. */
    public List<InstrumentConfig> instruments() {
        return List.copyOf(instruments.values());
    }

    /** Commands waiting for an instrument's thread, or 0 for an unknown instrument (for metrics). */
    public int queueDepth(String symbol) {
        SymbolWorker worker = workers.get(symbol);
        return worker == null ? 0 : worker.queueDepth();
    }

    /** Commands of an instrument processed but not yet reported and acknowledged (ADR-0026); 0 for an unknown one. */
    public int pendingReports(String symbol) {
        SymbolWorker worker = workers.get(symbol);
        return worker == null ? 0 : worker.pendingReports();
    }

    /** How many commands an instrument's queue holds before it refuses with {@code OVERLOADED}. */
    public int queueCapacity(String symbol) {
        SymbolWorker worker = workers.get(symbol);
        return worker == null ? 0 : worker.queueCapacity();
    }

    /** Device flushes of an instrument's command journal so far, 0 for an unknown symbol (ADR-0020). */
    public long flushes(String symbol) {
        SymbolWorker worker = workers.get(symbol);
        return worker == null ? 0 : worker.flushes();
    }

    /** Snapshots of an instrument the standby has stored, 0 for an unknown symbol or without a standby (RS-018). */
    public long snapshotsReplicated(String symbol) {
        SymbolWorker worker = workers.get(symbol);
        return worker == null ? 0 : worker.snapshotsReplicated();
    }

    /** Snapshots of an instrument that did not reach the standby, which recovers from an older one (RS-018). */
    public long snapshotReplicationFailures(String symbol) {
        SymbolWorker worker = workers.get(symbol);
        return worker == null ? 0 : worker.snapshotReplicationFailures();
    }

    /** Whether an instrument stopped after a journal failure (OE-006). */
    public boolean isHalted(String symbol) {
        SymbolWorker worker = workers.get(symbol);
        return worker != null && worker.isHalted();
    }

    /** What recovery did for each instrument at start. */
    public Map<String, RecoveryReport> recoveries() {
        return recoveries;
    }

    /** Processes what is queued, then closes every journal (OE-007). */
    @Override
    public void close() throws IOException {
        IOException failure = closeAll(workers.values());
        if (failure != null) {
            throw failure;
        }
    }

    private <T> CompletableFuture<T> withWorker(String symbol, Function<SymbolWorker, CompletableFuture<T>> call) {
        SymbolWorker worker = workers.get(symbol);
        if (worker == null) {
            return CompletableFuture.failedFuture(new RequestRefusedException(Reason.UNKNOWN_INSTRUMENT, symbol));
        }
        return call.apply(worker);
    }

    /** Closes every worker, even if some fail, and returns the first failure with the others suppressed. */
    private static IOException closeAll(Collection<SymbolWorker> workers) {
        IOException failure = null;
        for (SymbolWorker worker : workers) {
            try {
                worker.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        return failure;
    }

    /** A new order or a replace: what a restricted member may not send; a cancel always may (RK-007). */
    private static boolean entersOrder(Command command) {
        return command instanceof io.github.ahmedberrada.lob.core.LimitOrder
                || command instanceof io.github.ahmedberrada.lob.core.MarketOrder
                || command instanceof io.github.ahmedberrada.lob.core.StopOrder
                || command instanceof ReplaceOrder;
    }
}
