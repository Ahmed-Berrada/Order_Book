package io.github.ahmedberrada.lob.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.OrderAccepted;
import io.github.ahmedberrada.lob.core.OrderBook;
import io.github.ahmedberrada.lob.core.OrderReplaced;
import io.github.ahmedberrada.lob.core.RejectReason;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.ReplaceRejected;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.TimeInForce;
import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The large-in-scale threshold of hidden orders, checked before the instrument (PW-002, PW-003). */
class HiddenOrderServiceTest {

    /** Hidden from 50,000.00: 100.00 times 500 lots. */
    private static final InstrumentConfig AAPL = new InstrumentConfig("AAPL", new BigDecimal("0.01"), 10_000,
            new BigDecimal("1000.00")).withLargeInScaleOrder(new BigDecimal("50000"));
    private static final InstrumentConfig MSFT =
            new InstrumentConfig("MSFT", new BigDecimal("0.01"), 10_000, new BigDecimal("1000.00"));
    private static final JournalOptions OPTIONS = new JournalOptions(FsyncPolicy.OS, 500);

    @TempDir
    Path directory;

    private MatchingService start(IngressLimits limits) throws IOException {
        return MatchingService.start(directory, List.of(AAPL, MSFT), OPTIONS, () -> 1_000_000L, 100,
                CommandObserver.NONE, limits, Map.of(), Map.of());
    }

    private static LimitOrder hidden(long priceTicks, long quantity) {
        return LimitOrder.hidden(Side.SELL, priceTicks, quantity, TimeInForce.GTC);
    }

    private static void assertRefused(CompletableFuture<?> future, Reason reason) {
        assertThatThrownBy(future::join).isInstanceOf(CompletionException.class).cause()
                .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private static long orderId(EventBatch batch) {
        return batch.events().stream().filter(OrderAccepted.class::isInstance)
                .map(e -> ((OrderAccepted) e).orderId()).findFirst().orElseThrow();
    }

    @Test
    @Rulebook({"PW-002", "PW-006"})
    void aHiddenOrderMustBeLargeInScaleAtEntry() throws IOException {
        try (MatchingService service = start(IngressLimits.NONE)) {
            assertRefused(service.submit("AAPL", hidden(10_000, 499), 7, null), Reason.NOT_LARGE_IN_SCALE);
            assertRefused(service.submit("MSFT", hidden(10_000, 5_000), 7, null), Reason.NOT_LARGE_IN_SCALE);
            assertThat(service.state("AAPL").join().lastCommandSequence()).as("nothing journaled").isZero();

            long id = orderId(service.submit("AAPL", hidden(10_000, 500), 7, null).join());   // 50,000.00 exactly
            assertThat(id).as("the refused orders took no order ID").isEqualTo(1);
            assertThat(service.restingQuantity("AAPL", id).join()).isEqualTo(500);
            assertThat(service.submit("AAPL", new LimitOrder(Side.SELL, 10_000, 1), 7, null).join().events())
                    .as("a shown order of any size").hasSize(2);
            BookSnapshot book = service.book("AAPL", 10).join();
            assertThat(book.asks()).containsExactly(new OrderBook.Level(10_000, 1, 1));
            assertThat(book.bids()).isEmpty();
        }
        assertThatIllegalArgumentException().isThrownBy(() -> AAPL.withLargeInScaleOrder(BigDecimal.ZERO))
                .withMessageContaining("must be positive");
        assertThat(AAPL.withLargeInScaleOrder(null).isLargeInScale(1, Long.MAX_VALUE)).isFalse();
    }

    @Test
    @Rulebook("PW-003")
    void aReplaceOfAHiddenOrderIsAssessedAgainAndAnotherMemberLearnsNothing() throws IOException {
        try (MatchingService service = start(IngressLimits.NONE)) {
            long id = orderId(service.submit("AAPL", hidden(10_000, 600), 7, 2, null).join());
            assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 400), 7, null),
                    Reason.NOT_LARGE_IN_SCALE);
            assertThat(service.restingQuantity("AAPL", id).join()).as("unchanged").isEqualTo(600);
            assertThat(service.submit("AAPL", new ReplaceOrder(id, 12_500, 400), 7, 2, null).join().events())
                    .containsExactly(new OrderReplaced(3, id, Side.SELL, 12_500, 400, false),
                            new io.github.ahmedberrada.lob.core.OrderRested(4, id, Side.SELL, 12_500, 400, 0));
            // an order the sender may not replace is unknown to it, as any other order (MB-003, MB-007)
            assertThat(service.submit("AAPL", new ReplaceOrder(id, 100, 1), 8, null).join().events())
                    .containsExactly(new ReplaceRejected(5, id, RejectReason.UNKNOWN_ORDER));
            assertThat(service.submit("AAPL", new ReplaceOrder(id, 100, 1), 7, 3, null).join().events())
                    .containsExactly(new ReplaceRejected(6, id, RejectReason.UNKNOWN_ORDER));
            // the operator is assessed like the owner
            assertRefused(service.submit("AAPL", new ReplaceOrder(id, 100, 1), 0, null), Reason.NOT_LARGE_IN_SCALE);
            // a replace of a shown order is not assessed
            long shown = orderId(service.submit("AAPL", new LimitOrder(Side.SELL, 13_000, 1), 7, null).join());
            assertThat(service.submit("AAPL", new ReplaceOrder(shown, 13_000, 2), 7, null).join().events())
                    .hasSize(2);
        }
    }

    @Test
    @Rulebook("PW-003")
    void aRefusedReplaceIsNotAMessage() throws IOException {
        try (MatchingService service = start(new IngressLimits(2, 0, 0))) {
            long id = orderId(service.submit("AAPL", hidden(10_000, 600), 7, null).join());
            for (int i = 0; i < 3; i++) {
                assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 1), 7, null),
                        Reason.NOT_LARGE_IN_SCALE);
            }
            assertThat(service.submit("AAPL", new ReplaceOrder(id, 10_000, 550), 7, null).join().events())
                    .as("the second message of the second").hasSize(1);
            assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 520), 7, null), Reason.THROTTLED);
        }
    }
}
