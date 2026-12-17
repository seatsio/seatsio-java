package seatsio.util;

import java.util.ArrayList;
import java.util.List;

class FakeClock implements RetryClock {
    final List<Long> sleeps = new ArrayList<>();
    volatile long now;
    Runnable onSleep = () -> {};

    @Override
    public long millis() {
        return now;
    }

    @Override
    public void sleep(long millis) throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        sleeps.add(millis);
        onSleep.run();
        now += millis;
    }
}
