package seatsio.util;

import kong.unirest.HttpRequest;
import kong.unirest.Unirest;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.QueueDispatcher;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import seatsio.SeatsioClient;
import seatsio.SeatsioException;
import seatsio.events.UpdateEventParams;
import seatsio.exceptions.RateLimitExceededException;

import kong.unirest.UnirestException;
import org.apache.http.conn.ConnectTimeoutException;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.stream.Stream;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static seatsio.MockResponses.json;

public class IdempotentRetryTest {

    private static final int APACHE_DEFAULT_ATTEMPTS = 1 + 3;
    private static final String BOOK = "/events/{key}/actions/book";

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

    @ParameterizedTest
    @ValueSource(strings = {"POST", "DELETE"})
    public void aLostResponseIsRetriedWithTheSameKeyOnARouteThatHonorsKeys(String method) {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(json(200, "{\"replayed\": true}"), "replayed"));

        wrapper.stringResponse(request(method));
        String response = wrapper.stringResponse(request(method));

        assertThat(response).isEqualTo("{\"replayed\": true}");
        List<String> keys = sentIdempotencyKeys();
        assertThat(keys).hasSize(3).doesNotContainNull();
        assertThat(keys.get(2)).isEqualTo(keys.get(1)).isNotEqualTo(keys.get(0));
    }

    @Test
    public void theOldestRoutesAreForgottenWhenTheMemoryIsFull() {
        UnirestWrapper wrapper = wrapper();
        MockResponse[] replies = new MockResponse[1002];
        java.util.Arrays.fill(replies, keyStatus(200, "executed"));
        replies[1001] = lostResponse();
        replyWith(replies);

        wrapper.stringResponse(book("first"));
        for (int i = 0; i < 1000; i++) {
            wrapper.stringResponse(Unirest.post(baseUrl() + "/other-" + i).body("{}"));
        }
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(book("first")));

        assertThat(server.getRequestCount()).isEqualTo(1002);
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aLostResponseIsNotRetriedOnARouteThatIgnoresKeys() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "ignored"), lostResponse());

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThat(e.idempotencyKey).isEqualTo(UUID.fromString(sentIdempotencyKeys().get(1)));
    }

    @Test
    public void aLostResponseIsNotRetriedOnARouteThatNeverSentAStatus() {
        UnirestWrapper wrapper = wrapper();
        replyWith(status(200), lostResponse());

        wrapper.stringResponse(request("POST"));
        assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "DELETE", "PATCH"})
    public void theFirstRequestToARouteIsNotRetriedAfterALostResponse(String method) {
        replyWith(lostResponse(), status(200));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request(method)));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThat(e.idempotencyKey).isEqualTo(UUID.fromString(sentIdempotencyKeys().get(0)));
    }

    @Test
    public void aRequestThatWasNeverSentIsRetriedWithTheSameKey() throws Exception {
        int port = freePort();
        try (MockWebServer late = new MockWebServer()) {
            late.enqueue(status(200));
            clock.onSleep = () -> start(late, port);
            HttpRequest<?> request = Unirest.post("http://localhost:" + port + "/").body("{}");

            wrapper().stringResponse(request);

            assertThat(clock.sleeps).isEqualTo(1);
            assertThat(late.getRequestCount()).isEqualTo(1);
            assertThat(late.takeRequest().getHeaders().get(IdempotencyKeyStatus.KEY_HEADER))
                    .isEqualTo(request.getHeaders().getFirst(IdempotencyKeyStatus.KEY_HEADER))
                    .isNotEmpty();
        }
    }

    @Test
    public void routesAreRememberedSeparately() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), status(200));

        wrapper.stringResponse(Unirest.post(baseUrl() + "/a").body("{}"));
        assertThrows(SeatsioException.class, () -> wrapper.stringResponse(Unirest.post(baseUrl() + "/b").body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    public void methodsAreRememberedSeparately() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), status(200));

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("DELETE")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void ignoredOnAnyRouteStopsRetriesOnEveryRoute() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), keyStatus(200, "ignored"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(book("event1"));
        wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(book("event1")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aRouteRelearnsThatItHonorsKeysAfterIgnoredOnAnotherRoute() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), keyStatus(200, "ignored"), keyStatus(200, "executed"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(book("event1"));
        wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));
        wrapper.stringResponse(book("event1"));
        wrapper.stringResponse(book("event1"));

        assertThat(server.getRequestCount()).isEqualTo(5);
    }

    @Test
    public void aHonoredStatusThatArrivesAfterIgnoredOfALaterRequestIsNotRemembered() {
        UnirestWrapper wrapper = wrapper();
        AtomicInteger books = new AtomicInteger();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if (request.getTarget().startsWith("/other")) {
                    return keyStatus(200, "ignored");
                }
                if (books.incrementAndGet() == 1) {
                    wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));
                    return keyStatus(200, "executed");
                }
                return lostResponse();
            }
        });

        wrapper.stringResponse(book("event1"));
        assertThrows(SeatsioException.class, () -> wrapper.stringResponse(book("event1")));

        assertThat(books.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 400, 500})
    public void theLatestKnownStatusOfARouteWins(int ignoredStatus) {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), keyStatus(ignoredStatus, "ignored"), lostResponse());

        wrapper.stringResponse(request("POST"));
        ignoreFailure(() -> wrapper.stringResponse(request("POST")));
        assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 429})
    public void aResponseWithoutAStatusLeavesTheMemoryAlone(int status) {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), error(status, "SOME_ERROR"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(request("POST"));
        wrapper.maxRetries(0);
        assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));
        wrapper.maxRetries(1);
        wrapper.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(4);
    }

    @Test
    public void aRetryAfterHeaderIsCappedAtThirtySeconds() {
        UnirestWrapper wrapper = wrapper();
        replyWith(error(429, "RATE_LIMIT_EXCEEDED").newBuilder().setHeader("Retry-After", "3600").build(), keyStatus(200, "executed"));

        wrapper.stringResponse(request("POST"));

        assertThat(clock.now).isEqualTo(30_000);
    }

    @Test
    public void aClientRetriesWithTheKeyOfAnException() throws InterruptedException {
        SeatsioClient client = new SeatsioClient("secretKey", null, baseUrl());
        replyWith(keyStatus(204, "executed"), error(500, "SOME_ERROR"), keyStatus(204, "replayed"));

        client.workspaces.setDefault("workspace1");
        SeatsioException e = assertThrows(SeatsioException.class, () -> client.workspaces.setDefault("workspace1"));
        client.withIdempotencyKey(e).workspaces.setDefault("workspace1");

        assertThat(server.getRequestCount()).isEqualTo(3);
        server.takeRequest();
        server.takeRequest();
        String retryKey = server.takeRequest().getHeaders().get(IdempotencyKeyStatus.KEY_HEADER);
        assertThat(retryKey).isEqualTo(e.idempotencyKey.toString());
    }

    @Test
    public void routesAreRememberedSafelyAcrossThreads() throws Exception {
        UnirestWrapper wrapper = wrapper();
        int threads = 8;
        int perThread = 50;
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return keyStatus(200, "executed");
            }
        });
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int id = t;
            futures.add(pool.submit(() -> {
                for (int i = 0; i < perThread; i++) {
                    wrapper.stringResponse(Unirest.post(baseUrl() + "/route-" + id + "-" + i).body("{}"));
                    wrapper.stringResponse(Unirest.post(baseUrl() + "/route-" + id + "-" + i).body("{}"));
                }
            }));
        }
        for (java.util.concurrent.Future<?> future : futures) {
            future.get(30, java.util.concurrent.TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(server.getRequestCount()).isEqualTo(threads * perThread * 2);
    }

    @Test
    public void aRetryAfterHeaderLengthensTheWait() {
        UnirestWrapper wrapper = wrapper();
        replyWith(error(429, "RATE_LIMIT_EXCEEDED").newBuilder().setHeader("Retry-After", "7").build(), keyStatus(200, "executed"));

        wrapper.stringResponse(request("POST"));

        assertThat(clock.now).isGreaterThanOrEqualTo(7000);
    }

    @Test
    public void theWaitIsJitteredAndOverAnUnparsableRetryAfterHeaderIgnored() {
        UnirestWrapper wrapper = wrapper();
        replyWith(error(429, "RATE_LIMIT_EXCEEDED").newBuilder().setHeader("Retry-After", "soon").build(), keyStatus(200, "executed"));

        wrapper.stringResponse(request("POST"));

        assertThat(clock.now).isBetween(200L, 400L);
    }

    @Test
    public void aLostResponseFollowedByRateLimitsLeavesTheOutcomeUnknown() {
        UnirestWrapper wrapper = wrapper().maxRetries(2);
        replyWith(keyStatus(200, "executed"), lostResponse());
        replyWith(3, error(429, "RATE_LIMIT_EXCEEDED"));

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void concretePathsOfTheSameTemplateShareTheMemory() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(book("event1"));
        wrapper.stringResponse(book("event2"));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void copiesWithAKeyShareTheMemory() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(request("POST"));
        wrapper.withIdempotencyKey(UUID.randomUUID()).stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void otherWrappersDontShareTheMemory() {
        replyWith(keyStatus(200, "executed"), lostResponse());

        new UnirestWrapper("aSecretKey", null, clock).stringResponse(request("POST"));
        assertThrows(SeatsioException.class, () -> new UnirestWrapper("anotherSecretKey", null, clock).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    public void aRetrySendsTheSameRequest() throws InterruptedException {
        UnirestWrapper wrapper = new UnirestWrapper("secretKey", "aWorkspaceKey", clock);
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(book("event1"));
        wrapper.stringResponse(Unirest.post(baseUrl() + BOOK).routeParam("key", "event2").queryString("expand", "x").body("{\"objects\": [\"A-1\"]}"));

        server.takeRequest();
        RecordedRequest lost = server.takeRequest();
        RecordedRequest retry = server.takeRequest();
        assertThat(retry.getMethod()).isEqualTo(lost.getMethod()).isEqualTo("POST");
        assertThat(retry.getTarget()).isEqualTo(lost.getTarget()).isEqualTo("/events/event2/actions/book?expand=x");
        assertThat(retry.getBody()).isEqualTo(lost.getBody());
        assertThat(retry.getBody().utf8()).isEqualTo("{\"objects\": [\"A-1\"]}");
        for (String header : List.of(IdempotencyKeyStatus.KEY_HEADER, "X-Workspace-Key", "Authorization")) {
            assertThat(retry.getHeaders().values(header)).hasSize(1).isEqualTo(lost.getHeaders().values(header));
        }
    }

    @Test
    public void anUnknownStatusLeavesTheMemoryAlone() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), keyStatus(200, "maybe"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(request("POST"));
        wrapper.stringResponse(request("POST"));
        wrapper.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(4);
    }

    @Test
    public void anUnknownStatusDoesNotMarkARouteAsHonoringKeys() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "maybe"), lostResponse());

        wrapper.stringResponse(request("POST"));
        assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    public void theStatusIsCaseInsensitive() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "Executed"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(request("POST"));
        wrapper.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(3);
        List<String> keys = sentIdempotencyKeys();
        assertThat(keys.get(2)).isEqualTo(keys.get(1));
    }

    @Test
    public void inUseMarksARouteAsHonoringKeys() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(error(409, "IDEMPOTENCY_KEY_IN_USE"), "in-use"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.maxRetries(0);
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));
        wrapper.maxRetries(1);
        wrapper.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.idempotencyKeyHonored).isTrue();
        assertThat(e.replayed).isFalse();
    }

    @Test
    public void reusedMarksARouteAsHonoringKeys() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(error(422, "IDEMPOTENCY_KEY_REUSED"), "reused"), lostResponse(), keyStatus(200, "replayed"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));
        wrapper.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.idempotencyKeyHonored).isTrue();
        assertThat(e.replayed).isFalse();
        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void replayedMarksARouteAsHonoringKeys() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "replayed"), lostResponse(), keyStatus(200, "replayed"));

        wrapper.stringResponse(request("POST"));
        wrapper.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aReplayedErrorIsReportedAsReplayed() {
        replyWith(keyStatus(error(400, "SOME_ERROR"), "replayed"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(e.replayed).isTrue();
        assertThat(e.idempotencyKeyHonored).isTrue();
        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void anErrorWithoutAStatusSaysNothingAboutTheKey() {
        replyWith(error(400, "SOME_ERROR"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(e.idempotencyKeyHonored).isNull();
        assertThat(e.replayed).isFalse();
    }

    @Test
    public void reusedIsNotRetried() {
        replyWith(keyStatus(error(422, "IDEMPOTENCY_KEY_REUSED"), "reused"), status(200));

        assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    public void lostResponsesCountAgainstMaxRetries() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"));
        replyWith(3, lostResponse());

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.maxRetries(2).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1 + 3);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
        assertThat(sentIdempotencyKeys().subList(1, 4)).containsOnly(e.idempotencyKey.toString());
    }

    @Test
    public void allKindsOfFailureShareOneRetryCount() throws Exception {
        int port = freePort();
        try (MockWebServer late = new MockWebServer()) {
            late.enqueue(error(429, "RATE_LIMIT_EXCEEDED"));
            late.enqueue(keyStatus(error(409, "IDEMPOTENCY_KEY_IN_USE"), "in-use"));
            late.enqueue(lostResponse());
            late.enqueue(status(200));
            clock.onSleep = () -> {
                if (clock.sleeps == 1) {
                    start(late, port);
                }
            };
            HttpRequest<?> request = Unirest.post("http://localhost:" + port + BOOK).routeParam("key", "event1").body("{}");

            SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(3).stringResponse(request));

            assertThat(clock.sleeps).isEqualTo(3);
            assertThat(late.getRequestCount()).isEqualTo(3);
            assertThat(e.getCause()).isNotNull();
            assertThat(e.outcomeIsUnknown()).isTrue();
            assertThat(e.isSafeToRetryWithSameKey()).isTrue();
        }
    }

    @Test
    public void setDefaultWorkspaceIsRetriedAfterALostResponse() {
        SeatsioClient client = new SeatsioClient("secretKey", null, baseUrl());
        replyWith(keyStatus(204, "executed"), lostResponse(), keyStatus(204, "replayed"));

        client.workspaces.setDefault("workspace1");
        client.workspaces.setDefault("workspace2");

        List<String> keys = sentIdempotencyKeys();
        assertThat(keys).hasSize(3);
        assertThat(keys.get(2)).isEqualTo(keys.get(1));
    }

    @Test
    public void aRequestThatWasNeverSentIsSafeToRetryWithTheSameKey() {
        String url = server.url("/").toString();
        server.close();

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(Unirest.post(url).body("{}")));

        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
        assertThat(e.idempotencyKey).isNotNull();
    }

    @Test
    public void aGetThatWasNeverSentHasAKnownOutcome() {
        String url = server.url("/").toString();
        server.close();

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(Unirest.get(url)));

        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aGetThatWasNeverSentIsRetriedUntilTheRetriesRunOut() {
        String url = server.url("/").toString();
        server.close();

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(2).stringResponse(Unirest.get(url)));

        assertThat(clock.sleeps).isEqualTo(2);
    }

    @Test
    public void aGetWithALostResponseHasAnUnknownOutcome() {
        replyWith(APACHE_DEFAULT_ATTEMPTS, lostResponse());

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("GET")));

        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @ParameterizedTest
    @MethodSource("failuresBeforeSending")
    public void failuresBeforeAnyByteIsSentCountAsNeverSent(IOException cause) {
        assertThat(UnirestWrapper.neverSent(new UnirestException(cause))).isTrue();
    }

    static Stream<IOException> failuresBeforeSending() {
        return Stream.of(
                new ConnectException("refused"),
                new ConnectTimeoutException("connect timed out"),
                new UnknownHostException("seatsio.invalid"),
                new SSLHandshakeException("handshake failed"));
    }

    @Test
    public void aReadTimeoutMayHaveBeenSentDespiteBeingATimeout() {
        assertThat(UnirestWrapper.neverSent(new UnirestException(new SocketTimeoutException("Read timed out")))).isFalse();
    }

    @Test
    public void aWriteToAnUnknownHostIsRetriedWithTheSameKey() {
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(1)
                .stringResponse(Unirest.post("http://seatsio.invalid/").body("{}")));

        assertThat(clock.sleeps).isEqualTo(1);
        assertThat(e.getCause()).hasRootCauseInstanceOf(UnknownHostException.class);
        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void aWriteThatFailsTheTlsHandshakeIsRetriedWithTheSameKey() {
        String url = server.url("/").toString().replace("http://", "https://");

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(1)
                .stringResponse(Unirest.post(url).body("{}")));

        assertThat(clock.sleeps).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void aLostResponseIsSafeToRetryWithTheSameKeyOnARouteThatHonorsKeys() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse());

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.maxRetries(0).stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void aRetryAfter429IsNotCutOffByTheKeyWindowButByTheNeverSentWindow() {
        replyWith(error(429, "RATE_LIMIT_EXCEEDED").newBuilder().setHeader("Connection", "close").build());
        clock.onSleep = () -> {
            server.close();
            clock.now = Duration.ofMinutes(6).toMillis();
        };

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(2).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isEqualTo(1);
        assertThat(e.getCause()).isNotNull();
        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void retriesOfNeverSentRequestsStopAfterAShortWindow() {
        String url = server.url("/").toString();
        server.close();
        clock.onSleep = () -> clock.now += Duration.ofSeconds(10).toMillis();

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(20).stringResponse(Unirest.post(url).body("{}")));

        assertThat(clock.sleeps).isEqualTo(3);
        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void retriesOfNeverSentGetsStopAfterAShortWindow() {
        String url = server.url("/").toString();
        server.close();
        clock.onSleep = () -> clock.now += Duration.ofSeconds(10).toMillis();

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(20).stringResponse(Unirest.get(url)));

        assertThat(clock.sleeps).isEqualTo(3);
    }

    @Test
    public void a429OnlyWriteKeepsRetryingPastTheRetryWindow() {
        replyWith(3, error(429, "RATE_LIMIT_EXCEEDED"));
        clock.onSleep = () -> clock.now += Duration.ofMinutes(6).toMillis();

        assertThrows(RateLimitExceededException.class, () -> wrapper().maxRetries(2).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aReplayed5xxIsNotSafeToRetryWithTheSameKey() {
        replyWith(keyStatus(error(500, "SOME_ERROR"), "replayed"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aNonJson429GivesARateLimitExceededException() {
        replyWith(3, status(429));

        assertThrows(RateLimitExceededException.class, () -> wrapper().maxRetries(2).stringResponse(request("POST")));
    }

    @Test
    public void lostResponsesAreNotRetriedOnceTheKeyMayHaveExpired() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"));
        replyWith(4, lostResponse());
        clock.onSleep = () -> clock.now += Duration.ofMinutes(2).toMillis();

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1 + 3);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aLostResponseIsNoLongerSafeToRetryOnceTheKeyMayHaveExpired() {
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper());

        clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS;
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
        clock.now += 1;
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void a5xxIsNoLongerSafeToRetryOnceTheKeyMayHaveExpired() {
        replyWith(keyStatus(error(500, "SOME_ERROR"), "executed"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS + 1;

        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aRequestThatWasNeverSentStaysSafeToRetry() {
        String url = server.url("/").toString();
        server.close();
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(Unirest.post(url).body("{}")));

        clock.now += Duration.ofHours(1).toMillis();

        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void aRetryWithTheKeyOfAnExceptionSendsThatKey() {
        UnirestWrapper wrapper = wrapper();
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper);
        replyWith(keyStatus(200, "replayed"));

        wrapper.withIdempotencyKey(e).stringResponse(request("POST"));

        assertThat(sentIdempotencyKeys().get(2)).isEqualTo(e.idempotencyKey.toString());
    }

    @Test
    public void aRetryWithTheKeyOfAnExceptionStopsRetryingWithinTheWindowOfTheFirstCall() {
        UnirestWrapper wrapper = wrapper();
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper);
        replyWith(3, lostResponse());
        wrapper.maxRetries(5);
        clock.now += Duration.ofMinutes(4).toMillis();
        clock.onSleep = () -> clock.now += Duration.ofMinutes(1).toMillis();

        SeatsioException retryFailure = assertThrows(SeatsioException.class, () -> wrapper.withIdempotencyKey(e).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2 + 1);
        assertThat(retryFailure.outcomeIsUnknown()).isTrue();
        assertThat(retryFailure.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aRetryWithTheKeyOfAnExceptionThatIsRateLimitedLeavesTheOutcomeUnknown() {
        UnirestWrapper wrapper = wrapper();
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper);
        replyWith(error(429, "RATE_LIMIT_EXCEEDED"));

        SeatsioException retryFailure = assertThrows(SeatsioException.class, () -> wrapper.withIdempotencyKey(e).stringResponse(request("POST")));

        assertThat(retryFailure.outcomeIsUnknown()).isTrue();
        assertThat(retryFailure.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void aRetryWithTheKeyOfAnExceptionIsRefusedOnceTheKeyMayHaveExpired() {
        UnirestWrapper wrapper = wrapper();
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper);
        clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS + 1;

        assertThrows(IllegalArgumentException.class, () -> wrapper.withIdempotencyKey(e));
    }

    @Test
    public void aRetryWithTheKeyOfAnExceptionIsNotSentOnceTheKeyMayHaveExpired() {
        UnirestWrapper wrapper = wrapper();
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper);
        UnirestWrapper copy = wrapper.withIdempotencyKey(e);
        clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS + 1;

        SeatsioException refused = assertThrows(SeatsioException.class, () -> copy.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(refused.outcomeIsUnknown()).isTrue();
        assertThat(refused.isSafeToRetryWithSameKey()).isFalse();
        assertThat(refused.idempotencyKey).isEqualTo(e.idempotencyKey);
    }

    @Test
    public void aRetryWithTheKeyOfAnExceptionThatWasNeverSentHasNoDeadline() {
        String url = server.url("/").toString();
        server.close();
        UnirestWrapper wrapper = wrapper().maxRetries(0);
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(Unirest.post(url).body("{}")));
        clock.now += Duration.ofHours(1).toMillis();

        UnirestWrapper copy = wrapper.withIdempotencyKey(e);

        assertThat(copy).isNotNull();
    }

    @Test
    public void clientsMadeFromTheSameRateLimitedExceptionShareTheDeadlineOfTheKey() {
        UnirestWrapper wrapper = wrapper().maxRetries(0);
        replyWith(error(429, "RATE_LIMIT_EXCEEDED"), lostResponse());
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));
        assertThrows(SeatsioException.class, () -> wrapper.withIdempotencyKey(e).stringResponse(request("POST")));
        clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS + 1;

        SeatsioException refused = assertThrows(SeatsioException.class, () -> wrapper.withIdempotencyKey(e).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(refused.outcomeIsUnknown()).isTrue();
        assertThat(refused.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void clientsMadeFromTheSameNeverSentExceptionShareTheDeadlineOfTheKey() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        String url = "http://localhost:" + port + "/";
        UnirestWrapper wrapper = wrapper().maxRetries(0);
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(Unirest.post(url).body("{}")));
        replyWith(lostResponse());
        assertThrows(SeatsioException.class, () -> wrapper.withIdempotencyKey(e).stringResponse(request("POST")));
        clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS + 1;

        SeatsioException refused = assertThrows(SeatsioException.class, () -> wrapper.withIdempotencyKey(e).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(refused.outcomeIsUnknown()).isTrue();
        assertThat(refused.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void anIgnoredStatusStopsRetriesOfOtherWritesBeforeItsBodyHasBeenRead() throws Exception {
        UnirestWrapper wrapper = wrapper();
        MockResponse ignoredWithASlowBody = keyStatus(200, "ignored").newBuilder().body("{}    ").throttleBody(1, 500, TimeUnit.MILLISECONDS).build();
        replyWith(keyStatus(200, "executed"), lostResponse(), ignoredWithASlowBody, status(200));
        wrapper.stringResponse(request("POST"));
        AtomicReference<Thread> slowWrite = new AtomicReference<>();
        clock.onSleep = () -> {
            clock.onSleep = () -> {
            };
            Thread thread = new Thread(() -> wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}")));
            slowWrite.set(thread);
            thread.start();
            try {
                server.takeRequest();
                server.takeRequest();
                server.takeRequest(5, TimeUnit.SECONDS);
                Thread.sleep(300);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        };

        assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));
        slowWrite.get().join();

        assertThat(clock.sleeps).isEqualTo(1);
        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aClientMadeFromARateLimitedExceptionDoesNotSendWhenASiblingMayHaveRunOnARouteThatIsNotTrusted() {
        UnirestWrapper wrapper = wrapper().maxRetries(0);
        replyWith(error(429, "RATE_LIMIT_EXCEEDED"), lostResponse(), status(200));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));
        SeatsioException lost = assertThrows(SeatsioException.class, () -> wrapper.withIdempotencyKey(e).stringResponse(request("POST")));
        assertThat(lost.isSafeToRetryWithSameKey()).isFalse();

        SeatsioException refused = assertThrows(SeatsioException.class, () -> wrapper.withIdempotencyKey(e).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(refused.outcomeIsUnknown()).isTrue();
        assertThat(refused.isSafeToRetryWithSameKey()).isFalse();
        assertThat(refused.idempotencyKey).isEqualTo(e.idempotencyKey);
    }

    @Test
    public void aChosenKeyIsNotSentAgainOnceTheServerReportedIgnoredAfterAnEarlierWriteMayHaveRun() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(200, "ignored"), status(200));
        wrapper.stringResponse(request("POST"));
        UUID key = UUID.randomUUID();
        UnirestWrapper keyed = wrapper.withIdempotencyKey(key);
        wrapper.maxRetries(0);
        assertThrows(SeatsioException.class, () -> keyed.stringResponse(request("POST")));
        wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));

        SeatsioException refused = assertThrows(SeatsioException.class, () -> keyed.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(refused.outcomeIsUnknown()).isTrue();
        assertThat(refused.isSafeToRetryWithSameKey()).isFalse();
        assertThat(refused.idempotencyKey).isEqualTo(key);
    }

    @Test
    public void aRetryWithTheKeyOfAnExceptionThatIsNotSafeToRetryIsRefused() {
        replyWith(error(400, "SOME_ERROR"));
        UnirestWrapper wrapper = wrapper();
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThrows(IllegalArgumentException.class, () -> wrapper.withIdempotencyKey(e));
    }

    @ParameterizedTest
    @ValueSource(strings = {"executed", "reused"})
    public void anAnswerThatSaysExecutedOrReusedAfterALostResponseHasAKnownOutcome(String keyStatus) {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(error(400, "SOME_ERROR"), keyStatus));

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void anAnswerWithoutAStatusAfterALostResponseStillHasAnUnknownOutcome() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), error(400, "SOME_ERROR"));

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void aWriteThatMayHaveRunIsNotRetriedAfterARetryableAnswerSaysTheKeyWasIgnored() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(error(429, "RATE_LIMIT_EXCEEDED"), "ignored"));

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(clock.sleeps).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aClientDerivedFromAnExceptionDoesNotSendOnceTheRouteNoLongerHonorsKeys() {
        UnirestWrapper wrapper = wrapper();
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper);
        wrapper.maxRetries(5);
        replyWith(keyStatus(200, "ignored"));
        wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));
        UnirestWrapper copy = wrapper.withIdempotencyKey(e);
        replyWith(status(200));

        SeatsioException refused = assertThrows(SeatsioException.class, () -> copy.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(refused.outcomeIsUnknown()).isTrue();
        assertThat(refused.isSafeToRetryWithSameKey()).isFalse();
        assertThat(refused.idempotencyKey).isEqualTo(e.idempotencyKey);
    }

    @Test
    public void aClientDerivedFromAnExceptionDoesNotSendWhenTheRouteStopsHonoringKeysAfterTheCopyWasMade() {
        UnirestWrapper wrapper = wrapper();
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper);
        wrapper.maxRetries(5);
        UnirestWrapper copy = wrapper.withIdempotencyKey(e);
        replyWith(keyStatus(200, "ignored"), status(200));
        wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));

        assertThrows(SeatsioException.class, () -> copy.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aClientDerivedFromAnExceptionStillSendsWhenAnotherRouteWasIgnoredBeforeTheException() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "ignored"));
        wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));
        SeatsioException e = lostResponseOnARouteThatHonorsKeys(wrapper);
        UnirestWrapper copy = wrapper.withIdempotencyKey(e);
        replyWith(keyStatus(200, "replayed"));

        copy.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(4);
    }

    @Test
    public void aLostWriteIsNotSafeToRetryWhenTheRouteIsRelearnedDuringItsBackoff() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(200, "ignored"), keyStatus(200, "executed"));
        wrapper.stringResponse(request("POST"));
        clock.onSleep = () -> {
            clock.onSleep = () -> {
            };
            wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));
            wrapper.stringResponse(request("POST"));
        };

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(4);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThrows(IllegalArgumentException.class, () -> wrapper.withIdempotencyKey(e));
    }

    @Test
    public void anAnswerWithoutAStatusAfterALostResponseIsNotSafeToRetryWhenTheRouteWasRelearnedMeanwhile() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"));
        wrapper.stringResponse(request("POST"));
        server.setDispatcher(new Dispatcher() {
            private int count;

            @Override
            public MockResponse dispatch(RecordedRequest request) {
                switch (++count) {
                    case 1:
                        return lostResponse();
                    case 2:
                        wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));
                        wrapper.stringResponse(request("POST"));
                        return error(400, "SOME_ERROR");
                    case 3:
                        return keyStatus(200, "ignored");
                    default:
                        return keyStatus(200, "executed");
                }
            }
        });

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThrows(IllegalArgumentException.class, () -> wrapper.withIdempotencyKey(e));
    }

    @Test
    public void aChosenKeyStillRetriesKeyInUseOnARouteThatIsNotTrusted() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "ignored"));
        wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));
        UnirestWrapper copy = wrapper.withIdempotencyKey(UUID.randomUUID());
        replyWith(error(409, "IDEMPOTENCY_KEY_IN_USE"), status(200));

        copy.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aWriteIsNotRetriedWhenTheBodyFailsAfterAnIgnoredStatus() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), keyStatus(truncatedBody(), "ignored"), keyStatus(200, "executed"));

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aBodyThatFailsOnARouteWithoutATrustedStatusLeavesTheOutcomeUnknown() {
        UnirestWrapper wrapper = wrapper();
        replyWith(truncatedBody());

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aBodyThatFailsOnAGetIsNotReturnedAsAnEmptyAnswer() {
        UnirestWrapper wrapper = wrapper();
        replyWith(truncatedBody());

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("GET")));

        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void aWriteIsStillRetriedWhenTheBodyFailsAfterAHonoredStatus() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), keyStatus(truncatedBody(), "executed"), keyStatus(200, "replayed"));

        wrapper.stringResponse(request("POST"));
        wrapper.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aRetryIsNotSentWhenTheBackoffEndsLateAfterTheWindowClosed() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), lostResponse());
        clock.onSleep = () -> clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS + 1;

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(clock.sleeps).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aNeverSentRetryIsNotSentWhenTheBackoffEndsLateAfterThirtySeconds() {
        String url = server.url("/").toString();
        server.close();
        clock.onSleep = () -> clock.now += Duration.ofSeconds(31).toMillis();

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(Unirest.post(url).body("{}")));

        assertThat(clock.sleeps).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void aWriteThatMayHaveRunIsNotRetriedWhenAnIgnoredAnswerArrivesDuringTheBackoff() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(200, "ignored"), lostResponse());
        clock.onSleep = () -> wrapper.stringResponse(Unirest.post(baseUrl() + "/other").body("{}"));

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void retriesWithAChosenKeyStopWhenTheWindowOfItsFirstWriteWouldCloseFirst() {
        UnirestWrapper parent = wrapper();
        UnirestWrapper chosen = parent.withIdempotencyKey(UUID.randomUUID());
        replyWith(keyStatus(200, "executed"), keyStatus(200, "executed"), lostResponse(), lostResponse());
        parent.stringResponse(request("POST"));
        chosen.stringResponse(request("POST"));
        clock.now += Duration.ofMinutes(4).toMillis();
        clock.onSleep = () -> clock.now += Duration.ofMinutes(1).toMillis();

        SeatsioException e = assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aChosenKeyFailsBeforeSendingWhenTheWindowOfItsFirstWriteHasClosed() {
        UnirestWrapper chosen = wrapper().withIdempotencyKey(UUID.randomUUID());
        replyWith(keyStatus(200, "executed"), status(200));
        chosen.stringResponse(request("POST"));
        clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS + 1;

        SeatsioException e = assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aChosenKeyKeepsTheWindowOfTheEarliestWriteWhenALaterOneIsAnsweredFirst() {
        UnirestWrapper parent = wrapper().maxRetries(1);
        UnirestWrapper chosen = parent.withIdempotencyKey(UUID.randomUUID());
        replyWith(keyStatus(200, "executed"), lostResponse(), keyStatus(200, "executed"), lostResponse());
        parent.stringResponse(request("POST"));
        clock.onSleep = () -> {
            clock.onSleep = () -> {
            };
            clock.now += Duration.ofMinutes(4).toMillis();
            chosen.stringResponse(request("POST"));
        };
        assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST")));
        clock.now = UnirestWrapper.RETRY_WINDOW_MILLIS + 1;

        assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(4);
    }

    @Test
    public void aChosenKeyDoesNotRetryAfterTheWindowOfAnEarlierWriteStillInFlight() {
        UnirestWrapper parent = wrapper();
        UnirestWrapper chosen = parent.withIdempotencyKey(UUID.randomUUID());
        replyWith(keyStatus(200, "executed"), lostResponse(), lostResponse(), lostResponse());
        parent.stringResponse(request("POST"));
        AtomicReference<SeatsioException> later = new AtomicReference<>();
        clock.onSleep = () -> {
            clock.onSleep = () -> clock.now += Duration.ofMinutes(1).toMillis();
            clock.now += Duration.ofMinutes(4).toMillis();
            later.set(assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST"))));
        };

        assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST")));

        assertThat(later.get().outcomeIsUnknown()).isTrue();
        assertThat(later.get().isSafeToRetryWithSameKey()).isFalse();
        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aChosenKeyFailsBeforeSendingWhenTheWindowOfAWriteStillInFlightHasClosed() {
        UnirestWrapper chosen = wrapper().withIdempotencyKey(UUID.randomUUID());
        AtomicReference<SeatsioException> concurrent = new AtomicReference<>();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                clock.now += UnirestWrapper.RETRY_WINDOW_MILLIS + 1;
                concurrent.set(assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST"))));
                return status(200);
            }
        });

        chosen.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(concurrent.get().outcomeIsUnknown()).isTrue();
        assertThat(concurrent.get().isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aChosenKeyKeepsTheWindowOfAWriteStillInFlightForALaterConcurrentWrite() {
        UnirestWrapper parent = wrapper();
        UnirestWrapper chosen = parent.withIdempotencyKey(UUID.randomUUID());
        replyWith(keyStatus(200, "executed"));
        parent.stringResponse(request("POST"));
        AtomicReference<SeatsioException> concurrent = new AtomicReference<>();
        server.setDispatcher(new Dispatcher() {
            private int count;

            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if (++count == 1) {
                    clock.now += Duration.ofMinutes(4).toMillis();
                    concurrent.set(assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST"))));
                    return status(200);
                }
                return lostResponse();
            }
        });
        clock.onSleep = () -> clock.now += Duration.ofMinutes(2).toMillis();

        chosen.stringResponse(request("POST"));

        assertThat(concurrent.get().outcomeIsUnknown()).isTrue();
        assertThat(concurrent.get().isSafeToRetryWithSameKey()).isFalse();
        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aRateLimitedWriteStopsRetryingAtTheWindowOnceAConcurrentWriteWithTheSameKeyRan() {
        UnirestWrapper chosen = wrapper().withIdempotencyKey(UUID.randomUUID());
        server.setDispatcher(new Dispatcher() {
            private int count;

            @Override
            public MockResponse dispatch(RecordedRequest request) {
                int current = ++count;
                if (current == 1) {
                    chosen.stringResponse(request("POST"));
                }
                return current == 2 ? keyStatus(200, "executed") : error(429, "RATE_LIMIT_EXCEEDED");
            }
        });
        clock.onSleep = () -> clock.now += Duration.ofMinutes(6).toMillis();

        SeatsioException e = assertThrows(RateLimitExceededException.class, () -> chosen.maxRetries(20).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void aRateLimitedWriteHasAnUnknownOutcomeWhenAConcurrentWriteWithTheSameKeyLostItsResponse() {
        UnirestWrapper chosen = wrapper().withIdempotencyKey(UUID.randomUUID());
        server.setDispatcher(new Dispatcher() {
            private int count;

            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if (++count == 1) {
                    assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST")));
                    return error(429, "RATE_LIMIT_EXCEEDED");
                }
                return lostResponse();
            }
        });

        SeatsioException e = assertThrows(RateLimitExceededException.class, () -> chosen.maxRetries(0).stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThrows(IllegalArgumentException.class, () -> chosen.withIdempotencyKey(e));
    }

    @Test
    public void aWriteThatWasNeverSentHasAnUnknownOutcomeWhenAConcurrentWriteWithTheSameKeyLostItsResponse() throws Exception {
        UnirestWrapper chosen = wrapper().withIdempotencyKey(UUID.randomUUID());
        replyWith(lostResponse(), lostResponse(), lostResponse(), lostResponse());
        clock.onSleep = () -> {
            clock.onSleep = () -> {
            };
            assertThrows(SeatsioException.class, () -> chosen.stringResponse(request("POST")));
        };
        HttpRequest<?> unreachable = Unirest.post("http://localhost:" + freePort() + "/").body("{}");

        SeatsioException e = assertThrows(SeatsioException.class, () -> chosen.maxRetries(1).stringResponse(unreachable));

        assertThat(clock.sleeps).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThrows(IllegalArgumentException.class, () -> chosen.withIdempotencyKey(e));
    }

    @Test
    public void aClientDerivedFromAKnownOutcomeKeepsTheWindowOfAnEarlierWriteWithTheSameKey() {
        UnirestWrapper chosen = wrapper().withIdempotencyKey(UUID.randomUUID());
        replyWith(keyStatus(200, "executed"), keyStatus(error(429, "RATE_LIMIT_EXCEEDED"), "executed"), status(200));
        chosen.stringResponse(request("POST"));
        clock.now += Duration.ofMinutes(4).toMillis();
        SeatsioException e = assertThrows(SeatsioException.class, () -> chosen.maxRetries(0).stringResponse(request("POST")));
        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
        UnirestWrapper copy = chosen.withIdempotencyKey(e);
        clock.now += Duration.ofMinutes(1).toMillis() + 1;

        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThrows(SeatsioException.class, () -> copy.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    public void aClientDerivedFromA429ThatDidNotRunDoesNotTreatItsWritesAsMayHaveRun() {
        UnirestWrapper wrapper = wrapper();
        replyWith(error(429, "RATE_LIMIT_EXCEEDED"), error(429, "RATE_LIMIT_EXCEEDED"), status(200));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.maxRetries(0).stringResponse(request("POST")));
        assertThat(e.outcomeIsUnknown()).isFalse();
        UnirestWrapper copy = wrapper.maxRetries(5).withIdempotencyKey(e);

        copy.stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    private SeatsioException lostResponseOnARouteThatHonorsKeys(UnirestWrapper wrapper) {
        replyWith(keyStatus(200, "executed"), lostResponse());
        wrapper.stringResponse(request("POST"));
        int maxRetries = 0;
        return assertThrows(SeatsioException.class, () -> wrapper.maxRetries(maxRetries).stringResponse(request("POST")));
    }

    @Test
    public void getsAreRetriedByTheHttpClientOnlyNotOnTopOfIt() {
        replyWith(APACHE_DEFAULT_ATTEMPTS, lostResponse());

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("GET")));

        assertThat(server.getRequestCount()).isEqualTo(APACHE_DEFAULT_ATTEMPTS);
        assertThat(e.idempotencyKey).isNull();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void writesAreNotResentByTheHttpClient() throws InterruptedException {
        MockResponse resetWhileSending = new MockResponse.Builder().onRequestBody(new SocketEffect.CloseSocket()).build();
        replyWith(APACHE_DEFAULT_ATTEMPTS, resetWhileSending);
        String largeBody = "x".repeat(16 * 1024 * 1024);

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0)
                .stringResponse(UnirestWrapper.post(server.url("/").toString()).body(largeBody)));

        // the server records a request only after the reset, possibly after the client has thrown
        assertThat(server.takeRequest(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(server.takeRequest(500, TimeUnit.MILLISECONDS)).isNull();
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void requestConstructionErrorsAreNotRetried() {
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(Unirest.post("unknownProtocol:///x").body("{}")));

        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThat(clock.sleeps).isZero();
    }

    @Test
    public void aReadRejectedBeforeSendingHasAKnownOutcome() {
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(Unirest.get("unknownProtocol:///x")));

        assertThat(clock.sleeps).isZero();
        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void writesAreRetriedOn429WithTheSameKey() {
        replyWith(error(429, "RATE_LIMIT_EXCEEDED"), status(200));

        wrapper().stringResponse(request("POST"));

        List<String> keys = sentIdempotencyKeys();
        assertThat(keys).hasSize(2);
        assertThat(keys.get(1)).isEqualTo(keys.get(0));
    }

    @Test
    public void writesAreRetriedOnKeyInUseWithTheSameKey() {
        replyWith(error(409, "IDEMPOTENCY_KEY_IN_USE"), status(200));

        wrapper().stringResponse(request("POST"));

        List<String> keys = sentIdempotencyKeys();
        assertThat(keys).hasSize(2);
        assertThat(keys.get(1)).isEqualTo(keys.get(0));
    }

    @Test
    public void callerKeySurvivesARetry() {
        UUID key = UUID.randomUUID();
        replyWith(error(409, "IDEMPOTENCY_KEY_IN_USE"), status(200));

        wrapper().withIdempotencyKey(key).stringResponse(request("POST"));

        assertThat(sentIdempotencyKeys()).containsExactly(key.toString(), key.toString());
    }

    @Test
    public void keyInUseErrorIsThrownWhenRetriesRunOut() {
        replyWith(3, error(409, "IDEMPOTENCY_KEY_IN_USE"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(2).stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.errors.get(0).getCode()).isEqualTo("IDEMPOTENCY_KEY_IN_USE");
        assertThat(sentIdempotencyKeys()).containsOnly(e.idempotencyKey.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"errors\": [{\"code\": \"SOME_OTHER_CONFLICT\", \"message\": \"conflict\"}]}",
            "{\"errors\": []}",
            "{}",
            "not json",
            ""
    })
    public void otherConflictsAreNotRetried(String body) {
        replyWith(json(409, body), status(200));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.idempotencyKey).isNotNull();
    }

    @Test
    public void doesNotRetryWhenTheThreadIsInterrupted() {
        server.setDispatcher(interruptingTheClientAndReplying(Thread.currentThread(), error(429, "RATE_LIMIT_EXCEEDED")));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.idempotencyKey).isNotNull();
        assertThat(Thread.interrupted()).isTrue();
    }

    @Test
    public void doesNotRetryALostResponseWhenTheThreadIsInterrupted() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"));
        wrapper.stringResponse(request("POST"));
        server.setDispatcher(interruptingTheClientAndReplying(Thread.currentThread(), lostResponse()));

        assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(Thread.interrupted()).isTrue();
    }

    @Test
    public void headersAreSentOncePerAttempt() throws InterruptedException {
        replyWith(error(429, "RATE_LIMIT_EXCEEDED"), status(200));

        wrapper().stringResponse(request("POST"));

        assertThat(server.getRequestCount()).isEqualTo(2);
        for (int i = 0; i < 2; i++) {
            RecordedRequest request = server.takeRequest();
            assertThat(request.getHeaders().values("X-Client-Lib")).hasSize(1);
            assertThat(request.getHeaders().values("Authorization")).hasSize(1);
            assertThat(request.getHeaders().values(IdempotencyKeyStatus.KEY_HEADER)).hasSize(1);
        }
    }

    @Test
    public void maxRetriesIsSharedWithClientsThatHaveAKey() {
        replyWith(3, error(429, "RATE_LIMIT_EXCEEDED"));
        SeatsioClient client = new SeatsioClient("secretKey", null, baseUrl());
        SeatsioClient copy = client.withIdempotencyKey(UUID.randomUUID());

        client.maxRetries(2);
        assertThrows(RateLimitExceededException.class, () -> copy.events.update("anEvent", new UpdateEventParams().withKey("anotherEvent")));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503})
    public void outcomeIsUnknownAfterA5xx(int status) {
        replyWith(error(status, "SOME_ERROR"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void a5xxIsSafeToRetryWithTheSameKeyWhenTheKeyWasHonored() {
        replyWith(keyStatus(error(500, "SOME_ERROR"), "executed"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(e.idempotencyKeyHonored).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void a5xxWithoutAStatusIsSafeToRetryWithTheSameKeyOnARouteThatHonorsKeys() {
        UnirestWrapper wrapper = wrapper();
        replyWith(keyStatus(200, "executed"), error(502, "BAD_GATEWAY"));

        wrapper.stringResponse(request("POST"));
        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper.stringResponse(request("POST")));

        assertThat(e.idempotencyKeyHonored).isNull();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void a5xxIsNotSafeToRetryWithTheSameKeyWhenTheKeyWasIgnored() {
        replyWith(keyStatus(error(500, "SOME_ERROR"), "ignored"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(e.idempotencyKeyHonored).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void outcomeIsUnknownWhenTheKeyIsStillInUseAfterAllRetries() {
        replyWith(keyStatus(error(409, "IDEMPOTENCY_KEY_IN_USE"), "in-use"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 409, 422})
    public void outcomeIsKnownAfterA4xx(int status) {
        replyWith(keyStatus(error(status, "SOME_ERROR"), "executed"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(request("POST")));

        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
    }

    @Test
    public void anOperationWithUnknownOutcomeCanBeRetriedWithTheKeyOfTheException() {
        replyWith(keyStatus(error(500, "SOME_ERROR"), "executed"), json(200, "{}"));
        SeatsioClient client = new SeatsioClient("secretKey", null, baseUrl());
        SeatsioException e = assertThrows(SeatsioException.class,
                () -> client.events.update("anEvent", new UpdateEventParams().withKey("anotherEvent")));

        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
        client.withIdempotencyKey(e).events.update("anEvent", new UpdateEventParams().withKey("anotherEvent"));

        assertThat(sentIdempotencyKeys()).containsExactly(e.idempotencyKey.toString(), e.idempotencyKey.toString());
    }

    @ParameterizedTest
    @MethodSource("writesAndRedirects")
    public void aWriteDoesNotFollowARedirect(String method, int status) throws IOException {
        String elsewhere = "http://localhost:" + freePort() + "/elsewhere";
        replyWith(redirect(status, elsewhere));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(sdkRequest(method)));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isZero();
        assertThat(e.getCause()).isNull();
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isFalse();
        assertThat(e.idempotencyKey).isEqualTo(UUID.fromString(sentIdempotencyKeys().get(0)));
    }

    @Test
    public void aRedirectedWriteIsSafeToRetryWithTheSameKeyWhenTheServerHonorsKeys() throws IOException {
        String elsewhere = "http://localhost:" + freePort() + "/elsewhere";
        replyWith(keyStatus(redirect(303, elsewhere), "executed"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(sdkRequest("POST")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.isSafeToRetryWithSameKey()).isTrue();
    }

    @Test
    public void aGetFollowsARedirect() throws InterruptedException {
        replyWith(redirect(302, "/elsewhere"), json(200, "{\"a\": 1}"));

        String response = wrapper().stringResponse(sdkRequest("GET"));

        assertThat(response).isEqualTo("{\"a\": 1}");
        assertThat(server.takeRequest().getTarget()).isEqualTo("/");
        assertThat(server.takeRequest().getTarget()).isEqualTo("/elsewhere");
    }

    private static Stream<Arguments> writesAndRedirects() {
        return Stream.of("POST", "DELETE").flatMap(method ->
                Stream.of(301, 302, 303, 307, 308).map(status -> Arguments.of(method, status)));
    }

    private HttpRequest<?> sdkRequest(String method) {
        String url = server.url("/").toString();
        switch (method) {
            case "GET":
                return UnirestWrapper.get(url);
            case "POST":
                return UnirestWrapper.post(url).body("{}");
            case "DELETE":
                return UnirestWrapper.delete(url).body("{}");
            default:
                throw new IllegalArgumentException(method);
        }
    }

    private static MockResponse redirect(int status, String location) {
        return status(status).newBuilder().setHeader("Location", location).build();
    }

    private UnirestWrapper wrapper() {
        return new UnirestWrapper("secretKey", null, clock);
    }

    private HttpRequest<?> request(String method) {
        String url = server.url("/").toString();
        if (method.equals("GET")) {
            return Unirest.get(url);
        }
        return Unirest.request(method, url).body("{}");
    }

    private HttpRequest<?> book(String eventKey) {
        return Unirest.post(baseUrl() + BOOK).routeParam("key", eventKey).body("{}");
    }

    private String baseUrl() {
        String url = server.url("/").toString();
        return url.substring(0, url.length() - 1);
    }

    private void replyWith(MockResponse... replies) {
        for (MockResponse reply : replies) {
            server.enqueue(reply);
        }
    }

    private void replyWith(int times, MockResponse reply) {
        for (int i = 0; i < times; i++) {
            server.enqueue(reply);
        }
    }

    private List<String> sentIdempotencyKeys() {
        List<String> keys = new ArrayList<>();
        try {
            for (int i = 0; i < server.getRequestCount(); i++) {
                keys.add(server.takeRequest().getHeaders().get(IdempotencyKeyStatus.KEY_HEADER));
            }
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        return keys;
    }

    private static void ignoreFailure(Runnable call) {
        try {
            call.run();
        } catch (SeatsioException e) {
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void start(MockWebServer server, int port) {
        try {
            server.start(port);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static Dispatcher interruptingTheClientAndReplying(Thread client, MockResponse reply) {
        return new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                client.interrupt();
                return reply;
            }
        };
    }

    private static MockResponse lostResponse() {
        return new MockResponse.Builder().onResponseStart(new SocketEffect.CloseSocket()).build();
    }

    private static MockResponse truncatedBody() {
        return new MockResponse.Builder().code(200).body("{}").setHeader("Content-Length", "100").onResponseEnd(new SocketEffect.CloseSocket()).build();
    }

    private static MockResponse status(int code) {
        return new MockResponse.Builder().code(code).build();
    }

    private static MockResponse keyStatus(int code, String keyStatus) {
        return keyStatus(status(code), keyStatus);
    }

    private static MockResponse keyStatus(MockResponse response, String keyStatus) {
        return response.newBuilder().setHeader(IdempotencyKeyStatus.HEADER, keyStatus).build();
    }

    private static MockResponse error(int code, String errorCode) {
        return json(code, "{\"errors\": [{\"code\": \"" + errorCode + "\", \"message\": \"" + errorCode + "\"}], \"requestId\": \"aRequestId\"}");
    }

    private static class FakeClock implements RetryClock {
        long now;
        int sleeps;
        Runnable onSleep = () -> {
        };

        @Override
        public long millis() {
            return now;
        }

        @Override
        public void sleep(long millis) throws InterruptedException {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            sleeps++;
            now += millis;
            onSleep.run();
        }
    }
}
