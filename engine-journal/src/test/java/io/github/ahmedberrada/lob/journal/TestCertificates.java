package io.github.ahmedberrada.lob.journal;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Key and trust stores for TLS tests, made with the JDK's keytool: self-signed, so each is its own CA. */
final class TestCertificates {

    public static final String PASSWORD = "changeit-test";

    private TestCertificates() {
    }

    /** A PKCS12 key store with a fresh EC key and a self-signed certificate valid for localhost and 127.0.0.1. */
    public static Path keyStore(Path directory, String name) throws IOException, InterruptedException {
        return keyStore(directory, name, "CN=" + name);
    }

    /** Like {@link #keyStore(Path, String)}, its certificate's subject {@code subject}. */
    public static Path keyStore(Path directory, String name, String subject) throws IOException, InterruptedException {
        return keyStore(directory, name, subject, "dns:localhost,ip:127.0.0.1");
    }

    /** Like the others, the certificate valid for these subject alternative names only. */
    public static Path keyStore(Path directory, String name, String subject, String names)
            throws IOException, InterruptedException {
        Path store = directory.resolve(name + ".p12");
        keytool("-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                "-dname", subject, "-ext", "san=" + names, "-storetype", "PKCS12",
                "-keystore", store.toString(), "-storepass", PASSWORD, "-keypass", PASSWORD);
        return store;
    }

    /** An empty PKCS12 key store: a client with it presents no certificate at all. */
    public static Path emptyKeyStore(Path directory) throws java.security.GeneralSecurityException, IOException {
        Path store = directory.resolve("empty.p12");
        java.security.KeyStore keyStore = java.security.KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        try (var out = java.nio.file.Files.newOutputStream(store)) {
            keyStore.store(out, PASSWORD.toCharArray());
        }
        return store;
    }

    /** A PKCS12 trust store holding the certificates of the given key stores. */
    public static Path trustStore(Path directory, String name, Path... keyStores) throws IOException, InterruptedException {
        Path store = directory.resolve(name + ".p12");
        for (Path keyStore : keyStores) {
            String alias = keyStore.getFileName().toString().replace(".p12", "");
            Path certificate = directory.resolve(alias + ".crt");
            keytool("-exportcert", "-rfc", "-alias", alias, "-keystore", keyStore.toString(), "-storetype", "PKCS12",
                    "-storepass", PASSWORD, "-file", certificate.toString());
            keytool("-importcert", "-noprompt", "-alias", alias, "-file", certificate.toString(), "-storetype", "PKCS12",
                    "-keystore", store.toString(), "-storepass", PASSWORD);
        }
        return store;
    }

    private static void keytool(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(List.of(args));
        Path log = java.nio.file.Files.createTempFile("keytool", ".log");
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            boolean finished = process.waitFor(60, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
            }
            if (!finished || process.exitValue() != 0) {
                throw new IOException("keytool failed: " + String.join(" ", args) + "\n" + java.nio.file.Files.readString(log));
            }
        } finally {
            java.nio.file.Files.deleteIfExists(log);
        }
    }
}
