package seatsio;

import kong.unirest.HttpRequest;
import kong.unirest.RawResponse;
import seatsio.events.BestAvailableObjectsNotFoundException;
import seatsio.exceptions.RateLimitExceededException;
import seatsio.util.ErrorResponse;
import seatsio.util.IdempotencyKeyStatus;
import seatsio.util.IdempotencyKeyWindow;

import java.util.List;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;

public class SeatsioException extends RuntimeException {

    public List<ApiError> errors;
    public String requestId;
    public UUID idempotencyKey;
    public Boolean idempotencyKeyHonored;
    public boolean replayed;
    private boolean outcomeIsUnknown;
    private boolean safeToRetryWithSameKey;
    private IdempotencyKeyWindow idempotencyKeyWindow;
    private boolean windowBindsRetries;
    private long ignoredCountWhenThrown;

    public SeatsioException(String message) {
        super(message);
    }

    public SeatsioException(Throwable t, HttpRequest request) {
        this(t, request, true, false, null, false, 0);
    }

    private SeatsioException(Throwable t, HttpRequest request, boolean outcomeIsUnknown, boolean safeToRetryWithSameKey, IdempotencyKeyWindow idempotencyKeyWindow, boolean windowBindsRetries, long ignoredCountWhenThrown) {
        super("Error while executing " + request.getHttpMethod() + " " + request.getUrl(), t);
        this.idempotencyKey = idempotencyKey(request);
        this.outcomeIsUnknown = outcomeIsUnknown;
        this.safeToRetryWithSameKey = safeToRetryWithSameKey && idempotencyKey != null;
        this.idempotencyKeyWindow = idempotencyKeyWindow;
        this.windowBindsRetries = windowBindsRetries;
        this.ignoredCountWhenThrown = ignoredCountWhenThrown;
    }

    public static SeatsioException fromConnectionFailure(Throwable t, HttpRequest request, boolean outcomeIsUnknown, boolean safeToRetryWithSameKey, IdempotencyKeyWindow idempotencyKeyWindow, boolean windowBindsRetries, long ignoredCountWhenThrown) {
        return new SeatsioException(t, request, outcomeIsUnknown, safeToRetryWithSameKey, idempotencyKeyWindow, windowBindsRetries, ignoredCountWhenThrown);
    }

    protected SeatsioException(List<ApiError> errors, String requestId) {
        super(exceptionMessage(errors));
        this.errors = errors;
        this.requestId = requestId;
    }

    protected SeatsioException(String message, List<ApiError> errors, String requestId) {
        super(message);
        this.errors = errors;
        this.requestId = requestId;
    }

    private SeatsioException(HttpRequest request, RawResponse response, byte[] responseBody) {
        super(exceptionMessage(request, response, responseBody));
    }

    public static SeatsioException from(HttpRequest request, RawResponse response, byte[] responseBody, boolean routeHonorsKeys, boolean mayHaveRun, IdempotencyKeyWindow idempotencyKeyWindow, boolean windowBindsRetries, long ignoredCountWhenThrown) {
        SeatsioException exception = create(request, response, responseBody);
        IdempotencyKeyStatus status = IdempotencyKeyStatus.of(response);
        exception.idempotencyKey = idempotencyKey(request);
        exception.idempotencyKeyHonored = status == null ? null : status.keyHonored();
        exception.replayed = status == IdempotencyKeyStatus.REPLAYED;
        exception.outcomeIsUnknown = response.getStatus() >= 500
                || (response.getStatus() >= 300 && response.getStatus() < 400)
                || ErrorResponse.isIdempotencyKeyInUse(response, responseBody)
                || (mayHaveRun && !answeredThisAttempt(status));
        boolean keyHonored = status == null ? routeHonorsKeys : status.keyHonored();
        boolean rejectedBeforeRunning = response.getStatus() == 429 && !exception.outcomeIsUnknown;
        exception.safeToRetryWithSameKey = exception.idempotencyKey != null
                && !exception.replayed
                && (rejectedBeforeRunning || (exception.outcomeIsUnknown && keyHonored));
        exception.idempotencyKeyWindow = idempotencyKeyWindow;
        exception.windowBindsRetries = windowBindsRetries;
        exception.ignoredCountWhenThrown = ignoredCountWhenThrown;
        return exception;
    }

    private static boolean answeredThisAttempt(IdempotencyKeyStatus status) {
        return status == IdempotencyKeyStatus.REPLAYED || status == IdempotencyKeyStatus.EXECUTED || status == IdempotencyKeyStatus.REUSED;
    }

    public static SeatsioException idempotencyKeyMayHaveExpired(UUID idempotencyKey) {
        SeatsioException exception = new SeatsioException("The server may have forgotten idempotency key " + idempotencyKey + ", so a retry with it could execute the request twice");
        exception.idempotencyKey = idempotencyKey;
        exception.outcomeIsUnknown = true;
        return exception;
    }

    public static SeatsioException idempotencyKeyIsNotTrusted(UUID idempotencyKey, long ignoredCountWhenThrown) {
        SeatsioException exception = new SeatsioException("An earlier request with idempotency key " + idempotencyKey + " may have been executed, and the server has not confirmed that it honors idempotency keys for this request, so sending it again could execute it twice");
        exception.idempotencyKey = idempotencyKey;
        exception.outcomeIsUnknown = true;
        exception.ignoredCountWhenThrown = ignoredCountWhenThrown;
        return exception;
    }

    public static SeatsioException idempotencyKeyIsNoLongerTrusted(UUID idempotencyKey, long ignoredCountWhenThrown) {
        SeatsioException exception = new SeatsioException("The server has since reported that it ignores idempotency keys, so a retry with key " + idempotencyKey + " could execute the request twice");
        exception.idempotencyKey = idempotencyKey;
        exception.outcomeIsUnknown = true;
        exception.ignoredCountWhenThrown = ignoredCountWhenThrown;
        return exception;
    }

    /**
     * How many {@code ignored} idempotency key statuses the client had seen when this exception was thrown. A client
     * made with {@code withIdempotencyKey(e)} refuses to send once it has seen more.
     */
    public long ignoredCountWhenThrown() {
        return ignoredCountWhenThrown;
    }

    public boolean outcomeIsUnknown() {
        return outcomeIsUnknown;
    }

    public boolean isSafeToRetryWithSameKey() {
        return safeToRetryWithSameKey && (inheritedIdempotencyKeyWindow() == null || inheritedIdempotencyKeyWindow().isOpen());
    }

    public IdempotencyKeyWindow idempotencyKeyWindow() {
        return outcomeIsUnknown ? idempotencyKeyWindow : null;
    }

    /**
     * The window a client made with {@code withIdempotencyKey(e)} must keep to. It is wider than
     * {@link #idempotencyKeyWindow()}: a request with a known outcome can still be bound by the window of an earlier
     * write with the same key.
     */
    public IdempotencyKeyWindow inheritedIdempotencyKeyWindow() {
        return outcomeIsUnknown || windowBindsRetries ? idempotencyKeyWindow : null;
    }

    private static UUID idempotencyKey(HttpRequest request) {
        String key = request.getHeaders().getFirst(IdempotencyKeyStatus.KEY_HEADER);
        return key.isEmpty() ? null : UUID.fromString(key);
    }

    private static SeatsioException create(HttpRequest request, RawResponse response, byte[] responseBody) {
        boolean rateLimited = response.getStatus() == 429;
        ErrorResponse errorResponse = ErrorResponse.parseIfAny(response, responseBody);
        if (errorResponse == null) {
            String message = exceptionMessage(request, response, responseBody);
            return rateLimited ? new RateLimitExceededException(message) : new SeatsioException(request, response, responseBody);
        }
        if (!errorResponse.hasErrorCode()) {
            String message = exceptionMessage(request, response, responseBody);
            return rateLimited
                    ? new RateLimitExceededException(message, errorResponse.errors, errorResponse.requestId)
                    : new SeatsioException(message, errorResponse.errors, errorResponse.requestId);
        }
        if (rateLimited) {
            return new RateLimitExceededException(errorResponse.errors, errorResponse.requestId);
        }
        if (isBestAvailableObjectsNotFound(errorResponse)) {
            return new BestAvailableObjectsNotFoundException(errorResponse.errors, errorResponse.requestId);
        }
        return new SeatsioException(errorResponse.errors, errorResponse.requestId);
    }

    private static boolean isBestAvailableObjectsNotFound(ErrorResponse errorResponse) {
        return errorResponse.errors.stream().anyMatch(e -> "BEST_AVAILABLE_OBJECTS_NOT_FOUND".equals(e.getCode()));
    }

    private static String exceptionMessage(List<ApiError> errors) {
        return errors.stream().map(ApiError::getMessage).collect(joining(", "));
    }

    private static String exceptionMessage(HttpRequest request, RawResponse response, byte[] responseBody) {
        return request.getHttpMethod() + " " + request.getUrl() + " resulted in a " + response.getStatus() + " " + response.getStatusText() + " response. Body: " + new String(responseBody, UTF_8);
    }
}
