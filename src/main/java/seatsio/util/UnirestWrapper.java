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
            .concurrency(200, 200));

    // Only the retry loop below may resend a write, and a redirect on a write is an error, not something to follow.
    private static final UnirestInstance writes = new UnirestInstance(new Config()
            .socketTimeout(10000)
            .concurrency(200, 200)
            .automaticRetries(false)
            .followRedirects(false));

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final String IDEMPOTENCY_KEY_STATUS_HEADER = "Idempotency-Key-Status";
    private static final Set<HttpMethod> SAFE_METHODS = Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS, HttpMethod.TRACE);
    private static final long MAX_RETRY_AFTER_MILLIS = Duration.ofSeconds(30).toMillis();
    // Well inside the 10 minutes for which the server remembers an idempotency key
    private static final long RETRY_DEADLINE_MILLIS = Duration.ofMinutes(5).toMillis();

    private int maxRetries = 5;
    private final String secretKey;
    private final String workspaceKey;
    private final UUID idempotencyKey;
    private final RetryClock clock;

    public UnirestWrapper(String secretKey, String workspaceKey) {
        this(secretKey, workspaceKey, RetryClock.SYSTEM);
    }

    UnirestWrapper(String secretKey, String workspaceKey, RetryClock clock) {
        this(secretKey, workspaceKey, null, clock);
    }

    private UnirestWrapper(String secretKey, String workspaceKey, UUID idempotencyKey, RetryClock clock) {
        this.secretKey = secretKey;
        this.workspaceKey = workspaceKey;
        this.idempotencyKey = idempotencyKey;
        this.clock = clock;
    }

    /**
     * A wrapper that sends {@code idempotencyKey} with every write (any request other than {@code GET}, {@code HEAD},
     * {@code OPTIONS} or {@code TRACE}), with the same settings as this one.
     */
    public UnirestWrapper withIdempotencyKey(UUID idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.version() != 4 || idempotencyKey.variant() != 2) {
            throw new IllegalArgumentException("Idempotency key " + idempotencyKey + " is not a v4 UUID");
        }
        return new UnirestWrapper(secretKey, workspaceKey, idempotencyKey, clock).maxRetries(maxRetries);
    }

    public String stringResponse(HttpRequest request) {
        byte[] response = binaryResponse(request);
        return new String(response, UTF_8);
    }

    public byte[] binaryResponse(HttpRequest request) {
        if (isWrite(request)) {
            request.header(IDEMPOTENCY_KEY_HEADER, (idempotencyKey != null ? idempotencyKey : UUID.randomUUID()).toString());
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
        // Set by an attempt that may have run, and kept until a later attempt gets a definite answer
        boolean outcomeIsUnknown = false;
        for (int retryCount = 0; ; retryCount++) {
            AtomicReference<RawResponse> response = new AtomicReference<>();
            AtomicReference<byte[]> responseBody = new AtomicReference<>();
            Throwable failure = null;
            try {
                request.thenConsume(r -> {
                    response.set((RawResponse) r);
                    responseBody.set(response.get().getContentAsBytes());
                });
            } catch (UnirestException e) {
                failure = e.getCause() instanceof IOException ? e.getCause() : e;
            }
            if (failure == null && responseBody.get() == null) {
                // Unirest gives no body, rather than an exception, when the connection broke while reading it
                failure = new IOException("The response body could not be read in full");
            }
            if (failure != null) {
                outcomeIsUnknown = outcomeIsUnknown || !ConnectionFailures.neverSent(failure);
                if (!ConnectionFailures.isRetryable(failure) || !waitBeforeRetry(retryCount, 0, deadline)) {
                    throw new SeatsioException(failure, request, outcomeIsUnknown);
                }
            } else {
                outcomeIsUnknown = outcomeIsUnknownAfter(response.get(), responseBody.get(), outcomeIsUnknown);
                if (!isRetryable(response.get(), responseBody.get()) || !waitBeforeRetry(retryCount, retryAfterMillis(response.get()), deadline)) {
                    return processResponse(request, response.get(), responseBody.get(), outcomeIsUnknown);
                }
            }
        }
    }

    /**
     * A 429 says nothing about earlier attempts. Any other answer to a request with the same key is the outcome of the
     * write: unknown for a 5xx, a redirect or a key in use, known for the rest. An answer that ignored the key is not the
     * outcome of earlier attempts, which may have run as well.
     */
    private static boolean outcomeIsUnknownAfter(RawResponse response, byte[] responseBody, boolean outcomeWasUnknown) {
        int status = response.getStatus();
        if (status == 429) {
            return outcomeWasUnknown;
        }
        boolean unknown = status >= 500 || status < 400 || ErrorResponse.isIdempotencyKeyInUse(response, responseBody);
        return unknown || (outcomeWasUnknown && keyWasIgnored(response));
    }

    /**
     * A 5xx that ignored the key is not retried: the write may have run, and a retry would run it again.
     */
    private static boolean isRetryable(RawResponse response, byte[] responseBody) {
        return response.getStatus() == 429
                || (response.getStatus() >= 500 && !keyWasIgnored(response))
                || ErrorResponse.isIdempotencyKeyInUse(response, responseBody);
    }

    private static boolean keyWasIgnored(RawResponse response) {
        String status = response.getHeaders().getFirst(IDEMPOTENCY_KEY_STATUS_HEADER);
        return status != null && status.trim().equalsIgnoreCase("ignored");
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

    public static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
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
