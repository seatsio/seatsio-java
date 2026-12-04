package seatsio.util;

public final class IdempotencyKeyWindow {

    private final RetryClock clock;
    private final long start;

    IdempotencyKeyWindow(RetryClock clock, long start) {
        this.clock = clock;
        this.start = start;
    }

    static IdempotencyKeyWindow earliest(IdempotencyKeyWindow a, IdempotencyKeyWindow b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return b.start < a.start ? b : a;
    }

    public boolean isOpen() {
        return isOpenAfter(0);
    }

    boolean isOpenAfter(long delay) {
        return clock.millis() + delay - start <= UnirestWrapper.RETRY_WINDOW_MILLIS;
    }
}
