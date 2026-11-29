package io.github.ahmedberrada.lob.journal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Objects;
import java.util.Properties;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * TLS for the replication link (RS-017): this end's key and certificate, and the CA its peer's certificate must chain
 * to. Always mutual: the standby takes only a primary with a trusted certificate, and the primary checks the standby's
 * certificate names the host it connected to. TLS 1.2 and 1.3 only. Inside it, both ends still prove the shared secret
 * and every message is authenticated (ADR-0025 §5).
 */
public record ReplicationTls(Path keyStore, String keyStorePassword, String keyStoreType, Path trustStore,
        String trustStorePassword, String trustStoreType) {

    static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

    public ReplicationTls {
        Objects.requireNonNull(keyStore, "keyStore");
        Objects.requireNonNull(keyStorePassword, "keyStorePassword");
        Objects.requireNonNull(keyStoreType, "keyStoreType");
        Objects.requireNonNull(trustStore, "trustStore: the CA of the other end's certificate");
        Objects.requireNonNull(trustStorePassword, "trustStorePassword");
        Objects.requireNonNull(trustStoreType, "trustStoreType");
        if (!Files.isReadable(keyStore) || !Files.isReadable(trustStore)) {
            throw new IllegalArgumentException("replication key or trust store not readable: " + keyStore + ", "
                    + trustStore);
        }
    }

    /**
     * Reads a properties file: {@code key-store}, {@code key-store-password}, {@code trust-store},
     * {@code trust-store-password}, and optionally {@code key-store-type} and {@code trust-store-type} (PKCS12).
     */
    public static ReplicationTls load(Path file) throws IOException {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            properties.load(in);
        }
        for (String key : properties.stringPropertyNames()) {
            if (!key.matches("(key|trust)-store(-password|-type)?")) {
                throw new IllegalArgumentException("unknown replication TLS setting: " + key);
            }
        }
        return new ReplicationTls(path(properties, "key-store"), password(properties, "key-store-password"),
                properties.getProperty("key-store-type", "PKCS12").strip(), path(properties, "trust-store"),
                password(properties, "trust-store-password"),
                properties.getProperty("trust-store-type", "PKCS12").strip());
    }

    /** A password as written: only the line's end is not part of it. */
    private static String password(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value == null) {
            throw new IllegalArgumentException("replication TLS setting missing: " + key);
        }
        return value;
    }

    private static Path path(Properties properties, String key) {
        return Path.of(required(properties, key));
    }

    private static String required(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value == null) {
            throw new IllegalArgumentException("replication TLS setting missing: " + key);
        }
        return value.strip();
    }

    /** The context both ends use: this end's key, the peer's CA. */
    SSLContext context() throws IOException {
        try {
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(load(keyStore, keyStorePassword, keyStoreType), keyStorePassword.toCharArray());
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(load(trustStore, trustStorePassword, trustStoreType));
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IOException("replication TLS: " + e.getMessage(), e);
        }
    }

    /**
     * The socket's own parameters (its side's cipher suites, as {@code jdk.tls.*.cipherSuites} set them), restricted
     * to TLS 1.2 or 1.3; for the primary, the standby's certificate must name the host connected to.
     */
    static SSLParameters parameters(SSLParameters parameters, boolean primary) {
        parameters.setProtocols(PROTOCOLS);
        if (primary) {
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
        } else {
            parameters.setNeedClientAuth(true);
        }
        return parameters;
    }

    private static KeyStore load(Path file, String password, String type) throws IOException,
            GeneralSecurityException {
        KeyStore store = KeyStore.getInstance(type);
        try (InputStream in = Files.newInputStream(file)) {
            store.load(in, password.toCharArray());
        }
        return store;
    }

    @Override
    public String toString() {                        // never the passwords
        return "ReplicationTls[keyStore=" + keyStore + ", trustStore=" + trustStore + "]";
    }
}
