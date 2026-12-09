package io.github.ahmedberrada.lob.fix;

import io.github.ahmedberrada.lob.core.SelfTradeInstruction;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import quickfix.Acceptor;
import quickfix.ConfigError;
import quickfix.DefaultMessageFactory;
import quickfix.FileStoreFactory;
import quickfix.SLF4JLogFactory;
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.ThreadedSocketAcceptor;

/**
 * The FIX acceptor: one session per member or trader of a member, persistent sequence numbers, messages validated
 * against the FIX 4.4 data dictionary (ADR-0006).
 */
public final class FixGateway implements AutoCloseable {

    static final String BEGIN_STRING = "FIX.4.4";

    /** Who a member session acts for: its member and the trader of it, 0 for the member itself (MB-005). */
    public record SessionOwner(long memberId, long traderId) {
    }

    private final Acceptor acceptor;
    private final FixApplication application;
    private final FixGatewayConfig config;
    private final Runnable stopTimers;              // stops the venue's own cancel-on-disconnect timers, if any

    private FixGateway(Acceptor acceptor, FixApplication application, FixGatewayConfig config, Runnable stopTimers) {
        this.acceptor = acceptor;
        this.application = application;
        this.config = config;
        this.stopTimers = stopTimers;
    }

    /** Starts accepting member connections. */
    public static FixGateway start(MatchingService service, FixGatewayConfig config) throws ConfigError {
        return start(service, config, LogonAuthenticator.ALLOW_ALL);
    }

    /** Starts accepting member connections; a session logs on only if the authenticator accepts it. */
    public static FixGateway start(MatchingService service, FixGatewayConfig config,
            LogonAuthenticator authenticator) throws ConfigError {
        return start(service, config, authenticator, null);
    }

    /** Like {@link #start(MatchingService, FixGatewayConfig, LogonAuthenticator)}, over TLS unless {@code tls} is null. */
    public static FixGateway start(MatchingService service, FixGatewayConfig config,
            LogonAuthenticator authenticator, FixTls tls) throws ConfigError {
        return start(service, config, authenticator, tls, null);
    }

    /**
     * Like {@link #start(MatchingService, FixGatewayConfig, LogonAuthenticator, FixTls)}, timing grace periods (RK-016)
     * on {@code scheduler}, or on a thread of its own if null.
     */
    static FixGateway start(MatchingService service, FixGatewayConfig config, LogonAuthenticator authenticator,
            FixTls tls, DisconnectGuard.Scheduler scheduler) throws ConfigError {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(authenticator, "authenticator");
        SessionSettings settings = settings(config, tls);
        List<SessionID> dropCopies = config.dropCopyCompIds().stream()
                .map(target -> new SessionID(BEGIN_STRING, config.senderCompId(), target)).toList();
        Map<SessionID, SelfTradeInstruction> selfTrade = new HashMap<>();
        Map<SessionID, Long> traders = new HashMap<>();
        for (String member : config.memberCompIds()) {
            SessionID session = new SessionID(BEGIN_STRING, config.senderCompId(), member);
            selfTrade.put(session, new SelfTradeInstruction(config.memberId(member), config.selfTradeMode()));
            if (config.traderId(member) != 0) {
                traders.put(session, config.traderId(member));                   // MB-005
            }
        }
        FixApplication application = new FixApplication(service, dropCopies, selfTrade, traders, authenticator);
        application.namedTraders(config::isTraderOf);                     // MB-009
        Runnable stopTimers = () -> { };
        try {
            if (!config.cancelOnDisconnect().isEmpty()) {                 // RK-016
                Map<SessionID, Duration> graces = new HashMap<>();
                config.cancelOnDisconnect().forEach((compId, policy) ->
                        graces.put(new SessionID(BEGIN_STRING, config.senderCompId(), compId), policy.grace()));
                if (scheduler == null) {
                    DisconnectGuard.ThreadScheduler thread = new DisconnectGuard.ThreadScheduler();
                    scheduler = thread;
                    stopTimers = thread::close;
                }
                application.cancelOnDisconnect(graces, scheduler);
            }
            service.addListener(application);
            ThreadedSocketAcceptor acceptor = new ThreadedSocketAcceptor(application,
                    new FileStoreFactory(settings), settings, new SLF4JLogFactory(settings),
                    new DefaultMessageFactory());
            if (tls != null && tls.bindCertificateToCompId()) {          // AC-013
                PeerCertificates peers = new PeerCertificates();
                acceptor.setIoFilterChainBuilder(chain -> chain.addLast("lob-peer-certificates", peers));
                application.bindCertificates(peers);
            }
            acceptor.start();
            return new FixGateway(acceptor, application, config, stopTimers);
        } catch (ConfigError | RuntimeException e) {
            // not started (the port in use, say): nothing may outlive it, the timer thread included
            application.close();
            stopTimers.run();
            throw e;
        }
    }

    /** Who a member session acts for, or empty for a drop copy session or a CompID the gateway does not serve. */
    public Optional<SessionOwner> owner(String compId) {
        return config.memberCompIds().contains(compId)
                ? Optional.of(new SessionOwner(config.memberId(compId), config.traderId(compId))) : Optional.empty();
    }

    /**
     * Suspends a member session (RK-015): it is logged out at once, its Logon is rejected and its new orders and
     * replaces are refused until it is resumed. Its orders are not cancelled here: for a trader's session, the trader's
     * kill switch does that (RK-012). In memory: a restart of the venue lifts it.
     *
     * @return false if the CompID is not a member session of this gateway
     */
    public boolean suspend(String compId) {
        if (owner(compId).isEmpty()) {
            return false;
        }
        application.suspend(session(compId));
        return true;
    }

    /** Lets a suspended member session log on again; false if the CompID is not a member session of this gateway. */
    public boolean resume(String compId) {
        if (owner(compId).isEmpty()) {
            return false;
        }
        application.resume(session(compId));
        return true;
    }

    /** Whether a member session's orders are due to be cancelled when its grace period ends (RK-016). */
    boolean isCancelOnDisconnectPending(String compId) {
        return application.isCancelOnDisconnectPending(session(compId));
    }

    /** Whether a member session is suspended (RK-015). */
    public boolean isSuspended(String compId) {
        return owner(compId).isPresent() && application.isSuspended(session(compId));
    }

    private SessionID session(String compId) {
        return new SessionID(BEGIN_STRING, config.senderCompId(), compId);
    }

    static SessionSettings settings(FixGatewayConfig config) {
        return settings(config, null);
    }

    static SessionSettings settings(FixGatewayConfig config, FixTls tls) {
        SessionSettings settings = new SessionSettings();
        if (tls != null) {                                             // AC-010, AC-011
            settings.setString("SocketUseSSL", "Y");
            settings.setString("SocketKeyStore", tls.keyStore().toAbsolutePath().toString());
            settings.setString("SocketKeyStorePassword", tls.keyStorePassword());
            settings.setString("KeyStoreType", tls.keyStoreType());
            settings.setString("EnabledProtocols", FixTls.PROTOCOLS);
            if (tls.trustStore() != null) {
                settings.setString("SocketTrustStore", tls.trustStore().toAbsolutePath().toString());
                settings.setString("SocketTrustStorePassword", tls.trustStorePassword());
                settings.setString("TrustStoreType", tls.trustStoreType());
            }
            settings.setString("NeedClientAuth", tls.needClientAuth() ? "Y" : "N");
        }
        settings.setString("ConnectionType", "acceptor");
        settings.setString("BeginString", BEGIN_STRING);
        settings.setString("SenderCompID", config.senderCompId());
        settings.setString("SocketAcceptAddress", config.bindAddress());
        settings.setLong("SocketAcceptPort", config.port());
        settings.setString("NonStopSession", "Y");               // sequence numbers persist; no daily reset yet
        settings.setString("UseDataDictionary", "Y");
        settings.setString("DataDictionary", "FIX44.xml");
        settings.setString("FileStorePath", config.storeDirectory().toString());
        settings.setString("SLF4JLogHeartbeats", "N");
        List<String> sessions = new ArrayList<>(config.memberCompIds());
        sessions.addAll(config.dropCopyCompIds());
        for (String member : sessions) {
            SessionID session = new SessionID(BEGIN_STRING, config.senderCompId(), member);
            settings.setString(session, "TargetCompID", member);
        }
        return settings;
    }

    /**
     * Logs every session out and stops accepting connections. These logouts cancel nothing, and cancels still in their
     * grace period are dropped: the orders stay in the book across the restart (RK-016).
     */
    @Override
    public void close() {
        application.close();
        acceptor.stop();
        stopTimers.run();
    }
}
