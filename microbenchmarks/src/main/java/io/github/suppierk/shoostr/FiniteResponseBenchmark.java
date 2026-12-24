package io.github.suppierk.shoostr;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpFields.Mutable;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.server.Components;
import org.eclipse.jetty.server.ConnectionMetaData;
import org.eclipse.jetty.server.Context;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.util.Callback;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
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

/** Measures public finite-body staging without peer construction, completion or network output. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(
    value = 2,
    jvmArgsAppend = {"-Xms512m", "-Xmx512m", "-XX:+UseG1GC"})
@Threads(1)
public class FiniteResponseBenchmark {
  /** Connection shared by the native request fixtures. */
  static final ConnectionMetaData HTTP_1_1_CONNECTION = connection();

  private static final String CONTENT_TYPE = "text/plain; charset=utf-8";

  /** Number of characters in the response body. */
  @Param({"0", "13", "1024", "16384"})
  public int characters;

  /** Character repertoire used to build the response. */
  @Param({"ascii", "unicode"})
  public String shape;

  /** Response API used to send the prepared body. */
  @Param({"bytes", "text"})
  public String representation;

  private String text;
  private byte[] payload;
  private Response response;
  private boolean textMode;
  private boolean written;
  private byte[] submitted;

  /** Initializes the fixture's empty transport capture before trial setup. */
  public FiniteResponseBenchmark() {
    this.submitted = new byte[0];
  }

  /**
   * Replaces one open response's staged body using the real public byte or text operation.
   *
   * @return the response retaining the staged bytes
   */
  @Benchmark
  public Response stage() {
    return textMode ? response.text(text) : response.body(CONTENT_TYPE, payload);
  }

  /**
   * Prepares equivalent UTF-8 payloads and an open response outside the measured operation.
   *
   * @throws IllegalArgumentException if a fixture parameter is unknown
   */
  @Setup
  public void setup() {
    textMode =
        switch (representation) {
          case "text" -> true;
          case "bytes" -> false;
          default ->
              throw new IllegalArgumentException("Unknown representation: " + representation);
        };
    text =
        switch (shape) {
          case "ascii" -> "x".repeat(characters);
          case "unicode" -> "é".repeat(characters);
          default -> throw new IllegalArgumentException("Unknown shape: " + shape);
        };
    payload = text.getBytes(StandardCharsets.UTF_8);
    var inbound = nativeRequest();
    var headers = HttpFields.build();
    var sink = responseSink(headers);
    response =
        io.github.suppierk.shoostr.Request.create(inbound, sink, new Options(), Callback.NOOP)
            .response();
  }

  /**
   * Creates the native request fixture used by the benchmark.
   *
   * @return native request fixture
   */
  static Request nativeRequest() {
    var components = components();

    return (Request)
        Proxy.newProxyInstance(
            FiniteResponseBenchmark.class.getClassLoader(),
            new Class<?>[] {Request.class},
            (ignored, method, ignoredObjectValues) ->
                switch (method.getName()) {
                  case "getComponents" -> components;
                  case "getContext" -> context();
                  case "getHttpURI" -> HttpURI.from("/rooms");
                  case "getMethod" -> "GET";
                  case "getConnectionMetaData" -> HTTP_1_1_CONNECTION;
                  case "getHeaders" -> HttpFields.EMPTY;
                  case "consumeAvailable" -> true;
                  case "addHttpStreamWrapper" -> null;
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  /**
   * Treats the upgrade request URI as relative to the root context.
   *
   * @return root context
   */
  private static Context context() {
    return (Context)
        Proxy.newProxyInstance(
            FiniteResponseBenchmark.class.getClassLoader(),
            new Class<?>[] {Context.class},
            (ignored, method, args) -> {
              if ("getPathInContext".equals(method.getName())) {
                return args[0];
              }

              throw new UnsupportedOperationException(method.getName());
            });
  }

  /**
   * Supplies the protocol version read during request construction.
   *
   * @return native HTTP/1.1 connection fixture
   */
  private static ConnectionMetaData connection() {
    return (ConnectionMetaData)
        Proxy.newProxyInstance(
            FiniteResponseBenchmark.class.getClassLoader(),
            new Class<?>[] {ConnectionMetaData.class},
            (ignored, method, arguments) -> {
              if ("getHttpVersion".equals(method.getName())) {
                return HttpVersion.HTTP_1_1;
              }

              throw new UnsupportedOperationException(method.getName());
            });
  }

  /**
   * Supplies a real Jetty buffer pool for the lifetime of the trial.
   *
   * @return request components
   */
  static Components components() {
    var pool = new ArrayByteBufferPool();

    return (Components)
        Proxy.newProxyInstance(
            FiniteResponseBenchmark.class.getClassLoader(),
            new Class<?>[] {Components.class},
            (ignored, method, arguments) -> {
              if ("getByteBufferPool".equals(method.getName())) {
                return pool;
              }

              throw new UnsupportedOperationException(method.getName());
            });
  }

  /**
   * Creates the native response sink used by the benchmark.
   *
   * @param headers native mutable response headers
   * @return native response fixture
   */
  org.eclipse.jetty.server.Response responseSink(Mutable headers) {
    return (org.eclipse.jetty.server.Response)
        Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {org.eclipse.jetty.server.Response.class},
            (ignoredObject, method, arguments) ->
                switch (method.getName()) {
                  case "getStatus" -> 200;
                  case "getHeaders" -> headers;
                  case "isCommitted" -> written;
                  case "write" -> {
                    written = true;
                    var bytes = (ByteBuffer) arguments[1];
                    submitted = new byte[bytes.remaining()];
                    bytes.get(submitted);

                    ((Callback) arguments[2]).succeeded();
                    yield null;
                  }
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  /**
   * Completes the staged response solely for fixture correctness checks, outside JMH measurement.
   *
   * @return the exact bytes accepted by the fixture transport
   * @throws IOException if completion fails
   */
  byte[] complete() throws IOException {
    response.complete();

    return submitted;
  }

  /** Releases the final unsubmitted snapshot outside the measured operation. */
  @TearDown
  public void tearDown() {
    response.discardBody();
  }
}
