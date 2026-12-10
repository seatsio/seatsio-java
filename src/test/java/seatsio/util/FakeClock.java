package seatsio.util;

import java.util.ArrayList;
import java.util.List;

class FakeClock implements RetryClock {
    final List<Long> sleeps = new ArrayList<>();
    long now;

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
        now += millis;
    }
}
