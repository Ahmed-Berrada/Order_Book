package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.core.MemberLimits;
import io.github.ahmedberrada.lob.core.SetTraderLimits;
import io.github.ahmedberrada.lob.core.TraderState;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import io.github.ahmedberrada.lob.service.MatchingService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Traders' limits and their kill switch, across every instrument (docs/interfaces/rest-api.md). Only a trader
 * configured under its member (MB-005); they need the ADMIN role (AC-004, AC-016).
 */
@RestController
@RequestMapping("/api/v1/members/{memberId}/traders/{traderId}")
class TraderController {

    private final MatchingService service;
    private final TracedCommands traced;
    private final LobProperties properties;
    private final TraderKillSwitch killSwitch;

    TraderController(MatchingService service, TracedCommands traced, LobProperties properties,
            TraderKillSwitch killSwitch) {
        this.killSwitch = killSwitch;
        this.traced = traced;
        this.service = service;
        this.properties = properties;
    }

    @GetMapping
    CompletableFuture<TraderResponse> trader(@PathVariable @Positive long memberId,
            @PathVariable @Positive long traderId) {
        configured(memberId, traderId);
        return states(memberId, traderId);
    }

    /** The trader's own limits (RK-009). */
    @PutMapping("/limits")
    CompletableFuture<TraderResponse> setLimits(@PathVariable @Positive long memberId,
            @PathVariable @Positive long traderId, @Valid @RequestBody LimitsRequest request) {
        configured(memberId, traderId);
        List<CompletableFuture<?>> commands = service.instruments().stream().map(instrument -> traced.submit(
                        instrument.symbol(), new SetTraderLimits(memberId, traderId, request.toLimits(instrument)))
                .thenAccept(batch -> TraderKillSwitch.reject(batch.events().getFirst())))
                .collect(java.util.stream.Collectors.toList());
        return CompletableFuture.allOf(commands.toArray(CompletableFuture[]::new))
                .thenCompose(done -> states(memberId, traderId));
    }

    /**
     * The trader's kill switch (RK-012), in every instrument: one where the trader is already suspended counts as
     * done, so that a request that failed half-way can be repeated until the trader is suspended everywhere.
     */
    @PutMapping("/suspension")
    CompletableFuture<TraderSuspensionResponse> suspend(@PathVariable @Positive long memberId,
            @PathVariable @Positive long traderId) {
        configured(memberId, traderId);
        return killSwitch.suspend(memberId, traderId)
                .thenApply(cancelled -> new TraderSuspensionResponse(memberId, traderId, true, cancelled));
    }

    /** Lifts the suspension in every instrument; one where the trader is not suspended counts as done. */
    @DeleteMapping("/suspension")
    CompletableFuture<TraderSuspensionResponse> resume(@PathVariable @Positive long memberId,
            @PathVariable @Positive long traderId) {
        configured(memberId, traderId);
        return killSwitch.resume(memberId, traderId)
                .thenApply(done -> new TraderSuspensionResponse(memberId, traderId, false, 0));
    }

    /** A trader not configured under the member is not found: the API acts for the venue's traders only (AC-016). */
    private void configured(long memberId, long traderId) {
        if (!properties.hasTrader(memberId, traderId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "member " + memberId + " has no trader " + traderId + " (lob.members[].traders)");
        }
    }

    private CompletableFuture<TraderResponse> states(long memberId, long traderId) {
        List<InstrumentConfig> instruments = service.instruments();
        List<CompletableFuture<TraderResponse.InstrumentState>> futures = instruments.stream().map(instrument ->
                service.state(instrument.symbol()).thenApply(state -> TraderResponse.InstrumentState.of(instrument,
                        state.engine().traders().stream()
                                .filter(t -> t.memberId() == memberId && t.traderId() == traderId).findFirst()
                                .orElse(new TraderState(memberId, traderId, MemberLimits.NONE, false, 0))))).toList();
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).thenApply(done ->
                new TraderResponse(memberId, traderId, futures.stream().map(CompletableFuture::join).toList()));
    }
}
