package io.github.ahmedberrada.lob.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.CancelOrder;
import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MarketOrder;
import io.github.ahmedberrada.lob.core.MatchingEngine;
import io.github.ahmedberrada.lob.core.MemberLimits;
import io.github.ahmedberrada.lob.core.MemberSuspended;
import io.github.ahmedberrada.lob.core.OrderAccepted;
import io.github.ahmedberrada.lob.core.OrderBook;
import io.github.ahmedberrada.lob.core.OrderRejected;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.RestingOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SetMemberLimits;
import io.github.ahmedberrada.lob.core.SetPhase;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.SuspendMember;
import io.github.ahmedberrada.lob.core.TimeInForce;
import io.github.ahmedberrada.lob.core.TradingPhase;
import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalCorruptedException;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MatchingServiceTest {

    private static final InstrumentConfig AAPL =
            new InstrumentConfig("AAPL", new BigDecimal("0.01"), 1_000, new BigDecimal("1000.00"));
    private static final InstrumentConfig MSFT =
            new InstrumentConfig("MSFT", new BigDecimal("0.01"), 1_000, new BigDecimal("1000.00"));
    private static final JournalOptions OPTIONS = new JournalOptions(FsyncPolicy.OS, 500);

    @TempDir
    Path directory;

    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final TimeSource time = clock::incrementAndGet;

    private MatchingService start() throws IOException {
        return MatchingService.start(directory, List.of(AAPL, MSFT), OPTIONS, time, 10_000);
    }

    private static void assertRefused(CompletableFuture<?> future, Reason reason) {
        assertThatThrownBy(future::join).isInstanceOf(CompletionException.class)
                .cause().isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    /** A command together with the acknowledgement the service returned for it. */
    private record Acknowledged(String symbol, Command command, EventBatch batch) {
    }

    @Test
    @Rulebook("OE-003")
    void concurrentClientsGetTheResultsOfSequentialProcessingPerInstrument() throws Exception {
        List<Acknowledged> acknowledged = new CopyOnWriteArrayList<>();
        try (MatchingService service = start()) {
            List<Thread> clients = new ArrayList<>();
            for (int c = 0; c < 8; c++) {
                long seed = c;
                clients.add(Thread.ofVirtual().start(() -> {
                    SplittableRandom random = new SplittableRandom(seed);
                    for (int i = 0; i < 400; i++) {
                        String symbol = random.nextBoolean() ? "AAPL" : "MSFT";
                        Command command = randomCommand(random);
                        acknowledged.add(new Acknowledged(symbol, command, service.submit(symbol, command).join()));
                    }
                }));
            }
            for (Thread client : clients) {
                client.join();
            }
        }

        assertThat(acknowledged).hasSize(3_200);
        for (InstrumentConfig instrument : List.of(AAPL, MSFT)) {
            List<Acknowledged> inOrder = acknowledged.stream().filter(a -> a.symbol().equals(instrument.symbol()))
                    .sorted(Comparator.comparingLong(a -> a.batch().commandSequence())).toList();
            MatchingEngine sequential = new MatchingEngine(instrument.instrument());
            long lastTimestamp = 0;
            for (int i = 0; i < inOrder.size(); i++) {
                Acknowledged a = inOrder.get(i);
                assertThat(a.batch().commandSequence()).isEqualTo(i + 1);
                assertThat(a.batch().timestampMicros()).isGreaterThanOrEqualTo(lastTimestamp);
                assertThat(a.batch().events()).isEqualTo(sequential.process(a.command()));
                lastTimestamp = a.batch().timestampMicros();
            }
        }
    }

    @Test
    @Rulebook("OE-001")
    void unknownInstrumentsAreRefusedAndNotJournaled() throws IOException {
        try (MatchingService service = start()) {
            assertRefused(service.submit("TSLA", new MarketOrder(Side.BUY, 1)), Reason.UNKNOWN_INSTRUMENT);
            assertRefused(service.book("TSLA", 5), Reason.UNKNOWN_INSTRUMENT);
            assertRefused(service.restingQuantity("TSLA", 1), Reason.UNKNOWN_INSTRUMENT);
            assertThat(service.instrument("TSLA")).isEmpty();
            assertThat(service.isHalted("TSLA")).isFalse();
            assertThat(service.flushes("TSLA")).isZero();
            assertThat(service.queueDepth("TSLA")).isZero();
            assertThat(service.queueCapacity("TSLA")).isZero();
            assertThat(service.pendingReports("TSLA")).isZero();
            assertThat(service.pendingReports("AAPL")).isZero();
        }
        assertThat(directory.resolve("TSLA")).doesNotExist();
    }

    @Test
    @Rulebook("OE-004")
    void restartRecoversEveryInstrument() throws IOException {
        try (MatchingService service = start()) {
            service.submit("AAPL", new LimitOrder(Side.BUY, 18_500, 10)).join();
            service.submit("AAPL", new LimitOrder(Side.SELL, 18_600, 4)).join();
            EventBatch batch = service.submit("MSFT", new LimitOrder(Side.SELL, 41_000, 7)).join();
            assertThat(batch.commandSequence()).isEqualTo(1);
            assertThat(service.isHalted("AAPL")).isFalse();
        }

        try (MatchingService service = start()) {
            assertThat(service.recoveries().get("AAPL").lastCommandSequence()).isEqualTo(2);
            assertThat(service.recoveries().get("MSFT").lastCommandSequence()).isEqualTo(1);
            BookSnapshot book = service.book("AAPL", 10).join();
            assertThat(book.bids()).containsExactly(new OrderBook.Level(18_500, 10, 1));
            assertThat(book.asks()).containsExactly(new OrderBook.Level(18_600, 4, 1));
            assertThat(service.restingQuantity("MSFT", 1).join()).isEqualTo(7);
            assertThat(service.submit("AAPL", new CancelOrder(1)).join().commandSequence()).isEqualTo(3);
        }
    }

    @Test
    @Rulebook("IC-002")
    void theBookShowsIcebergPeaksOnly() throws IOException {
        try (MatchingService service = start()) {
            service.submit("AAPL", new LimitOrder(Side.SELL, 18_600, 40, TimeInForce.GTC, false, 5)).join();
            service.submit("AAPL", new LimitOrder(Side.SELL, 18_600, 3)).join();

            assertThat(service.book("AAPL", 10).join().asks()).containsExactly(new OrderBook.Level(18_600, 8, 2));
            assertThat(service.restingQuantity("AAPL", 1).join()).isEqualTo(40);
        }
    }

    @Test
    @Rulebook({"TP-002", "AU-006"})
    void aPhaseChangeIsJournaledAndSurvivesARestart() throws IOException {
        try (MatchingService service = start()) {
            assertThat(service.phase("AAPL").join()).isEqualTo(TradingPhase.CONTINUOUS);
            service.submit("AAPL", new SetPhase(TradingPhase.CALL)).join();
            service.submit("AAPL", new LimitOrder(Side.BUY, 18_600, 5)).join();
            service.submit("AAPL", new LimitOrder(Side.SELL, 18_500, 5)).join();

            assertThat(service.phase("AAPL").join()).isEqualTo(TradingPhase.CALL);
            assertThat(service.book("AAPL", 5).join().phase()).isEqualTo(TradingPhase.CALL);
            assertThat(service.phase("MSFT").join()).isEqualTo(TradingPhase.CONTINUOUS);
        }
        try (MatchingService service = start()) {
            assertThat(service.phase("AAPL").join()).isEqualTo(TradingPhase.CALL);
            assertThat(service.book("AAPL", 5).join().bids()).containsExactly(new OrderBook.Level(18_600, 5, 1));
            assertThat(service.book("AAPL", 5).join().asks()).containsExactly(new OrderBook.Level(18_500, 5, 1));
            service.submit("AAPL", new SetPhase(TradingPhase.CONTINUOUS)).join();
            assertThat(service.book("AAPL", 5).join().bids()).isEmpty();
        }
    }

    @Test
    @Rulebook({"MB-001", "RK-002", "RK-004"})
    void commandsRunForTheirMemberUnderItsLimitsAndTheKillSwitchWorks() throws IOException {
        try (MatchingService service = start()) {
            service.submit("AAPL", new SetMemberLimits(1, new MemberLimits(10, 0, 0, 0, 0))).join();

            assertThat(service.submit("AAPL", new LimitOrder(Side.BUY, 18_500, 11), 1, null).join().events())
                    .first().isInstanceOf(OrderRejected.class);
            assertThat(service.submit("AAPL", new LimitOrder(Side.BUY, 18_500, 11), null).join().events())
                    .first().isInstanceOf(OrderAccepted.class);                          // the operator: no limits
            EventBatch batch = service.submit("AAPL", new LimitOrder(Side.BUY, 18_500, 10), 1, null).join();
            assertThat(batch.memberId()).isEqualTo(1);

            assertThat(service.submit("AAPL", new SuspendMember(1)).join().events()).first()
                    .isEqualTo(new MemberSuspended(batch.events().getLast().sequence() + 1, 1, 1));
            assertThatIllegalArgumentException().isThrownBy(
                    () -> service.submit("AAPL", new SuspendMember(1), -1, null));
            assertThat(service.restingQuantity("AAPL", 3).join()).isZero();
        }
    }

    @Test
    void anObserverSeesEveryCommandWithItsDurationAndAFailingObserverChangesNothing() throws IOException {
        List<String> seen = new CopyOnWriteArrayList<>();
        AtomicLong failures = new AtomicLong();
        CommandObserver observer = (symbol, batch, nanos) -> {
            assertThat(nanos).isNotNegative();
            seen.add(symbol + ":" + batch.commandSequence());
            if (failures.incrementAndGet() == 2) {
                throw new IllegalStateException("observer failure");
            }
        };
        try (MatchingService service = MatchingService.start(directory, List.of(AAPL, MSFT), OPTIONS, time, 100,
                observer)) {
            service.submit("AAPL", new LimitOrder(Side.BUY, 18_500, 5)).join();
            assertThat(service.submit("AAPL", new LimitOrder(Side.BUY, 18_400, 5)).join().events()).isNotEmpty();
            service.submit("MSFT", new LimitOrder(Side.SELL, 18_600, 1)).join();

            assertThat(seen).containsExactly("AAPL:1", "AAPL:2", "MSFT:1");
            assertThat(service.queueDepth("AAPL")).isZero();
            assertThat(service.queueCapacity("AAPL")).isEqualTo(100);
            assertThat(service.queueDepth("TSLA")).isZero();
            assertThat(service.queueCapacity("TSLA")).isZero();
        }
        assertThatNullPointerException().isThrownBy(() -> MatchingService.start(directory, List.of(AAPL), OPTIONS,
                time, 100, null));
    }

    @Test
    void stateIsTheEnginesSnapshotAsOfTheLastCommand() throws IOException {
        try (MatchingService service = start()) {
            service.submit("AAPL", new LimitOrder(Side.BUY, 18_500, 10)).join();
            service.submit("AAPL", new LimitOrder(Side.SELL, 18_600, 4)).join();

            InstrumentState state = service.state("AAPL").join();

            assertThat(state.lastCommandSequence()).isEqualTo(2);
            assertThat(state.engine().restingOrders()).containsExactly(
                    new RestingOrder(1, Side.BUY, 18_500, 10), new RestingOrder(2, Side.SELL, 18_600, 4));
            assertThat(state.engine().nextSequence()).isEqualTo(5);
            assertRefused(service.state("TSLA"), Reason.UNKNOWN_INSTRUMENT);
            assertThatNullPointerException().isThrownBy(() -> new InstrumentState(0, null));
        }
    }

    @Test
    void listsItsInstrumentsInConfigurationOrder() throws IOException {
        try (MatchingService service = start()) {
            assertThat(service.instruments()).containsExactly(AAPL, MSFT);
            assertThat(service.instrument("MSFT")).contains(MSFT);
            assertThat(service.recoveries()).containsOnlyKeys("AAPL", "MSFT");
        }
    }

    @Test
    void failedStartStopsTheInstrumentsAlreadyStarted() throws IOException {
        Path corrupt = Files.createDirectories(directory.resolve("MSFT"));
        Files.write(corrupt.resolve("commands.journal"), new byte[] {0, 0, 0, 4, 1, 2, 3, 4, 9, 9, 9, 9, 0, 0, 0, 1});

        assertThatThrownBy(this::start).isInstanceOf(JournalCorruptedException.class);
        assertThat(Thread.getAllStackTraces().keySet()).noneMatch(t -> t.getName().equals("lob-AAPL"));
    }

    @Test
    void validatesItsArguments() throws IOException {
        assertThatIllegalArgumentException().isThrownBy(() ->
                MatchingService.start(directory, List.of(AAPL, AAPL), OPTIONS, time, 10)).withMessageContaining("duplicate");
        assertThatIllegalArgumentException().isThrownBy(() ->
                MatchingService.start(directory, List.of(AAPL), OPTIONS, time, 0));
        assertThatNullPointerException().isThrownBy(() -> MatchingService.start(null, List.of(AAPL), OPTIONS, time, 1));
        try (MatchingService service = start()) {
            assertThatNullPointerException().isThrownBy(() -> service.submit("AAPL", null));
            assertThatIllegalArgumentException().isThrownBy(() -> service.book("AAPL", -1));
            service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1)).join();
            assertThat(service.book("AAPL", 0).join().bids()).isEmpty();
        }
        try (MatchingService smallest = MatchingService.start(directory, List.of(MSFT), OPTIONS, time, 1)) {
            assertThat(smallest.submit("MSFT", new MarketOrder(Side.BUY, 1)).join().commandSequence()).isEqualTo(1);
        }
    }

    @Test
    void closeReportsEveryFailureAndCanBeRetried() throws IOException {
        MatchingService service = start();
        Thread.currentThread().interrupt();          // makes each worker's close() fail

        assertThatThrownBy(service::close).isInstanceOf(IOException.class)
                .satisfies(e -> assertThat(e.getSuppressed()).hasSize(1));
        assertThat(Thread.interrupted()).isTrue();
        service.close();
    }

    @Test
    void closingTwiceIsHarmless() throws IOException {
        MatchingService service = start();
        service.close();
        service.close();
        assertRefused(service.submit("AAPL", new MarketOrder(Side.BUY, 1)), Reason.STOPPED);
    }

    private static Command randomCommand(SplittableRandom random) {
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        return switch (random.nextInt(8)) {
            case 0 -> new MarketOrder(side, random.nextLong(1, 20));
            case 1, 2 -> new CancelOrder(random.nextLong(1, 300));
            default -> new LimitOrder(side, random.nextLong(9_990, 10_011), random.nextLong(1, 20));
        };
    }

    @Test
    @Rulebook("RK-007")
    void aRestrictedMemberEntersNoOrderInThatInstrumentButMayCancel() throws IOException {
        try (MatchingService service = MatchingService.start(directory, List.of(AAPL, MSFT), OPTIONS,
                () -> 1_000_000L, 10_000, CommandObserver.NONE, IngressLimits.NONE, java.util.Map.of(),
                java.util.Map.of(7L, java.util.Set.of("AAPL")))) {
            long resting = service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 8, null).join().events().stream()
                    .filter(e -> e instanceof io.github.ahmedberrada.lob.core.OrderAccepted)
                    .map(e -> ((io.github.ahmedberrada.lob.core.OrderAccepted) e).orderId()).findFirst().orElseThrow();
            assertRefused(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, null), Reason.RESTRICTED);
            assertRefused(service.submit("AAPL", new MarketOrder(Side.SELL, 1), 7, null), Reason.RESTRICTED);
            assertRefused(service.submit("AAPL", new io.github.ahmedberrada.lob.core.ReplaceOrder(resting, 101, 1), 7,
                    null), Reason.RESTRICTED);
            assertThat(service.submit("AAPL", new io.github.ahmedberrada.lob.core.CancelOrder(resting), 7, null).join())
                    .as("a cancel is never refused: here, of another member's order, which the engine rejects")
                    .isNotNull();
            assertThat(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 1), 7, null).join().events())
                    .as("another instrument").isNotEmpty();
        }
        assertThatIllegalArgumentException().isThrownBy(() -> MatchingService.start(directory.resolve("x"),
                List.of(AAPL), OPTIONS, () -> 1L, 10, CommandObserver.NONE, IngressLimits.NONE, java.util.Map.of(),
                java.util.Map.of(7L, java.util.Set.of("TSLA")))).withMessageContaining("not listed (RK-007)");
    }

    private MatchingService withCreditLimit(Path data, AtomicLong now, IngressLimits limits) throws IOException {
        return MatchingService.start(data, List.of(AAPL, MSFT), OPTIONS, now::get, 10_000, CommandObserver.NONE,
                limits, java.util.Map.of(), java.util.Map.of(), java.util.Map.of(7L, new BigDecimal("10.00")));
    }

    private static long orderId(EventBatch batch) {
        return batch.events().stream().filter(e -> e instanceof OrderAccepted)
                .map(e -> ((OrderAccepted) e).orderId()).findFirst().orElseThrow();
    }

    @Test
    @Rulebook("RK-008")
    void aMemberCannotPutMoreThanItsCreditLimitAtStakeAcrossTheVenue() throws IOException {
        AtomicLong now = new AtomicLong(1_000_000);
        long resting;
        try (MatchingService service = withCreditLimit(directory, now, IngressLimits.NONE)) {
            resting = orderId(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 6), 7, null).join());
            assertRefused(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 5), 7, null), Reason.CREDIT_LIMIT);
            orderId(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 4), 7, null).join());
            assertThat(service.creditExposure(7)).isEqualByComparingTo("10.00");
            assertRefused(service.submit("AAPL", new MarketOrder(Side.SELL, 1), 7, null), Reason.CREDIT_LIMIT);
            assertRefused(service.submit("AAPL", new io.github.ahmedberrada.lob.core.ReplaceOrder(resting, 100, 7), 7,
                    null), Reason.CREDIT_LIMIT);
            assertThat(service.submit("AAPL", new LimitOrder(Side.BUY, 100_000, 1_000), 8, null).join().events())
                    .as("a member with no limit").isNotEmpty();
            assertThat(service.creditExposure(8)).isNull();
        }
        try (MatchingService service = withCreditLimit(directory, now, IngressLimits.NONE)) {
            assertThat(service.creditExposure(7)).as("recovered").isEqualByComparingTo("10.00");
            assertRefused(service.submit("MSFT", new LimitOrder(Side.BUY, 1, 1), 7, null), Reason.CREDIT_LIMIT);
            service.submit("AAPL", new CancelOrder(resting), 7, null).join();
            assertThat(service.creditExposure(7)).isEqualByComparingTo("4.00");
            service.submit("MSFT", new LimitOrder(Side.SELL, 100, 3), 8, null).join();
            assertThat(service.creditExposure(7)).as("3 bought at 1.00, 1 still open").isEqualByComparingTo("4.00");
            service.submit("MSFT", new LimitOrder(Side.BUY, 100, 3), 8, null).join();
            assertThat(service.submit("MSFT", new MarketOrder(Side.SELL, 3), 7, null).join().events())
                    .as("reckoned at the last trade price now: 3.00 more").isNotEmpty();
            assertThat(service.creditExposure(7)).as("the position closed, 1 still open")
                    .isEqualByComparingTo("1.00");
        }
    }

    @Test
    @Rulebook("RK-008")
    void anOrderRefusedByTheThrottlesGivesItsReservationBack() throws IOException {
        AtomicLong now = new AtomicLong(1_000_000);
        try (MatchingService service = withCreditLimit(directory, now, new IngressLimits(1, 0, 0))) {
            service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, null).join();
            assertRefused(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, null), Reason.THROTTLED);
            assertThat(service.creditExposure(7)).isEqualByComparingTo("1.00");
        }
    }

    @Test
    @Rulebook("RK-008")
    void concurrentOrdersOnSeveralInstrumentsNeverTakeAMemberOverItsLimit() throws Exception {
        try (MatchingService service = withCreditLimit(directory, new AtomicLong(1), IngressLimits.NONE)) {
            List<CompletableFuture<EventBatch>> results = new CopyOnWriteArrayList<>();
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                String symbol = t % 2 == 0 ? "AAPL" : "MSFT";
                threads.add(Thread.ofPlatform().start(() -> {
                    for (int i = 0; i < 50; i++) {
                        results.add(service.submit(symbol, new LimitOrder(Side.BUY, 50, 1), 7, null));
                    }
                }));
            }
            for (Thread thread : threads) {
                thread.join();
            }
            long accepted = results.stream().filter(f -> {
                try {
                    f.join();
                    return true;
                } catch (CompletionException e) {
                    assertThat(e.getCause()).isInstanceOfSatisfying(RequestRefusedException.class,
                            r -> assertThat(r.reason()).isEqualTo(Reason.CREDIT_LIMIT));
                    return false;
                }
            }).count();
            assertThat(accepted).as("0.50 each against 10.00").isBetween(1L, 20L);
            assertThat(service.creditExposure(7)).isEqualByComparingTo(new BigDecimal("0.50").multiply(
                    BigDecimal.valueOf(accepted)));
        }
    }

    @Test
    @Rulebook("RK-008")
    void aSellIsReckonedAtTheBestBidItWouldTradeAt() throws IOException {
        try (MatchingService service = withCreditLimit(directory, new AtomicLong(1), IngressLimits.NONE)) {
            service.submit("AAPL", new LimitOrder(Side.BUY, 100, 10), 8, null).join();
            service.submit("MSFT", new LimitOrder(Side.BUY, 100, 10), 8, null).join();
            assertThat(service.submit("AAPL", new LimitOrder(Side.SELL, 1, 10), 7, null).join().events())
                    .as("10.00 at the bid, though priced at 0.01").isNotEmpty();
            assertRefused(service.submit("MSFT", new LimitOrder(Side.SELL, 1, 10), 7, null), Reason.CREDIT_LIMIT);
            assertRefused(service.submit("MSFT", new MarketOrder(Side.SELL, 1), 7, null), Reason.CREDIT_LIMIT);
            assertThat(service.creditExposure(7)).isEqualByComparingTo("10.00");
        }
    }

    @Test
    @Rulebook({"MB-005", "RK-008", "RK-010", "OE-008"})
    void tradersRunUnderTheirOwnLimitsAndShareTheirMembersCreditAndThrottles() throws IOException {
        AtomicLong now = new AtomicLong(1_000_000);
        try (MatchingService service = withCreditLimit(directory, now, new IngressLimits(2, 0, 0))) {
            service.submit("AAPL", new io.github.ahmedberrada.lob.core.SetTraderLimits(7, 3,
                    new MemberLimits(5, 0, 0, 0, 0))).join();
            assertThat(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 6), 7, 3, null).join().events())
                    .as("trader 3's own limit").first().isInstanceOf(OrderRejected.class);
            EventBatch batch = service.submit("AAPL", new LimitOrder(Side.BUY, 100, 5), 7, 3, null).join();
            assertThat(batch.memberId()).isEqualTo(7);
            assertThat(batch.traderId()).isEqualTo(3);
            orderId(batch);
            assertRefused(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 6), 7, 4, null), Reason.CREDIT_LIMIT);
            assertThat(service.creditExposure(7)).as("trader 3's order counts as the member's")
                    .isEqualByComparingTo("5.00");
            assertRefused(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 1), 7, 4, null), Reason.THROTTLED);
            now.addAndGet(1_000_000);                                            // a second later
            assertThat(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, null).join().traderId())
                    .as("the member itself is trader 0").isZero();
            assertThatIllegalArgumentException().isThrownBy(
                    () -> service.submit("AAPL", new MarketOrder(Side.BUY, 1), 7, -1, null));
            assertThatIllegalArgumentException().isThrownBy(
                    () -> service.submit("AAPL", new MarketOrder(Side.BUY, 1), 0, 1, null));
        }
    }

    @Test
    @Rulebook({"MB-005", "RK-007"})
    void aTraderOfARestrictedMemberIsRestrictedToo() throws IOException {
        try (MatchingService service = MatchingService.start(directory, List.of(AAPL, MSFT), OPTIONS,
                () -> 1_000_000L, 10_000, CommandObserver.NONE, IngressLimits.NONE, java.util.Map.of(),
                java.util.Map.of(7L, java.util.Set.of("AAPL")))) {
            assertRefused(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, 2, null), Reason.RESTRICTED);
            assertThat(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 1), 7, 2, null).join().traderId())
                    .isEqualTo(2);
        }
    }

    private MatchingService withTraderCreditLimits(Path data) throws IOException {
        return MatchingService.start(data, List.of(AAPL, MSFT), OPTIONS, () -> 1_000_000L, 10_000,
                CommandObserver.NONE, IngressLimits.NONE, java.util.Map.of(), java.util.Map.of(),
                java.util.Map.of(7L, new BigDecimal("10.00")),
                java.util.Map.of(7L, java.util.Map.of(3L, new BigDecimal("4.00"), 4L, new BigDecimal("8.00"))));
    }

    @Test
    @Rulebook("RK-014")
    void aTraderCannotPutMoreThanItsOwnCreditLimitAtStakeNorItsMemberMoreThanItsOwn() throws IOException {
        long resting;
        try (MatchingService service = withTraderCreditLimits(directory)) {
            resting = orderId(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 3), 7, 3, null).join());
            assertRefused(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 2), 7, 3, null), Reason.CREDIT_LIMIT);
            orderId(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 1), 7, 3, null).join());
            assertThat(service.creditExposure(7, 3)).isEqualByComparingTo("4.00");
            orderId(service.submit("MSFT", new LimitOrder(Side.BUY, 100, 5), 7, 4, null).join());
            assertRefused(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 2), 7, 4, null), Reason.CREDIT_LIMIT);
            assertThat(service.creditExposure(7, 4)).as("within its own 8.00, but not its member's 10.00")
                    .isEqualByComparingTo("5.00");
            assertThat(service.creditExposure(7)).isEqualByComparingTo("9.00");
            orderId(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, null).join());
            assertThat(service.creditExposure(7, 0)).as("the member itself counts only for the member")
                    .isEqualByComparingTo("10.00");
            assertThat(service.creditExposure(7, 9)).isNull();
        }
        try (MatchingService service = withTraderCreditLimits(directory)) {
            assertThat(service.creditExposure(7, 3)).as("recovered").isEqualByComparingTo("4.00");
            service.submit("AAPL", new CancelOrder(resting), 7, 3, null).join();
            assertThat(service.creditExposure(7, 3)).isEqualByComparingTo("1.00");
            service.submit("AAPL", new LimitOrder(Side.SELL, 100, 3), 8, null).join();      // 1 to the member itself
            assertThat(service.submit("AAPL", new MarketOrder(Side.BUY, 2), 7, 3, null).join().events())
                    .as("2 bought at 1.00").isNotEmpty();
            assertThat(service.creditExposure(7, 3)).as("its position at the last trade")
                    .isEqualByComparingTo("3.00");
            assertThat(service.creditExposure(7)).isEqualByComparingTo("9.00");
        }
    }

    @Test
    @Rulebook("RK-014")
    void concurrentOrdersOfTwoTradersOnSeveralInstrumentsNeverOvershootTheirLimitsOrTheirMembers()
            throws Exception {
        try (MatchingService service = withTraderCreditLimits(directory)) {
            List<CompletableFuture<EventBatch>> three = new CopyOnWriteArrayList<>();
            List<CompletableFuture<EventBatch>> four = new CopyOnWriteArrayList<>();
            List<Thread> threads = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                String symbol = t % 2 == 0 ? "AAPL" : "MSFT";
                long trader = t % 4 < 2 ? 3 : 4;
                threads.add(Thread.ofPlatform().start(() -> {
                    for (int i = 0; i < 50; i++) {
                        (trader == 3 ? three : four).add(
                                service.submit(symbol, new LimitOrder(Side.BUY, 50, 1), 7, trader, null));
                    }
                }));
            }
            for (Thread thread : threads) {
                thread.join();
            }
            long accepted3 = accepted(three);
            long accepted4 = accepted(four);
            assertThat(accepted3).as("0.50 each against 4.00").isBetween(1L, 8L);
            assertThat(accepted4).as("0.50 each against 8.00").isBetween(1L, 16L);
            assertThat(accepted3 + accepted4).as("and against the member's 10.00").isLessThanOrEqualTo(20);
            assertThat(service.creditExposure(7, 3)).isEqualByComparingTo(new BigDecimal("0.50").multiply(
                    BigDecimal.valueOf(accepted3)));
            assertThat(service.creditExposure(7)).isEqualByComparingTo(new BigDecimal("0.50").multiply(
                    BigDecimal.valueOf(accepted3 + accepted4)));
        }
    }

    private static long accepted(List<CompletableFuture<EventBatch>> results) {
        return results.stream().filter(f -> {
            try {
                f.join();
                return true;
            } catch (CompletionException e) {
                assertThat(e.getCause()).isInstanceOfSatisfying(RequestRefusedException.class,
                        r -> assertThat(r.reason()).isEqualTo(Reason.CREDIT_LIMIT));
                return false;
            }
        }).count();
    }

    private MatchingService withTraderLimitOnly(Path data, java.util.Map<Long, BigDecimal> memberLimits,
            IngressLimits throttles) throws IOException {
        return MatchingService.start(data, List.of(AAPL, MSFT), OPTIONS, () -> 1_000_000L, 10_000,
                CommandObserver.NONE, throttles, java.util.Map.of(), java.util.Map.of(), memberLimits,
                java.util.Map.of(7L, java.util.Map.of(3L, new BigDecimal("4.00"))));
    }

    private static boolean replaced(EventBatch batch) {
        return batch.events().getFirst() instanceof io.github.ahmedberrada.lob.core.OrderReplaced;
    }

    @Test
    @Rulebook("RK-014")
    void aReplaceByTheMemberItselfOfATradersOrderCannotTakeTheTraderOverItsLimit() throws IOException {
        // The member has no limit of its own, nor a message rate that refills: the clock stands still.
        try (MatchingService service = withTraderLimitOnly(directory, java.util.Map.of(),
                new IngressLimits(2, 0, 0))) {
            long order = orderId(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, 3, null).join());
            assertRefused(service.submit("AAPL", new ReplaceOrder(order, 100, 1_000), 7, 0, null),
                    Reason.CREDIT_LIMIT);
            assertThat(service.creditExposure(7, 3)).as("nothing journaled, nothing kept")
                    .isEqualByComparingTo("1.00");
            assertThat(service.restingQuantity("AAPL", order).join()).isEqualTo(1);
            assertThat(replaced(service.submit("AAPL", new ReplaceOrder(order, 100, 3), 7, 0, null).join()))
                    .as("within the trader's 4.00, the refused replace not counted as a message").isTrue();
            assertThat(service.creditExposure(7, 3)).isEqualByComparingTo("3.00");
            assertRefused(service.submit("AAPL", new LimitOrder(Side.BUY, 1, 1), 7, 0, null), Reason.THROTTLED);
        }
        try (MatchingService service = withTraderLimitOnly(directory, java.util.Map.of(), IngressLimits.NONE)) {
            long own = orderId(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 10), 7, 0, null).join());
            assertThat(replaced(service.submit("AAPL", new ReplaceOrder(own, 100, 1_000), 7, 0, null).join()))
                    .as("the member's own order: its traders' limits do not apply").isTrue();
            assertThat(service.creditExposure(7, 3)).isEqualByComparingTo("3.00");
        }
    }

    @Test
    @Rulebook("RK-014")
    void aReplaceByTheMemberItselfOfATradersOrderIsCheckedAgainstBothLimits() throws IOException {
        try (MatchingService service = withTraderLimitOnly(directory, java.util.Map.of(7L, new BigDecimal("10.00")),
                IngressLimits.NONE)) {
            long order = orderId(service.submit("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, 3, null).join());
            assertRefused(service.submit("AAPL", new ReplaceOrder(order, 100, 5), 7, 0, null), Reason.CREDIT_LIMIT);
            assertThat(service.creditExposure(7)).as("within the member's 10.00, but not the trader's: given back")
                    .isEqualByComparingTo("1.00");
            assertThat(service.creditExposure(7, 3)).isEqualByComparingTo("1.00");
            assertRefused(service.submit("AAPL", new ReplaceOrder(order, 100, 11), 7, 0, null), Reason.CREDIT_LIMIT);
            assertThat(replaced(service.submit("AAPL", new ReplaceOrder(order, 100, 3), 7, 0, null).join())).isTrue();
            assertThat(service.creditExposure(7)).isEqualByComparingTo("3.00");
            assertThat(service.creditExposure(7, 3)).isEqualByComparingTo("3.00");
            assertThat(replaced(service.submit("AAPL", new ReplaceOrder(order, 100, 1), 7, 3, null).join()))
                    .as("by the trader itself, as before").isTrue();
        }
    }
}
