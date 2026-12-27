package io.github.suppierk.shoostr;

import java.util.AbstractQueue;
import java.util.Collection;
import java.util.Iterator;
import java.util.Objects;
import java.util.Spliterator;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Experimental unbounded FIFO for evaluating Jetty worker handoffs. This queue rejects null
 * elements. Insertion never waits for space. Waiting consumers can be interrupted. A timed poll
 * uses a single timeout across retries. Iteration is weakly consistent and size is a linear-time
 * observation that can be approximate during concurrent changes.
 *
 * <p>Permits only ask blocked consumers to retry. Counting elements with permits could hide a
 * completed insertion if an earlier producer paused between linking and signalling. Waiters have no
 * priority over immediate polls. Wakeups are nonfair and require producers to finish signalling.
 * Bulk transfers can be partial if the destination throws.
 *
 * @param <E> non-null element type
 * @deprecated This experimental API is intended for removal. Use Jetty's default job queue or a
 *     supported JDK implementation such as {@link java.util.concurrent.LinkedTransferQueue}.
 */
@Deprecated(since = "2026.12.27.0", forRemoval = true)
@SuppressWarnings(
    "java:S1133") // The trial API deliberately warns consumers from its first release.
public final class ConcurrentLinkedBlockingQueue<E> extends AbstractQueue<E>
    implements BlockingQueue<E> {
  private static final long ONE_WAITER = 1L << Integer.SIZE;
  private static final long UNTIL_AVAILABLE = -1;

  private final ConcurrentLinkedQueue<E> elements;
  private final Semaphore notifications;
  // Upper half counts registered consumers. Lower half counts wakes from reservation through
  // acknowledgement, including any permits left behind when a consumer cancels.
  private final AtomicLong waits;

  /** Creates an empty queue. */
  public ConcurrentLinkedBlockingQueue() {
    this.elements = new ConcurrentLinkedQueue<>();
    this.notifications = new Semaphore(0);
    this.waits = new AtomicLong();
  }

  /** {@inheritDoc} */
  @Override
  public boolean offer(E element) {
    put(element);
    return true;
  }

  /** {@inheritDoc} */
  @Override
  public boolean offer(E element, long timeout, TimeUnit unit) {
    Objects.requireNonNull(unit);
    return offer(element);
  }

  /** {@inheritDoc} */
  @Override
  public void put(E element) {
    elements.add(element);
    signalWaiter();
  }

  /** {@inheritDoc} */
  @Override
  public int remainingCapacity() {
    return Integer.MAX_VALUE;
  }

  /** {@inheritDoc} */
  @Override
  public @Nullable E peek() {
    return elements.peek();
  }

  /** {@inheritDoc} */
  @Override
  public @Nullable E poll() {
    return elements.poll();
  }

  /** {@inheritDoc} */
  @Override
  public @Nullable E poll(long timeout, TimeUnit unit) throws InterruptedException {
    return awaitElement(Math.max(0L, unit.toNanos(timeout)));
  }

  /** {@inheritDoc} */
  @Override
  public E take() throws InterruptedException {
    return Objects.requireNonNull(awaitElement(UNTIL_AVAILABLE));
  }

  /** {@inheritDoc} */
  @Override
  public int drainTo(Collection<? super E> destination) {
    return drainTo(destination, Integer.MAX_VALUE);
  }

  /**
   * Transfers a FIFO prefix. If the destination throws, the element it rejected has already left
   * this queue.
   *
   * @param destination collection receiving the prefix
   * @param limit maximum elements to transfer
   * @return number of elements transferred
   * @throws IllegalArgumentException if the destination is this queue
   */
  @Override
  @SuppressWarnings("ReferenceEquality") // Only this instance is an invalid destination.
  public int drainTo(Collection<? super E> destination, int limit) {
    Objects.requireNonNull(destination);
    if (destination == this) {
      throw new IllegalArgumentException("Cannot drain a queue into itself");
    }

    int transferred = 0;
    while (transferred < limit) {
      final var element = poll();
      if (element == null) {
        break;
      }

      destination.add(element);
      transferred++;
    }

    return transferred;
  }

  /** {@inheritDoc} */
  @Override
  public Iterator<E> iterator() {
    return elements.iterator();
  }

  /** {@inheritDoc} */
  @Override
  public Spliterator<E> spliterator() {
    return elements.spliterator();
  }

  /** {@inheritDoc} */
  @Override
  public boolean isEmpty() {
    return elements.isEmpty();
  }

  /** {@inheritDoc} */
  @Override
  public boolean remove(@Nullable Object target) {
    return elements.remove(target);
  }

  /**
   * Traverses the queue. Concurrent changes can make the result approximate.
   *
   * @return the observed number of elements
   */
  @Override
  public int size() {
    return elements.size();
  }

  /**
   * Reserves at most one wake per registered consumer. Leftover notifications can temporarily
   * outnumber current waiters, but never exceed the peak number of waiters.
   */
  private void signalWaiter() {
    long state = waits.get();
    while ((int) state < (state >>> Integer.SIZE)) {
      if (waits.compareAndSet(state, state + 1)) {
        notifications.release();
        return;
      }

      state = waits.get();
    }
  }

  /**
   * Rechecks the FIFO after registration to close the gap between observing empty and sleeping.
   * Every acquired notification gets another poll, even if the deadline has just passed.
   *
   * @param budget nonnegative nanoseconds or the indefinite wait sentinel
   * @return the first available element or null on timeout
   * @throws InterruptedException if interrupted before or during a wait
   */
  private @Nullable E awaitElement(long budget) throws InterruptedException {
    if (Thread.interrupted()) {
      throw new InterruptedException();
    }

    final long start = budget == UNTIL_AVAILABLE ? 0 : System.nanoTime();
    while (true) {
      final var available = poll();
      if (available != null || budget == 0) {
        return available;
      }

      registerWaiter();
      boolean acquired = false;

      try {
        final var concurrent = poll();
        if (concurrent != null) {
          return concurrent;
        }

        acquired = awaitNotification(start, budget);
        if (!acquired) {
          return null;
        }
      } finally {
        waits.addAndGet(acquired ? -ONE_WAITER - 1 : -ONE_WAITER);
      }
    }
  }

  /**
   * Bounds both counters by the maximum permit count supported by the semaphore.
   *
   * @throws IllegalStateException if another registration would exceed the limit
   */
  private void registerWaiter() {
    long state = waits.get();
    while (true) {
      if ((state >>> Integer.SIZE) == Integer.MAX_VALUE) {
        throw new IllegalStateException("Too many waiting consumers");
      }

      if (waits.compareAndSet(state, state + ONE_WAITER)) {
        return;
      }

      state = waits.get();
    }
  }

  /**
   * Waits against the original timeout even when another consumer took the signalled element.
   *
   * @param start monotonic origin for a timed retrieval
   * @param budget total nanoseconds or the indefinite wait sentinel
   * @return whether a notification was consumed
   * @throws InterruptedException if interrupted while waiting
   */
  private boolean awaitNotification(long start, long budget) throws InterruptedException {
    if (budget == UNTIL_AVAILABLE) {
      notifications.acquire();
      return true;
    }

    final long remaining = budget - (System.nanoTime() - start);
    return remaining > 0 && notifications.tryAcquire(remaining, TimeUnit.NANOSECONDS);
  }
}
