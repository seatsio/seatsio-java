package seatsio;

import mockwebserver3.MockResponse;

public class MockResponses {

    public static MockResponse json(int code, String body) {
        return new MockResponse.Builder().code(code).setHeader("Content-Type", "application/json").body(body).build();
    }

    public static MockResponse serverError() {
        return json(500, "{\"errors\": [{\"code\": \"INTERNAL_ERROR\", \"message\": \"oops\"}]}");
    }

    public static MockResponse executedServerError() {
        return serverError().newBuilder().setHeader("Idempotency-Key-Status", "executed").build();
    }

    public static MockResponse keyInUse() {
        return json(409, "{\"errors\": [{\"code\": \"IDEMPOTENCY_KEY_IN_USE\", \"message\": \"in use\"}]}");
    }

    public static MockResponse rateLimited() {
        return json(429, "{\"errors\": [{\"code\": \"RATE_LIMIT_EXCEEDED\", \"message\": \"RATE_LIMIT_EXCEEDED\"}], \"requestId\": \"aRequestId\"}");
    }

    public static MockResponse withRetryAfter(MockResponse response, String retryAfter) {
        return response.newBuilder().setHeader("Retry-After", retryAfter).build();
    }
}
