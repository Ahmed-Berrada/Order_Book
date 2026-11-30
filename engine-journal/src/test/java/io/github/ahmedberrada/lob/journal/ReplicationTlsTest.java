package io.github.ahmedberrada.lob.journal;

import static io.github.ahmedberrada.lob.journal.CommandStream.INSTRUMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The replication link over mutual TLS: encrypted, each end's certificate checked (RS-017). */
@Rulebook("RS-017")
class ReplicationTlsTest {

    private static final byte[] SECRET = "a replication secret of 32 bytes or more".getBytes(StandardCharsets.UTF_8);
    private static final String PASSWORD = TestCertificates.PASSWORD;

    @TempDir
    static Path keys;

    static Path primaryKey;
    static Path standbyKey;
    static Path strangerKey;
    static Path wrongHostKey;
    static Path trustPrimary;
    static Path trustStandby;

    @TempDir
    Path primaryRoot;

    @TempDir
    Path standbyRoot;

    private ReplicaServer standby;

    @BeforeAll
    static void certificates() throws Exception {
        primaryKey = TestCertificates.keyStore(keys, "primary");
        standbyKey = TestCertificates.keyStore(keys, "standby");
        strangerKey = TestCertificates.keyStore(keys, "stranger");
        wrongHostKey = TestCertificates.keyStore(keys, "elsewhere", "CN=elsewhere", "dns:standby.example.test");
        trustPrimary = TestCertificates.trustStore(keys, "trust-primary", primaryKey);
        trustStandby = TestCertificates.trustStore(keys, "trust-standby", standbyKey, wrongHostKey);
    }

    @AfterEach
    void stop() throws IOException {
        if (standby != null) {
            standby.close();
        }
    }

    private static ReplicationTls tls(Path key, Path trust) {
        return new ReplicationTls(key, PASSWORD, "PKCS12", trust, PASSWORD, "PKCS12");
    }

    private JournaledEngine primary(ReplicationTls tls) throws IOException {
        return JournaledEngine.open(primaryRoot.resolve(INSTRUMENT.symbol()), INSTRUMENT, new JournalOptions(
                FsyncPolicy.GROUP, 0, null, new ReplicationTarget("127.0.0.1", standby.port(), SECRET,
                        Duration.ofSeconds(5), tls)), new ManualClock(1_759_910_400_000_000L));
    }

    @Test
    void aPrimaryAndItsStandbyReplicateOverTls() throws IOException {
        standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET, tls(standbyKey, trustPrimary));
        try (JournaledEngine engine = primary(tls(primaryKey, trustStandby))) {
            engine.process(new LimitOrder(Side.BUY, 100, 1));
            engine.sync();
        }
        String file = JournaledEngine.COMMANDS_FILE;
        assertThat(Files.readAllBytes(standbyRoot.resolve(INSTRUMENT.symbol()).resolve(file)))
                .isEqualTo(Files.readAllBytes(primaryRoot.resolve(INSTRUMENT.symbol()).resolve(file)));
    }

    @Test
    @Rulebook({"RS-017", "RS-018"})
    void snapshotsTravelOverTlsToo() throws Exception {
        standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET, tls(standbyKey, trustPrimary));
        Path directory = primaryRoot.resolve(INSTRUMENT.symbol());
        try (JournaledEngine engine = JournaledEngine.open(directory, INSTRUMENT, new JournalOptions(FsyncPolicy.GROUP,
                2, null, new ReplicationTarget("127.0.0.1", standby.port(), SECRET, Duration.ofSeconds(5),
                        tls(primaryKey, trustStandby))), new ManualClock(1_759_910_400_000_000L))) {
            engine.process(new LimitOrder(Side.BUY, 100, 1));
            engine.process(new LimitOrder(Side.SELL, 101, 1));
            engine.sync();
            for (int wait = 0; engine.snapshotsReplicated() == 0 && wait < 2_000; wait++) {
                Thread.sleep(10);
            }
            assertThat(engine.snapshotsReplicated()).isEqualTo(1);
        }
        Path snapshot = SnapshotStore.file(directory, 2);
        assertThat(Files.readAllBytes(standbyRoot.resolve(INSTRUMENT.symbol()).resolve(snapshot.getFileName())))
                .isEqualTo(Files.readAllBytes(snapshot));
    }

    @Test
    void eachEndRefusesAPeerItDoesNotTrust() throws IOException {
        standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET, tls(standbyKey, trustPrimary));
        assertThatThrownBy(() -> primary(tls(strangerKey, trustStandby))).as("a primary the standby does not trust")
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> primary(null)).as("a primary in clear").isInstanceOf(IOException.class);
        assertThatThrownBy(() -> primary(tls(primaryKey, trustPrimary))).as("a standby the primary does not trust")
                .isInstanceOf(IOException.class).hasStackTraceContaining("SSL");
        assertThat(Files.exists(standbyRoot.resolve(INSTRUMENT.symbol()).resolve(JournaledEngine.COMMANDS_FILE)))
                .as("nothing was replicated").isFalse();
    }

    @Test
    void thePrimaryChecksTheStandbysCertificateNamesTheHostItReached() throws IOException {
        standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET, tls(wrongHostKey, trustPrimary));
        assertThatThrownBy(() -> primary(tls(primaryKey, trustStandby)))
                .as("a trusted certificate, for another host").isInstanceOf(IOException.class)
                .hasStackTraceContaining("No subject alternative names matching IP address 127.0.0.1");
    }

    @Test
    void theTlsSettingsAreReadAndChecked() throws Exception {
        Path file = Files.write(keys.resolve("tls.properties"), List.of("key-store=" + standbyKey,
                "key-store-password=" + PASSWORD, "trust-store=" + trustPrimary, "trust-store-password=" + PASSWORD));
        ReplicationTls loaded = ReplicationTls.load(file);
        assertThat(loaded.keyStoreType()).isEqualTo("PKCS12");
        assertThat(loaded.toString()).doesNotContain(PASSWORD);
        Path unknown = Files.write(keys.resolve("bad.properties"), List.of("key-store=x", "cipher=weak"));
        assertThatIllegalArgumentException().isThrownBy(() -> ReplicationTls.load(unknown))
                .withMessageContaining("unknown replication TLS setting: cipher");
        Path missing = Files.write(keys.resolve("missing.properties"), List.of("key-store=" + standbyKey));
        assertThatIllegalArgumentException().isThrownBy(() -> ReplicationTls.load(missing))
                .withMessageContaining("missing");
        assertThatIllegalArgumentException().isThrownBy(() -> tls(keys.resolve("none.p12"), trustPrimary));
        assertThatIllegalArgumentException().isThrownBy(() -> tls(standbyKey, keys.resolve("none.p12")));
        java.io.PrintStream quiet = new java.io.PrintStream(new java.io.ByteArrayOutputStream());
        assertThat(ReplicaServer.run(new String[] {"r", "127.0.0.1", "1", "s", "t", "u"}, quiet, quiet)).isEqualTo(2);
        assertThat(ReplicaServer.run(new String[] {"r", "127.0.0.1", "1"}, quiet, quiet)).isEqualTo(2);
        assertThat(ReplicaServer.run(new String[] {"r", "127.0.0.1", "port", "s"}, quiet, quiet)).isEqualTo(2);
        assertThat(ReplicaServer.warnIfClear("0.0.0.0", null, quiet)).as("beyond loopback, in clear").isTrue();
        assertThat(ReplicaServer.warnIfClear("127.0.0.1", null, quiet)).isFalse();
        assertThat(ReplicaServer.warnIfClear("0.0.0.0", loaded, quiet)).isFalse();
        assertThat(new ReplicationTarget("h", 1, SECRET, Duration.ofSeconds(1), loaded).toString())
                .contains("tls=true").doesNotContain(PASSWORD);
    }

    @Test
    void aPrimaryWithNoCertificateIsRefused() throws Exception {
        standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET, tls(standbyKey, trustPrimary));
        assertThatThrownBy(() -> primary(tls(TestCertificates.emptyKeyStore(keys), trustStandby)))
                .isInstanceOf(IOException.class);
    }

    @Test
    void aClearLinkIsRefusedToAStandbyReachedBeyondLoopbackWhateverItsNameResolvedToBefore() throws Exception {
        java.net.InetAddress outside = java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                .stream().flatMap(i -> java.util.Collections.list(i.getInetAddresses()).stream())
                .filter(a -> a instanceof java.net.Inet4Address && !a.isLoopbackAddress()).findFirst().orElse(null);
        org.junit.jupiter.api.Assumptions.assumeTrue(outside != null, "no non-loopback address on this machine");
        standby = ReplicaServer.start(standbyRoot, outside.getHostAddress(), 0, SECRET);
        JournalOptions clear = new JournalOptions(FsyncPolicy.GROUP, 0, null, new ReplicationTarget(
                outside.getHostAddress(), standby.port(), SECRET, Duration.ofSeconds(5)));
        assertThatThrownBy(() -> JournaledEngine.open(primaryRoot.resolve(INSTRUMENT.symbol()), INSTRUMENT, clear,
                new ManualClock(1L))).hasRootCauseMessage("the standby " + outside.getHostAddress() + " is at /"
                        + outside.getHostAddress() + ", beyond loopback: the link would carry every order in clear "
                        + "(RS-017)");
        JournalOptions stated = new JournalOptions(FsyncPolicy.GROUP, 0, null, new ReplicationTarget(
                outside.getHostAddress(), standby.port(), SECRET, Duration.ofSeconds(5), null, true));
        try (JournaledEngine engine = JournaledEngine.open(primaryRoot.resolve(INSTRUMENT.symbol()), INSTRUMENT,
                stated, new ManualClock(1L))) {
            assertThat(engine.recovery().lastCommandSequence()).as("clear, as stated").isZero();
        }
    }

    @Test
    void theStandbyClosesAtOnceEvenWhileATlsPeerStopsReading() throws Exception {
        standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET, tls(standbyKey, trustPrimary));
        javax.net.ssl.SSLContext context = tls(primaryKey, trustStandby).context();
        javax.net.ssl.SSLSocket socket = (javax.net.ssl.SSLSocket) context.getSocketFactory()
                .createSocket("127.0.0.1", standby.port());
        socket.setSSLParameters(ReplicationTls.parameters(socket.getSSLParameters(), true));
        ReplicationLink link = ReplicationLink.asPrimary(socket, SECRET, INSTRUMENT.symbol(), 1);
        assertThat(link.receive().type()).isEqualTo(Replication.WELCOME);
        Thread flood = Thread.ofPlatform().daemon(true).start(() -> {
            try {
                byte[] sync = ReplicationLink.body(out -> out.writeLong(0));
                while (true) {                            // confirmations asked for and never read
                    link.send(Replication.SYNC, sync);
                    link.flush();
                }
            } catch (IOException e) {
                // the standby went away
            }
        });
        Thread.sleep(1_500);                                  // the standby's writes back up
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5), standby::close);
        standby = null;
        socket.close();
        flood.join(5_000);
    }
}
