package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.core.MemberLimits;
import io.github.ahmedberrada.lob.core.SelfTradeMode;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import io.github.ahmedberrada.lob.service.IngressLimits;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The venue as declared in {@code application.yml} under {@code lob} (ADR-0005 §5). Validated at
 * startup: the application does not start on an incomplete configuration.
 *
 * @param dataDirectory    where each instrument's journals live, one directory per symbol
 * @param queueCapacity    commands an instrument can hold before refusing with {@code OVERLOADED}
 * @param fsync            when the command journal is flushed to the device
 * @param snapshotInterval commands between automatic snapshots; 0 disables them
 * @param instruments      the listed instruments, fixed for the life of the process
 * @param fix              the FIX gateway (ADR-0006), off unless enabled
 * @param marketData       the market data feed (ADR-0007)
 * @param binaryFeed       the binary market data feed (ADR-0008), off unless enabled
 * @param throttle         the message-rate and order-to-trade throttles (ADR-0021)
 * @param transparency     post-trade transparency: the venue's MIC, its trading day, each instrument's ISIN, currency
 *                         and large-in-scale thresholds (ADR-0029)
 */
@Validated
@ConfigurationProperties("lob")
public record LobProperties(
        @NotNull Path dataDirectory,
        @DefaultValue("10000") @Positive int queueCapacity,
        @DefaultValue("GROUP") @NotNull FsyncPolicy fsync,
        @DefaultValue("10000") @PositiveOrZero int snapshotInterval,
        @NotEmpty List<@Valid InstrumentProperties> instruments,
        @DefaultValue @Valid FixProperties fix,
        @DefaultValue @Valid MarketDataProperties marketData,
        @DefaultValue @Valid BinaryFeedProperties binaryFeed,
        @DefaultValue List<@Valid MemberProperties> members,
        @DefaultValue @Valid SecurityProperties security,
        @DefaultValue @Valid ThrottleProperties throttle,
        @DefaultValue @Valid JournalSealProperties journalSeal,
        @DefaultValue @Valid ReplicationProperties replication,
        @DefaultValue @Valid TransparencyProperties transparency) {

    /**
     * Post-trade transparency (TT-001 to TT-010, ADR-0029).
     *
     * @param mic           the venue's market identifier code (ISO 10383), published with every trade
     * @param timeZone      the venue's local time, in which its trading days end (TT-005)
     * @param tradingDayEnd when each trading day ends, Monday to Friday, local time
     * @param instruments   each instrument's settings; an instrument left out has no ISIN, prices in EUR, and every
     *                      trade published at once
     * @param changes       the dated changes of these settings, in date order: those above are in force until the
     *                      first, each change from its date on (TT-007)
     */
    public record TransparencyProperties(@DefaultValue("XLOB") @NotBlank String mic,
            @DefaultValue("UTC") @NotNull java.time.ZoneId timeZone,
            @DefaultValue("16:30") @NotNull java.time.LocalTime tradingDayEnd,
            @DefaultValue List<@Valid InstrumentTransparencyProperties> instruments,
            @DefaultValue List<@Valid TransparencyChangeProperties> changes) {

        /**
         * The policy these properties describe.
         *
         * @throws IllegalArgumentException if an identifier is malformed, an instrument is not listed or is configured
         *                                  twice, its thresholds do not increase with their deferrals, or the changes
         *                                  are not in date order (TT-010)
         */
        public io.github.ahmedberrada.lob.marketdata.transparency.TransparencyPolicy policy(
                java.util.Set<String> listed) {
            List<io.github.ahmedberrada.lob.marketdata.transparency.InstrumentTransparency> settings =
                    new java.util.ArrayList<>();
            for (InstrumentTransparencyProperties instrument : instruments) {
                checkListed(listed, instrument.symbol());
                settings.add(instrument.settings());
            }
            var calendar = new io.github.ahmedberrada.lob.marketdata.transparency.TradingCalendar(timeZone,
                    tradingDayEnd);
            var policy = io.github.ahmedberrada.lob.marketdata.transparency.TransparencyPolicy.of(mic, calendar,
                    settings);
            for (TransparencyChangeProperties change : changes) {
                calendar = new io.github.ahmedberrada.lob.marketdata.transparency.TradingCalendar(
                        change.timeZone() == null ? calendar.zone() : change.timeZone(),
                        change.tradingDayEnd() == null ? calendar.dayEnd() : change.tradingDayEnd());
                java.util.Map<String, io.github.ahmedberrada.lob.marketdata.transparency.LargeInScale> thresholds =
                        new java.util.HashMap<>();
                for (ThresholdChangeProperties instrument : change.instruments()) {
                    checkListed(listed, instrument.symbol());
                    if (thresholds.put(instrument.symbol(), largeInScale(instrument.largeInScale())) != null) {
                        throw new IllegalArgumentException("the change of " + change.effectiveFrom() + " names "
                                + instrument.symbol() + " twice (TT-010)");
                    }
                }
                policy = policy.changedFrom(change.effectiveFrom(), calendar, thresholds);
            }
            return policy;
        }

        private static void checkListed(java.util.Set<String> listed, String symbol) {
            if (!listed.contains(symbol)) {
                throw new IllegalArgumentException("lob.transparency names " + symbol
                        + ", which is not a listed instrument (TT-010)");
            }
        }
    }

    /**
     * A change of the transparency settings from a date (TT-007), such as ESMA's annual recalibration of the
     * thresholds. What it leaves out stays as before it.
     *
     * @param effectiveFrom the first day it applies to, from its start in the venue's time zone before the change; a
     *                      trade before keeps the settings it was published with
     * @param timeZone      the venue's new time zone; left out, unchanged
     * @param tradingDayEnd the new end of the trading day; left out, unchanged
     * @param instruments   the instruments whose thresholds change, with all their new thresholds
     */
    public record TransparencyChangeProperties(@NotNull java.time.LocalDate effectiveFrom, java.time.ZoneId timeZone,
            java.time.LocalTime tradingDayEnd, @DefaultValue List<@Valid ThresholdChangeProperties> instruments) {
    }

    /**
     * An instrument's large-in-scale thresholds from a change on: they replace all its thresholds before it, its ISIN
     * and currency unchanged; none, every trade published at once (TT-004).
     */
    public record ThresholdChangeProperties(@NotBlank String symbol,
            @DefaultValue List<@Valid LargeInScaleProperties> largeInScale) {
    }

    private static io.github.ahmedberrada.lob.marketdata.transparency.LargeInScale largeInScale(
            List<LargeInScaleProperties> tiers) {
        return new io.github.ahmedberrada.lob.marketdata.transparency.LargeInScale(tiers.stream()
                .map(t -> new io.github.ahmedberrada.lob.marketdata.transparency.LargeInScale.Tier(
                        t.minimumValue(), t.deferral()))
                .toList());
    }

    /**
     * An instrument's post-trade transparency.
     *
     * @param isin         its ISIN; left out, the symbol identifies it in publications (TT-001)
     * @param currency     the currency of its prices and thresholds (ISO 4217)
     * @param largeInScale its thresholds, lowest first: from the instrument's band of average daily turnover in RTS 1
     *                     Annex II Table 4, as the operator reads it; none, every trade published at once (TT-004)
     * @param largeInScaleOrder the smallest value, in that currency, of an order that may rest hidden under the
     *                     large-in-scale waiver: from the same band in RTS 1 Annex II Table 1, as the operator reads
     *                     it; left out, no order may be hidden (PW-002)
     */
    public record InstrumentTransparencyProperties(@NotBlank String symbol, String isin,
            @DefaultValue("EUR") @NotBlank String currency,
            @DefaultValue List<@Valid LargeInScaleProperties> largeInScale,
            @Positive BigDecimal largeInScaleOrder) {

        io.github.ahmedberrada.lob.marketdata.transparency.InstrumentTransparency settings() {
            return new io.github.ahmedberrada.lob.marketdata.transparency.InstrumentTransparency(symbol, isin,
                    currency, LobProperties.largeInScale(largeInScale));
        }
    }

    /** A trade worth at least {@code minimumValue} may be published after {@code deferral} (TT-004, TT-005). */
    public record LargeInScaleProperties(@NotNull @Positive BigDecimal minimumValue,
            @NotNull io.github.ahmedberrada.lob.marketdata.transparency.Deferral deferral) {
    }

    /**
     * The standby every command journal is replicated to before any acknowledgement (RS-014); without a host, none.
     *
     * @param secretFile the secret the standby and this venue share to authenticate the link (32 bytes or more)
     * @param timeout    how long to wait for the standby to confirm before the instrument halts (RS-015)
     * @param tls        mutual TLS for the link (RS-017); required for a standby beyond loopback unless
     *                   {@code allowClearText}
     * @param allowClearText replicate in clear to a standby beyond loopback: only over a network already encrypted
     */
    public record ReplicationProperties(String standbyHost, @DefaultValue("9879") int standbyPort, Path secretFile,
            @DefaultValue("2s") @NotNull Duration timeout, @DefaultValue @Valid ReplicationTlsProperties tls,
            @DefaultValue("false") boolean allowClearText) {

        private static boolean loopback(String host) {
            try {
                return java.net.InetAddress.getByName(host).isLoopbackAddress();
            } catch (java.net.UnknownHostException e) {
                return false;                         // unknown here: not loopback, so it needs TLS
            }
        }

        /** The target these properties configure, or null without a standby. */
        public io.github.ahmedberrada.lob.journal.ReplicationTarget target() {
            if (standbyHost == null || standbyHost.isBlank()) {
                return null;
            }
            if (secretFile == null) {
                throw new IllegalStateException("lob.replication.standby-host needs lob.replication.secret-file");
            }
            io.github.ahmedberrada.lob.journal.ReplicationTls link = tls == null ? null : tls.toTls();
            try {
                if (link == null && !allowClearText && !loopback(standbyHost)) {
                    throw new IllegalStateException("lob.replication.standby-host " + standbyHost + " is beyond "
                            + "loopback: encrypt the link with lob.replication.tls.*, or state that the network is "
                            + "with lob.replication.allow-clear-text=true (RS-017)");
                }
                return new io.github.ahmedberrada.lob.journal.ReplicationTarget(standbyHost, standbyPort,
                        java.nio.file.Files.readAllBytes(secretFile), timeout, link, allowClearText);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("cannot read the replication secret: " + e.getMessage(), e);
            }
        }
    }

    /** Mutual TLS for the replication link (RS-017): this venue's key, and the CA of the standby's certificate. */
    public record ReplicationTlsProperties(@DefaultValue("false") boolean enabled, Path keyStore, String keyStorePassword,
            @DefaultValue("PKCS12") String keyStoreType, Path trustStore, String trustStorePassword,
            @DefaultValue("PKCS12") String trustStoreType) {

        io.github.ahmedberrada.lob.journal.ReplicationTls toTls() {
            if (!enabled) {
                if (keyStore != null || trustStore != null) {
                    throw new IllegalStateException("lob.replication.tls has stores but is not enabled: set "
                            + "lob.replication.tls.enabled=true, or remove them (RS-017)");
                }
                return null;
            }
            if (keyStore == null || keyStorePassword == null || trustStore == null || trustStorePassword == null) {
                throw new IllegalStateException("lob.replication.tls.enabled needs key-store, key-store-password, "
                        + "trust-store and trust-store-password");
            }
            return new io.github.ahmedberrada.lob.journal.ReplicationTls(keyStore, keyStorePassword, keyStoreType,
                    trustStore, trustStorePassword, trustStoreType);
        }

        @Override
        public String toString() {                    // never the passwords
            return "ReplicationTlsProperties[enabled=" + enabled + ", keyStore=" + keyStore + ", trustStore="
                    + trustStore + "]";
        }
    }

    /**
     * Seals of the command journals (RS-013): the venue's Ed25519 keys as PEM files; without a private key, no seals.
     *
     * @param interval the longest time between seals while commands arrive (10 ms to 1 h); also sealed at snapshots, at
     *                 close and after 10,000 commands
     * @param sealExistingJournal begin sealing journals that hold commands but no seal: once, when sealing is first
     *                 turned on for a venue that already traded; otherwise a missing seal stops the instrument
     */
    public record JournalSealProperties(Path privateKey, Path publicKey, @DefaultValue("1s") @NotNull Duration interval,
            @DefaultValue("false") boolean sealExistingJournal) {

        /** The sealing these properties configure, or null without a private key. */
        public io.github.ahmedberrada.lob.journal.JournalSealing sealing() {
            if (privateKey == null) {
                return null;
            }
            if (publicKey == null) {
                throw new IllegalStateException("lob.journal-seal.private-key needs lob.journal-seal.public-key, "
                        + "to check the seals at start-up");
            }
            try {
                return new io.github.ahmedberrada.lob.journal.JournalSealing(
                        io.github.ahmedberrada.lob.journal.SealKeys.privateKey(privateKey),
                        io.github.ahmedberrada.lob.journal.SealKeys.publicKey(publicKey), interval, sealExistingJournal);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("cannot read the journal seal keys: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Throttles on members' messages (OE-008, OE-009, ADR-0021); {@code 0} means no limit.
     *
     * @param messagesPerSecond    new orders and replaces a member may submit a second
     * @param maxOrderToTradeRatio messages per trade a member may reach in an instrument in a UTC day
     * @param orderToTradeMinimum  messages in an instrument that day before the ratio applies
     */
    public record ThrottleProperties(
            @DefaultValue("1000") @PositiveOrZero int messagesPerSecond,
            @DefaultValue("1000") @PositiveOrZero int maxOrderToTradeRatio,
            @DefaultValue("1000") @PositiveOrZero int orderToTradeMinimum) {

        /** The limits these properties set. */
        public IngressLimits limits() {
            return new IngressLimits(messagesPerSecond, maxOrderToTradeRatio, orderToTradeMinimum);
        }
    }

    /**
     * Who may call the venue (docs/rulebook/access-control.md).
     *
     * @param enabled whether callers must authenticate; on unless switched off by name (AC-003)
     * @param users   the REST principals
     * @param maxFailures failed authentications in a row, for one name from one address, before a lockout (AC-009);
     *                {@code 0} switches lockouts off
     * @param lockout how long a locked-out name is refused from that address
     * @param tlsTerminatedInFront the ports may listen beyond loopback in clear, because TLS ends in front of the
     *                venue (an ingress, a load balancer): an explicit choice, logged (AC-010)
     * @param credentialCache how long credentials bcrypt accepted are trusted without bcrypt again (AC-012);
     *                {@code 0} checks every request with bcrypt
     */
    public record SecurityProperties(
            @DefaultValue("true") boolean enabled, @DefaultValue List<@Valid UserProperties> users,
            @DefaultValue("5") @PositiveOrZero int maxFailures, @DefaultValue("1m") @NotNull Duration lockout,
            @DefaultValue("false") boolean tlsTerminatedInFront,
            @DefaultValue("10m") @NotNull Duration credentialCache,
            @DefaultValue @Valid OidcProperties oidc) {
    }

    /**
     * Bearer tokens from an OpenID Connect provider for the REST API (AC-014), on when {@code issuerUri} is set.
     *
     * @param issuerUri   the provider; a token's {@code iss} must be exactly this
     * @param jwkSetUri   where its signing keys are published (required: the venue does not discover it)
     * @param audience    the venue's audience: a token's {@code aud} must name it
     * @param rolesClaim  the claim listing the token's roles: {@code READ}, {@code MEMBER}, {@code ADMIN}
     * @param memberClaim the claim giving the member a {@code MEMBER} token acts for (AC-005)
     * @param clockSkew   how far the venue's clock and the provider's may disagree on a token's validity
     * @param traderClaim the claim giving the trader of its member a {@code MEMBER} token acts for, if any (AC-016)
     */
    public record OidcProperties(String issuerUri, String jwkSetUri, String audience,
            @DefaultValue("lob_roles") @NotBlank String rolesClaim,
            @DefaultValue("lob_member") @NotBlank String memberClaim,
            @DefaultValue("60s") @NotNull Duration clockSkew,
            @DefaultValue("lob_trader") @NotBlank String traderClaim) {

        /** Whether bearer tokens are accepted at all. */
        public boolean enabled() {
            return issuerUri != null && !issuerUri.isBlank();
        }
    }

    /**
     * A REST user.
     *
     * @param password a salted hash with its algorithm prefix, e.g. {@code {bcrypt}$2a$10$...} (AC-002)
     * @param roles    {@code READ}, {@code MEMBER} or {@code ADMIN}; a higher role includes the lower ones
     * @param memberId the member a {@code MEMBER} user acts for (AC-005)
     * @param traderId the trader of that member a {@code MEMBER} user acts for; 0, the member itself (AC-016)
     */
    public record UserProperties(
            @NotBlank String name, @NotBlank String password, @NotEmpty List<Role> roles,
            @PositiveOrZero long memberId, @PositiveOrZero long traderId) {
    }

    /** What a user may do (AC-004). */
    public enum Role { READ, MEMBER, ADMIN }

    /**
     * A member: who it is, which FIX sessions act for it and its limits per instrument (RK-001).
     *
     * @param id         the member ID, positive; 0 is the operator
     * @param fixCompIds TargetCompIDs of its FIX sessions; a session in no member takes an ID derived from
     *                   its CompID
     * @param creditLimit what the member may have at stake across the venue, in its currency (RK-008); {@code 0} or
     *                    left out, no limit
     * @param traders    its traders (MB-005); the member itself, trader 0, is not listed
     */
    public record MemberProperties(
            @Positive long id, @NotBlank String name, @DefaultValue List<String> fixCompIds,
            @Valid LimitProperties limits, @Valid MemberThrottleProperties throttle,
            @DefaultValue List<String> restrictedInstruments, @PositiveOrZero BigDecimal creditLimit,
            @DefaultValue List<@Valid TraderProperties> traders) {
    }

    /**
     * A trader of a member (MB-005): its short code at the venue, the FIX sessions that act for it, and its own
     * limits per instrument, which narrow its member's (RK-009).
     *
     * @param id          the trader ID, positive and unique within its member; 0 is the member itself
     * @param fixCompIds  TargetCompIDs of its FIX sessions
     * @param creditLimit what the trader may have at stake across the venue, in its currency, checked after its
     *                    member's (RK-014); {@code 0} or left out, none of its own
     * @param throttle    its own throttles, value by value over its member's, applied in addition to them (OE-011);
     *                    left out, its member's only
     */
    public record TraderProperties(
            @Positive long id, @NotBlank String name, @DefaultValue List<String> fixCompIds,
            @Valid LimitProperties limits, @PositiveOrZero BigDecimal creditLimit,
            @Valid MemberThrottleProperties throttle) {
    }

    /**
     * The traders of each member (MB-005), by member ID; a member without traders is not listed.
     *
     * @throws IllegalStateException if a member lists a trader ID twice: the venue does not start (AC-016)
     */
    java.util.Map<Long, java.util.Set<Long>> traderIds() {
        java.util.Map<Long, java.util.Set<Long>> ids = new java.util.HashMap<>();
        for (MemberProperties member : members) {
            java.util.Set<Long> traders = new java.util.HashSet<>();
            for (TraderProperties trader : member.traders()) {
                if (!traders.add(trader.id())) {
                    throw new IllegalStateException("trader " + trader.id() + " is configured twice under member "
                            + member.id() + " (AC-016)");
                }
            }
            if (!traders.isEmpty()) {
                ids.put(member.id(), java.util.Set.copyOf(traders));
            }
        }
        return java.util.Map.copyOf(ids);
    }

    /** Whether a trader is configured under a member; trader 0, the member itself, always is (AC-016). */
    boolean hasTrader(long memberId, long traderId) {
        return traderId == 0 || traderIds().getOrDefault(memberId, java.util.Set.of()).contains(traderId);
    }

    /** Each member with a credit limit across the venue, and its limit (RK-008). */
    java.util.Map<Long, BigDecimal> creditLimits() {
        java.util.Map<Long, BigDecimal> limits = new java.util.HashMap<>();
        for (MemberProperties member : members) {
            if (member.creditLimit() != null && member.creditLimit().signum() > 0) {
                limits.put(member.id(), member.creditLimit());
            }
        }
        return java.util.Map.copyOf(limits);
    }

    /** For each member, each of its traders with a credit limit of its own, and its limit (RK-014). */
    java.util.Map<Long, java.util.Map<Long, BigDecimal>> traderCreditLimits() {
        java.util.Map<Long, java.util.Map<Long, BigDecimal>> limits = new java.util.HashMap<>();
        for (MemberProperties member : members) {
            java.util.Map<Long, BigDecimal> traders = new java.util.HashMap<>();
            for (TraderProperties trader : member.traders()) {
                if (trader.creditLimit() != null && trader.creditLimit().signum() > 0) {
                    traders.put(trader.id(), trader.creditLimit());
                }
            }
            if (!traders.isEmpty()) {
                limits.put(member.id(), java.util.Map.copyOf(traders));
            }
        }
        return java.util.Map.copyOf(limits);
    }

    /** For each member restricted from some instruments, their symbols (RK-007). */
    java.util.Map<Long, java.util.Set<String>> restrictedInstruments() {
        java.util.Map<Long, java.util.Set<String>> restricted = new java.util.HashMap<>();
        for (MemberProperties member : members) {
            if (!member.restrictedInstruments().isEmpty()) {
                restricted.put(member.id(), java.util.Set.copyOf(member.restrictedInstruments()));
            }
        }
        return java.util.Map.copyOf(restricted);
    }

    /**
     * A member's own throttles (OE-010): each value given replaces the venue's ({@code lob.throttle}) for this member,
     * {@code 0} meaning no limit; a value left out is the venue's. A trader's (OE-011) are over its member's.
     */
    public record MemberThrottleProperties(@PositiveOrZero Integer messagesPerSecond,
            @PositiveOrZero Integer maxOrderToTradeRatio, @PositiveOrZero Integer orderToTradeMinimum) {

        IngressLimits over(IngressLimits venue) {
            return new IngressLimits(messagesPerSecond == null ? venue.messagesPerSecond() : messagesPerSecond,
                    maxOrderToTradeRatio == null ? venue.maxOrderToTradeRatio() : maxOrderToTradeRatio,
                    orderToTradeMinimum == null ? venue.orderToTradeMinimum() : orderToTradeMinimum);
        }
    }

    /** The members whose throttles are their own (OE-010). */
    java.util.Map<Long, IngressLimits> memberThrottles() {
        java.util.Map<Long, IngressLimits> limits = new java.util.HashMap<>();
        for (MemberProperties member : members) {
            if (member.throttle() != null) {
                limits.put(member.id(), member.throttle().over(throttle.limits()));
            }
        }
        return java.util.Map.copyOf(limits);
    }

    /**
     * For each member, its traders whose throttles are their own (OE-011): each value given replaces its member's
     * effective one (OE-010), {@code 0} meaning no limit of its own.
     */
    java.util.Map<Long, java.util.Map<Long, IngressLimits>> traderThrottles() {
        java.util.Map<Long, java.util.Map<Long, IngressLimits>> limits = new java.util.HashMap<>();
        for (MemberProperties member : members) {
            IngressLimits memberLimits = member.throttle() == null ? throttle.limits()
                    : member.throttle().over(throttle.limits());
            java.util.Map<Long, IngressLimits> traders = new java.util.HashMap<>();
            for (TraderProperties trader : member.traders()) {
                if (trader.throttle() != null) {
                    traders.put(trader.id(), trader.throttle().over(memberLimits));
                }
            }
            if (!traders.isEmpty()) {
                limits.put(member.id(), java.util.Map.copyOf(traders));
            }
        }
        return java.util.Map.copyOf(limits);
    }

    /**
     * Pre-trade limits in venue units; {@code 0} means no limit. {@code maxOrderNotional} is a price times a
     * quantity, in the instrument's currency.
     */
    public record LimitProperties(
            @PositiveOrZero long maxOrderQuantity, @DefaultValue("0") @NotNull @PositiveOrZero BigDecimal maxOrderNotional,
            @PositiveOrZero long priceCollarBps, @PositiveOrZero long maxOpenOrders,
            @PositiveOrZero long maxNetPosition) {

        /** The limits as the engine of one instrument takes them. */
        MemberLimits toLimits(InstrumentConfig instrument) {
            return new MemberLimits(maxOrderQuantity,
                    maxOrderNotional.divide(instrument.tickSize(), java.math.RoundingMode.FLOOR).longValue(),
                    priceCollarBps, maxOpenOrders, maxNetPosition);
        }
    }

    /**
     * The binary feed (docs/interfaces/market-data-binary.md).
     *
     * @param streamHost    where packets go: a multicast group or a unicast address
     * @param servicePort   TCP retransmission and snapshot service, on {@code serviceAddress}
     * @param retention     messages kept for retransmission
     */
    public record BinaryFeedProperties(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("127.0.0.1") @NotBlank String streamHost,
            @DefaultValue("9900") @Positive int streamPort,
            @DefaultValue("127.0.0.1") @NotBlank String serviceAddress,
            @DefaultValue("9901") @PositiveOrZero int servicePort,
            @DefaultValue("1000000") @Positive int retention,
            @DefaultValue("1s") Duration heartbeat,
            @DefaultValue("100000") @Positive int queueCapacity) {
    }

    /**
     * The WebSocket market data feed.
     *
     * @param queueCapacity messages buffered per connection before it is closed as a slow consumer (MD-008)
     */
    public record MarketDataProperties(@DefaultValue("1000") @Positive int queueCapacity) {
    }

    /**
     * The FIX acceptor. It listens on the loopback interface unless told otherwise; with security on, a
     * session needs a password hash in {@code passwords} (AC-007).
     *
     * @param dropCopySessions read-only sessions receiving a copy of every execution report (DC-001)
     * @param storeDirectory sequence numbers and sent messages; defaults to {@code <data-directory>/fix}
     * @param selfTradeMode  what happens when a member's order meets its own resting order; every member
     *                       session is its own self-trade prevention group (SP-001)
     * @param cancelOnDisconnect by CompID, the member sessions whose party's orders are cancelled when they disconnect
     *                       and do not log on again within a grace period (RK-016); the others' orders stay
     */
    public record FixProperties(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("127.0.0.1") @NotBlank String bindAddress,
            @DefaultValue("9878") int port,
            @DefaultValue("LOB") @NotBlank String senderCompId,
            @DefaultValue List<String> members,
            @DefaultValue List<String> dropCopySessions,
            Path storeDirectory,
            @DefaultValue("CANCEL_NEWEST") SelfTradeMode selfTradeMode,
            @DefaultValue java.util.Map<String, String> passwords,
            @DefaultValue @Valid FixTlsProperties tls,
            @DefaultValue java.util.Map<String, @Valid CancelOnDisconnectProperties> cancelOnDisconnect) {

        /** The gateway's settings of cancel on disconnect, by CompID (RK-016). */
        java.util.Map<String, io.github.ahmedberrada.lob.fix.FixGatewayConfig.CancelOnDisconnect> cancelOnDisconnects() {
            java.util.Map<String, io.github.ahmedberrada.lob.fix.FixGatewayConfig.CancelOnDisconnect> sessions =
                    new java.util.HashMap<>();
            cancelOnDisconnect.forEach((compId, session) -> sessions.put(compId,
                    new io.github.ahmedberrada.lob.fix.FixGatewayConfig.CancelOnDisconnect(session.scope(),
                            session.grace())));
            return sessions;
        }
    }

    /**
     * Cancel on disconnect for one FIX session (RK-016).
     *
     * @param scope what its disconnection cancels, which must be what the session acts for: {@code TRADER} for a
     *              trader's session, its trader's orders; {@code MEMBER} for a member's own session, all the member's
     *              orders, its traders' and those entered over REST included. Any other scope stops the venue
     * @param grace how long it may stay disconnected before they are cancelled; {@code 0s}, at once
     */
    public record CancelOnDisconnectProperties(
            @NotNull io.github.ahmedberrada.lob.fix.FixGatewayConfig.CancelOnDisconnect.Scope scope,
            @DefaultValue("5s") @NotNull Duration grace) {
    }

    /**
     * TLS for the FIX acceptor (AC-010, AC-011).
     *
     * @param needClientAuth mutual TLS: a connection must present a certificate from a CA in {@code trustStore}
     * @param bindCertificateToCompId with mutual TLS, the certificate's common name must be the session's CompID
     *                       (AC-013); switch it off only for certificates that cannot name their member
     */
    public record FixTlsProperties(
            @DefaultValue("false") boolean enabled, Path keyStore, String keyStorePassword,
            @DefaultValue("PKCS12") String keyStoreType, Path trustStore, String trustStorePassword,
            @DefaultValue("PKCS12") String trustStoreType, @DefaultValue("false") boolean needClientAuth,
            @DefaultValue("true") boolean bindCertificateToCompId) {

        @Override
        public String toString() {                    // never the passwords
            return "FixTlsProperties[enabled=" + enabled + ", keyStore=" + keyStore + ", trustStore=" + trustStore
                    + ", needClientAuth=" + needClientAuth + ", bindCertificateToCompId=" + bindCertificateToCompId
                    + "]";
        }
    }

    /** One listed instrument. */
    public record InstrumentProperties(
            @NotBlank String symbol,
            @NotNull @Positive BigDecimal tickSize,
            @Positive long maxOrderQuantity,
            @NotNull @Positive BigDecimal maxPrice,
            @DefaultValue List<@Valid TickBandProperties> tickRegime,
            @PositiveOrZero long volatilityBandBps) {

        InstrumentConfig toConfig() {
            return new InstrumentConfig(symbol, tickSize, maxOrderQuantity, maxPrice,
                    tickRegime.stream().map(b -> new InstrumentConfig.PriceBand(b.fromPrice(), b.step())).toList(),
                    volatilityBandBps);
        }
    }

    /** One band of an instrument's tick-size regime. */
    public record TickBandProperties(@NotNull @Positive BigDecimal fromPrice, @NotNull @Positive BigDecimal step) {
    }

    /** The IDs of the venue's configured members: the only members a REST caller can act for (AC-015). */
    java.util.Set<Long> memberIds() {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (MemberProperties member : members) {
            ids.add(member.id());
        }
        return java.util.Set.copyOf(ids);
    }

    /**
     * The member ID of each FIX session that a configured member, or one of its traders, owns.
     *
     * @throws IllegalArgumentException if a CompID is configured twice, under one member or two (AC-016)
     */
    java.util.Map<String, Long> fixMemberIds() {
        java.util.Map<String, Long> ids = new java.util.HashMap<>();
        for (MemberProperties member : members) {
            List<String> compIds = new java.util.ArrayList<>(member.fixCompIds());
            member.traders().forEach(trader -> compIds.addAll(trader.fixCompIds()));
            for (String compId : compIds) {
                if (ids.put(compId, member.id()) != null) {
                    throw new IllegalArgumentException("FIX session " + compId + " is configured twice in lob.members");
                }
            }
        }
        return ids;
    }

    /** The trader ID of each FIX session that a configured trader owns (MB-005); the others act as trader 0. */
    java.util.Map<String, Long> fixTraderIds() {
        java.util.Map<String, Long> ids = new java.util.HashMap<>();
        for (MemberProperties member : members) {
            for (TraderProperties trader : member.traders()) {
                trader.fixCompIds().forEach(compId -> ids.put(compId, trader.id()));
            }
        }
        return ids;
    }

    /** The listed instruments, each with its large-in-scale order threshold, if configured (PW-002). */
    List<InstrumentConfig> instrumentConfigs() {
        java.util.Map<String, BigDecimal> thresholds = new java.util.HashMap<>();
        for (InstrumentTransparencyProperties instrument : transparency.instruments()) {
            if (instrument.largeInScaleOrder() != null) {
                thresholds.put(instrument.symbol(), instrument.largeInScaleOrder());
            }
        }
        return instruments.stream().map(i -> i.toConfig().withLargeInScaleOrder(thresholds.get(i.symbol()))).toList();
    }
}
