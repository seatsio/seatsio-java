package seatsio.util;

import java.util.ArrayList;
import java.util.List;

/**
 * The writes made with one chosen idempotency key. The server times a key from the first request that reached it,
 * so every write with that key is bounded by the earliest window among those writes. A write that is still in
 * flight counts even before it is known to have reached the server: it may have, and its window starts when it was
 * sent. Once it finishes without having reached the server, it stops counting.
 */
final class KeyHistory {

    private IdempotencyKeyWindow recorded;
    private final List<Flight> inFlight = new ArrayList<>();

    KeyHistory(IdempotencyKeyWindow recorded) {
        this.recorded = recorded;
    }

    /** Bounds every write with this key by {@code window} too, e.g. that of the exception a client was made from. */
    synchronized void inherit(IdempotencyKeyWindow window) {
        recorded = IdempotencyKeyWindow.earliest(recorded, window);
    }

    synchronized Flight begin(IdempotencyKeyWindow window) {
        Flight flight = new Flight(window, earliest(null));
        inFlight.add(flight);
        return flight;
    }

    synchronized void reached(Flight flight) {
        flight.reached = true;
    }

    synchronized void finish(Flight flight) {
        inFlight.remove(flight);
        if (flight.reached) {
            recorded = IdempotencyKeyWindow.earliest(recorded, flight.window);
        }
    }

    /** Whether another write with this key, besides the active {@code flight}, may have reached the server. */
    synchronized boolean othersMayHaveRun(Flight flight) {
        return recorded != null || inFlight.stream().anyMatch(other -> other != flight);
    }

    synchronized IdempotencyKeyWindow earliest(IdempotencyKeyWindow own) {
        IdempotencyKeyWindow earliest = IdempotencyKeyWindow.earliest(own, recorded);
        for (Flight flight : inFlight) {
            earliest = IdempotencyKeyWindow.earliest(earliest, flight.window);
        }
        return earliest;
    }

    static final class Flight {
        private final IdempotencyKeyWindow window;
        private boolean reached;
        final IdempotencyKeyWindow earlier;

        private Flight(IdempotencyKeyWindow window, IdempotencyKeyWindow earlier) {
            this.window = window;
            this.earlier = earlier;
        }
    }
}
