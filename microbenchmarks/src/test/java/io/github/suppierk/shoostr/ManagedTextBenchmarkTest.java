package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import org.eclipse.jetty.websocket.api.Callback;
import org.junit.jupiter.api.Test;

class ManagedTextBenchmarkTest {
  @Test
  void deliversEachTextOnceAndCompletesEachSendBeforeReturning() throws Exception {
    var benchmark = new ManagedTextBenchmark();
    benchmark.open();

    try {
      assertEquals(1, benchmark.receive());
      Callback first = benchmark.send();
      assertEquals(2, benchmark.receive());
      assertNotSame(first, benchmark.send());
    } finally {
      benchmark.close();
    }
  }
}
