package seatsio.util;

import kong.unirest.UnirestException;
import org.apache.http.NoHttpResponseException;
import org.apache.http.client.ClientProtocolException;
import org.apache.http.conn.ConnectTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class ConnectionFailuresTest {

    static Stream<IOException> neverSentFailures() {
        return Stream.of(
                new ConnectException("Connection refused"),
                new ConnectTimeoutException("connect timed out"),
                connectTimeoutCausedByASocketTimeout(),
                new UnknownHostException("api.seatsio.net"),
                new NoRouteToHostException("No route to host"),
                new SSLHandshakeException("handshake failed")
        );
    }

    static Stream<IOException> lostResponses() {
        return Stream.of(
                new SocketException("Connection reset"),
                new NoHttpResponseException("The target server failed to respond"),
                new IOException("The response body could not be read in full")
        );
    }

    @ParameterizedTest
    @MethodSource("neverSentFailures")
    public void aRequestThatWasNeverSentIsRetryable(IOException cause) {
        UnirestException failure = new UnirestException(cause);

        assertThat(ConnectionFailures.neverSent(failure)).isTrue();
        assertThat(ConnectionFailures.retryableOnARead(failure)).isTrue();
    }

    @ParameterizedTest
    @MethodSource("lostResponses")
    public void aLostResponseIsRetryableOnAReadButMayHaveBeenSent(IOException cause) {
        UnirestException failure = new UnirestException(cause);

        assertThat(ConnectionFailures.neverSent(failure)).isFalse();
        assertThat(ConnectionFailures.retryableOnARead(failure)).isTrue();
    }

    @Test
    public void aReadTimeoutIsNotRetryable() {
        UnirestException failure = new UnirestException(new SocketTimeoutException("Read timed out"));

        assertThat(ConnectionFailures.neverSent(failure)).isFalse();
        assertThat(ConnectionFailures.retryableOnARead(failure)).isFalse();
    }

    @Test
    public void aProtocolErrorIsNotRetryable() {
        UnirestException failure = new UnirestException(new ClientProtocolException("URI does not specify a valid host name"));

        assertThat(ConnectionFailures.neverSent(failure)).isFalse();
        assertThat(ConnectionFailures.retryableOnARead(failure)).isFalse();
    }

    private static IOException connectTimeoutCausedByASocketTimeout() {
        ConnectTimeoutException connectTimeout = new ConnectTimeoutException("Connect to api.seatsio.net:443 failed: connect timed out");
        connectTimeout.initCause(new SocketTimeoutException("connect timed out"));
        return connectTimeout;
    }
}
