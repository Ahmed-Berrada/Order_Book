package io.github.ahmedberrada.lob.fix;

import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.security.auth.x500.X500Principal;
import org.apache.mina.core.filterchain.IoFilterAdapter;
import org.apache.mina.core.session.IoSession;
import org.apache.mina.filter.ssl.SslFilter;

/**
 * Binds a member's certificate to its CompID (AC-013): keeps each open connection by its remote address, the
 * address a FIX session's responder reports, so that at Logon the certificate the connection presented can be
 * checked to name the CompID it logs on as. A certificate from a trusted CA proves only that its holder is a member;
 * this makes it prove which one.
 */
final class PeerCertificates extends IoFilterAdapter {

    private final Map<String, IoSession> open = new ConcurrentHashMap<>();

    @Override
    public void sessionOpened(NextFilter next, IoSession session) throws Exception {
        if (session.getRemoteAddress() != null) {
            open.put(session.getRemoteAddress().toString(), session);
        }
        next.sessionOpened(session);
    }

    @Override
    public void sessionClosed(NextFilter next, IoSession session) throws Exception {
        if (session.getRemoteAddress() != null) {
            open.remove(session.getRemoteAddress().toString(), session);
        }
        next.sessionClosed(session);
    }

    /**
     * Why the connection from this address may not log on as this CompID, or {@code null} if its certificate's one
     * common name is the CompID. The reason names the certificate (its subject and serial, public data) for the log.
     */
    String refusal(String remoteAddress, String compId) {
        IoSession session = remoteAddress == null ? null : open.get(remoteAddress);
        if (session == null) {
            return "no TLS connection known from " + remoteAddress;
        }
        if (!(session.getAttribute(SslFilter.SSL_SECURED) instanceof SSLSession ssl)) {
            return "the connection from " + remoteAddress + " has no TLS session";
        }
        Certificate[] chain;
        try {
            chain = ssl.getPeerCertificates();
        } catch (SSLPeerUnverifiedException e) {
            return "the connection from " + remoteAddress + " presented no certificate";
        }
        if (chain.length == 0 || !(chain[0] instanceof X509Certificate certificate)) {
            return "the connection from " + remoteAddress + " presented no X.509 certificate";
        }
        if (List.of(compId).equals(commonNames(certificate))) {
            return null;
        }
        return "the certificate from " + remoteAddress + " (subject " + certificate.getSubjectX500Principal().getName()
                + ", serial " + certificate.getSerialNumber().toString(16) + ") does not name " + compId;
    }

    /**
     * Every common name in a certificate's subject, those of multi-valued RDNs included; a value that is not text
     * counts as one that names nothing, so that a subject with two names, or one unreadable, never passes as one.
     */
    static List<String> commonNames(X509Certificate certificate) {
        List<String> names = new ArrayList<>();
        try {
            LdapName subject = new LdapName(certificate.getSubjectX500Principal().getName(X500Principal.RFC2253));
            for (Rdn rdn : subject.getRdns()) {
                NamingEnumeration<? extends Attribute> attributes = rdn.toAttributes().getAll();
                while (attributes.hasMore()) {
                    Attribute attribute = attributes.next();
                    if ("CN".equalsIgnoreCase(attribute.getID())) {
                        NamingEnumeration<?> values = attribute.getAll();
                        while (values.hasMore()) {
                            Object value = values.next();
                            names.add(value instanceof String text ? text : "");
                        }
                    }
                }
            }
        } catch (NamingException e) {
            return List.of();
        }
        return names;
    }
}
