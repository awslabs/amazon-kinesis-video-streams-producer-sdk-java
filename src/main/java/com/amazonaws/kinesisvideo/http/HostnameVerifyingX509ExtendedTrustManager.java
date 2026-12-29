package com.amazonaws.kinesisvideo.http;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.http.conn.ssl.DefaultHostnameVerifier;
import org.apache.http.conn.util.PublicSuffixMatcherLoader;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/*
     Adapted from (Apache 2.0 License):

     https://github.com/apache/zookeeper/blob/master/zookeeper-server/src/main/java/org/apache/zookeeper/common/
     ZKTrustManager.java

     A custom TrustManager that supports hostname verification via org.apache.http.conn.ssl.DefaultHostnameVerifier.
     *
     * We attempt to perform verification using just the IP address first (skippable) and if that fails will attempt to perform a
     * reverse DNS lookup and verify using the hostname.
*/

public class HostnameVerifyingX509ExtendedTrustManager extends X509ExtendedTrustManager {

    private static final DefaultHostnameVerifier DEFAULT_HOSTNAME_VERIFIER = new DefaultHostnameVerifier(
            PublicSuffixMatcherLoader.getDefault());
    private Logger log = LogManager.getLogger(HostnameVerifyingX509ExtendedTrustManager.class);
    private final boolean clientSideHostnameVerificationEnabled;
    private final boolean skipHostAddressVerification;

    private final X509ExtendedTrustManager x509ExtendedTrustManager;

    public HostnameVerifyingX509ExtendedTrustManager(final boolean clientSideHostnameVerificationEnabled) {
        this(clientSideHostnameVerificationEnabled, false);
    }

    public HostnameVerifyingX509ExtendedTrustManager(
            final boolean clientSideHostnameVerificationEnabled,
            final boolean skipHostAddressVerification) {
        this.x509ExtendedTrustManager = getX509ExtendedTrustManager();
        this.clientSideHostnameVerificationEnabled = clientSideHostnameVerificationEnabled;
        this.skipHostAddressVerification = skipHostAddressVerification;
    }

    private X509ExtendedTrustManager getX509ExtendedTrustManager() {
        TrustManagerFactory factory;
        try {
            factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init((KeyStore) null);
        } catch (NoSuchAlgorithmException nsae) {
            throw new RuntimeException("Unable to initialize default TrustManagerFactory", nsae);
        } catch (KeyStoreException nse) {
            throw new RuntimeException("Unable to initialize default TrustManagerFactory", nse);
        }

        for (TrustManager tm : factory.getTrustManagers()) {
            if (tm instanceof X509ExtendedTrustManager) {
                return (X509ExtendedTrustManager) tm;
            }
        }

        throw new RuntimeException("No default X509TrustManager found");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return x509ExtendedTrustManager.getAcceptedIssuers();
    }

    @Override
    public void checkClientTrusted(
            final X509Certificate[] chain,
            final String authType,
            final Socket socket) throws CertificateException {
        x509ExtendedTrustManager.checkClientTrusted(chain, authType, socket);
        if (clientSideHostnameVerificationEnabled) {
            performHostVerification(socket.getInetAddress(), chain[0]);
        }
    }

    @Override
    public void checkServerTrusted(
            final X509Certificate[] chain,
            final String authType,
            final Socket socket) throws CertificateException {
        x509ExtendedTrustManager.checkServerTrusted(chain, authType, socket);
        performHostVerification(socket.getInetAddress(), chain[0]);
        if (socket instanceof SSLSocket) {
            logHandshake(socket.getInetAddress(), ((SSLSocket) socket).getHandshakeSession());
        }
    }

    @Override
    public void checkClientTrusted(
            final X509Certificate[] chain,
            final String authType,
            final SSLEngine engine) throws CertificateException {
        x509ExtendedTrustManager.checkClientTrusted(chain, authType, engine);
        if (clientSideHostnameVerificationEnabled) {
            try {
                performHostVerification(InetAddress.getByName(engine.getPeerHost()), chain[0]);
            } catch (UnknownHostException e) {
                throw new CertificateException("Failed to verify host", e);
            }
        }
    }

    @Override
    public void checkServerTrusted(
            final X509Certificate[] chain,
            final String authType,
            final SSLEngine engine) throws CertificateException {
        x509ExtendedTrustManager.checkServerTrusted(chain, authType, engine);
        try {
            performHostVerification(InetAddress.getByName(engine.getPeerHost()), chain[0]);
        } catch (UnknownHostException e) {
            throw new CertificateException("Failed to verify host", e);
        }
        logHandshake(engine.getPeerHost(), engine.getHandshakeSession());
    }

    /**
     * Logs the negotiated TLS protocol version and cipher suite at debug level. All three of the
     * SDK's TLS paths (SocketFactory, the sync and the async Apache client) verify the server
     * through this trust manager, so this one line covers every full handshake (a resumed TLS 1.3
     * session sends no certificate and is not logged). The version depends on
     * the JDK, the JSSE provider and the service endpoint, and Java has no public API for the
     * negotiated key exchange group, so the version and cipher suite are what can be logged.
     */
    private void logHandshake(final Object peer, final SSLSession session) {
        if (session != null && log.isDebugEnabled()) {
            log.debug("TLS handshake with {}: protocol={}, cipherSuite={}", peer, session.getProtocol(), session.getCipherSuite());
        }
    }

    @Override
    public void checkClientTrusted(final X509Certificate[] chain, final String authType) throws CertificateException {
        x509ExtendedTrustManager.checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(final X509Certificate[] chain, final String authType) throws CertificateException {
        x509ExtendedTrustManager.checkServerTrusted(chain, authType);
    }

    /**
     * Compares peer's hostname with the one stored in the provided client certificate. Performs verification
     * with the help of provided HostnameVerifier.
     *
     * @param inetAddress Peer's inet address.
     * @param certificate Peer's certificate
     * @throws CertificateException Thrown if the provided certificate doesn't match the peer hostname.
     */
    public void performHostVerification(
            final InetAddress inetAddress,
            final X509Certificate certificate
    ) throws CertificateException {
        performHostVerification(inetAddress.getHostAddress(), inetAddress.getHostName(), certificate);
    }

    /**
     * Compares peer's hostname with the one stored in the provided client certificate. Performs verification
     * with the help of provided HostnameVerifier.
     * We attempt to perform verification using just the IP address first (skippable) and if that fails will
     * attempt to perform a reverse DNS lookup and verify using the hostname.
     *
     * @param hostAddress Peer's host address.
     * @param hostName    Peer's host name.
     * @param certificate Peer's certificate
     * @throws CertificateException Thrown if the provided certificate doesn't match the peer hostname.
     */
    public void performHostVerification(
            final String hostAddress,
            final String hostName,
            final X509Certificate certificate
    ) throws CertificateException {
        SSLException addressVerificationException = null;
        if (!skipHostAddressVerification) {
            try {
                DEFAULT_HOSTNAME_VERIFIER.verify(hostAddress, certificate);
                return;
            } catch (final SSLException ex) {
                addressVerificationException = ex;
                log.debug(
                        "Failed to verify host address: {} attempting to verify host name with reverse dns lookup {}",
                        hostAddress,
                        addressVerificationException);
            }
        }

        try {
            DEFAULT_HOSTNAME_VERIFIER.verify(hostName, certificate);
        } catch (final SSLException hostnameVerificationException) {
            if (!skipHostAddressVerification) {
                log.error("Failed to verify host address: {}", hostAddress, addressVerificationException);
            }
            log.error("Failed to verify hostname: {}", hostName, hostnameVerificationException);
            throw new CertificateException("Failed to verify both host address and host name",
                    hostnameVerificationException);
        }
    }
}
