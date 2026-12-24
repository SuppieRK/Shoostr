package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.suppierk.shoostr.http.exceptions.BadRequestException;
import io.github.suppierk.shoostr.http.exceptions.ContentTooLargeException;
import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.io.Content.Chunk;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.server.Components;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class BufferedRequestBodyTest {
  private static Content.Chunk[] fragments(byte[] bytes) {
    int size = 1024;
    if (bytes.length == 0) {
      return new Content.Chunk[] {Content.Chunk.from(ByteBuffer.wrap(bytes), true)};
    }

    var chunks = new ArrayList<Content.Chunk>();
    for (int offset = 0; offset < bytes.length; offset += size) {
      int end = Math.min(offset + size, bytes.length);
      chunks.add(
          Content.Chunk.from(ByteBuffer.wrap(bytes, offset, end - offset), end == bytes.length));
    }

    return chunks.toArray(Content.Chunk[]::new);
  }

  private static Request request(long declaredLength, int limit, Content.Chunk... input) {
    return request(declaredLength, limit, true, input);
  }

  private static Request request(
      long declaredLength, int limit, boolean complete, Content.Chunk... input) {
    return request(ByteBufferPool.NON_POOLING, declaredLength, limit, complete, input);
  }

  private static Request request(
      ByteBufferPool pool,
      long declaredLength,
      int limit,
      boolean complete,
      Content.Chunk... input) {
    var chunks = new ArrayDeque<>(List.of(input));
    var failure = new AtomicReference<>(Content.Chunk.EMPTY);
    final var delegate = nativeRequest(declaredLength, failure, chunks, complete, components(pool));
    final var sink = createSinkForRequest();

    var defaults = new Options();
    var options = new Options();
    options.setMaxRequestBytes(limit);
    options.setMaxResponseBytes(defaults.getMaxResponseBytes());
    options.setStreamBufferBytes(defaults.getStreamBufferBytes());
    options.setMaxParameters(1000);
    options.setMultipart(new MultipartOptions());

    return Request.create(delegate, sink, options, Callback.NOOP);
  }

  private static Components components(ByteBufferPool pool) {
    return (Components)
        Proxy.newProxyInstance(
            BufferedRequestBodyTest.class.getClassLoader(),
            new Class<?>[] {Components.class},
            (ignored, method, arguments) -> {
              if ("getByteBufferPool".equals(method.getName())) {
                return pool;
              }

              throw new UnsupportedOperationException(method.getName());
            });
  }

  private static org.eclipse.jetty.server.Request nativeRequest(
      long declaredLength,
      AtomicReference<Chunk> failure,
      ArrayDeque<Chunk> chunks,
      boolean complete,
      Components components) {
    return (org.eclipse.jetty.server.Request)
        Proxy.newProxyInstance(
            BufferedRequestBodyTest.class.getClassLoader(),
            new Class<?>[] {org.eclipse.jetty.server.Request.class},
            (ignored, method, arguments) ->
                switch (method.getName()) {
                  case "getComponents" -> components;
                  case "getHeaders" -> HttpFields.EMPTY;
                  case "getMethod" -> "GET";
                  case "getConnectionMetaData" -> HttpContractTest.HTTP_1_1_CONNECTION;
                  case "getLength" -> declaredLength;
                  case "read" -> {
                    var failed = failure.get();
                    if (!Content.Chunk.EMPTY.equals(failed)) {
                      yield failed;
                    }

                    if (chunks.isEmpty()) {
                      yield complete ? Content.Chunk.EOF : null;
                    }

                    yield chunks.removeFirst();
                  }
                  case "fail" -> {
                    failure.compareAndSet(
                        Content.Chunk.EMPTY, Content.Chunk.from((Throwable) arguments[0]));
                    chunks.forEach(Content.Chunk::release);
                    chunks.clear();
                    yield null;
                  }
                  case "demand" -> {
                    if (!complete && chunks.isEmpty()) {
                      fail("Input is unavailable after the overflow byte");
                    }

                    ((Runnable) arguments[0]).run();
                    yield null;
                  }
                  case "addHttpStreamWrapper" -> null;
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  private static Response createSinkForRequest() {
    return (Response)
        Proxy.newProxyInstance(
            BufferedRequestBodyTest.class.getClassLoader(),
            new Class<?>[] {Response.class},
            (ignoredObject, method, ignoredObjectValues) -> {
              throw new UnsupportedOperationException(method.getName());
            });
  }

  @Test
  void rejectsKnownLengthBodyThatEndsBeforeTheDeclaredLength() {
    var request = request(4, 16, Content.Chunk.from(ByteBuffer.wrap(new byte[] {1, 2, 3}), true));

    assertInstanceOf(
        EOFException.class, assertThrows(BadRequestException.class, request::bodyBytes).getCause());
  }

  @ParameterizedTest
  @CsvSource({
    "0,true",
    "0,false",
    "1024,true",
    "1024,false",
    "4095,true",
    "4096,true",
    "4097,true",
    "16385,true",
    "16384,true",
    "16384,false",
    "1048576,true",
    "1048576,false"
  })
  void readsFragmentedBodiesAtSizeBoundaries(int size, boolean known) throws Exception {
    var expected = new byte[size];
    Arrays.fill(expected, (byte) 0x5A);
    var request = request(known ? size : -1, 1_048_576, fragments(expected));

    try {
      assertArrayEquals(expected, request.bodyBytes());
    } finally {
      request.finish();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void readsOnlyWrittenBytesFromRoundedSlicesOrNonArrayBuffers(boolean direct) throws Exception {
    var payload = new byte[32769];
    Arrays.fill(payload, (byte) 'x');
    payload[16384] = 'y';
    payload[32768] = 'z';
    var releases = new AtomicInteger();
    var pool = slicedPool(direct, releases);
    var request = request(pool, -1, 65536, true, fragments(payload));

    try {
      var first = request.bodyBytes();
      assertArrayEquals(payload, first);
      first[0] = 0;
      assertEquals("x".repeat(16384) + "y" + "x".repeat(16383) + "z", request.bodyText());
      assertEquals(3, releases.get());
      assertArrayEquals(payload, request.bodyBytes());
    } finally {
      request.finish();
    }

    assertEquals(3, releases.get());
  }

  private static ByteBufferPool slicedPool(boolean direct, AtomicInteger releases) {
    return new ByteBufferPool.Wrapper(ByteBufferPool.NON_POOLING) {
      @Override
      public RetainableByteBuffer.Mutable acquire(int size, boolean ignored) {
        var bytes = direct ? ByteBuffer.allocateDirect(size + 32) : ByteBuffer.allocate(size + 32);
        var page = bytes.slice(8, size + 16).limit(0);
        return RetainableByteBuffer.wrap(page, releases::incrementAndGet);
      }
    };
  }

  @Test
  void rejectsOverflowBeforeLargeDeclarationMismatchAndReturnsEveryPage() {
    var releases = new AtomicInteger();
    var pool = slicedPool(false, releases);
    var chunk = Content.Chunk.from(ByteBuffer.wrap(new byte[16387]), false);
    var request = request(pool, 16385, 16386, false, chunk);

    assertThrows(ContentTooLargeException.class, request::bodyBytes);
    assertThrows(ContentTooLargeException.class, request::bodyText);
    assertEquals(2, releases.get());
  }

  @Test
  void keepsReadFailurePrimaryWhenReturningMultiplePagesFails() {
    var releases = new AtomicInteger();
    var chunk = Content.Chunk.from(ByteBuffer.allocate(20000), false);
    var failure = new IOException("truncated");
    var request =
        request(rejectingPool(releases), -1, 65536, true, chunk, Content.Chunk.from(failure, true));

    var thrown = assertThrows(IOException.class, request::bodyBytes);
    assertEquals("truncated", thrown.getMessage());
    assertEquals(2, releases.get());
    assertEquals(2, thrown.getSuppressed().length);
  }

  @Test
  void retiresEveryPageOnceWhenThePoolRejectsTerminalRelease() throws Exception {
    var releases = new AtomicInteger();
    var payload = new byte[20000];
    var request = request(rejectingPool(releases), -1, 65536, true, fragments(payload));
    assertArrayEquals(payload, request.bodyBytes());

    request.finish();
    request.finish();

    assertEquals(2, releases.get());
    assertThrows(IllegalStateException.class, request::bodyBytes);
  }

  private static ByteBufferPool rejectingPool(AtomicInteger releases) {
    return new ByteBufferPool.Wrapper(ByteBufferPool.NON_POOLING) {
      @Override
      public RetainableByteBuffer.Mutable acquire(int size, boolean ignored) {
        return RetainableByteBuffer.wrap(
            ByteBuffer.allocate(size).limit(0),
            () -> {
              releases.incrementAndGet();
              throw new IllegalStateException("release");
            });
      }
    };
  }

  @Test
  void returnsEarlierPagesWhenTheNextAcquisitionFails() {
    var releases = new AtomicInteger();
    var failure = new IllegalStateException("pool exhausted");
    var pool = failingPool(releases, failure);
    var request = request(pool, -1, 65536, true, fragments(new byte[20000]));

    assertSame(failure, assertThrows(IllegalStateException.class, request::bodyBytes));
    assertEquals(1, releases.get());
  }

  private static ByteBufferPool failingPool(AtomicInteger releases, RuntimeException failure) {
    return new ByteBufferPool.Wrapper(slicedPool(false, releases)) {
      private int acquisitions;

      @Override
      public RetainableByteBuffer.Mutable acquire(int size, boolean direct) {
        if (++acquisitions > 1) {
          throw failure;
        }

        return super.acquire(size, direct);
      }
    };
  }

  @ParameterizedTest
  @ValueSource(ints = {4095, 4096, 4097, 8191, 8192, 8193, 16384})
  void validatesExactLengthAndTrailingFailureBeforePublishingBytes(int size) {
    var missing = request(size, size, fragments(new byte[size - 1]));
    assertInstanceOf(
        EOFException.class, assertThrows(BadRequestException.class, missing::bodyBytes).getCause());

    var extra = request(size, size, fragments(new byte[size + 1]));
    assertThrows(BadRequestException.class, extra::bodyBytes);

    var failed = delayedFailure(size);
    assertEquals("delayed", assertThrows(IOException.class, failed::bodyBytes).getMessage());
  }

  private static Request delayedFailure(int size) {
    return request(
        size,
        size,
        Content.Chunk.from(ByteBuffer.allocate(size), false),
        Content.Chunk.from(new IOException("delayed"), true));
  }

  @ParameterizedTest
  @ValueSource(ints = {4095, 4096, 4097, 8191, 8192, 8193, 16384, 16385})
  void preservesTrustedTextAcrossCallerMutationInBothOrders(int size) throws Exception {
    var data = new byte[size];
    Arrays.fill(data, (byte) 'a');
    var text = "a".repeat(size);
    var request = request(size, size, fragments(data));

    try {
      assertEquals(text, request.bodyText());
      request.bodyBytes()[0] = 0;
      assertEquals(text, request.bodyText());
      assertArrayEquals(data, request.bodyBytes());
    } finally {
      request.finish();
    }

    var bytesFirst = request(size, size, fragments(data));

    try {
      bytesFirst.bodyBytes()[0] = 0;
      assertEquals(text, bytesFirst.bodyText());
      assertArrayEquals(data, bytesFirst.bodyBytes());
    } finally {
      bytesFirst.finish();
    }
  }

  @Test
  void returnsIndependentCopiesOfCachedKnownLengthBody() throws Exception {
    var request = request(3, 16, Content.Chunk.from(ByteBuffer.wrap(new byte[] {1, 2, 3}), true));

    var first = request.bodyBytes();
    first[0] = 9;

    assertArrayEquals(new byte[] {1, 2, 3}, request.bodyBytes());
  }

  @Test
  void rejectsContentBeyondTheDeclaredLength() {
    var request =
        request(3, 16, Content.Chunk.from(ByteBuffer.wrap(new byte[] {1, 2, 3, 4}), true));

    assertThrows(BadRequestException.class, request::bodyBytes);
  }

  @Test
  void rejectsTruncatedKnownLengthBodyBeyondTheDirectReadThreshold() {
    var bytes = new byte[16_384];
    var request = request(16_385, 1_048_576, Content.Chunk.from(ByteBuffer.wrap(bytes), true));

    assertInstanceOf(
        EOFException.class, assertThrows(BadRequestException.class, request::bodyBytes).getCause());
  }

  @Test
  void propagatesFailureAfterExactlyTheDeclaredBytes() {
    var request = createRequestForPropagatesFailureAfterExactlyTheDeclaredBytes();

    var failure = assertThrows(IOException.class, request::bodyBytes);
    assertEquals("read failed", failure.getMessage());
  }

  private Request createRequestForPropagatesFailureAfterExactlyTheDeclaredBytes() {
    return request(
        3,
        16,
        Content.Chunk.from(ByteBuffer.wrap(new byte[] {1, 2, 3}), false),
        Content.Chunk.from(new IOException("read failed"), true));
  }

  @Test
  void rejectsOversizedKnownLengthBeforeReading() {
    var request = request(17, 16, Content.Chunk.from(ByteBuffer.wrap(new byte[0]), true));

    assertThrows(ContentTooLargeException.class, request::bodyBytes);
  }

  @Test
  void rejectsUnknownLengthAfterTheConsumedByteLimit() {
    var request = request(-1, 16, Content.Chunk.from(ByteBuffer.wrap(new byte[17]), true));

    assertThrows(ContentTooLargeException.class, request::bodyBytes);
  }

  @Test
  void releasesPartiallyConsumedChunkAfterSizeRejection() {
    var releases = new AtomicInteger();
    var chunk = Content.Chunk.from(ByteBuffer.wrap(new byte[32]), true, releases::incrementAndGet);
    var request = request(-1, 16, chunk);

    assertThrows(ContentTooLargeException.class, request::bodyBytes);
    assertThrows(ContentTooLargeException.class, request::bodyBytes);
    assertEquals(1, releases.get());
  }

  @ParameterizedTest
  @ValueSource(ints = {16, 16_384})
  void rejectsOverflowWithoutDemandingAnotherChunk(int limit) {
    var request =
        request(-1, limit, false, Content.Chunk.from(ByteBuffer.wrap(new byte[limit + 1]), false));

    assertThrows(ContentTooLargeException.class, request::bodyBytes);
  }

  @Test
  void keepsOversizedRejectionPrimaryWhenCleanupFails() {
    var cleanupFailure = new IOException("cleanup failed");
    var request = createRequestForKeepsOversizedRejectionPrimaryWhenCleanupFails(cleanupFailure);

    var failure = assertThrows(ContentTooLargeException.class, request::bodyBytes);
    assertArrayEquals(new Throwable[] {cleanupFailure}, failure.getSuppressed());
    assertThrows(ContentTooLargeException.class, request::bodyBytes);
  }

  private Request createRequestForKeepsOversizedRejectionPrimaryWhenCleanupFails(
      IOException cleanupFailure) {
    return request(
        -1,
        16,
        Content.Chunk.from(ByteBuffer.wrap(new byte[17]), false),
        Content.Chunk.from(cleanupFailure, true));
  }

  @Test
  void releasesPartiallyConsumedChunkAfterDeclaredLengthMismatch() {
    var releases = new AtomicInteger();
    var chunk = Content.Chunk.from(ByteBuffer.wrap(new byte[32]), true, releases::incrementAndGet);
    var request = request(3, 16, chunk);

    assertThrows(BadRequestException.class, request::bodyBytes);
    assertEquals(1, releases.get());
  }

  @Test
  void keepsDeclaredLengthMismatchPrimaryWhenCleanupFails() {
    var cleanupFailure = new IOException("cleanup failed");
    var request =
        createRequestForKeepsDeclaredLengthMismatchPrimaryWhenCleanupFails(cleanupFailure);

    var failure = assertThrows(BadRequestException.class, request::bodyBytes);
    assertArrayEquals(new Throwable[] {cleanupFailure}, failure.getSuppressed());
  }

  private Request createRequestForKeepsDeclaredLengthMismatchPrimaryWhenCleanupFails(
      IOException cleanupFailure) {
    return request(
        3,
        16,
        Content.Chunk.from(ByteBuffer.wrap(new byte[4]), false),
        Content.Chunk.from(cleanupFailure, true));
  }

  @Test
  void keepsReadFailurePrimaryWhenCleanupFails() {
    var original = new IOException("read failed");
    var cleanup = new IOException("cleanup failed");
    var request =
        request(-1, 16, Content.Chunk.from(original, false), Content.Chunk.from(cleanup, true));

    var failure = assertThrows(IOException.class, request::bodyBytes);
    assertSame(original, failure);
    assertArrayEquals(new Throwable[] {cleanup}, failure.getSuppressed());
  }

  @Test
  void continuesRejectingAnOversizedUnknownLengthBodyOnRepeatedAccess() {
    var request = request(-1, 16, Content.Chunk.from(ByteBuffer.wrap(new byte[17]), true));

    assertThrows(ContentTooLargeException.class, request::bodyBytes);
    assertThrows(ContentTooLargeException.class, request::bodyBytes);
  }
}
