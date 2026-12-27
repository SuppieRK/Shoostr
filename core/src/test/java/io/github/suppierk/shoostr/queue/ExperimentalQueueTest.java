package io.github.suppierk.shoostr.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.ConcurrentLinkedBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.junit.jupiter.api.Test;

class ExperimentalQueueTest {
  @Test
  @SuppressWarnings("removal")
  void externalCallersCanConstructTheQueueAndSeeItsPlannedRemoval() throws InterruptedException {
    final BlockingQueue<String> jobs = new ConcurrentLinkedBlockingQueue<>();
    assertTrue(jobs.getClass().getAnnotation(Deprecated.class).forRemoval());

    jobs.put("job");
    assertEquals("job", jobs.take());
  }
}
