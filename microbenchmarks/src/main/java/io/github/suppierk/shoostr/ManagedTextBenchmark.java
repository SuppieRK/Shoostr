package io.github.suppierk.shoostr;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/** Measures managed text delivery and acknowledged sends without thread handoff or network I/O. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(
    value = 2,
    jvmArgsAppend = {"-Xms256m", "-Xmx256m", "-XX:+UseG1GC"})
@Threads(1)
public class ManagedTextBenchmark {
  private static final String MESSAGE = "message";
  private static final WebSocketRuntime RUNTIME = new WebSocketRuntime(Runnable::run);

  private ManagedWebSocket listener;
  private WebSocketConnection connection;
  private int demand;
  private int received;
  private int sent;
  private Callback acknowledged;

  /** Opens a separate connection per worker on the shared runtime. */
  @Setup
  public void open() {
    var events = new WebSocket();
    events.onOpen(opened -> connection = opened);
    events.onText((peer, text) -> {
      if (peer == connection && MESSAGE.equals(text)) {
        received++;
      }
    });
    events.freeze();

    listener = new ManagedWebSocket(events, handshake(), RUNTIME);
    listener.onWebSocketOpen(session());
  }

  /**
   * Delivers one complete text frame and checks that demand resumed.
   *
   * @return cumulative text callback count
   * @throws IllegalStateException if the callback or next demand is missing
   */
  @Benchmark
  public int receive() {
    var before = received;
    listener.onWebSocketText(MESSAGE);
    if (received != before + 1 || demand != received + 1) {
      throw new IllegalStateException("Incomplete text delivery");
    }

    return received;
  }

  /**
   * Writes text to a session that acknowledges the frame immediately.
   *
   * @return transport callback retained across sends so it escapes the write
   * @throws IOException if the connection fails
   * @throws InterruptedException if a send is interrupted
   * @throws IllegalStateException if the send is missing
   */
  @Benchmark
  public Callback send() throws IOException, InterruptedException {
    var before = sent;
    connection.send(MESSAGE);
    if (sent != before + 1) {
      throw new IllegalStateException("Incomplete text write");
    }

    return acknowledged;
  }

  /** Releases the managed connection after the trial. */
  @TearDown
  public void close() {
    listener.onWebSocketClose(1000, "", Callback.NOOP);
  }

  /**
   * Supplies the native session used for demand and text writes.
   *
   * @return session bound to this worker
   */
  private Session session() {
    return (Session)
        Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {Session.class},
            (ignored, method, args) ->
                switch (method.getName()) {
                  case "demand" -> {
                    demand++;
                    yield null;
                  }
                  case "sendText" -> {
                    if (MESSAGE.equals(args[0])) {
                      sent++;
                    }

                    acknowledged = (Callback) args[1];
                    acknowledged.succeed();
                    yield null;
                  }
                  case "isOpen" -> true;
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  /**
   * Constructs the upgrade request outside measurement.
   *
   * @return request with a detached path and no parameters
   */
  private static Request handshake() {
    var sink = new FiniteResponseBenchmark().responseSink(HttpFields.build());
    return Request.create(
        FiniteResponseBenchmark.nativeRequest(),
        sink,
        new Options(),
        org.eclipse.jetty.util.Callback.NOOP);
  }
}
