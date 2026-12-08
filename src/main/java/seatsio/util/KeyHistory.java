package seatsio.util;

import java.util.ArrayList;
import java.util.List;

/**
 * The writes made with one chosen idempotency key. The server times a key from the first request that reached it,
 * so every write with that key is bounded by the earliest window among those writes. A write that is still in
 * flight counts even before it is known to have reached the server: it may have, and its window starts when it was
 * sent. Once it finishes without having reached the server, it stops counting.
 * <p>
 * It also keeps the number of {@code ignored} statuses the client had seen when the first finished write with this
 * key that may have executed was sent. Once the client has seen more, the server may have ignored the key for that
 * write, and sending the key again could execute the operation twice. Writes still in flight are handled when they
 * overlap a later write instead (see {@link #othersMayHaveRun}).
 */
final class KeyHistory {

    private IdempotencyKeyWindow recorded;
    private Long ignoredCountBeforeExecution;
    private final List<Flight> inFlight = new ArrayList<>();

    KeyHistory(IdempotencyKeyWindow recorded) {
        this.recorded = recorded;
    }

    /**
     * Bounds every write with this key by {@code window} too, e.g. that of the exception a client was made from. A
     * non-null {@code ignoredCount} says that a write with this key may have executed when the client had seen that
     * many {@code ignored} statuses.
     */
    synchronized void inherit(IdempotencyKeyWindow window, Long ignoredCount) {
        recorded = IdempotencyKeyWindow.earliest(recorded, window);
        ignoredCountBeforeExecution = min(ignoredCountBeforeExecution, ignoredCount);
    }

    synchronized Flight begin(IdempotencyKeyWindow window, long ignoredCountAtStart) {
        Flight flight = new Flight(window, earliest(null), ignoredCountAtStart);
        inFlight.add(flight);
        return flight;
    }

    synchronized void reached(Flight flight) {
        flight.reached = true;
    }

    /** The write reached the server, and the server may have executed it (any answer but a {@code 429}). */
    synchronized void mayHaveExecuted(Flight flight) {
        flight.reached = true;
        flight.mayHaveExecuted = true;
    }

    synchronized void finish(Flight flight) {
        inFlight.remove(flight);
        if (flight.reached) {
            recorded = IdempotencyKeyWindow.earliest(recorded, flight.window);
        }
        if (flight.mayHaveExecuted) {
            ignoredCountBeforeExecution = min(ignoredCountBeforeExecution, flight.ignoredCountAtStart);
        }
    }

    /** Whether another write with this key, besides the active {@code flight}, may have reached the server. */
    synchronized boolean othersMayHaveRun(Flight flight) {
        return recorded != null || inFlight.stream().anyMatch(other -> other != flight);
    }

    /**
     * The lowest {@code ignored} count at the start of a finished write with this key that may have executed, or
     * {@code null} if none may have.
     */
    synchronized Long ignoredCountBeforeEarlierExecution() {
        return ignoredCountBeforeExecution;
    }

    synchronized IdempotencyKeyWindow earliest(IdempotencyKeyWindow own) {
        IdempotencyKeyWindow earliest = IdempotencyKeyWindow.earliest(own, recorded);
        for (Flight flight : inFlight) {
            earliest = IdempotencyKeyWindow.earliest(earliest, flight.window);
        }
        return earliest;
    }

    private static Long min(Long a, Long b) {
        return a == null ? b : b == null ? a : Long.valueOf(Math.min(a, b));
    }

    static final class Flight {
        private final IdempotencyKeyWindow window;
        private final long ignoredCountAtStart;
        private boolean reached;
        private boolean mayHaveExecuted;
        final IdempotencyKeyWindow earlier;

        private Flight(IdempotencyKeyWindow window, IdempotencyKeyWindow earlier, long ignoredCountAtStart) {
            this.window = window;
            this.earlier = earlier;
            this.ignoredCountAtStart = ignoredCountAtStart;
        }
    }
}
