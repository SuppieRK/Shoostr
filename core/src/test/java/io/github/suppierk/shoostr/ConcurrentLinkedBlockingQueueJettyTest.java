package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Closeable;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
@SuppressWarnings("removal") // This suite exercises the experimental queue directly.
class ConcurrentLinkedBlockingQueueJettyTest {
  @ParameterizedTest
  @ValueSource(ints = {0, 30000})
  void idleWorkerRunsQueuedJobsAndStopsWithoutFurtherSubmissions(int idleTimeout) throws Exception {
    final var jobs = new ConcurrentLinkedBlockingQueue<Runnable>();
    final var pool = new QueuedThreadPool(1, 1, idleTimeout, jobs);
    pool.setReservedThreads(0);
    pool.setDetailedDump(true);

    final var release = new CountDownLatch(1);
    final Thread worker;

    try {
      pool.start();
      final var initial = new FutureTask<>(Thread::currentThread);
      pool.execute(initial);
      worker = initial.get(3, TimeUnit.SECONDS);
      final var idle = idleTimeout == 0 ? Thread.State.WAITING : Thread.State.TIMED_WAITING;
      await().until(() -> worker.getState() == idle);

      final var entered = new CountDownLatch(1);
      pool.execute(() -> hold(entered, release));
      assertTrue(entered.await(3, TimeUnit.SECONDS));

      final var queued = new FutureTask<>(Thread::currentThread);
      pool.execute(queued);
      assertTrue(pool.dump().contains("jobs size=1"));
      assertTrue(jobs.contains(queued));
      release.countDown();

      assertEquals(worker, queued.get(3, TimeUnit.SECONDS));
      await().until(() -> worker.getState() == idle);
    } finally {
      release.countDown();
      pool.stop();
    }

    assertTrue(worker.join(Duration.ofSeconds(3)));
    assertTrue(jobs.isEmpty());
    final var rejected = new PendingJob();
    assertThrows(RejectedExecutionException.class, () -> pool.execute(rejected));
  }

  @Test
  void stoppingInterruptsTheBusyWorkerAndClosesPendingJobsExactlyOnce() throws Exception {
    final var jobs = new ConcurrentLinkedBlockingQueue<Runnable>();
    final var pool = new QueuedThreadPool(1, 1, jobs);
    pool.setReservedThreads(0);
    pool.setStopTimeout(1000);

    final var interrupted = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var pending = new PendingJob();
    final var worker = new FutureTask<>(Thread::currentThread);

    try {
      pool.start();
      pool.execute(worker);
      final var entered = new CountDownLatch(1);
      pool.execute(() -> {
        hold(entered, release);
        if (Thread.currentThread().isInterrupted()) {
          interrupted.countDown();
        }
      });
      assertTrue(entered.await(3, TimeUnit.SECONDS));
      pool.execute(pending);

      pool.stop();

      assertTrue(interrupted.await(3, TimeUnit.SECONDS));
      assertTrue(worker.get(3, TimeUnit.SECONDS).join(Duration.ofSeconds(3)));
      assertEquals(0, pending.executions.get());
      assertEquals(1, pending.closures.get());
      assertTrue(jobs.isEmpty());
    } finally {
      release.countDown();
      pool.stop();
    }
  }

  private static void hold(CountDownLatch entered, CountDownLatch release) {
    entered.countDown();

    try {
      release.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static final class PendingJob implements Runnable, Closeable {
    private final AtomicInteger executions;
    private final AtomicInteger closures;

    private PendingJob() {
      this.executions = new AtomicInteger();
      this.closures = new AtomicInteger();
    }

    @Override
    public void run() {
      executions.incrementAndGet();
    }

    @Override
    public void close() {
      closures.incrementAndGet();
    }
  }
}
