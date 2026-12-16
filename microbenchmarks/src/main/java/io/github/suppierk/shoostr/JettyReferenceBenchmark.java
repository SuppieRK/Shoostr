package io.github.suppierk.shoostr;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.server.LocalConnector;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.runner.IterationType;

/** Measures one complete binary-safe HTTP/1.1 exchange on a local connector. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(
    value = 3,
    jvmArgsAppend = {"-Xms512m", "-Xmx512m", "-XX:+UseG1GC"})
@Threads(1)
public class JettyReferenceBenchmark {
  private static final byte[] OK = "HTTP/1.1 200 ".getBytes(StandardCharsets.US_ASCII);

  /** One valid workload and server pairing. */
  @Param({
    "plain-jetty",
    "plain-shoostr",
    "smallEcho-jetty",
    "smallEcho-shoostr",
    "largeEcho-jetty",
    "largeEcho-shoostr",
    "receipt-jetty",
    "receipt-shoostr",
    "smallFile-jetty",
    "smallFile-shoostr",
    "largeFile-jetty",
    "largeFile-shoostr",
    "plain-nonblocking",
    "plain-graceful"
  })
  public String scenario;

  /** Reproducible client corpus seed. */
  @Param("70625")
  public long seed;

  private ReferenceExchange[] examples;
  private int first;
  private int next;
  private LocalConnector connector;
  private ReferenceServer server;

  /**
   * Starts and verifies the selected server before measurement.
   *
   * @throws Exception if setup or response verification fails
   */
  @Setup
  public void setup() throws Exception {
    server = new ReferenceServer(true);

    try {
      server.start(scenario, seed);
      examples = server.examples;
      connector = server.connector;
      verifyResponses(connector, server.root);
    } catch (Exception | Error failure) {
      try {
        close();
      } catch (Exception | Error cleanup) {
        failure.addSuppressed(cleanup);
      }

      throw failure;
    }
  }

  /**
   * Validates the trial corpus and warms any file data.
   *
   * @param local trial connector
   * @param directory temporary root for file trials, otherwise null
   * @throws Exception if a response fails verification
   */
  void verifyResponses(LocalConnector local, Path directory) throws Exception {
    for (var example : examples) {
      example.verify(local.getResponse(example.request()));
    }
  }

  /**
   * Replays separate warmup and measurement inputs in deterministic order.
   *
   * @param params JMH iteration settings
   */
  @Setup(Level.Iteration)
  public void iteration(IterationParams params) {
    first = examples.length == 1 || params.getType() == IterationType.WARMUP ? 0 : 2;
    next = first;
  }

  /**
   * Runs one complete local exchange.
   *
   * @return full wire response for consumption by JMH
   * @throws Exception if the exchange fails
   */
  @Benchmark
  public ByteBuffer exchange() throws Exception {
    var example = examples[next++];
    if (next == examples.length || first == 0 && next == 2) {
      next = first;
    }

    return requireSuccess(connector.getResponse(example.request()));
  }

  /**
   * Rejects transport failures and error responses without consuming the measured response.
   *
   * @param wire connector output, or null on timeout or early close
   * @return the original successful response
   * @throws IllegalStateException if the exchange did not return HTTP/1.1 200
   */
  static ByteBuffer requireSuccess(ByteBuffer wire) {
    if (wire == null || wire.remaining() < OK.length) {
      throw new IllegalStateException("Missing or short local response");
    }

    for (int i = 0; i < OK.length; i++) {
      if (wire.get(wire.position() + i) != OK[i]) {
        throw new IllegalStateException("Unexpected local response status");
      }
    }

    return wire;
  }

  /**
   * Stops the transport before deleting its static root, including after setup failure.
   *
   * @throws Exception if cleanup fails
   */
  @TearDown
  public void close() throws Exception {
    server.close();
  }
}
