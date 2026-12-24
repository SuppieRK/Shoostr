package io.github.suppierk.shoostr;

import io.github.suppierk.shoostr.http.HttpCharacters;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.io.content.ByteBufferContentSource;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/** Measures the framework's bounded body read through Jetty's real content-to-input adapter. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(
    value = 2,
    jvmArgsAppend = {"-Xms512m", "-Xmx512m", "-XX:+UseG1GC"})
@Threads(1)
public class BufferedRequestBenchmark {
  private static final int LIMIT = 1_048_576;

  /** Number of bytes in the buffered request body. */
  @Param({"0", "1024", "16384", "1048576"})
  public int bytes;

  /** How the request declares its content length. */
  @Param({"known", "unknown"})
  public String length;

  /** Number of extra headers on each request. */
  @Param({"0", "4", "12"})
  public int headers;

  /** Character set declared for the request body. */
  @Param({"UTF-8"})
  public String charset;

  /** Content pattern used to generate the request body. */
  @Param({"ascii"})
  public String content;

  private byte[] payload;
  private byte[] textPayload;
  private Charset textCharset;
  private int contentLength;
  private Request delegate;
  private Response sink;
  private Options options;
  private ByteBufferContentSource source;

  /** Initializes the parameter defaults also used by direct fixture callers. */
  public BufferedRequestBenchmark() {
    this.charset = "UTF-8";
    this.content = "ascii";
  }

  /**
   * Reads a freshly paired request body, including peer construction, caching and its public copy.
   *
   * @return owned copy of the bytes read through Jetty's Content.Source adapter
   * @throws IOException if the source fails
   */
  @Benchmark
  public byte[] bodyBytes() throws IOException {
    var current = request(payload);

    try {
      return current.bodyBytes();
    } finally {
      current.finish();
    }
  }

  /**
   * Reads and decodes a fresh bounded request using an encoded payload prepared during setup.
   *
   * @return decoded text through the public charset body operation
   * @throws IOException if the source fails
   */
  @Benchmark
  public String bodyText() throws IOException {
    var current = request(textPayload);

    try {
      return current.bodyText(textCharset);
    } finally {
      current.finish();
    }
  }

  /**
   * Builds reusable payload and transport proxies outside the measured operation.
   *
   * @throws IllegalStateException if the fixture does not expose the configured header count
   * @throws IllegalArgumentException if the charset, text shape or encoded size is unsupported
   */
  @Setup
  public void setup() {
    payload = new byte[bytes];
    Arrays.fill(payload, (byte) HttpCharacters.Z_UPPERCASE);

    textCharset =
        switch (charset) {
          case "UTF-8" -> StandardCharsets.UTF_8;
          case "ISO-8859-1" -> StandardCharsets.ISO_8859_1;
          case "UTF-16BE" -> StandardCharsets.UTF_16BE;
          default -> throw new IllegalArgumentException("Unknown benchmark charset: " + charset);
        };
    var unit = textUnit();
    int unitBytes = unit.getBytes(textCharset).length;
    if (bytes % unitBytes != 0) {
      throw new IllegalArgumentException("Body size must contain complete encoded text units");
    }

    textPayload = unit.repeat(bytes / unitBytes).getBytes(textCharset);
    contentLength = payload.length;

    var defaults = new Options();
    options = new Options();
    options.setMaxRequestBytes(LIMIT);
    options.setMaxResponseBytes(defaults.getMaxResponseBytes());
    options.setStreamBufferBytes(defaults.getStreamBufferBytes());
    options.setMaxParameters(1000);
    options.setMultipart(new MultipartOptions());

    var fields = HttpFields.build();
    for (int index = 0; index < headers; index++) {
      fields.add("X-Benchmark-" + index, "value-" + index);
    }

    var inboundHeaders = fields.asImmutable();
    var components = FiniteResponseBenchmark.components();

    delegate =
        (Request)
            Proxy.newProxyInstance(
                BufferedRequestBenchmark.class.getClassLoader(),
                new Class<?>[] {Request.class},
                (ignored, method, arguments) ->
                    switch (method.getName()) {
                      case "getComponents" -> components;
                      case "getHeaders" -> inboundHeaders;
                      case "getMethod" -> "GET";
                      case "getConnectionMetaData" -> FiniteResponseBenchmark.HTTP_1_1_CONNECTION;
                      case "getLength" -> "known".equals(length) ? (long) contentLength : -1L;
                      case "read" -> source.read();
                      case "demand" -> {
                        source.demand((Runnable) arguments[0]);
                        yield null;
                      }
                      case "addHttpStreamWrapper" -> null;
                      default -> throw new UnsupportedOperationException(method.getName());
                    });

    sink =
        (Response)
            Proxy.newProxyInstance(
                BufferedRequestBenchmark.class.getClassLoader(),
                new Class<?>[] {Response.class},
                (ignoredObject, method, ignoredObjectValues) -> {
                  throw new UnsupportedOperationException(method.getName());
                });

    var current = request(payload);

    try {
      if (current.headerMap().size() != headers) {
        throw new IllegalStateException("Unexpected header fixture size");
      }
    } finally {
      current.finish();
    }
  }

  /**
   * Selects the text fixture for the configured request-body scenario.
   *
   * @return text unit repeated to build the request body
   * @throws IllegalArgumentException if the configured benchmark scenario is unknown
   */
  private String textUnit() {
    return switch (content) {
      case "ascii" -> "Z";
      case "unicode" -> "é";
      default -> throw new IllegalArgumentException("Unknown benchmark text: " + content);
    };
  }

  /**
   * Pairs one fresh content source with its exact declared length and framework wrapper.
   *
   * @param body prepared encoded bytes
   * @return fresh bounded request
   */
  private io.github.suppierk.shoostr.Request request(byte[] body) {
    contentLength = body.length;
    source = new ByteBufferContentSource(ByteBuffer.wrap(body));

    return io.github.suppierk.shoostr.Request.create(delegate, sink, options, Callback.NOOP);
  }
}
