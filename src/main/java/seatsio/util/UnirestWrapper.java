package seatsio.util;

import kong.unirest.*;
import org.apache.http.conn.ConnectTimeoutException;
import seatsio.SeatsioException;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;

public class UnirestWrapper {

    private static final UnirestInstance reads = new UnirestInstance(config());
    // Every resend of a write must go through the checks in execute(), so the HTTP client must not resend on its own
    private static final UnirestInstance writes = new UnirestInstance(config().followRedirects(false).automaticRetries(false));

    private static final Set<HttpMethod> SAFE_METHODS = Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS, HttpMethod.TRACE);

    static final long RETRY_WINDOW_MILLIS = Duration.ofMinutes(5).toMillis();
    static final long NEVER_SENT_RETRY_WINDOW_MILLIS = Duration.ofSeconds(30).toMillis();
    private static final long MAX_RETRY_AFTER_MILLIS = Duration.ofSeconds(30).toMillis();

    private final String secretKey;
    private final String workspaceKey;
    private final UUID idempotencyKey;
    private final KeyHistory keyHistory;
    private final SharedState state;

    public UnirestWrapper(String secretKey, String workspaceKey) {
        this(secretKey, workspaceKey, RetryClock.SYSTEM);
    }

    UnirestWrapper(String secretKey, String workspaceKey, RetryClock clock) {
        this(secretKey, workspaceKey, null, null, new SharedState(clock));
    }

    private UnirestWrapper(String secretKey, String workspaceKey, UUID idempotencyKey, KeyHistory keyHistory, SharedState state) {
        this.secretKey = secretKey;
        this.workspaceKey = workspaceKey;
        this.idempotencyKey = idempotencyKey;
        this.keyHistory = keyHistory;
        this.state = state;
    }

    public UnirestWrapper withIdempotencyKey(UUID idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.version() != 4 || idempotencyKey.variant() != 2) {
            throw new IllegalArgumentException("Idempotency key " + idempotencyKey + " is not a v4 UUID");
        }
        return new UnirestWrapper(secretKey, workspaceKey, idempotencyKey, new KeyHistory(null), state);
    }

    public UnirestWrapper withIdempotencyKey(SeatsioException e) {
        if (!e.isSafeToRetryWithSameKey()) {
            throw new IllegalArgumentException("The request that failed with this exception is not safe to retry with the same idempotency key", e);
        }
        KeyHistory history = state.keyHistoryOf(e);
        IdempotencyKeyWindow window = e.inheritedIdempotencyKeyWindow();
        history.inherit(window, window == null ? null : e.ignoredCountWhenThrown());
        return new UnirestWrapper(secretKey, workspaceKey, e.idempotencyKey, history, state);
    }

    public String stringResponse(HttpRequest request) {
        byte[] response = binaryResponse(request);
        return new String(response, UTF_8);
    }

    public byte[] binaryResponse(HttpRequest request) {
        addIdempotencyKey(request);
        request.header("X-Client-Lib", "Java");
        authenticate(request, secretKey, workspaceKey);
        return execute(request);
    }

    private void addIdempotencyKey(HttpRequest request) {
        if (!isSafe(request)) {
            request.header(IdempotencyKeyStatus.KEY_HEADER, (idempotencyKey != null ? idempotencyKey : UUID.randomUUID()).toString());
        }
    }

    private byte[] execute(HttpRequest request) {
        Call call = isSafe(request) ? new Read(request) : new Write(request);
        try {
            return execute(request, call);
        } finally {
            call.finished();
        }
    }

    private byte[] execute(HttpRequest request, Call call) {
        long start = state.clock.millis();
        for (int retryCount = 0; ; retryCount++) {
            AtomicReference<RawResponse> response = new AtomicReference<>();
            AtomicReference<byte[]> responseBody = new AtomicReference<>();
            AtomicReference<RuntimeException> bodyFailure = new AtomicReference<>();
            UnirestException failure = null;
            try {
                request.thenConsume(r -> {
                    response.set((RawResponse) r);
                    call.headersArrived(response.get());
                    try {
                        responseBody.set(response.get().getContentAsBytes());
                    } catch (RuntimeException e) {
                        // Unirest swallows what a consumer throws, so keep it here
                        bodyFailure.set(e);
                    }
                });
            } catch (UnirestException e) {
                failure = e;
            }
            if (failure == null && bodyFailure.get() != null) {
                failure = bodyFailure.get() instanceof UnirestException ? (UnirestException) bodyFailure.get() : new UnirestException(bodyFailure.get());
            }
            if (failure != null) {
                boolean answered = response.get() != null;
                if (answered) {
                    call.answeredWithoutBody(response.get());
                } else if (rejectedBeforeSending(failure)) {
                    throw call.rejectedBeforeSending(failure);
                }
                long deadline = !answered && neverSent(failure) ? start + NEVER_SENT_RETRY_WINDOW_MILLIS : Long.MAX_VALUE;
                if (call.failed(failure) && waitBeforeRetry(retryCount, call, deadline, 0)) {
                    continue;
                }
                throw call.connectionFailure(failure);
            }
            call.answered(response.get(), responseBody.get());
            if (!isRetryable(response.get(), responseBody.get()) || !waitBeforeRetry(retryCount, call, Long.MAX_VALUE, retryAfterMillis(response.get()))) {
                return processResponse(request, response.get(), responseBody.get(), call);
            }
        }
    }

    private static boolean isRetryable(RawResponse response, byte[] responseBody) {
        return response.getStatus() == 429 || ErrorResponse.isIdempotencyKeyInUse(response, responseBody);
    }

    private static boolean isSafe(HttpRequest request) {
        return SAFE_METHODS.contains(request.getHttpMethod());
    }

    private static long retryAfterMillis(RawResponse response) {
        String value = response.getHeaders().getFirst("Retry-After");
        if (value == null) {
            return 0;
        }
        try {
            return Math.min(Long.parseLong(value.trim()) * 1000, MAX_RETRY_AFTER_MILLIS);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private boolean waitBeforeRetry(int retryCount, Call call, long deadline, long retryAfterMillis) {
        if (retryCount >= state.maxRetries) {
            return false;
        }
        long backoff = (long) Math.pow(2, retryCount + 2) * 100;
        long delay = Math.max(backoff / 2 + ThreadLocalRandom.current().nextLong(backoff / 2 + 1), retryAfterMillis);
        if (!call.mayRetryAfter(delay)) {
            return false;
        }
        if (deadline != Long.MAX_VALUE && state.clock.millis() + delay > deadline) {
            return false;
        }
        try {
            state.clock.sleep(delay);
            return call.mayRetryAfter(0) && (deadline == Long.MAX_VALUE || state.clock.millis() <= deadline);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private byte[] processResponse(HttpRequest request, RawResponse response, byte[] responseBody, Call call) {
        if (call.isError(response)) {
            throw call.error(response, responseBody);
        } else {
            return responseBody;
        }
    }

    private static Config config() {
        return new Config()
                .socketTimeout(10000)
                .concurrency(200, 200);
    }

    public static GetRequest get(String url) {
        return reads.get(url);
    }

    public static HttpRequestWithBody post(String url) {
        return writes.post(url);
    }

    public static HttpRequestWithBody delete(String url) {
        return writes.delete(url);
    }

    private <T extends HttpRequest> T authenticate(T request, String secretKey, String workspaceKey) {
        request.basicAuth(secretKey, null);
        if (workspaceKey != null) {
            request.header("X-Workspace-Key", workspaceKey);
        }
        return request;
    }

    public UnirestWrapper maxRetries(int maxRetries) {
        state.maxRetries = maxRetries;
        return this;
    }

    public static void reinitializeHttpConnectionPool() {
        reads.shutDown(false);
        writes.shutDown(false);
    }

    static boolean neverSent(UnirestException e) {
        Throwable cause = e.getCause();
        return cause instanceof ConnectException
                || cause instanceof ConnectTimeoutException
                || cause instanceof UnknownHostException
                || cause instanceof SSLHandshakeException;
    }

    static boolean rejectedBeforeSending(UnirestException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof IOException) {
                return false;
            }
        }
        return true;
    }

    private interface Call {

        /** Called before the body is read, so that what the headers say is known to other calls while it is. */
        default void headersArrived(RawResponse response) {
        }

        void answered(RawResponse response, byte[] responseBody);

        /** The headers arrived but the body could not be read. */
        void answeredWithoutBody(RawResponse response);

        default void finished() {
        }

        boolean failed(UnirestException e);

        boolean mayRetryAfter(long delay);

        SeatsioException connectionFailure(UnirestException e);

        SeatsioException rejectedBeforeSending(UnirestException e);

        SeatsioException error(RawResponse response, byte[] responseBody);

        default boolean isError(RawResponse response) {
            return response.getStatus() >= 400;
        }
    }

    private static class Read implements Call {

        private final HttpRequest<?> request;

        Read(HttpRequest<?> request) {
            this.request = request;
        }

        @Override
        public void answered(RawResponse response, byte[] responseBody) {
        }

        @Override
        public void answeredWithoutBody(RawResponse response) {
        }

        @Override
        public boolean failed(UnirestException e) {
            return neverSent(e);
        }

        @Override
        public boolean mayRetryAfter(long delay) {
            return true;
        }

        @Override
        public SeatsioException connectionFailure(UnirestException e) {
            return SeatsioException.fromConnectionFailure(e, request, !neverSent(e), false, null, false, 0);
        }

        @Override
        public SeatsioException rejectedBeforeSending(UnirestException e) {
            return SeatsioException.fromConnectionFailure(e, request, false, false, null, false, 0);
        }

        @Override
        public SeatsioException error(RawResponse response, byte[] responseBody) {
            return SeatsioException.from(request, response, responseBody, false, false, null, false, 0);
        }
    }

    private class Write implements Call {

        private final HttpRequest<?> request;
        private final String route;
        private final IdempotencyKeyWindow ownWindow;
        private final KeyHistory.Flight flight;
        private final long ignoredCountAtStart;
        private boolean mayHaveRun;
        private boolean keyInUse;

        Write(HttpRequest<?> request) {
            this.request = request;
            this.route = request.getHttpMethod() + " " + request.toSummary().getRawPath();
            this.ignoredCountAtStart = state.ignoredCount();
            this.ownWindow = new IdempotencyKeyWindow(state.clock, state.clock.millis());
            this.flight = keyHistory == null ? null : keyHistory.begin(ownWindow, ignoredCountAtStart);
            if (flight != null && flight.earlier != null) {
                if (!flight.earlier.isOpen()) {
                    keyHistory.finish(flight);
                    throw SeatsioException.idempotencyKeyMayHaveExpired(idempotencyKey);
                }
                this.mayHaveRun = true;
                refuseIfTheKeyIsNotTrusted();
            }
        }

        /**
         * Sending a key again after an earlier, finished write with it may have executed is only safe if the server
         * honors keys for this operation now, and has not reported {@code ignored} since that earlier write was sent.
         */
        private void refuseIfTheKeyIsNotTrusted() {
            Long ignoredCountBeforeEarlierWrites = keyHistory.ignoredCountBeforeEarlierExecution();
            if (ignoredCountBeforeEarlierWrites == null) {
                return;
            }
            if (ignoredCountAtStart > ignoredCountBeforeEarlierWrites) {
                keyHistory.finish(flight);
                throw SeatsioException.idempotencyKeyIsNoLongerTrusted(idempotencyKey, ignoredCountAtStart);
            }
            if (!state.honorsKeys(route)) {
                keyHistory.finish(flight);
                throw SeatsioException.idempotencyKeyIsNotTrusted(idempotencyKey, ignoredCountAtStart);
            }
        }

        private IdempotencyKeyWindow window() {
            return keyHistory == null ? ownWindow : keyHistory.earliest(ownWindow);
        }

        private boolean windowBinds() {
            return mayHaveRunWithThisKey() || window() != ownWindow;
        }

        /** Also true when another write with the same chosen key overlapped this one: it may have run. */
        private boolean mayHaveRunWithThisKey() {
            return mayHaveRun || (flight != null && keyHistory.othersMayHaveRun(flight));
        }

        private void reachedTheServer() {
            if (flight != null) {
                keyHistory.reached(flight);
            }
        }

        private void reachedTheServer(RawResponse response) {
            if (response.getStatus() == 429) {
                reachedTheServer();
            } else {
                mayHaveExecuted();
            }
        }

        private void mayHaveExecuted() {
            if (flight != null) {
                keyHistory.mayHaveExecuted(flight);
            }
        }

        @Override
        public void finished() {
            if (flight != null) {
                keyHistory.finish(flight);
            }
        }

        @Override
        public void headersArrived(RawResponse response) {
            state.remember(route, IdempotencyKeyStatus.of(response), ignoredCountAtStart);
        }

        @Override
        public void answered(RawResponse response, byte[] responseBody) {
            reachedTheServer(response);
            if (ErrorResponse.isIdempotencyKeyInUse(response, responseBody)) {
                keyInUse = true;
                mayHaveRun = true;
            } else if (isRedirect(response)) {
                mayHaveRun = true;
            }
        }

        @Override
        public void answeredWithoutBody(RawResponse response) {
            reachedTheServer(response);
        }

        @Override
        public boolean isError(RawResponse response) {
            return isRedirect(response) || Call.super.isError(response);
        }

        private boolean isRedirect(RawResponse response) {
            return response.getStatus() >= 300 && response.getStatus() < 400;
        }

        @Override
        public boolean failed(UnirestException e) {
            if (neverSent(e)) {
                return true;
            }
            mayHaveRun = true;
            mayHaveExecuted();
            return routeHonorsKeys();
        }

        @Override
        public boolean mayRetryAfter(long delay) {
            return !mayHaveRunWithThisKey() || (window().isOpenAfter(delay) && stillTrustsTheKey());
        }

        private boolean stillTrustsTheKey() {
            return keyInUse ? noIgnoredSinceStart() : routeHonorsKeys();
        }

        private boolean noIgnoredSinceStart() {
            return state.ignoredCount() == ignoredCountAtStart;
        }

        /**
         * Trust learned after an {@code ignored} status that arrived while this write was running says nothing about
         * this write: it may have run while the server ignored keys.
         */
        boolean routeHonorsKeys() {
            return noIgnoredSinceStart() && state.honorsKeys(route);
        }

        @Override
        public SeatsioException rejectedBeforeSending(UnirestException e) {
            return SeatsioException.fromConnectionFailure(e, request, false, false, null, false, ignoredCountAtStart);
        }

        @Override
        public SeatsioException error(RawResponse response, byte[] responseBody) {
            return sharingTheKeyHistory(SeatsioException.from(request, response, responseBody, routeHonorsKeys(), mayHaveRunWithThisKey(), window(), windowBinds(), ignoredCountAtStart));
        }

        @Override
        public SeatsioException connectionFailure(UnirestException e) {
            boolean operationMayHaveRun = mayHaveRunWithThisKey();
            boolean safeToRetryWithSameKey = !operationMayHaveRun || routeHonorsKeys();
            return sharingTheKeyHistory(SeatsioException.fromConnectionFailure(e, request, operationMayHaveRun, safeToRetryWithSameKey, window(), windowBinds(), ignoredCountAtStart));
        }

        /** Clients made from the exception with {@code withIdempotencyKey(e)} share the key history of this write. */
        private SeatsioException sharingTheKeyHistory(SeatsioException e) {
            if (keyHistory != null) {
                state.shareKeyHistory(e, keyHistory);
            }
            return e;
        }
    }

    private static class SharedState {
        private static final int MAX_REMEMBERED_ROUTES = 1000;
        final RetryClock clock;
        volatile int maxRetries = 5;
        private final Map<String, Boolean> routesHonoringKeys = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > MAX_REMEMBERED_ROUTES;
            }
        };
        private long ignoredCount;
        /**
         * The key history of each exception that clients were made from, so that every client made from one exception
         * keeps to the deadline set by the first of them whose write may have run. Exceptions compare by identity.
         */
        private final Map<SeatsioException, KeyHistory> keyHistories = new WeakHashMap<>();

        SharedState(RetryClock clock) {
            this.clock = clock;
        }

        synchronized void remember(String route, IdempotencyKeyStatus status, long ignoredCountAtStart) {
            if (status == null) {
                return;
            }
            if (!status.keyHonored()) {
                ignoredCount++;
                routesHonoringKeys.clear();
                routesHonoringKeys.put(route, false);
            } else if (ignoredCountAtStart == ignoredCount) {
                routesHonoringKeys.put(route, true);
            }
        }

        synchronized KeyHistory keyHistoryOf(SeatsioException e) {
            return keyHistories.computeIfAbsent(e, ignored -> new KeyHistory(null));
        }

        synchronized void shareKeyHistory(SeatsioException e, KeyHistory keyHistory) {
            keyHistories.put(e, keyHistory);
        }

        synchronized long ignoredCount() {
            return ignoredCount;
        }

        synchronized boolean honorsKeys(String route) {
            return Boolean.TRUE.equals(routesHonoringKeys.get(route));
        }
    }
}
