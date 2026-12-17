package io.github.suppierk.shoostr;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.util.Callback;
import org.jspecify.annotations.Nullable;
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

/** Measures Shoostr file selection and transfer to an inline Jetty sink without network I/O. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 4, time = 1)
@Fork(
    value = 2,
    jvmArgsAppend = {"-Xms256m", "-Xmx256m", "-XX:+UseG1GC"})
@Threads(1)
public class FileDownloadBenchmark {
  /** Size of the hot file in bytes. */
  @Param({"1024", "65536"})
  public int bytes;

  private final Options options;
  private final Request request;
  private final HttpFields.Mutable headers;
  private final org.eclipse.jetty.server.Response sink;
  private final Callback completion;
  private Path file;
  private int written;
  private int completed;
  private boolean last;
  private @Nullable Throwable failure;
  private @Nullable ByteBuffer capture;

  /** Creates the reusable transport for one benchmark thread. */
  public FileDownloadBenchmark() {
    this.options = new Options();
    this.request = FiniteResponseBenchmark.nativeRequest();
    this.headers = HttpFields.build();
    this.sink = responseSink();
    this.completion = Callback.from(() -> this.completed++, cause -> this.failure = cause);
  }

  /**
   * Creates and warms the file, checking its bytes once outside measurement.
   *
   * @throws IOException if the file cannot be prepared or transferred
   * @throws IllegalStateException if the sink receives different bytes
   */
  @Setup
  public void setup() throws IOException {
    var payload = new byte[bytes];
    new Random(42).nextBytes(payload);
    file = Files.createTempFile("shoostr-download-", ".bin");

    try {
      Files.write(file, payload);
      capture = ByteBuffer.allocate(bytes);
      transfer();
      if (!ByteBuffer.wrap(payload).equals(capture.flip())) {
        throw new IllegalStateException("File contents changed during transfer");
      }

      capture = null;
    } catch (IOException | RuntimeException | Error cause) {
      try {
        close();
      } catch (IOException cleanup) {
        cause.addSuppressed(cleanup);
      }

      throw cause;
    }
  }

  /**
   * Measures peer construction and file selection, which opens no descriptor.
   *
   * @return the staged response
   * @throws IOException if selection fails
   */
  @Benchmark
  public Response select() throws IOException {
    headers.clear();
    written = 0;
    completed = 0;
    last = false;
    failure = null;

    var response =
        io.github.suppierk.shoostr.Request.create(request, sink, options, completion).response();
    return response.file(file, "application/octet-stream");
  }

  /**
   * Measures selection through terminal completion, including file reads.
   *
   * @return number of bytes accepted by the sink
   * @throws IOException if the download fails
   */
  @Benchmark
  public int transfer() throws IOException {
    select().complete();
    if (failure != null || completed != 1 || !last || written != bytes) {
      throw new IOException("Incomplete file transfer", failure);
    }

    return written;
  }

  /**
   * Adapts the inline byte consumer to Jetty.
   *
   * @return reusable sink for the current thread
   */
  private org.eclipse.jetty.server.Response responseSink() {
    return (org.eclipse.jetty.server.Response)
        Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {org.eclipse.jetty.server.Response.class},
            (ignored, method, args) ->
                switch (method.getName()) {
                  case "getStatus" -> 200;
                  case "getHeaders" -> headers;
                  case "isCommitted" -> written != 0 || last;
                  case "write" -> {
                    accept((boolean) args[0], (ByteBuffer) args[1]);
                    ((Callback) args[2]).succeeded();
                    yield null;
                  }
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  /**
   * Consumes each buffer before acknowledging the write.
   *
   * @param terminal whether this is the final write
   * @param buffer submitted file bytes
   * @throws IllegalStateException if a write follows the last buffer
   */
  private void accept(boolean terminal, ByteBuffer buffer) {
    if (last) {
      throw new IllegalStateException("Write after final buffer");
    }

    last = terminal;
    written += buffer.remaining();
    if (capture != null) {
      capture.put(buffer);
    } else {
      buffer.position(buffer.limit());
    }
  }

  /**
   * Deletes the trial's file after the final transfer.
   *
   * @throws IOException if deletion fails
   */
  @TearDown
  public void close() throws IOException {
    Files.deleteIfExists(file);
  }
}
