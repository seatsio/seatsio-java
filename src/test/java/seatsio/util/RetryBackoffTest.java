package seatsio.util;

import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.QueueDispatcher;
import mockwebserver3.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import seatsio.SeatsioException;
import seatsio.exceptions.RateLimitExceededException;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static seatsio.MockResponses.json;

public class RetryBackoffTest {

    private final MockWebServer server = new MockWebServer();
    private final FakeClock clock = new FakeClock();

    @BeforeEach
    public void startServer() throws IOException {
        ((QueueDispatcher) server.getDispatcher()).setFailFast(true);
        server.start();
    }

    @AfterEach
    public void stopServer() {
        Thread.interrupted();
        server.close();
    }

    @RepeatedTest(20)
    public void eachWaitIsBetweenHalfAndAllOfTheExponentialBackoff() {
        for (int i = 0; i < 5; i++) {
            server.enqueue(rateLimited());
        }
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.get(url()));

        assertThat(clock.sleeps).hasSize(5);
        long backoff = 400;
        for (long sleep : clock.sleeps) {
            assertThat(sleep).isBetween(backoff / 2, backoff);
            backoff *= 2;
        }
    }

    @Test
    public void aRetryAfterHeaderLengthensTheWait() {
        server.enqueue(rateLimited().newBuilder().setHeader("Retry-After", "7").build());
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.post(url()));

        assertThat(clock.sleeps).containsExactly(7000L);
    }

    @Test
    public void aRetryAfterHeaderOnAServerErrorLengthensTheWait() {
        server.enqueue(json(503, "{}").newBuilder().setHeader("Retry-After", "7").build());
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.post(url()));

        assertThat(clock.sleeps).containsExactly(7000L);
    }

    @Test
    public void aRetryAfterHeaderOnAKeyInUseLengthensTheWait() {
        server.enqueue(json(409, "{\"errors\": [{\"code\": \"IDEMPOTENCY_KEY_IN_USE\", \"message\": \"in use\"}]}").newBuilder().setHeader("Retry-After", "7").build());
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.post(url()));

        assertThat(clock.sleeps).containsExactly(7000L);
    }

    @Test
    public void aRetryAfterHeaderOfMoreThanThirtySecondsOnAServerErrorFailsRightAway() {
        server.enqueue(json(503, "{}").newBuilder().setHeader("Retry-After", "86400").build());

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url())));

        assertThat(e).isNotInstanceOf(RateLimitExceededException.class);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isEmpty();
    }

    @Test
    public void aRequestThatStaysRateLimitedThrowsRateLimitExceededException() {
        for (int i = 0; i < 6; i++) {
            server.enqueue(rateLimited());
        }

        assertThrows(RateLimitExceededException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url())));

        assertThat(server.getRequestCount()).isEqualTo(6);
        assertThat(clock.sleeps).hasSize(5);
    }

    @Test
    public void aRetryAfterHeaderOfThirtySecondsIsWaitedFor() {
        server.enqueue(rateLimited().newBuilder().setHeader("Retry-After", "30").build());
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.post(url()));

        assertThat(clock.sleeps).containsExactly(30_000L);
    }

    @Test
    public void aRetryAfterHeaderOfMoreThanThirtySecondsFailsRightAway() {
        server.enqueue(rateLimited().newBuilder().setHeader("Retry-After", "86400").build());

        assertThrows(RateLimitExceededException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url())));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isEmpty();
    }

    @Test
    public void anUnparsableRetryAfterHeaderIsIgnored() {
        server.enqueue(rateLimited().newBuilder().setHeader("Retry-After", "soon").build());
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.post(url()));

        assertThat(clock.sleeps).hasSize(1);
        assertThat(clock.sleeps.get(0)).isBetween(200L, 400L);
    }

    @Test
    public void stopsRetryingWhenTheThreadIsInterruptedAndKeepsTheInterruptFlag() {
        Thread client = Thread.currentThread();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                client.interrupt();
                return rateLimited();
            }
        });

        assertThrows(RateLimitExceededException.class, () -> wrapper().stringResponse(UnirestWrapper.get(url())));

        assertThat(Thread.interrupted()).isTrue();
        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isEmpty();
    }

    @Test
    public void headersAreSentOncePerAttempt() throws InterruptedException {
        server.enqueue(rateLimited());
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.get(url()));

        server.takeRequest();
        assertThat(server.takeRequest().getHeaders().values("X-Client-Lib")).containsExactly("Java");
    }

    private UnirestWrapper wrapper() {
        return new UnirestWrapper("secretKey", null, clock);
    }

    private String url() {
        return server.url("/").toString();
    }

    private static MockResponse rateLimited() {
        return json(429, "{\"errors\": [{\"code\": \"RATE_LIMIT_EXCEEDED\", \"message\": \"RATE_LIMIT_EXCEEDED\"}], \"requestId\": \"aRequestId\"}");
    }
}
