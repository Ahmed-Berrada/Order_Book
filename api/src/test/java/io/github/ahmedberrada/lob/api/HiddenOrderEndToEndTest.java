package io.github.ahmedberrada.lob.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.marketdata.BookLevel;
import io.github.ahmedberrada.lob.marketdata.binary.BinaryFeedClient;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A hidden order of the large-in-scale waiver as the public and its member see it, on the running application: the
 * REST book, the WebSocket feed and the binary feed, their snapshots and the images a reconnecting client is given,
 * and the trades it makes (PW-001 to PW-006).
 */
class HiddenOrderEndToEndTest {

    @TempDir
    Path directory;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();
    private int port;

    /** Collects every text message of a connection. */
    private static final class Listener implements WebSocket.Listener {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                messages.add(partial.toString());
                partial.setLength(0);
            }
            socket.request(1);
            return null;
        }
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode order(String body, int status) throws Exception {
        HttpResponse<String> response = send("POST", "/api/v1/instruments/AAPL/orders", body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }

    private JsonNode get(String path) throws Exception {
        HttpResponse<String> response = send("GET", path, null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private JsonNode next(Listener listener) throws Exception {
        String message = listener.messages.poll(5, TimeUnit.SECONDS);
        assertThat(message).as("message received").isNotNull();
        return json.readTree(message);
    }

    private static void await(BinaryFeedClient consumer, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            consumer.poll(100);
        }
    }

    @Test
    @Rulebook({"PW-001", "PW-002", "PW-003", "PW-006"})
    void aHiddenOrderIsInNoPublicViewAndItsTradesArePublishedAsTrades() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        int streamPort;
        int servicePort;
        try (DatagramSocket udp = new DatagramSocket(0, loopback); ServerSocket tcp = new ServerSocket(0)) {
            streamPort = udp.getLocalPort();
            servicePort = tcp.getLocalPort();
        }
        InetSocketAddress stream = new InetSocketAddress(loopback, streamPort);
        InetSocketAddress service = new InetSocketAddress(loopback, servicePort);
        try (ConfigurableApplicationContext venue = new SpringApplicationBuilder(LobEngineApplication.class)
                .run("--server.port=0", "--lob.data-directory=" + directory, "--lob.fsync=OS",
                        "--lob.security.enabled=false", "--lob.fix.enabled=false",
                        "--lob.binary-feed.stream-port=" + streamPort, "--lob.binary-feed.service-port=" + servicePort,
                        "--lob.transparency.instruments[0].symbol=AAPL",
                        "--lob.transparency.instruments[0].large-in-scale-order=50000",
                        "--lob.transparency.instruments[0].large-in-scale[0].minimum-value=50000",
                        "--lob.transparency.instruments[0].large-in-scale[0].deferral=MINUTES_60");
                BinaryFeedClient consumer = new BinaryFeedClient(stream, service).start()) {
            port = ((WebServerApplicationContext) venue).getWebServer().getPort();
            Listener early = new Listener();
            WebSocket earlySocket = http.newWebSocketBuilder()
                    .buildAsync(URI.create("ws://localhost:" + port + "/api/v1/market-data/AAPL"), early).get();
            assertThat(next(early).get("type").asString()).isEqualTo("snapshot");

            order("{\"side\":\"SELL\",\"type\":\"LIMIT\",\"price\":\"185.30\",\"quantity\":10}", 201);
            assertThat(next(early).get("asks").toString())
                    .isEqualTo("[{\"price\":\"185.30\",\"quantity\":10,\"orders\":1}]");
            // 300 at 185.25 is worth 55,575.00: large in scale
            JsonNode hidden = order("{\"side\":\"SELL\",\"type\":\"LIMIT\",\"price\":\"185.25\",\"quantity\":300,"
                    + "\"hidden\":true}", 201);
            assertThat(hidden.get("status").asString()).isEqualTo("NEW");
            assertThat(hidden.get("restingQuantity").asLong()).isEqualTo(300);
            long hiddenId = hidden.get("orderId").asLong();
            // 100 at 185.00 is worth 18,500.00: refused, never journaled
            JsonNode small = order("{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"185.00\",\"quantity\":100,"
                    + "\"hidden\":true}", 422);
            assertThat(small.get("reason").asString()).isEqualTo("NOT_LARGE_IN_SCALE");
            order("{\"side\":\"BUY\",\"type\":\"MARKET\",\"quantity\":1,\"hidden\":true}", 400);
            HttpResponse<String> replace = send("PUT", "/api/v1/instruments/AAPL/orders/" + hiddenId,
                    "{\"price\":\"185.25\",\"quantity\":200}");
            assertThat(replace.statusCode()).as(replace.body()).isEqualTo(422);
            assertThat(replace.body()).contains("NOT_LARGE_IN_SCALE");

            // the member sees its order; the public sees nothing of it
            JsonNode status = get("/api/v1/instruments/AAPL/orders/" + hiddenId);
            assertThat(status.get("restingQuantity").asLong()).isEqualTo(300);
            JsonNode book = get("/api/v1/instruments/AAPL/book");
            assertThat(book.get("asks").toString()).isEqualTo("[{\"price\":\"185.30\",\"quantity\":10,\"orders\":1}]");
            assertThat(book.get("bids").toString()).isEqualTo("[]");
            Listener late = new Listener();
            WebSocket lateSocket = http.newWebSocketBuilder()
                    .buildAsync(URI.create("ws://localhost:" + port + "/api/v1/market-data/AAPL"), late).get();
            JsonNode snapshot = next(late);
            assertThat(snapshot.get("asks").toString())
                    .isEqualTo("[{\"price\":\"185.30\",\"quantity\":10,\"orders\":1}]");
            assertThat(snapshot.get("bids").toString()).isEqualTo("[]");

            // a buy at 185.30 trades with the hidden order, at its better price: a trade, and no level
            JsonNode taker = order("{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"185.30\",\"quantity\":20}", 201);
            assertThat(taker.get("trades").get(0).get("makerOrderId").asLong()).isEqualTo(hiddenId);
            for (Listener listener : List.of(early, late)) {
                JsonNode update = next(listener);
                assertThat(update.get("trades").toString())
                        .isEqualTo("[{\"price\":\"185.25\",\"quantity\":20,\"aggressor\":\"BUY\"}]");
                assertThat(update.get("asks").toString()).isEqualTo("[]");
                assertThat(update.get("bids").toString()).isEqualTo("[]");
                assertThat(update.get("bestAsk").toString())
                        .isEqualTo("{\"price\":\"185.30\",\"quantity\":10,\"orders\":1}");
            }
            // its remainder, 280 at 185.25 (51,870.00), trades large in scale: deferred, so on no feed at all
            order("{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"185.25\",\"quantity\":280,\"timeInForce\":\"IOC\"}",
                    201);
            order("{\"side\":\"SELL\",\"type\":\"LIMIT\",\"price\":\"185.40\",\"quantity\":1}", 201);
            for (Listener listener : List.of(early, late)) {
                JsonNode update = next(listener);
                assertThat(update.get("asks").toString())
                        .isEqualTo("[{\"price\":\"185.40\",\"quantity\":1,\"orders\":1}]");
                assertThat(update.get("trades").toString()).isEqualTo("[]");
            }
            assertThat(get("/api/v1/instruments/AAPL/trades").get("trades").toString())
                    .contains("\"quantity\":20").doesNotContain("\"quantity\":280");

            // the binary feed, as its live consumer and as a consumer starting now, from a snapshot
            List<BookLevel> asks = List.of(new BookLevel(18_530, 10, 1), new BookLevel(18_540, 1, 1));
            await(consumer, () -> consumer.asks("AAPL").equals(asks));
            assertThat(consumer.asks("AAPL")).isEqualTo(asks);
            assertThat(consumer.bids("AAPL")).isEmpty();
            assertThat(consumer.feedSequence("AAPL")).as("a feed update per public change only").isEqualTo(3);
            consumer.close();                                      // and back, on the same port
            try (BinaryFeedClient reconnected = new BinaryFeedClient(stream, service).start()) {
                assertThat(reconnected.snapshots()).isPositive();
                await(reconnected, () -> reconnected.asks("AAPL").equals(asks));
                assertThat(reconnected.asks("AAPL")).isEqualTo(asks);
                assertThat(reconnected.bids("AAPL")).isEmpty();
            }
            earlySocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
            lateSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
    }
}
