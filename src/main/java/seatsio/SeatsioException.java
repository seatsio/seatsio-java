package seatsio;

import kong.unirest.HttpRequest;
import kong.unirest.RawResponse;
import seatsio.events.BestAvailableObjectsNotFoundException;
import seatsio.exceptions.RateLimitExceededException;
import seatsio.util.ErrorResponse;

import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;

public class SeatsioException extends RuntimeException {

    public List<ApiError> errors;
    public String requestId;

    public SeatsioException(String message) {
        super(message);
    }

    public SeatsioException(Throwable t, HttpRequest request) {
        super("Error while executing " + request.getHttpMethod() + " " + request.getUrl(), t);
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
