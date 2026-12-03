package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.fix.FixGateway;
import java.util.concurrent.CompletableFuture;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * A FIX session's kill switch (RK-015, docs/interfaces/rest-api.md): the session is logged out and blocked, and a
 * trader's session suspends its trader (RK-012). Only with the FIX gateway; it needs the ADMIN role (AC-004).
 */
@RestController
@RequestMapping("/api/v1/fix/sessions/{compId}")
@ConditionalOnBooleanProperty("lob.fix.enabled")
class FixSessionController {

    private final FixGateway gateway;
    private final TraderKillSwitch killSwitch;

    FixSessionController(FixGateway gateway, TraderKillSwitch killSwitch) {
        this.gateway = gateway;
        this.killSwitch = killSwitch;
    }

    /**
     * Blocks the session first, so that it sends no new order, then, for a trader's session, suspends the trader
     * everywhere, which cancels or refuses an order the session was already submitting too (RK-015). Repeatable until
     * it succeeds everywhere.
     */
    @PutMapping("/suspension")
    CompletableFuture<FixSessionSuspensionResponse> suspend(@PathVariable String compId) {
        FixGateway.SessionOwner owner = owner(compId);
        gateway.suspend(compId);
        CompletableFuture<Long> cancelled = owner.traderId() == 0 ? CompletableFuture.completedFuture(0L)
                : killSwitch.suspend(owner.memberId(), owner.traderId());
        return cancelled.thenApply(n -> response(compId, owner, true, n));
    }

    /** Resumes a trader's trader everywhere first, then lets the session log on again. */
    @DeleteMapping("/suspension")
    CompletableFuture<FixSessionSuspensionResponse> resume(@PathVariable String compId) {
        FixGateway.SessionOwner owner = owner(compId);
        CompletableFuture<Void> resumed = owner.traderId() == 0 ? CompletableFuture.completedFuture(null)
                : killSwitch.resume(owner.memberId(), owner.traderId());
        return resumed.thenApply(done -> {
            gateway.resume(compId);
            return response(compId, owner, false, 0);
        });
    }

    /** A drop copy session, or a CompID the gateway does not serve, is not found. */
    private FixGateway.SessionOwner owner(String compId) {
        return gateway.owner(compId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "no member FIX session " + compId + " (lob.fix.members)"));
    }

    private static FixSessionSuspensionResponse response(String compId, FixGateway.SessionOwner owner,
            boolean suspended, long cancelled) {
        return new FixSessionSuspensionResponse(compId, owner.memberId(), owner.traderId(), suspended, cancelled);
    }
}
