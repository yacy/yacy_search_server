package net.yacy.crawler.data;

import static net.yacy.search.SwitchboardConstants.CRAWLJOB_STATUS;
import static net.yacy.search.SwitchboardConstants.CRAWLJOB_SYNC;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

public class CrawlQueuesTest {

    @Test
    public void resumeFollowedByPauseDoesNotReleaseWorker() throws Exception {
        final Object[] status = {new Object(), Boolean.TRUE};
        final Object lock = status[CRAWLJOB_SYNC];
        final FutureTask<Boolean> permission = new FutureTask<>(() -> CrawlQueues.awaitUnpaused(status));
        final Thread worker = new Thread(permission, "crawl-pause-test");
        worker.start();
        try {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (worker.getState() != Thread.State.WAITING && worker.isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(Thread.State.WAITING, worker.getState());
            synchronized (lock) {
                status[CRAWLJOB_STATUS] = Boolean.FALSE;
                lock.notifyAll();
                // Pause again before the notified worker can acquire the lock.
                status[CRAWLJOB_STATUS] = Boolean.TRUE;
            }
            worker.join(200);
            assertFalse("a notification is not a resume", permission.isDone());
            synchronized (lock) {
                status[CRAWLJOB_STATUS] = Boolean.FALSE;
                lock.notifyAll();
            }
            assertTrue(permission.get(5, TimeUnit.SECONDS));
        } finally {
            worker.interrupt();
            worker.join(5000);
        }
    }

    @Test
    public void interruptedWaitDoesNotAllowWork() {
        final Object[] status = {new Object(), Boolean.TRUE};
        Thread.currentThread().interrupt();
        try {
            assertFalse(CrawlQueues.awaitUnpaused(status));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
