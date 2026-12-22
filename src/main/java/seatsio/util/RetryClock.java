package seatsio.util;

interface RetryClock {

    RetryClock SYSTEM = new RetryClock() {
        @Override
        public void sleep(long millis) throws InterruptedException {
            Thread.sleep(millis);
        }
    };

    void sleep(long millis) throws InterruptedException;
}
