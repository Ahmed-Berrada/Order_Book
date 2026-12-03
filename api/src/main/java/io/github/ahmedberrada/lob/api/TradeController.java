package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.marketdata.transparency.TradePublications;
import io.github.ahmedberrada.lob.service.MatchingService;
import io.github.ahmedberrada.lob.service.RequestRefusedException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Post-trade publication of an instrument's trades (TT-001 to TT-008, docs/interfaces/rest-api.md). */
@RestController
@RequestMapping("/api/v1/instruments")
class TradeController {

    private final MatchingService service;
    private final TradePublications publications;
    private final TimeSource time;

    TradeController(MatchingService service, TradePublications publications, TimeSource time) {
        this.service = service;
        this.publications = publications;
        this.time = time;
    }

    /**
     * The trades made public after {@code since} (all of them without it), in the order they became public, up to
     * the venue's time less one microsecond: a deferred trade is never shown before its publication time (TT-006).
     * The venue's time is read first, then a read is queued behind the instrument's commands: once it completes,
     * every trade stamped before that time has reached the publications, so a later request from {@code next}
     * misses none. The venue's clock never goes back (VenueConfiguration), so no later command is stamped before a
     * time already served, whatever NTP does to the wall clock.
     *
     * @throws ResponseStatusException {@code 400} if {@code since} is beyond what microseconds since the epoch hold
     */
    @GetMapping("/{symbol}/trades")
    CompletableFuture<TradesResponse> trades(@PathVariable String symbol,
            @RequestParam(required = false) Instant since,
            @RequestParam(defaultValue = "1000") @Min(1) @Max(1000) int limit) {
        if (service.instrument(symbol).isEmpty()) {
            throw new RequestRefusedException(RequestRefusedException.Reason.UNKNOWN_INSTRUMENT, symbol);
        }
        long horizon = time.nowMicros() - 1;
        long after;
        try {
            after = since == null ? Long.MIN_VALUE : Timestamps.micros(since);
        } catch (ArithmeticException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "since is out of range: microseconds since the epoch cannot hold " + since, e);
        }
        return service.phase(symbol).thenApply(phase ->
                TradesResponse.of(symbol, horizon, publications.publishable(symbol, after, horizon, limit)));
    }
}
