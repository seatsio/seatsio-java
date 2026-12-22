package seatsio.util;

import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.QueueDispatcher;
import mockwebserver3.RecordedRequest;
import mockwebserver3.SocketEffect;
import org.apache.http.ConnectionClosedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import seatsio.SeatsioException;
import seatsio.exceptions.RateLimitExceededException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static seatsio.MockResponses.executedServerError;
import static seatsio.MockResponses.json;
import static seatsio.MockResponses.keyInUse;
import static seatsio.MockResponses.serverError;

public class RetryTest {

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

    @Test
    public void aServerErrorOnAWriteThatHonouredTheKeyIsRetriedWithTheSameKey() throws InterruptedException {
        server.enqueue(executedServerError());
        server.enqueue(json(200, "{\"ok\": true}"));

        String response = wrapper().stringResponse(UnirestWrapper.post(url()).body("{}"));

        assertThat(response).isEqualTo("{\"ok\": true}");
        assertThat(sentKey()).isNotNull().isEqualTo(sentKey());
    }

    @Test
    public void aWriteThatKeepsGettingServerErrorsHasAnUnknownOutcome() throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            server.enqueue(executedServerError());
        }

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(2).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.idempotencyKey.toString()).isEqualTo(sentKey());
    }

    @Test
    public void aServerErrorOnAReadIsRetried() {
        server.enqueue(serverError());
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.get(url()));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    public void aReadNeverHasAnUnknownOutcome() {
        server.enqueue(serverError());

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(UnirestWrapper.get(url())));

        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void aKeyInUseIsRetriedWithTheSameKey() throws InterruptedException {
        server.enqueue(keyInUse());
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.post(url()).body("{}"));

        assertThat(sentKey()).isNotNull().isEqualTo(sentKey());
    }

    @Test
    public void aWriteWhoseKeyStaysInUseHasAnUnknownOutcome() {
        for (int i = 0; i < 3; i++) {
            server.enqueue(keyInUse());
        }

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(2).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(3);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void anotherConflictIsNotRetriedAndItsOutcomeIsKnown() {
        server.enqueue(json(409, "{\"errors\": [{\"code\": \"EVENT_KEY_ALREADY_EXISTS\", \"message\": \"exists\"}]}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void aClientErrorIsNotRetriedAndItsOutcomeIsKnown() {
        server.enqueue(json(400, "{\"errors\": [{\"code\": \"CHART_NOT_FOUND\", \"message\": \"not found\"}]}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void aRateLimitedWriteHasAKnownOutcome() {
        server.enqueue(json(429, "{\"errors\": [{\"code\": \"RATE_LIMIT_EXCEEDED\", \"message\": \"slow down\"}]}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void aRedirectOnAWriteIsNotFollowedAndHasAnUnknownOutcome() {
        server.enqueue(new MockResponse.Builder().code(302).setHeader("Location", server.url("/elsewhere")).build());
        server.enqueue(json(200, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void aWriteThatIsNeverSentIsRetriedAndHasAKnownOutcome() throws IOException {
        String url = urlNobodyListensOn();

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(2).stringResponse(UnirestWrapper.post(url).body("{}")));

        assertThat(clock.sleeps).hasSize(2);
        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.idempotencyKey).isNotNull();
    }

    @Test
    public void aReadThatIsNeverSentIsRetried() throws IOException {
        String url = urlNobodyListensOn();

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(2).stringResponse(UnirestWrapper.get(url)));

        assertThat(clock.sleeps).hasSize(2);
    }

    static Stream<MockResponse> lostResponses() {
        return Stream.of(
                new MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection.INSTANCE).build(),
                json(200, "{\"a\": \"long enough to be cut off\"}").newBuilder().onResponseBody(SocketEffect.ShutdownConnection.INSTANCE).build()
        );
    }

    @ParameterizedTest
    @MethodSource("lostResponses")
    public void aLostResponseOnAWriteIsNotRetriedAndItsOutcomeIsUnknown(MockResponse lost) {
        server.enqueue(lost);
        server.enqueue(json(200, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isEmpty();
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.idempotencyKey).isNotNull();
    }

    @Test
    public void aResponseCutOffMidBodyThrowsWithTheIOExceptionThatCutItOffAsItsCause() {
        server.enqueue(json(200, "{\"a\": \"long enough to be cut off\"}").newBuilder().onResponseBody(SocketEffect.ShutdownConnection.INSTANCE).build());

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(e.getCause()).isInstanceOf(ConnectionClosedException.class);
    }

    @ParameterizedTest
    @MethodSource("lostResponses")
    public void theHttpLibraryDoesNotResendAWriteByItself(MockResponse lost) {
        server.enqueue(lost);
        server.enqueue(json(200, "{}"));

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @MethodSource("lostResponses")
    public void theHttpLibraryDoesNotResendAReadByItself(MockResponse lost) {
        server.enqueue(lost);
        server.enqueue(json(200, "{}"));

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(UnirestWrapper.get(url())));

        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @MethodSource("lostResponses")
    public void aLostResponseOnAReadIsRetried(MockResponse lost) {
        server.enqueue(lost);
        server.enqueue(json(200, "{\"ok\": true}"));

        String response = wrapper().maxRetries(1).stringResponse(UnirestWrapper.get(url()));

        assertThat(response).isEqualTo("{\"ok\": true}");
        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(clock.sleeps).hasSize(1);
    }

    @ParameterizedTest
    @MethodSource("lostResponses")
    public void aReadWhoseResponsesKeepGettingLostHasAKnownOutcome(MockResponse lost) {
        server.enqueue(lost);
        server.enqueue(lost);

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(1).stringResponse(UnirestWrapper.get(url())));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isFalse();
        assertThat(e.idempotencyKey).isNull();
    }

    @Test
    public void aWriteWhoseResponseTimesOutIsNotRetriedAndItsOutcomeIsUnknown() {
        server.enqueue(timedOut());
        server.enqueue(json(200, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}").socketTimeout(200)));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
        assertThat(e.getCause()).isInstanceOf(SocketTimeoutException.class);
    }

    @Test
    public void aReadWhoseResponseTimesOutIsNotRetried() {
        server.enqueue(timedOut());
        server.enqueue(json(200, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.get(url()).socketTimeout(200)));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isEmpty();
        assertThat(e.getCause()).isInstanceOf(SocketTimeoutException.class);
    }

    @Test
    public void aServerErrorFollowedByARefusedConnectionKeepsTheOutcomeUnknown() {
        server.enqueue(executedServerError().newBuilder().setHeader("Connection", "close").build());
        clock.onSleep = server::close;

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(2).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(clock.sleeps).hasSize(2);
        assertThat(e.getCause()).isInstanceOf(ConnectException.class);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void aServerErrorFollowedByRateLimitingKeepsTheOutcomeUnknown() {
        server.enqueue(executedServerError());
        server.enqueue(json(429, "{}").newBuilder().setHeader("Retry-After", "60").build());

        SeatsioException e = assertThrows(RateLimitExceededException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 407})
    public void aServerErrorFollowedByAnAuthenticationErrorKeepsTheOutcomeUnknown(int status) {
        server.enqueue(executedServerError());
        server.enqueue(json(status, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 407})
    public void anAuthenticationErrorOnTheFirstAttemptHasAKnownOutcome(int status) {
        server.enqueue(json(status, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @ParameterizedTest
    @MethodSource("clientErrorsFromAServerThatCheckedTheKey")
    public void aServerErrorFollowedByAClientErrorFromAServerThatCheckedTheKeyHasAKnownOutcome(MockResponse clientError) {
        server.enqueue(executedServerError());
        server.enqueue(clientError);

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    static Stream<MockResponse> clientErrorsFromAServerThatCheckedTheKey() {
        return Stream.of(
                keyStatus(json(400, "{\"errors\": [{\"code\": \"CHART_NOT_FOUND\", \"message\": \"not found\"}]}"), "executed"),
                keyStatus(json(422, "{\"errors\": [{\"code\": \"IDEMPOTENCY_KEY_REUSED\", \"message\": \"reused\"}]}"), "reused"));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404})
    public void aServerErrorFollowedByAClientErrorWithoutAKeyStatusKeepsTheOutcomeUnknown(int status) {
        server.enqueue(executedServerError());
        server.enqueue(json(status, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @ParameterizedTest
    @MethodSource("serverErrorsThatDoNotSayTheKeyWasHonoured")
    public void aServerErrorOnAWriteThatDoesNotSayTheKeyWasHonouredIsNotRetriedAndItsOutcomeIsUnknown(MockResponse reply) {
        server.enqueue(reply);
        server.enqueue(json(200, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isEmpty();
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    static Stream<MockResponse> serverErrorsThatDoNotSayTheKeyWasHonoured() {
        return Stream.of(
                serverError(),
                keyStatus(serverError(), "replayed"),
                new MockResponse.Builder().code(502).body("Bad Gateway").build(),
                new MockResponse.Builder().code(504).body("Gateway Timeout").build()
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"executed", " Executed "})
    public void aServerErrorOnAWriteIsRetriedWhenTheHeaderSaysTheKeyWasHonoured(String status) {
        server.enqueue(keyStatus(serverError(), status));
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.post(url()).body("{}"));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ignored", " Ignored "})
    public void aServerErrorThatIgnoredTheKeyIsNotRetriedAndItsOutcomeIsUnknown(String status) {
        server.enqueue(keyStatus(serverError(), status));
        server.enqueue(json(200, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void aRateLimitedWriteThatIgnoredTheKeyIsRetried() {
        server.enqueue(keyStatus(json(429, "{}"), "ignored"));
        server.enqueue(json(200, "{}"));

        wrapper().stringResponse(UnirestWrapper.post(url()).body("{}"));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 409})
    public void aWriteWithAnUnknownOutcomeIsNotRetriedOnceTheKeyIsIgnored(int status) {
        server.enqueue(executedServerError());
        server.enqueue(keyStatus(status == 429 ? json(429, "{}") : keyInUse(), " Ignored "));
        server.enqueue(json(200, "{}"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void aServerErrorFollowedByAClientErrorThatIgnoredTheKeyKeepsTheOutcomeUnknown() {
        server.enqueue(executedServerError());
        server.enqueue(keyStatus(json(400, "{\"errors\": [{\"code\": \"OBJECT_ALREADY_BOOKED\", \"message\": \"booked\"}]}"), "ignored"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(2);
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @Test
    public void aClientErrorThatIgnoredTheKeyOnTheFirstAttemptHasAKnownOutcome() {
        server.enqueue(keyStatus(json(400, "{\"errors\": [{\"code\": \"CHART_NOT_FOUND\", \"message\": \"not found\"}]}"), "ignored"));

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(e.outcomeIsUnknown()).isFalse();
    }

    @Test
    public void noRetryStartsMoreThanFiveMinutesAfterTheCallStarted() {
        List<Long> attemptStarts = new CopyOnWriteArrayList<>();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                attemptStarts.add(clock.now);
                clock.now += 60_000;
                return keyInUse();
            }
        });

        SeatsioException e = assertThrows(SeatsioException.class, () -> wrapper().maxRetries(100).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(attemptStarts).hasSize(5).allSatisfy(start -> assertThat(start).isLessThanOrEqualTo(300_000L));
        assertThat(e.outcomeIsUnknown()).isTrue();
    }

    @ParameterizedTest
    @MethodSource("busyResponses")
    public void aRateLimitedRequestOrAKeyInUseIsRetriedFiveTimesByDefault(MockResponse reply) {
        for (int i = 0; i < 6; i++) {
            server.enqueue(reply);
        }

        assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(6);
    }

    static Stream<MockResponse> busyResponses() {
        return Stream.of(keyInUse(), json(429, "{}"));
    }

    @Test
    public void aServerErrorIsRetriedTwiceByDefault() {
        for (int i = 0; i < 3; i++) {
            server.enqueue(executedServerError());
        }

        assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void aLostResponseOnAReadIsRetriedTwiceByDefault() {
        for (int i = 0; i < 3; i++) {
            server.enqueue(new MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection.INSTANCE).build());
        }

        assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.get(url())));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void rateLimitingBetweenServerErrorsDoesNotUseUpTheRetriesOfServerErrors() {
        server.enqueue(executedServerError());
        server.enqueue(json(429, "{}"));
        server.enqueue(keyInUse());
        server.enqueue(executedServerError());
        server.enqueue(executedServerError());

        assertThrows(SeatsioException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(5);
    }

    @Test
    public void aServerErrorAfterRateLimitingIsRetried() {
        server.enqueue(json(429, "{}"));
        server.enqueue(json(429, "{}"));
        server.enqueue(json(429, "{}"));
        server.enqueue(executedServerError());
        server.enqueue(json(200, "{}"));

        String response = wrapper().stringResponse(UnirestWrapper.post(url()).body("{}"));

        assertThat(response).isEqualTo("{}");
        assertThat(server.getRequestCount()).isEqualTo(5);
    }

    @Test
    public void serverErrorsBeforeRateLimitingCountTowardsMaxRetries() {
        server.enqueue(executedServerError());
        server.enqueue(executedServerError());
        for (int i = 0; i < 4; i++) {
            server.enqueue(json(429, "{}"));
        }

        assertThrows(RateLimitExceededException.class, () -> wrapper().stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(6);
    }

    @Test
    public void maxRetriesAboveTwoRaisesOnlyTheRetriesOfARateLimitedRequestOrAKeyInUse() {
        for (int i = 0; i < 3; i++) {
            server.enqueue(executedServerError());
        }

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(4).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    @Test
    public void maxRetriesBelowTwoAlsoLowersTheRetriesOfOtherFailures() {
        for (int i = 0; i < 2; i++) {
            server.enqueue(executedServerError());
        }

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(1).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @MethodSource("retryableResponses")
    public void maxRetriesZeroTurnsOffEveryRetry(MockResponse reply) {
        server.enqueue(reply);
        server.enqueue(json(200, "{}"));

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(UnirestWrapper.post(url()).body("{}")));

        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(clock.sleeps).isEmpty();
    }

    static Stream<MockResponse> retryableResponses() {
        return Stream.of(executedServerError(), keyInUse(), json(429, "{}"));
    }

    @Test
    public void maxRetriesZeroAlsoTurnsOffRetryingAWriteThatIsNeverSent() throws IOException {
        String url = urlNobodyListensOn();

        assertThrows(SeatsioException.class, () -> wrapper().maxRetries(0).stringResponse(UnirestWrapper.post(url).body("{}")));

        assertThat(clock.sleeps).isEmpty();
    }

    private static String urlNobodyListensOn() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return "http://localhost:" + socket.getLocalPort() + "/";
        }
    }

    private static MockResponse timedOut() {
        return json(200, "{}").newBuilder().headersDelay(2, TimeUnit.SECONDS).build();
    }

    private static MockResponse keyStatus(MockResponse response, String status) {
        return response.newBuilder().addHeader("Idempotency-Key-Status", status).build();
    }

    private UnirestWrapper wrapper() {
        return new UnirestWrapper("secretKey", null, clock);
    }

    private String url() {
        return server.url("/").toString();
    }

    private String sentKey() throws InterruptedException {
        return server.takeRequest().getHeaders().get(UnirestWrapper.IDEMPOTENCY_KEY_HEADER);
    }
}
