package seatsio.util;

/**
 * The time during which a retry with the idempotency key of a write can count on the server still remembering the key:
 * it starts with the first attempt of the write and lasts half the lifetime of a key on the server.
 */
public final class IdempotencyKeyWindow {

    private final RetryClock clock;
    private final long start;

    IdempotencyKeyWindow(RetryClock clock, long start) {
        this.clock = clock;
        this.start = start;
    }

    /**
     * True if a retry with the key started now is still within the window.
     */
    public boolean isOpen() {
        return isOpenAfter(0);
    }

    boolean isOpenAfter(long delay) {
        return clock.millis() + delay - start <= UnirestWrapper.RETRY_WINDOW_MILLIS;
    }
}
