package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
@SuppressWarnings("removal") // This suite exercises the experimental queue directly.
class ConcurrentLinkedBlockingQueueConcurrencyTest {
  @Test
  void preexistingInterruptLeavesAnAvailableElementUntouched() throws InterruptedException {
    final BlockingQueue<Integer> queue = new ConcurrentLinkedBlockingQueue<>();
    queue.put(1);
    Thread.currentThread().interrupt();
    assertThrows(InterruptedException.class, queue::take);

    Thread.currentThread().interrupt();
    assertThrows(InterruptedException.class, () -> queue.poll(0, TimeUnit.NANOSECONDS));
    assertEquals(1, queue.take());
  }

  @Test
  void interruptingOneOfTwoWaitersLeavesTheOtherAbleToReceiveWork() throws Exception {
    final BlockingQueue<Integer> queue = new ConcurrentLinkedBlockingQueue<>();
    final var cancelled =
        new FutureTask<>(() -> assertThrows(InterruptedException.class, queue::take));
    final var receiver = new FutureTask<>(() -> queue.poll(10, TimeUnit.SECONDS));
    final var first = Thread.ofPlatform().daemon().unstarted(cancelled);
    final var second = Thread.ofPlatform().daemon().unstarted(receiver);

    try {
      first.start();
      second.start();
      await().until(() -> first.getState() == Thread.State.WAITING);
      await().until(() -> second.getState() == Thread.State.TIMED_WAITING);
      first.interrupt();
      cancelled.get(3, TimeUnit.SECONDS);

      queue.put(42);
      assertEquals(42, receiver.get(3, TimeUnit.SECONDS));
      assertNull(queue.poll());
    } finally {
      first.interrupt();
      second.interrupt();
      first.join(3000);
      second.join(3000);
    }
  }

  @Test
  void interruptRacingPublicationLeavesEachJobWithOneOwner() throws Exception {
    final BlockingQueue<Integer> queue = new ConcurrentLinkedBlockingQueue<>();
    for (int value = 1; value <= 100; value++) {
      final var started = new CountDownLatch(1);
      final var result = new FutureTask<>(() -> takeOrCancel(queue, started));
      final var consumer = Thread.ofVirtual().start(result);

      try {
        assertTrue(started.await(3, TimeUnit.SECONDS));
        queue.offer(value);
        consumer.interrupt();

        final var received = result.get(3, TimeUnit.SECONDS);
        assertEquals(value, received == null ? queue.poll() : received);
        assertNull(queue.poll());
      } finally {
        consumer.interrupt();
        consumer.join(3000);
      }
    }

    queue.put(101);
    assertEquals(101, queue.poll(1, TimeUnit.SECONDS));
  }

  private static Integer takeOrCancel(BlockingQueue<Integer> queue, CountDownLatch started) {
    started.countDown();

    try {
      return queue.take();
    } catch (InterruptedException cancelled) {
      Thread.currentThread().interrupt();
      return null;
    }
  }

  @Test
  void earlierInsertionCannotHideCompletedWorkFromTheNextPoll() throws Exception {
    final BlockingQueue<String> queue = new ConcurrentLinkedBlockingQueue<>();
    for (int attempt = 0; attempt < 200; attempt++) {
      final var other = Thread.ofVirtual().start(() -> queue.add("other"));
      queue.add("mine");
      final var first = queue.poll();
      final var second = queue.poll();
      assertTrue(other.join(Duration.ofSeconds(3)));

      if ("other".equals(first)) {
        assertEquals("mine", second);
      } else {
        assertEquals("mine", first);
        assertEquals("other", second == null ? queue.poll() : second);
      }

      assertNull(queue.poll());
    }
  }

  @Test
  void immediateAndTimedConsumersCannotLoseOrDuplicatePublishedWork() throws Exception {
    final BlockingQueue<int[]> queue = new ConcurrentLinkedBlockingQueue<>();
    final var start = new CountDownLatch(1);
    final var producers = new ArrayList<Future<Void>>();
    final var consumers = new ArrayList<Future<List<Integer>>>();
    final var workers = Executors.newFixedThreadPool(8);

    try {
      for (int i = 0; i < 4; i++) {
        final int offset = i * 1000;
        producers.add(workers.submit(() -> publish(queue, start, offset)));
        consumers.add(workers.submit(() -> consume(queue, start)));
      }
      start.countDown();

      final var seen = new HashSet<Integer>();
      for (final var producer : producers) {
        producer.get(5, TimeUnit.SECONDS);
      }
      for (final var consumer : consumers) {
        for (final int value : consumer.get(5, TimeUnit.SECONDS)) {
          assertTrue(value > 0 && value <= 4000);
          assertTrue(seen.add(value));
        }
      }

      assertEquals(4000, seen.size());
      assertTrue(queue.isEmpty());
      assertNull(queue.poll(1, TimeUnit.MILLISECONDS));
    } finally {
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  private static Void publish(BlockingQueue<int[]> queue, CountDownLatch start, int offset)
      throws InterruptedException {
    start.await();
    for (int i = 1; i <= 1000; i++) {
      final int[] payload = new int[1];
      payload[0] = offset + i;
      queue.put(payload);
    }
    return null;
  }

  private static List<Integer> consume(BlockingQueue<int[]> queue, CountDownLatch start)
      throws InterruptedException {
    start.await();
    final var values = new ArrayList<Integer>();
    for (int i = 0; i < 1000; i++) {
      final var immediate = queue.poll();
      final var item = immediate == null ? queue.poll(3, TimeUnit.SECONDS) : immediate;
      assertNotNull(item);
      values.add(item[0]);
    }
    return values;
  }
}
