package seatsio.util;

import kong.unirest.*;
import seatsio.SeatsioException;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;

public class UnirestWrapper {

    private static final UnirestInstance unirest = new UnirestInstance(new Config()
            .socketTimeout(10000)
            .concurrency(200, 200)
            .automaticRetries(false));

    private static final UnirestInstance writes = new UnirestInstance(new Config()
            .socketTimeout(10000)
            .concurrency(200, 200)
            .automaticRetries(false)
            .followRedirects(false));

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final String IDEMPOTENCY_KEY_STATUS_HEADER = "Idempotency-Key-Status";
    private static final Set<HttpMethod> SAFE_METHODS = Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS, HttpMethod.TRACE);
    private static final Set<Integer> STATUSES_ANSWERED_BEFORE_THE_WRITE = Set.of(401, 403, 407);
    private static final long MAX_RETRY_AFTER_MILLIS = Duration.ofSeconds(30).toMillis();
    private static final Duration SERVER_KEY_LIFETIME = Duration.ofMinutes(10);
    private static final long RETRY_DEADLINE_MILLIS = SERVER_KEY_LIFETIME.dividedBy(2).toMillis();

    private static final int MAX_RETRIES_OF_OTHER_FAILURES = 2;

    private int maxRetries = 5;
    private final String secretKey;
    private final String workspaceKey;
    private final RetryClock clock;

    public UnirestWrapper(String secretKey, String workspaceKey) {
        this(secretKey, workspaceKey, RetryClock.SYSTEM);
    }

    UnirestWrapper(String secretKey, String workspaceKey, RetryClock clock) {
        this.secretKey = secretKey;
        this.workspaceKey = workspaceKey;
        this.clock = clock;
    }

    public String stringResponse(HttpRequest request) {
        byte[] response = binaryResponse(request);
        return new String(response, UTF_8);
    }

    public byte[] binaryResponse(HttpRequest request) {
        if (isWrite(request)) {
            request.header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString());
        }
        request.header("X-Client-Lib", "Java");
        authenticate(request, secretKey, workspaceKey);
        return execute(request);
    }

    private static boolean isWrite(HttpRequest request) {
        return !SAFE_METHODS.contains(request.getHttpMethod());
    }

    private byte[] execute(HttpRequest request) {
        long deadline = clock.millis() + RETRY_DEADLINE_MILLIS;
        boolean outcomeIsUnknown = false;
        int retriesOfOtherFailures = 0;
        for (int retryCount = 0; ; retryCount++) {
            AtomicReference<RawResponse> response = new AtomicReference<>();
            AtomicReference<byte[]> responseBody = new AtomicReference<>();
            AtomicReference<Throwable> bodyFailure = new AtomicReference<>();
            Throwable failure;
            try {
                request.thenConsume(r -> {
                    response.set((RawResponse) r);
                    try {
                        responseBody.set(response.get().getContentAsBytes());
                    } catch (UnirestException e) {
                        bodyFailure.set(ioCauseOf(e));
                    }
                });
                failure = bodyFailure.get();
            } catch (UnirestException e) {
                failure = ioCauseOf(e);
            }
            if (failure != null) {
                outcomeIsUnknown = outcomeIsUnknown || !ConnectionFailures.neverSent(failure);
                if (!isRetryable(request, failure) || retriesOfOtherFailures >= maxRetriesOfOtherFailures() || !waitBeforeRetry(retryCount, 0, deadline)) {
                    throw new SeatsioException(failure, request, outcomeIsUnknown);
                }
                retriesOfOtherFailures++;
            } else {
                outcomeIsUnknown = outcomeIsUnknownAfter(response.get(), responseBody.get(), outcomeIsUnknown);
                boolean serverIsBusy = serverIsBusy(response.get(), responseBody.get());
                if (!isRetryable(request, response.get(), responseBody.get())
                        || couldRunAWriteThatMayHaveRunAgain(request, response.get(), outcomeIsUnknown)
                        || (!serverIsBusy && retriesOfOtherFailures >= maxRetriesOfOtherFailures())
                        || !waitBeforeRetry(retryCount, retryAfterMillis(response.get()), deadline)) {
                    return processResponse(request, response.get(), responseBody.get(), outcomeIsUnknown);
                }
                if (!serverIsBusy) {
                    retriesOfOtherFailures++;
                }
            }
        }
    }

    private static Throwable ioCauseOf(UnirestException e) {
        return e.getCause() instanceof IOException ? e.getCause() : e;
    }

    private static boolean outcomeIsUnknownAfter(RawResponse response, byte[] responseBody, boolean outcomeWasUnknown) {
        int status = response.getStatus();
        if (status == 429 || STATUSES_ANSWERED_BEFORE_THE_WRITE.contains(status)) {
            return outcomeWasUnknown;
        }
        boolean unknown = status >= 500 || status < 400 || ErrorResponse.isIdempotencyKeyInUse(response, responseBody);
        return unknown || (outcomeWasUnknown && !keyWasHandled(response));
    }

    private static boolean isRetryable(HttpRequest request, Throwable failure) {
        return isWrite(request) ? ConnectionFailures.neverSent(failure) : ConnectionFailures.retryableOnARead(failure);
    }

    private int maxRetriesOfOtherFailures() {
        return Math.min(maxRetries, MAX_RETRIES_OF_OTHER_FAILURES);
    }

    private static boolean serverIsBusy(RawResponse response, byte[] responseBody) {
        return response.getStatus() == 429 || ErrorResponse.isIdempotencyKeyInUse(response, responseBody);
    }

    private static boolean isRetryable(HttpRequest request, RawResponse response, byte[] responseBody) {
        if (serverIsBusy(response, responseBody)) {
            return true;
        }
        return response.getStatus() >= 500 && (!isWrite(request) || keyWasHonoured(response));
    }

    private static boolean keyWasHonoured(RawResponse response) {
        return keyStatusIs(response, "executed");
    }

    private static boolean couldRunAWriteThatMayHaveRunAgain(HttpRequest request, RawResponse response, boolean outcomeIsUnknown) {
        return isWrite(request) && outcomeIsUnknown && keyWasIgnored(response);
    }

    private static boolean keyWasIgnored(RawResponse response) {
        return keyStatusIs(response, "ignored");
    }

    private static boolean keyWasHandled(RawResponse response) {
        String status = response.getHeaders().getFirst(IDEMPOTENCY_KEY_STATUS_HEADER);
        return status != null && !status.isBlank() && !keyWasIgnored(response);
    }

    private static boolean keyStatusIs(RawResponse response, String expected) {
        String status = response.getHeaders().getFirst(IDEMPOTENCY_KEY_STATUS_HEADER);
        return status != null && status.trim().equalsIgnoreCase(expected);
    }

    private boolean waitBeforeRetry(int retryCount, long retryAfterMillis, long deadline) {
        if (retryCount >= maxRetries || retryAfterMillis > MAX_RETRY_AFTER_MILLIS) {
            return false;
        }
        long backoff = (long) Math.min(Math.pow(2, retryCount + 2) * 100, RETRY_DEADLINE_MILLIS);
        long delay = Math.max(backoff / 2 + ThreadLocalRandom.current().nextLong(backoff / 2 + 1), retryAfterMillis);
        if (clock.millis() + delay > deadline) {
            return false;
        }
        try {
            clock.sleep(delay);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static long retryAfterMillis(RawResponse response) {
        String value = response.getHeaders().getFirst("Retry-After");
        try {
            return Math.multiplyExact(Long.parseLong(value.trim()), 1000);
        } catch (NumberFormatException e) {
            return 0;
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    private byte[] processResponse(HttpRequest request, RawResponse response, byte[] responseBody, boolean outcomeIsUnknown) {
        if (response.getStatus() >= 400 || (isWrite(request) && response.getStatus() >= 300)) {
            throw SeatsioException.from(request, response, responseBody, outcomeIsUnknown);
        } else {
            return responseBody;
        }
    }

    public static GetRequest get(String url) {
        return unirest.get(url);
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
        this.maxRetries = maxRetries;
        return this;
    }

    public static void reinitializeHttpConnectionPool() {
        unirest.shutDown(false);
        writes.shutDown(false);
    }

}
