package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.core.Event;
import io.github.ahmedberrada.lob.core.RejectReason;
import io.github.ahmedberrada.lob.core.ResumeTrader;
import io.github.ahmedberrada.lob.core.SuspendTrader;
import io.github.ahmedberrada.lob.core.TraderCommandRejected;
import io.github.ahmedberrada.lob.core.TraderSuspended;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.springframework.stereotype.Component;

/**
 * A trader's kill switch (RK-012) in every instrument, for the trader endpoints and a trader's FIX session (RK-015):
 * an instrument where the trader is already in the state asked counts as done, so that a request that failed half-way
 * can be repeated until the trader is in that state everywhere.
 */
@Component
class TraderKillSwitch {

    private final MatchingService service;
    private final TracedCommands traced;

    TraderKillSwitch(MatchingService service, TracedCommands traced) {
        this.service = service;
        this.traced = traced;
    }

    /** Suspends the trader everywhere; the number of its open orders cancelled. */
    CompletableFuture<Long> suspend(long memberId, long traderId) {
        List<CompletableFuture<Long>> commands = service.instruments().stream().map(instrument ->
                traced.submit(instrument.symbol(), new SuspendTrader(memberId, traderId)).thenApply(batch -> {
                    Event first = batch.events().getFirst();
                    if (alreadyDone(first)) {
                        return 0L;
                    }
                    reject(first);
                    return ((TraderSuspended) first).cancelledOrders();
                })).toList();
        return CompletableFuture.allOf(commands.toArray(CompletableFuture[]::new))
                .thenApply(done -> commands.stream().mapToLong(CompletableFuture::join).sum());
    }

    /** Lifts the trader's suspension everywhere. */
    CompletableFuture<Void> resume(long memberId, long traderId) {
        List<CompletableFuture<?>> commands = service.instruments().stream().map(instrument ->
                traced.submit(instrument.symbol(), new ResumeTrader(memberId, traderId))
                        .thenAccept(batch -> {
                            Event first = batch.events().getFirst();
                            if (!alreadyDone(first)) {
                                reject(first);
                            }
                        }))
                .collect(java.util.stream.Collectors.toList());
        return CompletableFuture.allOf(commands.toArray(CompletableFuture[]::new));
    }

    /**
     * Whether the engine refused a suspension or a resume because the trader is already in that state: for a
     * configured trader, whose member and trader IDs are positive, that is the only {@code INVALID_TRADER} (RK-012).
     */
    private static boolean alreadyDone(Event first) {
        return first instanceof TraderCommandRejected rejected && rejected.reason() == RejectReason.INVALID_TRADER;
    }

    static void reject(Event first) {
        if (first instanceof TraderCommandRejected rejected) {
            throw new TraderCommandRejectedException(rejected.memberId(), rejected.traderId(), rejected.reason());
        }
    }
}
