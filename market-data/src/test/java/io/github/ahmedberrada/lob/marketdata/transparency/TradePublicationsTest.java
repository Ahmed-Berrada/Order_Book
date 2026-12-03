package io.github.ahmedberrada.lob.marketdata.transparency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.TradeExecuted;
import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.marketdata.MarketDataMessage;
import io.github.ahmedberrada.lob.marketdata.MarketDataMessage.Update;
import io.github.ahmedberrada.lob.marketdata.MarketDataPublisher;
import io.github.ahmedberrada.lob.marketdata.Trade;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import io.github.ahmedberrada.lob.service.MatchingService;
import io.github.ahmedberrada.lob.service.RequestRefusedException;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TradePublicationsTest {

    private static final InstrumentConfig AAPL =
            new InstrumentConfig("AAPL", new BigDecimal("0.01"), 1_000_000, new BigDecimal("1000.00"));
    private static final InstrumentConfig MSFT =
            new InstrumentConfig("MSFT", new BigDecimal("0.01"), 1_000_000, new BigDecimal("1000.00"));
    private static final TransparencyPolicy POLICY = TransparencyPolicyTest.POLICY;
    private static final long TEN_AM = TransparencyPolicyTest.TEN_AM;
    private static final long HOUR = 3_600_000_000L;

    @TempDir
    Path directory;

    private final AtomicLong clock = new AtomicLong(TEN_AM);

    private MatchingService startService() throws IOException {
        return MatchingService.start(directory, List.of(AAPL, MSFT), new JournalOptions(FsyncPolicy.OS, 0),
                clock::get, 10_000);
    }

    /** A resting sell of 5,000 at 100.00, then a buy of 100 (10,000.00) and a buy of 4,000 (400,000.00). */
    private static void trade(MatchingService service) {
        service.submit("AAPL", new LimitOrder(Side.SELL, 10_000, 5_000)).join();
        service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 100)).join();
        service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 4_000)).join();
    }

    private static List<TradePublication> visible(TradePublications publications, long now) {
        return publications.publishable("AAPL", Long.MIN_VALUE, now, 1_000).publications();
    }

    @Test
    @Rulebook({"TT-003", "TT-006", "MD-002"})
    void aDeferredTradeIsInNoUpdateAndIsServedOnlyFromItsPublicationTime() throws Exception {
        try (MatchingService service = startService()) {
            TradePublications publications = TradePublications.start(service, directory, POLICY);
            List<MarketDataMessage> feed = new CopyOnWriteArrayList<>();
            MarketDataPublisher.start(service, POLICY).subscribe("AAPL", message -> feed.add(message));
            trade(service);

            List<Update> updates = feed.stream().skip(1).map(Update.class::cast).toList();
            assertThat(updates).hasSize(3);
            assertThat(updates.get(1).trades()).containsExactly(new Trade(10_000, 100, Side.BUY));
            assertThat(updates.get(2).trades()).isEmpty();                    // the large trade waits for its time
            assertThat(updates.get(2).asks()).isNotEmpty();                   // the book is real time all the same

            TradePublication small = visible(publications, TEN_AM).getFirst();
            assertThat(small.quantity()).isEqualTo(100);
            assertThat(small.publicationTimeMicros()).isEqualTo(TEN_AM);
            assertThat(visible(publications, TEN_AM + HOUR - 1)).containsExactly(small);

            List<TradePublication> later = visible(publications, TEN_AM + HOUR);
            assertThat(later).hasSize(2);
            TradePublication large = later.getLast();
            assertThat(large.quantity()).isEqualTo(4_000);
            assertThat(large.flags()).containsExactly("LRGS");
            assertThat(large.tradeTimeMicros()).isEqualTo(TEN_AM);
            assertThat(large.publicationTimeMicros()).isEqualTo(TEN_AM + HOUR);
            assertThat(publications.all("AAPL")).containsExactly(small, large);
        }
    }

    @Test
    @Rulebook({"TT-007", "TT-006"})
    void afterARestartADeferredTradeIsStillPublishedAtItsTimeFromTheJournal() throws Exception {
        List<TradePublication> before;
        try (MatchingService service = startService()) {
            TradePublications publications = TradePublications.start(service, directory, POLICY);
            trade(service);
            before = publications.all("AAPL");
        }
        clock.set(TEN_AM + 10 * 60_000_000L);                                // restarted ten minutes later
        try (MatchingService service = startService()) {
            TradePublications publications = TradePublications.start(service, directory, POLICY);
            assertThat(publications.all("AAPL")).isEqualTo(before);         // the same, from the journal
            assertThat(visible(publications, clock.get())).hasSize(1);
            assertThat(visible(publications, TEN_AM + HOUR)).isEqualTo(before);

            service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 1)).join();   // and the listener continues
            assertThat(publications.all("AAPL")).hasSize(3);
            assertThat(publications.all("MSFT")).isEmpty();
        }
    }

    @Test
    @Rulebook({"TT-007", "TT-004", "TT-006"})
    void thresholdsChangedFromALaterDateKeepTheTimesAlreadyPublishedAcrossARestart() throws Exception {
        long cursor;
        try (MatchingService service = startService()) {
            TradePublications publications = TradePublications.start(service, directory, POLICY);
            trade(service);                                                   // 400,000.00 deferred to 11:00
            cursor = publications.publishable("AAPL", Long.MIN_VALUE, TEN_AM + 10 * 60_000_000L, 1_000).next();
        }
        // recalibrated from the next day: 400,000.00 is no longer large in scale from then on
        TransparencyPolicy recalibrated = POLICY.changedFrom(LocalDate.of(2026, 12, 3), TransparencyPolicyTest.CALENDAR,
                Map.of("AAPL", LargeInScale.parse("500000:MINUTES_60")));
        clock.set(TEN_AM + 20 * 60_000_000L);
        try (MatchingService service = startService()) {
            TradePublications publications = TradePublications.start(service, directory, recalibrated);
            List<TradePublication> followed = publications.publishable("AAPL", cursor, TEN_AM + 3 * HOUR, 1_000)
                    .publications();
            assertThat(followed).singleElement().satisfies(large -> {
                assertThat(large.quantity()).isEqualTo(4_000);
                assertThat(large.publicationTimeMicros()).isEqualTo(TEN_AM + HOUR);   // as before the restart
                assertThat(large.flags()).containsExactly("LRGS");
            });

            clock.set(TEN_AM + 24 * HOUR);                                    // a trade on the day of the change
            service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 900)).join();
            TradePublication after = publications.all("AAPL").getLast();
            assertThat(after.quantity()).isEqualTo(900);
            assertThat(publications.all("AAPL")).hasSize(3);
            service.submit("AAPL", new LimitOrder(Side.SELL, 10_000, 4_000)).join();
            service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 4_000)).join();
            TradePublication large = publications.all("AAPL").getLast();
            assertThat(large.quantity()).isEqualTo(4_000);
            assertThat(large.flags()).isEmpty();                              // below the new threshold: at once
            assertThat(large.publicationTimeMicros()).isEqualTo(TEN_AM + 24 * HOUR);
        }
    }

    @Test
    @Rulebook("TT-007")
    void anUnreadableJournalStopsTheStart() throws Exception {
        try (MatchingService service = startService()) {
            trade(service);
            Files.delete(directory.resolve("AAPL").resolve("commands.journal"));
            assertThatThrownBy(() -> TradePublications.start(service, directory, POLICY))
                    .isInstanceOf(java.io.UncheckedIOException.class).hasMessageContaining("AAPL");
        }
    }

    private static EventBatch batch(long command, long timestamp, long... tradeSequences) {
        return new EventBatch(command, timestamp, java.util.Arrays.stream(tradeSequences)
                .mapToObj(s -> (io.github.ahmedberrada.lob.core.Event) new TradeExecuted(s, 2, 1, Side.BUY, 10_000, 1,
                        0, 0)).toList());
    }

    @Test
    @Rulebook("TT-006")
    void batchesThatArriveWhileStartingAreAppliedOnceInOrder() {
        TradePublications publications = new TradePublications(List.of(AAPL), POLICY);
        publications.onEvents("AAPL", batch(2, TEN_AM + 2, 4), null);   // already in the history
        publications.onEvents("AAPL", batch(3, TEN_AM + 3, 6), null);
        publications.initialize("AAPL", 2, List.of(batch(1, TEN_AM + 1, 2), batch(2, TEN_AM + 2, 4)));
        publications.onEvents("AAPL", batch(4, TEN_AM + 4, 8), null);

        assertThat(publications.all("AAPL")).extracting(TradePublication::eventSequence).containsExactly(2L, 4L, 6L, 8L);
    }

    @Test
    void pagesNeverSplitAPublicationTime() {
        TradePublications publications = new TradePublications(List.of(AAPL), POLICY);
        publications.initialize("AAPL", 0, List.of(batch(1, TEN_AM, 1, 2, 3), batch(2, TEN_AM + 5, 4)));

        TradePublications.Page first = publications.publishable("AAPL", Long.MIN_VALUE, TEN_AM + 10, 2);
        assertThat(first.publications()).extracting(TradePublication::eventSequence).containsExactly(1L, 2L, 3L);
        assertThat(first.complete()).isFalse();
        assertThat(first.next()).isEqualTo(TEN_AM);

        TradePublications.Page second = publications.publishable("AAPL", first.next(), TEN_AM + 10, 2);
        assertThat(second.publications()).extracting(TradePublication::eventSequence).containsExactly(4L);
        assertThat(second.complete()).isTrue();
        assertThat(second.next()).isEqualTo(TEN_AM + 10);

        TradePublications.Page empty = publications.publishable("AAPL", TEN_AM + 20, TEN_AM + 10, 2);
        assertThat(empty.publications()).isEmpty();
        assertThat(empty.next()).isEqualTo(TEN_AM + 20);                // a cursor never moves back
    }

    @Test
    void unknownInstrumentsAndEmptyPagesAreRefused() {
        TradePublications publications = new TradePublications(List.of(AAPL), POLICY);
        assertThatThrownBy(() -> publications.publishable("TSLA", 0, 0, 1))
                .isInstanceOf(RequestRefusedException.class);
        assertThatIllegalArgumentException().isThrownBy(() -> publications.publishable("AAPL", 0, 0, 0));
    }
}
