package io.github.ahmedberrada.lob.marketdata.transparency;

import io.github.ahmedberrada.lob.core.Event;
import io.github.ahmedberrada.lob.core.TradeExecuted;
import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.EventJournal;
import io.github.ahmedberrada.lob.service.EventListener;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import io.github.ahmedberrada.lob.service.InstrumentState;
import io.github.ahmedberrada.lob.service.MatchingService;
import io.github.ahmedberrada.lob.service.RequestRefusedException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Every trade's publication, by instrument, in the order it becomes public (ADR-0029 §3). Built from the instruments'
 * event journals at start, then kept up to date by listening to the service, so a trade deferred before a restart is
 * still published at its time after it (TT-007). Which publications may be shown is decided by the caller's venue
 * time, never here: this class reads no clock (TT-006).
 */
public final class TradePublications implements EventListener {

    /** Publications in the order they become public: by publication time, then by trade. */
    private static final Comparator<TradePublication> ORDER = Comparator
            .comparingLong(TradePublication::publicationTimeMicros).thenComparingLong(TradePublication::eventSequence);

    /**
     * A page of publications.
     *
     * @param publications in the order they became public
     * @param next         the {@code since} of the next request: the last publication time returned if the page is
     *                     not {@code complete}, otherwise the horizon of this one
     * @param complete     whether every publication up to the horizon was returned
     */
    public record Page(List<TradePublication> publications, long next, boolean complete) {
        public Page {
            publications = List.copyOf(publications);
        }
    }

    private static final class Channel {
        final BigDecimal tickSize;
        final NavigableSet<TradePublication> publications = new TreeSet<>(ORDER);
        final List<EventBatch> pending = new ArrayList<>();
        boolean ready;
        long lastCommandSequence;

        Channel(BigDecimal tickSize) {
            this.tickSize = tickSize;
        }
    }

    private final TransparencyPolicy policy;
    private final Map<String, Channel> channels = new HashMap<>();

    TradePublications(List<InstrumentConfig> instruments, TransparencyPolicy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
        instruments.forEach(i -> channels.put(i.symbol(), new Channel(i.tickSize())));
    }

    /**
     * Starts keeping the publications of every instrument of the service, whose journals are under
     * {@code dataDirectory/<symbol>}. The listener is registered first; each instrument's state is then read, which
     * names the last command it includes, and the event journal is read up to that command: its batches are on the
     * file once the read completes (ADR-0020 §3). Later batches come from the listener. Returns once every
     * instrument's history is read.
     *
     * @throws UncheckedIOException if a journal cannot be read
     */
    public static TradePublications start(MatchingService service, Path dataDirectory, TransparencyPolicy policy) {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(dataDirectory, "dataDirectory");
        TradePublications publications = new TradePublications(service.instruments(), policy);
        service.addListener(publications);
        for (InstrumentConfig instrument : service.instruments()) {
            InstrumentState state = service.state(instrument.symbol()).join();
            List<EventBatch> history = new ArrayList<>();
            if (state.lastCommandSequence() > 0) {
                try (EventJournal journal = EventJournal.open(dataDirectory.resolve(instrument.symbol()))) {
                    for (EventBatch batch = journal.next(); batch != null; batch = journal.next()) {
                        history.add(batch);
                        if (batch.commandSequence() >= state.lastCommandSequence()) {
                            break;                       // later ones come from the listener, never read twice
                        }
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException("cannot read the journals of " + instrument.symbol(), e);
                }
            }
            publications.initialize(instrument.symbol(), state.lastCommandSequence(), history);
        }
        return publications;
    }

    /**
     * Installs an instrument's history, up to and including command {@code lastCommandSequence}, then the batches
     * the listener buffered after it.
     */
    void initialize(String symbol, long lastCommandSequence, List<EventBatch> history) {
        Channel channel = channels.get(symbol);
        synchronized (channel) {
            history.forEach(batch -> add(symbol, channel, batch));
            channel.lastCommandSequence = Math.max(channel.lastCommandSequence, lastCommandSequence);
            channel.ready = true;
            channel.pending.forEach(batch -> add(symbol, channel, batch));
            channel.pending.clear();
        }
    }

    /** Called on the instrument's publisher thread for every command, in sequence order (ADR-0026). */
    @Override
    public void onEvents(String symbol, EventBatch batch, Object context) {
        Channel channel = channels.get(symbol);
        synchronized (channel) {
            if (!channel.ready) {
                channel.pending.add(batch);
                return;
            }
            add(symbol, channel, batch);
        }
    }

    /**
     * The publications of an instrument that became public after {@code sinceMicros} and no later than
     * {@code horizonMicros}, in that order. A page ends with every publication of its last publication time, so a
     * request from {@link Page#next()} misses none and repeats none.
     *
     * @param sinceMicros   exclusive; {@link Long#MIN_VALUE} for every publication
     * @param horizonMicros inclusive: the caller's venue time, before which every trade is known (TT-006)
     * @param limit         publications wanted, positive; a page may hold more to end a publication time
     * @throws RequestRefusedException {@code UNKNOWN_INSTRUMENT} if the symbol is not listed
     */
    public Page publishable(String symbol, long sinceMicros, long horizonMicros, int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive: " + limit);
        }
        Channel channel = channels.get(symbol);
        if (channel == null) {
            throw new RequestRefusedException(RequestRefusedException.Reason.UNKNOWN_INSTRUMENT, symbol);
        }
        List<TradePublication> page = new ArrayList<>();
        synchronized (channel) {
            for (TradePublication publication : channel.publications) {
                long published = publication.publicationTimeMicros();
                if (published <= sinceMicros) {
                    continue;
                }
                if (published > horizonMicros) {
                    break;
                }
                if (page.size() >= limit && published != page.getLast().publicationTimeMicros()) {
                    return new Page(page, page.getLast().publicationTimeMicros(), false);
                }
                page.add(publication);
            }
        }
        return new Page(page, Math.max(sinceMicros, horizonMicros), true);
    }

    /** Every publication of an instrument, public or not yet, in the order they become public. */
    public List<TradePublication> all(String symbol) {
        Channel channel = channels.get(symbol);
        synchronized (channel) {
            return List.copyOf(channel.publications);
        }
    }

    private void add(String symbol, Channel channel, EventBatch batch) {
        if (batch.commandSequence() <= channel.lastCommandSequence) {
            return;
        }
        channel.lastCommandSequence = batch.commandSequence();
        for (TradePublication publication : of(policy, symbol, channel.tickSize, batch)) {
            channel.publications.add(publication);
        }
    }

    /** The publications of one command's trades, in execution order. */
    static List<TradePublication> of(TransparencyPolicy policy, String symbol, BigDecimal tickSize, EventBatch batch) {
        List<TradePublication> publications = new ArrayList<>();
        for (Event event : batch.events()) {
            if (event instanceof TradeExecuted trade) {
                publications.add(policy.publication(symbol, tickSize, batch.timestampMicros(), trade));
            }
        }
        return publications;
    }
}
