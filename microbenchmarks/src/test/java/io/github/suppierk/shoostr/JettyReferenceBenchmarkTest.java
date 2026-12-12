package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.handler.ResourceHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.runner.IterationType;
import org.openjdk.jmh.runner.options.TimeValue;

class JettyReferenceBenchmarkTest {
  static Stream<String> scenarios() throws Exception {
    var field = JettyReferenceBenchmark.class.getField("scenario");
    var cases = field.getAnnotation(Param.class).value();
    assertEquals(14, Stream.of(cases).distinct().count());
    return Stream.of(cases);
  }

  @ParameterizedTest
  @MethodSource("scenarios")
  void replaysSeparateWarmupAndMeasurementCorporaAndRejectsStaleBodies(String scenario)
      throws Exception {
    var benchmark = new JettyReferenceBenchmark();
    benchmark.scenario = scenario;
    benchmark.seed = 70625;
    var workload = scenario.split("-")[0];
    var examples = ReferenceExchange.corpus(workload, benchmark.seed);
    benchmark.setup();

    try {
      benchmark.iteration(params(IterationType.WARMUP));
      for (int i = 0; i < 3; i++) {
        examples[i % Math.min(2, examples.length)].verify(benchmark.exchange());
      }

      benchmark.iteration(params(IterationType.MEASUREMENT));
      for (int i = 0; i < 5; i++) {
        var wire = benchmark.exchange();
        if (examples.length > 1) {
          assertThrows(IllegalStateException.class, () -> examples[0].verify(wire.duplicate()));
        }

        examples[examples.length == 1 ? 0 : 2 + i % 4].verify(wire);
      }
    } finally {
      benchmark.close();
    }
  }

  private static IterationParams params(IterationType type) {
    return new IterationParams(type, 1, TimeValue.seconds(1), 1);
  }

  @Test
  void rejectsMissingTimedResponses() {
    assertThrows(IllegalStateException.class, () -> JettyReferenceBenchmark.requireSuccess(null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"HTTP/1.1", "HTTP/1.1 500 Server Error", "HTTP/1.1 2000 Invalid"})
  void rejectsShortOrUnsuccessfulTimedResponses(String status) {
    var wire = ByteBuffer.wrap(status.getBytes(StandardCharsets.US_ASCII));
    assertThrows(IllegalStateException.class, () -> JettyReferenceBenchmark.requireSuccess(wire));
  }

  @Test
  void rejectsSchedulingControlsForBodyWorkloads() {
    var benchmark = new JettyReferenceBenchmark();
    benchmark.scenario = "receipt-nonblocking";
    assertThrows(IllegalArgumentException.class, benchmark::setup);
  }

  @ParameterizedTest
  @ValueSource(strings = {"smallFile-jetty", "largeFile-shoostr"})
  void stopsServerAndRemovesStaticRootWhenVerificationFails(String scenario) {
    var benchmark = new FailedVerification();
    benchmark.scenario = scenario;
    assertSame(benchmark.failure, assertThrows(IllegalStateException.class, benchmark::setup));
    assertTrue(benchmark.local.getServer().isStopped());
    assertFalse(Files.exists(benchmark.directory));
  }

  private static final class FailedVerification extends JettyReferenceBenchmark {
    private final IllegalStateException failure;
    private LocalConnector local;
    private Path directory;

    private FailedVerification() {
      this.failure = new IllegalStateException("verification failed");
    }

    @Override
    void verifyResponses(LocalConnector local, Path directory) throws Exception {
      this.local = local;
      this.directory = directory;
      super.verifyResponses(local, directory);
      if (scenario.endsWith("-jetty")) {
        assertEquals(ResourceHandler.class, local.getServer().getHandler().getClass());
      }

      throw failure;
    }
  }
}
