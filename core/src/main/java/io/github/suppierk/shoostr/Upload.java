package io.github.suppierk.shoostr;

import static io.github.suppierk.shoostr.Locks.runUnderLock;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import org.eclipse.jetty.http.MultiPart;
import org.eclipse.jetty.io.Content;
import org.jspecify.annotations.Nullable;

/** A handler-lifetime multipart file part that can explicitly transfer its content to a path. */
public final class Upload {
  private final MultiPart.Part delegate;
  private final Runnable access;
  private final List<InputStream> streams;
  private final ReentrantLock streamsLock;
  private @Nullable Map<String, List<String>> headerSnapshot;

  /**
   * Creates an upload wrapper scoped to one request's handler lifetime.
   *
   * @param delegate Jetty multipart file part
   * @param access request-lifetime guard
   */
  Upload(MultiPart.Part delegate, Runnable access) {
    this.delegate = delegate;
    this.access = access;
    this.streams = new ArrayList<>();
    this.streamsLock = new ReentrantLock();
  }

  /**
   * Returns the submitted multipart field name.
   *
   * @return exact multipart field name
   */
  public String name() {
    access.run();

    return delegate.getName();
  }

  /**
   * Returns the client-supplied filename, including an empty filename.
   *
   * @return client filename metadata
   */
  public String fileName() {
    access.run();

    return delegate.getFileName();
  }

  /**
   * Reads the first client-declared header value for this file part, including any parameters.
   *
   * @param name case-insensitive field name
   * @return the first raw field value, or empty when absent
   */
  public Optional<String> header(String name) {
    access.run();

    return Optional.ofNullable(delegate.getHeaders().get(Objects.requireNonNull(name)));
  }

  /**
   * Reads repeated client-declared header values for this file part without splitting at commas.
   *
   * @param name case-insensitive field name
   * @return immutable raw field values in arrival order, or an empty list
   */
  public List<String> headers(String name) {
    access.run();

    return List.copyOf(delegate.getHeaders().getValuesList(Objects.requireNonNull(name)));
  }

  /**
   * Returns a deeply immutable, case-insensitive map of the client-declared headers retained by the
   * multipart parser for this file part. The first call materializes the snapshot. Repeated field
   * lines retain their order and are not split at commas.
   *
   * @return immutable names and raw value lists
   */
  public Map<String, List<String>> headerMap() {
    access.run();
    if (headerSnapshot == null) {
      headerSnapshot = Request.parseHeaders(delegate.getHeaders());
    }

    return headerSnapshot;
  }

  /**
   * Returns the declared byte length.
   *
   * @return content byte count
   */
  public long size() {
    access.run();

    return delegate.getLength();
  }

  /**
   * Opens the file content while the handler owns the request.
   *
   * @return readable content
   */
  public InputStream content() {
    access.run();
    final var stream = openContentStream();

    runUnderLock(streamsLock, () -> streams.add(stream));

    return stream;
  }

  /**
   * Opens guarded content for immediate registration with this upload's cleanup owner.
   *
   * @return a stream that checks request access before each operation
   */
  private InputStream openContentStream() {
    return new FilterInputStream(Content.Source.asInputStream(delegate.createContentSource())) {
      /** Validates request lifetime before reading one byte. */
      @Override
      public int read() throws IOException {
        access.run();

        return super.read();
      }

      /** Validates request lifetime before reading a byte range. */
      @Override
      public int read(byte[] value, int offset, int length) throws IOException {
        access.run();
        Objects.checkFromIndexSize(offset, length, value.length);
        if (length == 0) {
          return 0;
        }

        return super.read(value, offset, length);
      }

      /** Validates request lifetime before advancing past bytes. */
      @Override
      public long skip(long count) throws IOException {
        access.run();

        return super.skip(count);
      }
    };
  }

  /**
   * Transfers the content to an application-owned destination path.
   *
   * @param destination application-selected output path
   * @return the supplied destination
   * @throws IOException if the transfer fails
   */
  public Path persistTo(Path destination) throws IOException {
    access.run();
    delegate.writeTo(Objects.requireNonNull(destination));

    return destination;
  }

  /** Closes content streams opened by this upload before its temporary part is released. */
  void close() {
    runUnderLock(
        streamsLock,
        () -> {
          for (final var stream : streams) {
            try {
              stream.close();
            } catch (IOException ignored) {
              // Cleanup continues so every resource gets a close attempt.
            }
          }

          streams.clear();
        });
  }
}
