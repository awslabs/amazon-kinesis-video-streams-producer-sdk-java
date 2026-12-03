package com.amazonaws.kinesisvideo.tls;

import com.amazonaws.kinesisvideo.socket.SocketFactory;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.net.ssl.SSLSocket;
import java.net.Socket;
import java.net.URI;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Guards the SDK's TLS protocol policy on every supported JDK: all three connection
 * paths the SDK builds its own SSLContext for (SocketFactory for PutMedia, and the
 * sync and async Apache HTTP clients behind the SDK's streaming read and media
 * clients) must enable TLSv1.3. These are the three sites that historically
 * hardcoded SSLContext.getInstance("TLSv1.2"); each test fails if any site regresses
 * to a TLS-1.2-only context, because the referee it handshakes with accepts TLSv1.3
 * only. The control-plane client, which the AWS SDK for Java builds, is covered by
 * {@link ControlPlaneClientTlsRefereeTest}. Runs offline against an in-process referee
 * server, no credentials.
 *
 * The SDK paths are driven by the shared drivers in {@link TlsKeyExchangeRefereeTest},
 * so each path has one driver and one set of timeouts.
 */
public class TlsProtocolPolicyTest {

    private static final String TLS_1_3 = "TLSv1.3";
    private static final String TLS_1_2 = "TLSv1.2";

    @BeforeClass
    public static void trustRefereeCertificate() throws Exception {
        TlsRefereeServer.installRefereeTrustStore();
    }

    @AfterClass
    public static void restoreDefaultTrust() {
        TlsRefereeServer.restoreDefaultTrustStore();
    }

    @Test(timeout = 60000)
    public void socketFactorySocketEnablesTls13AndTls12() throws Exception {
        final TlsRefereeServer referee = TlsRefereeServer.unconstrained();
        try {
            final Socket socket = new SocketFactory().createSocket(new URI(referee.getUrl()));
            try {
                final SSLSocket sslSocket = (SSLSocket) socket;
                assertTrue("SocketFactory must enable TLSv1.3; enabled: "
                                + Arrays.toString(sslSocket.getEnabledProtocols()),
                        Arrays.asList(sslSocket.getEnabledProtocols()).contains(TLS_1_3));
                assertTrue("SocketFactory must keep TLSv1.2 enabled for older endpoints; enabled: "
                                + Arrays.toString(sslSocket.getEnabledProtocols()),
                        Arrays.asList(sslSocket.getEnabledProtocols()).contains(TLS_1_2));
            } finally {
                socket.close();
            }
        } finally {
            referee.close();
        }
    }

    @Test(timeout = 60000)
    public void socketFactoryHandshakesWithTls13OnlyReferee() throws Exception {
        final TlsRefereeServer referee = TlsRefereeServer.withEnabledProtocols(TLS_1_3);
        try {
            TlsKeyExchangeRefereeTest.handshakeSdkSocketFactory(referee);
            assertEquals("Referee accepts TLSv1.3 only, so the socket must have negotiated it",
                    Arrays.asList(TLS_1_3), referee.getCompletedHandshakeProtocols());
        } finally {
            referee.close();
        }
    }

    @Test(timeout = 60000)
    public void apacheHttpClientHandshakesWithTls13OnlyReferee() throws Exception {
        final TlsRefereeServer referee = TlsRefereeServer.withEnabledProtocols(TLS_1_3);
        try {
            TlsKeyExchangeRefereeTest.executeSdkHttpClientRequest(referee);
            assertEquals("Referee accepts TLSv1.3 only, so the client must have negotiated it",
                    Arrays.asList(TLS_1_3), referee.getCompletedHandshakeProtocols());
        } finally {
            referee.close();
        }
    }

    @Test(timeout = 60000)
    public void apacheHttpAsyncClientHandshakesWithTls13OnlyReferee() throws Exception {
        final TlsRefereeServer referee = TlsRefereeServer.withEnabledProtocols(TLS_1_3);
        try {
            TlsKeyExchangeRefereeTest.executeSdkHttpAsyncClientRequest(referee);
            assertEquals("Referee accepts TLSv1.3 only, so the client must have negotiated it",
                    Arrays.asList(TLS_1_3), referee.getCompletedHandshakeProtocols());
        } finally {
            referee.close();
        }
    }
}
