package seatsio.util;

import kong.unirest.RawResponse;

import java.util.Locale;

public enum IdempotencyKeyStatus {

    EXECUTED("executed", true),
    REPLAYED("replayed", true),
    IN_USE("in-use", true),
    REUSED("reused", true),
    IGNORED("ignored", false);

    public static final String KEY_HEADER = "Idempotency-Key";
    public static final String HEADER = "Idempotency-Key-Status";

    private final String headerValue;
    private final boolean keyHonored;

    IdempotencyKeyStatus(String headerValue, boolean keyHonored) {
        this.headerValue = headerValue;
        this.keyHonored = keyHonored;
    }

    public boolean keyHonored() {
        return keyHonored;
    }

    public static IdempotencyKeyStatus of(RawResponse response) {
        String value = response.getHeaders().getFirst(HEADER).trim().toLowerCase(Locale.ROOT);
        for (IdempotencyKeyStatus status : values()) {
            if (status.headerValue.equals(value)) {
                return status;
            }
        }
        return null;
    }
}
