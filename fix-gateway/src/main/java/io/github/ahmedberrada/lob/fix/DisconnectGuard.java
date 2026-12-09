package io.github.ahmedberrada.lob.fix;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import quickfix.SessionID;

/**
 * Cancel on disconnect (RK-016): when a session configured for it goes from logged on to logged out, its party's
 * orders are cancelled once its grace period has passed, unless it has logged on again by then. Logouts the venue
 * causes itself, a session's kill switch (RK-015) or the gateway stopping, are not passed here.
 *
 * <p>Logons and logouts arrive on QuickFIX/J threads, the timers fire on the scheduler's: each session has at most one
 * pending cancel, and whichever of its timer and its next logon takes it from the map first wins, so a session that
 * has logged on again is never cancelled for the disconnection before.
 */
final class DisconnectGuard implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DisconnectGuard.class);

    /** Runs a task once after a delay. Replaced in tests by a scheduler whose time they move. */
    @FunctionalInterface
    interface Scheduler {
        /** Schedules {@code task} after {@code delay}; the result cancels it if it has not run yet. */
        Runnable schedule(Runnable task, Duration delay);
    }

    /** A scheduler on one daemon thread of its own, for the venue. */
    static final class ThreadScheduler implements Scheduler, AutoCloseable {
        private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "lob-fix-cancel-on-disconnect");
            thread.setDaemon(true);
            return thread;
        });

        @Override
        public Runnable schedule(Runnable task, Duration delay) {
            ScheduledFuture<?> future = executor.schedule(task, delay.toNanos(), TimeUnit.NANOSECONDS);
            return () -> future.cancel(false);
        }

        @Override
        public void close() {
            executor.shutdownNow();
        }
    }

    /** A cancel waiting for its session's grace period to end. */
    private static final class Pending {
        private volatile Runnable timer;

        void cancel() {
            Runnable t = timer;
            if (t != null) {
                t.run();
            }
        }
    }

    private final Map<SessionID, Duration> graces;
    private final Scheduler scheduler;
    private final Consumer<SessionID> cancel;
    private final Map<SessionID, Pending> pending = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /**
     * @param graces    the grace period of each session that cancels on disconnect; the others are ignored
     * @param scheduler where the grace periods are timed
     * @param cancel    cancels a session's party's orders
     */
    DisconnectGuard(Map<SessionID, Duration> graces, Scheduler scheduler, Consumer<SessionID> cancel) {
        this.graces = Map.copyOf(graces);
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.cancel = Objects.requireNonNull(cancel, "cancel");
    }

    /** A session logged on: a cancel still pending for its last disconnection is dropped. */
    void loggedOn(SessionID session) {
        Pending dropped = pending.remove(session);
        if (dropped != null) {
            dropped.cancel();
            LOG.info("FIX session {} logged on again within its grace period: its orders are not cancelled", session);
        }
    }

    /** A logged-on session disconnected, of its own accord or by a dropped connection or a heartbeat timeout. */
    void loggedOut(SessionID session) {
        Duration grace = graces.get(session);
        if (grace == null || closed) {
            return;
        }
        if (grace.isZero()) {
            LOG.warn("FIX session {} disconnected: cancelling its orders (cancel on disconnect)", session);
            cancel.accept(session);
            return;
        }
        LOG.warn("FIX session {} disconnected: its orders are cancelled unless it logs on within {}", session, grace);
        Pending armed = new Pending();
        Pending previous = pending.put(session, armed);
        if (previous != null) {
            previous.cancel();
        }
        armed.timer = scheduler.schedule(() -> {
            if (!closed && pending.remove(session, armed)) {
                LOG.warn("FIX session {} did not log on within {}: cancelling its orders (cancel on disconnect)",
                        session, grace);
                cancel.accept(session);
            }
        }, grace);
    }

    /** Whether a session's orders are due to be cancelled when its grace period ends. */
    boolean isPending(SessionID session) {
        return pending.containsKey(session);
    }

    /** The gateway is stopping: no cancel is started from now on, and those pending are dropped. */
    @Override
    public void close() {
        closed = true;
        pending.values().forEach(Pending::cancel);
        pending.clear();
    }
}
