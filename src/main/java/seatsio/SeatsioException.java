package seatsio;

import kong.unirest.HttpRequest;
import kong.unirest.RawResponse;
import seatsio.events.BestAvailableObjectsNotFoundException;
import seatsio.exceptions.RateLimitExceededException;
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
     * The {@code Idempotency-Key} sent with a write (any request other than {@code GET}, {@code HEAD}, {@code OPTIONS}
     * or {@code TRACE}), or {@code null} for other requests.
     */
    public UUID idempotencyKey;
    private boolean outcomeIsUnknown;

    public SeatsioException(String message) {
        super(message);
    }

    public SeatsioException(Throwable t, HttpRequest request) {
        this(t, request, false);
    }

    /**
     * @param outcomeIsUnknown whether a write may or may not have run; ignored for requests without an idempotency key
     */
    public SeatsioException(Throwable t, HttpRequest request, boolean outcomeIsUnknown) {
        super("Error while executing " + request.getHttpMethod() + " " + request.getUrl(), t);
        this.idempotencyKey = idempotencyKey(request);
        this.outcomeIsUnknown = idempotencyKey != null && outcomeIsUnknown;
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
        return from(request, response, responseBody, false);
    }

    /**
     * @param outcomeIsUnknown whether a write may or may not have run; ignored for requests without an idempotency key
     */
    public static SeatsioException from(HttpRequest request, RawResponse response, byte[] responseBody, boolean outcomeIsUnknown) {
        SeatsioException exception = create(request, response, responseBody);
        exception.idempotencyKey = idempotencyKey(request);
        exception.outcomeIsUnknown = exception.idempotencyKey != null && outcomeIsUnknown;
        return exception;
    }

    /**
     * {@code true} when this is a write (any request other than {@code GET}, {@code HEAD}, {@code OPTIONS} or
     * {@code TRACE}) that may or may not have been executed: an attempt's response was lost, or was a {@code 5xx}, a
     * redirect or {@code IDEMPOTENCY_KEY_IN_USE}, and no later attempt got a definite answer from a server that honoured
     * the key. Retrying it by hand with {@code client.withIdempotencyKey(e.idempotencyKey)} is safe.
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
