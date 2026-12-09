package io.github.ahmedberrada.lob.fix;

import io.github.ahmedberrada.lob.core.SelfTradeMode;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;

/** A complete venue for gateway tests: journals, service and FIX acceptor in a temporary directory. */
final class FixVenue implements AutoCloseable {

    /** Hidden orders from 50,000.00 (PW-002). */
    static final InstrumentConfig AAPL = new InstrumentConfig("AAPL", new BigDecimal("0.01"), 1_000,
            new BigDecimal("10000.00")).withLargeInScaleOrder(new BigDecimal("50000"));

    final MatchingService service;
    final FixGateway gateway;
    final int port;

    FixVenue(Path directory, int port) throws Exception {
        this(directory, port, SelfTradeMode.CANCEL_NEWEST);
    }

    FixVenue(Path directory, int port, SelfTradeMode selfTradeMode) throws Exception {
        this(directory, port, selfTradeMode, LogonAuthenticator.ALLOW_ALL);
    }

    FixVenue(Path directory, int port, SelfTradeMode selfTradeMode, LogonAuthenticator authenticator)
            throws Exception {
        this(directory, port, selfTradeMode, authenticator, null);
    }

    FixVenue(Path directory, int port, SelfTradeMode selfTradeMode, LogonAuthenticator authenticator, FixTls tls)
            throws Exception {
        this.port = port;
        this.service = MatchingService.start(directory.resolve("journals"), List.of(AAPL),
                new JournalOptions(FsyncPolicy.OS, 0), TimeSource.system(), 1_000);
        this.gateway = FixGateway.start(service, new FixGatewayConfig("127.0.0.1", port, "LOB",
                List.of("MEMBER1", "MEMBER2"), List.of("RISK"), directory.resolve("fix-store"), selfTradeMode),
                authenticator, tls);
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Override
    public void close() throws IOException {
        gateway.close();
        service.close();
    }
}
