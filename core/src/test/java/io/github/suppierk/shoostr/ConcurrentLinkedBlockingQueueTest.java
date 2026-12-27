package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Spliterator;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
@SuppressWarnings("removal") // This suite exercises the experimental queue directly.
class ConcurrentLinkedBlockingQueueTest {
  @Test
  void takeWakesForAnInsertionAndLeavesLaterWorkAvailable() throws Exception {
    final BlockingQueue<String> queue = new ConcurrentLinkedBlockingQueue<>();
    final var request = new FutureTask<>(queue::take);
    final var worker = Thread.ofPlatform().daemon().start(request);

    try {
      await().until(() -> worker.getState() == Thread.State.WAITING);
      queue.addAll(List.of("first", "second"));

      assertEquals("first", request.get(3, TimeUnit.SECONDS));
      assertEquals("second", queue.take());
    } finally {
      worker.interrupt();
      worker.join(3000);
    }
  }

  @Test
  void timedPollChecksForWorkEvenWhenTheBudgetIsExhausted() throws InterruptedException {
    final var queue = new ConcurrentLinkedBlockingQueue<String>();
    queue.put("first");
    assertThrows(NullPointerException.class, () -> queue.poll(0, null));
    assertEquals("first", queue.poll(-1, TimeUnit.SECONDS));
    assertNull(queue.poll(0, TimeUnit.SECONDS));
    assertNull(queue.poll(Long.MIN_VALUE, TimeUnit.DAYS));

    final long start = System.nanoTime();
    assertNull(queue.poll(20, TimeUnit.MILLISECONDS));
    assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(20));
  }

  @Test
  void drainingValidatesBeforeRemovingAndTransfersOnlyTheRequestedPrefix() {
    final var queue = new ConcurrentLinkedBlockingQueue<Integer>();
    queue.addAll(List.of(1, 2, 3));
    final var destination = new ArrayList<Integer>();
    assertThrows(NullPointerException.class, () -> queue.drainTo(null, 0));
    assertThrows(IllegalArgumentException.class, () -> queue.drainTo(queue));
    assertEquals(0, queue.drainTo(destination, -1));
    assertEquals(0, queue.drainTo(destination, 0));

    assertEquals(2, queue.drainTo(destination, 2));
    assertEquals(List.of(1, 2), destination);
    assertEquals(3, queue.peek());
    assertEquals(1, queue.drainTo(destination));
    assertEquals(List.of(1, 2, 3), destination);
    assertEquals(0, queue.drainTo(destination));
  }

  @Test
  void failedTransferPreservesTheUntouchedSuffix() {
    final var queue = new ConcurrentLinkedBlockingQueue<Integer>();
    queue.addAll(List.of(1, 2, 3));
    final var destination = new ArrayBlockingQueue<Integer>(1);

    assertThrows(IllegalStateException.class, () -> queue.drainTo(destination));

    assertEquals(1, destination.remove());
    assertEquals(3, queue.remove());
    assertTrue(queue.isEmpty());
  }

  @Test
  void unboundedInsertionSupportsAllFormsAndRejectsNulls() throws InterruptedException {
    final BlockingQueue<String> queue = new ConcurrentLinkedBlockingQueue<>();
    queue.put("first");
    assertTrue(queue.offer("second", -1, TimeUnit.SECONDS));
    assertEquals(Integer.MAX_VALUE, queue.remainingCapacity());

    assertThrows(NullPointerException.class, () -> queue.add(null));
    assertThrows(NullPointerException.class, () -> queue.put(null));
    assertThrows(NullPointerException.class, () -> queue.offer(null, 0, TimeUnit.SECONDS));
    assertThrows(NullPointerException.class, () -> queue.offer("third", 1, null));
    assertArrayEquals(new String[] {"first", "second"}, queue.toArray(String[]::new));
  }

  @Test
  void collectionViewsReflectRemovalOfOnlyTheSelectedOccurrences() {
    final var queue = new ConcurrentLinkedBlockingQueue<String>();
    assertTrue(queue.isEmpty());
    assertThrows(NoSuchElementException.class, queue::element);
    assertThrows(NoSuchElementException.class, queue::remove);
    assertFalse(queue.addAll(List.of()));
    queue.addAll(List.of("a", "b", "a", "c", "d", "e", "f"));

    assertTrue(queue.containsAll(List.of("a", "e")));
    assertTrue(
        queue.spliterator().hasCharacteristics(Spliterator.ORDERED | Spliterator.CONCURRENT));
    assertTrue(queue.remove("a"));
    assertFalse(queue.remove("missing"));
    final var iterator = queue.iterator();
    assertEquals("b", iterator.next());
    iterator.remove();
    assertThrows(IllegalStateException.class, iterator::remove);
    assertTrue(queue.removeIf("c"::equals));
    assertTrue(queue.removeAll(List.of("d")));
    assertTrue(queue.retainAll(List.of("e", "a")));
    assertArrayEquals(new Object[] {"a", "e"}, queue.toArray());
    assertEquals(List.of("a", "e"), queue.stream().toList());

    queue.clear();
    assertTrue(queue.isEmpty());
    assertFalse(queue.contains("a"));
    assertNull(queue.peek());
    assertEquals(0, queue.size());
  }

  @Test
  void duplicateElementsRemainInSubmissionOrderAcrossBulkAndSingleInsertion() {
    final BlockingQueue<String> queue = new ConcurrentLinkedBlockingQueue<>();

    assertTrue(queue.offer("first"));
    assertTrue(queue.addAll(List.of("second", "first")));

    assertEquals("first", queue.peek());
    assertEquals("first", queue.poll());
    assertEquals("second", queue.remove());
    assertEquals("first", queue.element());
    assertEquals(1, queue.size());
    assertEquals("first", queue.poll());
    assertNull(queue.poll());
  }
}
