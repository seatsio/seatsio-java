package seatsio;

import kong.unirest.HttpRequest;
import kong.unirest.RawResponse;
import seatsio.events.BestAvailableObjectsNotFoundException;
import seatsio.exceptions.RateLimitExceededException;
import seatsio.util.ConnectionFailures;
import seatsio.util.ErrorResponse;
import seatsio.util.UnirestWrapper;

import java.util.List;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;

public class SeatsioException extends RuntimeException {

    public List<ApiError> errors;
    public String requestId;
    /**
     * The {@code Idempotency-Key} sent with a {@code POST} or {@code DELETE}, or {@code null} for other requests.
     */
    public UUID idempotencyKey;
    private boolean outcomeIsUnknown;

    public SeatsioException(String message) {
        super(message);
    }

    public SeatsioException(Throwable t, HttpRequest request) {
        super("Error while executing " + request.getHttpMethod() + " " + request.getUrl(), t);
        this.idempotencyKey = idempotencyKey(request);
        this.outcomeIsUnknown = idempotencyKey != null && !ConnectionFailures.neverSent(t);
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

    public static SeatsioException from(HttpRequest request, RawResponse response, byte[] responseBody) {
        SeatsioException exception = create(request, response, responseBody);
        exception.idempotencyKey = idempotencyKey(request);
        exception.outcomeIsUnknown = exception.idempotencyKey != null
                && (response.getStatus() >= 500 || response.getStatus() < 400 || ErrorResponse.isIdempotencyKeyInUse(response, responseBody));
        return exception;
    }

    /**
     * {@code true} when this is a {@code POST} or {@code DELETE} that may or may not have been executed. Retrying it
     * by hand with {@code client.withIdempotencyKey(e.idempotencyKey)} is safe.
     */
    public boolean outcomeIsUnknown() {
        return outcomeIsUnknown;
    }

    private static UUID idempotencyKey(HttpRequest request) {
        String key = request.getHeaders().getFirst(UnirestWrapper.IDEMPOTENCY_KEY_HEADER);
        return key.isEmpty() ? null : UUID.fromString(key);
    }

    private static SeatsioException create(HttpRequest request, RawResponse response, byte[] responseBody) {
        boolean rateLimited = response.getStatus() == 429;
        ErrorResponse errorResponse = ErrorResponse.parseIfAny(response, responseBody);
        if (errorResponse == null) {
            String message = exceptionMessage(request, response, responseBody);
            return rateLimited ? new RateLimitExceededException(message) : new SeatsioException(message);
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
