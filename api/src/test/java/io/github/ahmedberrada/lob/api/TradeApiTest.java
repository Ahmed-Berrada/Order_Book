package io.github.ahmedberrada.lob.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.marketdata.MarketDataMessage;
import io.github.ahmedberrada.lob.marketdata.MarketDataMessage.Update;
import io.github.ahmedberrada.lob.marketdata.MarketDataPublisher;
import io.github.ahmedberrada.lob.marketdata.Trade;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/** The post-trade publications over REST, and what the level-2 feed shows of the same trades (ADR-0029). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(ManualVenueClock.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TradeApiTest {

    @DynamicPropertySource
    static void venue(DynamicPropertyRegistry registry) {
        TemporaryVenue.register(registry);
        registry.add("lob.transparency.mic", () -> "XLOB");
        registry.add("lob.transparency.instruments[0].symbol", () -> "AAPL");
        registry.add("lob.transparency.instruments[0].isin", () -> "US0378331005");
        registry.add("lob.transparency.instruments[0].large-in-scale[0].minimum-value", () -> "400000");
        registry.add("lob.transparency.instruments[0].large-in-scale[0].deferral", () -> "MINUTES_60");
        registry.add("lob.transparency.instruments[0].large-in-scale[1].minimum-value", () -> "1000000");
        registry.add("lob.transparency.instruments[0].large-in-scale[1].deferral", () -> "END_OF_DAY");
    }

    @Autowired
    MockMvcTester mvc;

    @Autowired
    AtomicLong venueClock;

    @Autowired
    MarketDataPublisher publisher;

    private void limit(String side, String price, long quantity) {
        assertThat(mvc.post().uri("/api/v1/instruments/AAPL/orders").contentType(MediaType.APPLICATION_JSON)
                .content("{\"side\":\"%s\",\"type\":\"LIMIT\",\"price\":\"%s\",\"quantity\":%d}"
                        .formatted(side, price, quantity))).hasStatus(HttpStatus.CREATED);
    }

    /** A resting sell of 5,000 at 100.00; a buy of 100 (10,000.00), then of 4,000 (400,000.00: large in scale). */
    private void trade() {
        limit("SELL", "100.00", 5_000);
        limit("BUY", "100.00", 100);
        limit("BUY", "100.00", 4_000);
    }

    @Test
    @Rulebook({"TT-001", "TT-002", "TT-003"})
    void aTradeIsPublishedAtOnceWithItsTransparencyFields() {
        trade();
        venueClock.addAndGet(1);

        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades")).hasStatusOk().bodyJson().isStrictlyEqualTo("""
                {"symbol":"AAPL","asOf":"2026-12-02T10:00:00Z","next":"2026-12-02T10:00:00Z","complete":true,
                 "trades":[{"transactionId":"AAPL0000000000000000004","tradeTime":"2026-12-02T10:00:00Z",
                   "publicationTime":"2026-12-02T10:00:00Z","instrumentIdType":"ISIN","instrumentId":"US0378331005",
                   "price":"100.00","currency":"EUR","quantity":100,"venue":"XLOB","flags":[]}]}""");
        assertThat(mvc.get().uri("/api/v1/instruments/MSFT/trades")).hasStatusOk().bodyJson()
                .extractingPath("$.trades.length()").isEqualTo(0);
    }

    @Test
    @Rulebook({"TT-006", "TT-004", "TT-008"})
    void aDeferredTradeIsNowhereBeforeItsTimeAndOnTheEndpointFromIt() {
        List<MarketDataMessage> feed = new CopyOnWriteArrayList<>();
        publisher.subscribe("AAPL", feed::add);
        trade();

        // the feed: the small trade at once, the large one never, though its effect on the book is shown
        List<Update> updates = feed.stream().skip(1).map(Update.class::cast).toList();
        assertThat(updates).flatMap(Update::trades).containsExactly(new Trade(10_000, 100, Side.BUY));
        assertThat(updates.getLast().asks()).isNotEmpty();

        venueClock.set(ManualVenueClock.TEN_AM + ManualVenueClock.HOUR);    // at its time: one microsecond short
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades")).bodyJson()
                .extractingPath("$.trades.length()").isEqualTo(1);
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?since=2026-12-02T10:00:00Z")).bodyJson()
                .isLenientlyEqualTo("{\"trades\":[],\"next\":\"2026-12-02T10:59:59.999999Z\"}");

        venueClock.addAndGet(1);
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?since=2026-12-02T10:00:00Z")).hasStatusOk()
                .bodyJson().isLenientlyEqualTo("""
                {"complete":true,"trades":[{"transactionId":"AAPL0000000000000000006","quantity":4000,
                  "tradeTime":"2026-12-02T10:00:00Z","publicationTime":"2026-12-02T11:00:00Z","flags":["LRGS"]}]}""");
    }

    @Test
    void aLimitedPageGivesTheCursorOfTheNext() {
        trade();
        venueClock.set(ManualVenueClock.TEN_AM + 2 * ManualVenueClock.HOUR);
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?limit=1")).bodyJson().isLenientlyEqualTo("""
                {"complete":false,"next":"2026-12-02T10:00:00Z","trades":[{"quantity":100}]}""");
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?limit=1&since=2026-12-02T10:00:00Z")).bodyJson()
                .isLenientlyEqualTo("{\"complete\":true,\"trades\":[{\"quantity\":4000}]}");
    }

    @Test
    @Rulebook({"TT-006", "RS-006"})
    void aWallClockSteppingBackNeverHidesATradeFromACursor() {
        limit("SELL", "100.00", 10);                                       // stamped 10:00:00
        venueClock.addAndGet(1_000_000);
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades")).bodyJson()
                .isLenientlyEqualTo("{\"next\":\"2026-12-02T10:00:00.999999Z\",\"trades\":[]}");

        venueClock.addAndGet(-500_000);                                    // NTP steps the wall clock back
        limit("BUY", "100.00", 10);                                        // trades, at the time already served
        venueClock.addAndGet(10_000_000);
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?since=2026-12-02T10:00:00.999999Z")).bodyJson()
                .isLenientlyEqualTo("""
                {"trades":[{"quantity":10,"tradeTime":"2026-12-02T10:00:01Z","publicationTime":"2026-12-02T10:00:01Z"}]}""");
    }

    @Test
    @Rulebook("OE-001")
    void unknownInstrumentsAndLimitsOutOfRangeAreRefused() {
        assertThat(mvc.get().uri("/api/v1/instruments/TSLA/trades")).hasStatus(HttpStatus.NOT_FOUND).bodyJson()
                .isLenientlyEqualTo("{\"reason\":\"UNKNOWN_INSTRUMENT\"}");
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?limit=0")).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?limit=1001")).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?since=yesterday")).hasStatus(HttpStatus.BAD_REQUEST);
        // instants Java holds, but microseconds since the epoch do not
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?since=+300000-01-01T00:00:00Z"))
                .hasStatus(HttpStatus.BAD_REQUEST).bodyJson().extractingPath("$.detail").asString()
                .contains("out of range");
        assertThat(mvc.get().uri("/api/v1/instruments/AAPL/trades?since=-300000-01-01T00:00:00Z"))
                .hasStatus(HttpStatus.BAD_REQUEST);
    }
}
