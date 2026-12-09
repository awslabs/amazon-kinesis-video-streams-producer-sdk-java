package com.amazonaws.kinesisvideo.tls;

import com.amazonaws.SdkClientException;
import com.amazonaws.auth.AWSStaticCredentialsProvider;
import com.amazonaws.auth.BasicAWSCredentials;
import com.amazonaws.kinesisvideo.java.service.JavaKinesisVideoServiceClient;
import com.amazonaws.regions.Region;
import com.amazonaws.regions.Regions;
import com.amazonaws.services.kinesisvideo.AmazonKinesisVideo;
import com.amazonaws.services.kinesisvideo.model.DescribeStreamRequest;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import javax.net.ssl.SSLHandshakeException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.amazonaws.kinesisvideo.tls.TlsNamedGroupSupport.CLASSICAL_X25519_GROUP;
import static com.amazonaws.kinesisvideo.tls.TlsNamedGroupSupport.HYBRID_MLKEM_GROUP;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

/**
 * TLS referee tests for the control-plane client.
 *
 * The producer's control-plane calls (CreateStream, DescribeStream, GetDataEndpoint)
 * do not go through the SDK's own HTTP stack but through the AWS SDK for Java's
 * {@code AmazonKinesisVideo} client, built by
 * {@link JavaKinesisVideoServiceClient#getAmazonKinesisVideoClient}. That client
 * brings its own TLS socket factory, which selects the enabled protocol versions
 * itself. These tests drive the client exactly as the producer builds it, against the
 * in-process {@link TlsRefereeServer}, so the control-plane path is covered by the same
 * referee assertions as the data-plane sockets:
 *
 * - a referee that accepts TLSv1.3 only completes a handshake iff the client offers
 *   TLSv1.3. Without this nothing below can hold: the hybrid post-quantum groups exist
 *   only in TLSv1.3;
 * - a referee that accepts X25519MLKEM768 only completes a handshake iff the client
 *   offered ML-KEM (Java has no public API for the negotiated group, so the referee's
 *   constraint is the assertion, as in {@link TlsKeyExchangeRefereeTest});
 * - a classical-only referee proves the fallback on servers without ML-KEM.
 *
 * The referee answers any request with a plain "200 ok", which the AWS SDK cannot parse
 * as a DescribeStream response, so each call is expected to fail AFTER the handshake.
 * Only a handshake-level failure fails the test; the referee's own handshake record is
 * the evidence either way. Credentials are static dummies: the request is signed locally
 * and never reaches a real service.
 *
 * Capability gating mirrors {@link TlsKeyExchangeRefereeTest}: the ML-KEM test skips
 * where the JVM cannot do ML-KEM (or fails with -Dkvs.tls.requireMlKem=true), the
 * group-pinned fallback test needs SSLParameters.setNamedGroups, and the TLSv1.3 test
 * runs on every lane.
 */
public class ControlPlaneClientTlsRefereeTest {

    private static final String TLS_1_3 = "TLSv1.3";
    private static final int RESPONSE_TIMEOUT_SECONDS = 30;
    private static final int CLIENT_TIMEOUT_MILLIS = 15000;
    private static final String DUMMY_STREAM_NAME = "tls-referee-stream";

    @BeforeClass
    public static void trustRefereeCertificate() throws Exception {
        TlsRefereeServer.installRefereeTrustStore();
    }

    @AfterClass
    public static void restoreDefaultTrust() {
        TlsRefereeServer.restoreDefaultTrustStore();
    }

    // ------------------------------------------------------------------
    // Protocol version: the control-plane client must negotiate TLSv1.3
    // ------------------------------------------------------------------

    @Test(timeout = 60000)
    public void controlPlaneClientHandshakesWithTls13OnlyReferee() throws Exception {
        final TlsRefereeServer referee = TlsRefereeServer.withEnabledProtocols(TLS_1_3);
        try {
            describeStreamExpectingPostHandshakeFailure(referee);
            assertAllHandshakesTls13("Referee accepts TLSv1.3 only, so the control-plane client must have offered it",
                    referee);
        } finally {
            referee.close();
        }
    }

    // ------------------------------------------------------------------
    // Key exchange: ML-KEM offered where the JVM supports it, classical fallback
    // ------------------------------------------------------------------

    @Test(timeout = 60000)
    public void controlPlaneClientOffersMlKemAgainstPqcOnlyReferee() throws Exception {
        TlsNamedGroupSupport.assumeMlKemKeyExchangeSupported(
                "JVM cannot do ML-KEM key exchange; the classical fallback test covers this lane");
        final TlsRefereeServer referee = TlsRefereeServer.withNamedGroups(HYBRID_MLKEM_GROUP);
        try {
            describeStreamExpectingPostHandshakeFailure(referee);
            assertAllHandshakesTls13("Referee accepts X25519MLKEM768 only, so the control-plane client must have offered it",
                    referee);
        } finally {
            referee.close();
        }
    }

    @Test(timeout = 60000)
    public void controlPlaneClientFallsBackToClassicalAgainstClassicalOnlyReferee() throws Exception {
        assumeTrue("JVM cannot pin referee named groups (SSLParameters.setNamedGroups absent); "
                + "the TLSv1.3 test covers this lane", TlsNamedGroupSupport.isNamedGroupsApiAvailable());
        final TlsRefereeServer referee = TlsRefereeServer.withNamedGroups(CLASSICAL_X25519_GROUP);
        try {
            describeStreamExpectingPostHandshakeFailure(referee);
            assertAllHandshakesTls13("Referee accepts x25519 only, so the control-plane client must have fallen back to it",
                    referee);
        } finally {
            referee.close();
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Builds the control-plane client the way the producer does, pointed at the referee,
     * and issues one DescribeStream. The referee cannot answer a real DescribeStream, so
     * the call must fail; the test only requires that it fails AFTER the TLS handshake.
     * A handshake failure (SSLHandshakeException anywhere in the cause chain, or no
     * handshake attempt recorded) fails the test.
     */
    private void describeStreamExpectingPostHandshakeFailure(final TlsRefereeServer referee) throws Exception {
        final AmazonKinesisVideo client = JavaKinesisVideoServiceClient.getAmazonKinesisVideoClient(
                new AWSStaticCredentialsProvider(new BasicAWSCredentials("referee-access-key", "referee-secret")),
                Region.getRegion(Regions.US_WEST_2),
                referee.getUrl(),
                CLIENT_TIMEOUT_MILLIS);
        try {
            client.describeStream(new DescribeStreamRequest().withStreamName(DUMMY_STREAM_NAME));
            fail("The referee answers a bare 200, which the AWS SDK must reject as a DescribeStream response");
        } catch (final SdkClientException e) {
            if (hasHandshakeFailure(e)) {
                throw new AssertionError("Control-plane client failed the TLS handshake with the referee: " + e, e);
            }
            // Expected: a post-handshake failure (unparseable response), the handshake itself completed.
        } finally {
            client.shutdown();
        }
        assertTrue("Referee never saw a handshake attempt",
                referee.awaitFirstHandshakeAttempt(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    /**
     * The AWS SDK retries a request whose response it cannot parse (default retry policy),
     * opening a fresh connection each time, so the referee records one handshake per
     * attempt. The assertion is therefore "at least one handshake, every one of them
     * TLSv1.3", not "exactly one": a single non-1.3 handshake would mean the referee's
     * constraint had been bypassed.
     */
    private static void assertAllHandshakesTls13(final String message, final TlsRefereeServer referee) {
        final List<String> protocols = referee.getCompletedHandshakeProtocols();
        assertTrue(message + " (no completed handshake recorded)", !protocols.isEmpty());
        for (final String protocol : protocols) {
            assertEquals(message, TLS_1_3, protocol);
        }
    }

    private static boolean hasHandshakeFailure(final Throwable t) {
        for (Throwable cause = t; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLHandshakeException) {
                return true;
            }
        }
        return false;
    }
}
