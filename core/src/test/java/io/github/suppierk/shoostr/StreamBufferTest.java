package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpFields.Mutable;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.server.Components;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class StreamBufferTest {
  private final ArrayByteBufferPool pool;

  StreamBufferTest() {
    this.pool = new ArrayByteBufferPool();
  }

  @Test
  void returnsStreamStorageAfterEachWriteWithoutLosingPendingBytes() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(8192, writes, -1);
    var stream = response.startStream("application/octet-stream");
    var bytes = new byte[8192];
    Arrays.fill(bytes, (byte) 7);
    pool.acquire(8192, true).release();

    stream.write(new byte[] {1});
    assertEquals(0, leasedBytes());
    stream.write(Arrays.copyOfRange(bytes, 1, 8191));
    assertEquals(8192, leasedBytes());
    assertEquals(1, writes.size());

    stream.write(new byte[] {7});
    assertEquals(0, leasedBytes());
    bytes[0] = 1;
    assertArrayEquals(bytes, writes.get(1).bytes());

    stream.write(Arrays.copyOf(bytes, 6000));
    assertEquals(8192, leasedBytes());
    response.complete();
    assertEquals(0, leasedBytes());
    assertArrayEquals(Arrays.copyOf(bytes, 6000), writes.getLast().bytes());
  }

  @Test
  void leavesHalfFullStreamsOnHeapUntilTheWriteNeedsTheLargerBuffer() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(8192, writes, -1);
    var stream = response.startStream("application/octet-stream");
    pool.acquire(8192, true).release();
    var prefix = new byte[4096];
    Arrays.fill(prefix, (byte) 3);

    stream.write(prefix);
    assertEquals(0, leasedBytes());

    stream.write(new byte[] {4});
    prefix[0] = 9;
    assertEquals(8192, leasedBytes());
    stream.flush();

    assertEquals(0, leasedBytes());
    var expected = new byte[4097];
    Arrays.fill(expected, (byte) 3);
    expected[4096] = 4;
    assertArrayEquals(expected, writes.get(1).bytes());
    response.complete();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void releasesStorageWhenSubmissionThrowsEvenAfterInlineCompletion(boolean completeFirst)
      throws Exception {
    pool.acquire(8192, true).release();
    var writes = new ArrayList<Write>();
    var response = throwingTransport(writes, completeFirst);
    var stream = response.startStream("application/octet-stream");

    stream.write(new byte[6000]);
    assertEquals(8192, leasedBytes());
    assertThrows(IllegalArgumentException.class, stream::flush);
    assertEquals(0, leasedBytes());
    assertThrows(IllegalStateException.class, stream::flush);
  }

  private Response throwingTransport(List<Write> writes, boolean completeFirst) {
    return response(
        8192,
        writes,
        -1,
        (index, callback) -> {
          if (index == 1 || completeFirst) {
            callback.succeeded();
          }

          if (index == 2) {
            throw new IllegalArgumentException("write failed");
          }
        });
  }

  @Test
  void preservesThePendingBatchWhenTheBeforeFlushHookFailsOnce() throws Exception {
    pool.acquire(8192, true).release();
    var writes = new ArrayList<Write>();
    var response = response(8192, writes, -1);
    var stream = response.startStream("application/octet-stream");
    var bytes = new byte[6000];
    Arrays.fill(bytes, (byte) 5);
    stream.write(bytes);

    var calls = new AtomicInteger();
    response.flushHooks(
        () -> {
          if (calls.incrementAndGet() == 1) {
            throw new IllegalArgumentException("preflight");
          }
        },
        null);

    assertThrows(IllegalArgumentException.class, stream::flush);
    assertEquals(8192, leasedBytes());
    assertEquals(1, writes.size());
    stream.flush();
    assertArrayEquals(bytes, writes.get(1).bytes());
    assertEquals(0, leasedBytes());
    response.complete();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void abortsTheCommittedWriteOnTransportOrAfterFlushError(boolean afterFlush) throws Exception {
    pool.acquire(8192, true).release();
    var failure = new LinkageError("committed write failed");
    var response = failingWrite(afterFlush, failure);
    var stream = response.startStream("application/octet-stream");
    if (afterFlush) {
      response.flushHooks(
          null,
          () -> {
            throw failure;
          });
    }

    stream.write(new byte[6000]);
    assertSame(failure, assertThrows(LinkageError.class, stream::flush));
    assertEquals(0, leasedBytes());
    assertThrows(IllegalStateException.class, () -> stream.write(new byte[] {1}));
  }

  private Response failingWrite(boolean afterFlush, LinkageError failure) {
    return response(
        8192,
        new ArrayList<>(),
        -1,
        (index, callback) -> {
          if (!afterFlush && index == 2) {
            throw failure;
          }

          callback.succeeded();
        });
  }

  @Test
  void capsHeapGrowthBeforePromotingAnUnevenBatch() throws Exception {
    pool.acquire(8192, true).release();
    var capacity = new AtomicInteger();
    var response = captureSecondWriteCapacity(capacity);
    var stream = response.startStream("application/octet-stream");

    stream.write(new byte[4095]).write(new byte[1]);
    stream.flush();
    assertEquals(4096, capacity.get());

    stream.write(new byte[4095]).write(new byte[1]).write(new byte[1]);
    assertEquals(8192, leasedBytes());
    response.complete();
    assertEquals(0, leasedBytes());
  }

  private Response captureSecondWriteCapacity(AtomicInteger capacity) {
    var writes = new ArrayList<Write>();
    return response(
        8192,
        writes,
        -1,
        (index, callback) -> callback.succeeded(),
        2,
        (source, callback) -> {
          capacity.set(source.capacity());
          var payload = new byte[source.remaining()];
          source.get(payload);
          writes.add(new Write(false, payload));
          callback.succeeded();
        });
  }

  private long leasedBytes() {
    return pool.getDirectMemory() - pool.getAvailableDirectMemory();
  }

  @Test
  void multilineEventsAndCommentsPreserveUtf8AndFlushBoundaries() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(7, writes, -1);
    var before = new AtomicInteger();
    var after = new AtomicInteger();
    response.flushHooks(before::incrementAndGet, after::incrementAndGet);
    var events = response.startEventStream();
    var payload =
        "😀\r\n" + Character.MIN_HIGH_SURROGATE + "\n𐐀\r" + Character.MIN_LOW_SURROGATE + "\n";

    events.send(payload).comment(payload);
    response.complete();

    var emitted = new ByteArrayOutputStream();
    for (var write : writes) {
      emitted.write(write.bytes());
    }

    var expected = createExpectedForMultilineEventsAndCommentsPreserveUtf8AndFlushBoundaries();

    assertArrayEquals(expected.getBytes(StandardCharsets.UTF_8), emitted.toByteArray());
    assertEquals(
        List.of(0, 7, 7, 7, 7, 7, 7, 4, 7, 7, 7, 5, 0),
        writes.stream().map(write -> write.bytes().length).toList());
    assertTrue(writes.getLast().last());
    assertEquals(13, before.get());
    assertEquals(13, after.get());
  }

  private String createExpectedForMultilineEventsAndCommentsPreserveUtf8AndFlushBoundaries() {
    return
        """
        data: 😀
        data: ?
        data: 𐐀
        data: ?
        data:\s

        : 😀
        : ?
        : 𐐀
        : ?
        :\s

        """;
  }

  @ParameterizedTest
  @ValueSource(strings = {"first\nsecond", "first\nsecond\r\nthird"})
  void failedAutomaticWriteDuringMultilineFramingRejectsLaterEventsAndComments(String payload)
      throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(7, writes, 3);
    var events = response.startEventStream();

    assertThrows(IOException.class, () -> events.send(payload));
    assertThrows(IllegalStateException.class, () -> events.send("later"));
    assertThrows(IllegalStateException.class, () -> events.comment("later"));
    assertEquals(3, writes.size());
    assertArrayEquals("data: f".getBytes(StandardCharsets.UTF_8), writes.get(1).bytes());
    assertArrayEquals("irst\nda".getBytes(StandardCharsets.UTF_8), writes.getLast().bytes());
  }

  @Test
  void emptyStreamCommitsHeadersAndCompletesWithAnEmptyFinalWrite() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(8192, writes, -1);

    response.startStream("application/octet-stream");
    response.complete();

    assertEquals(List.of(0, 0), writes.stream().map(write -> write.bytes().length).toList());
    assertEquals(List.of(false, true), writes.stream().map(Write::last).toList());
  }

  @Test
  void physicalGrowthDoesNotFlushBeforeConfiguredCapacity() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(300, writes, -1);
    var stream = response.startStream("application/octet-stream");
    var first = new byte[255];
    var second = new byte[44];
    Arrays.fill(first, (byte) 1);
    Arrays.fill(second, (byte) 2);

    stream.write(first);
    stream.write(second);

    assertEquals(1, writes.size());

    stream.write(new byte[] {3});

    assertEquals(List.of(0, 300), writes.stream().map(write -> write.bytes().length).toList());

    response.complete();

    assertEquals(List.of(0, 300, 0), writes.stream().map(write -> write.bytes().length).toList());

    var expected = new byte[300];
    Arrays.fill(expected, 0, 255, (byte) 1);
    Arrays.fill(expected, 255, 299, (byte) 2);
    expected[299] = 3;

    assertArrayEquals(expected, writes.get(1).bytes());
  }

  @Test
  void configuredCapacityBelowInitialStorageStillControlsAutomaticFlushes() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(3, writes, -1);
    var stream = response.startStream("application/octet-stream");

    stream.write(new byte[] {1, 2, 3, 4, 5, 6, 7});
    response.complete();

    assertEquals(List.of(0, 3, 3, 1), writes.stream().map(write -> write.bytes().length).toList());
    assertEquals(List.of(false, false, false, true), writes.stream().map(Write::last).toList());
  }

  @Test
  void largeWriteUsesConfiguredCapacityAndFinishesWithPendingBytes() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(8192, writes, -1);
    var stream = response.startStream("application/octet-stream");
    var input = new byte[65537];
    for (int index = 0; index < input.length; index++) {
      input[index] = (byte) (index % 251 + 1);
    }

    stream.write(input);
    response.complete();

    assertEquals(10, writes.size());
    assertEquals(0, writes.getFirst().bytes().length);

    for (int index = 1; index <= 8; index++) {
      assertEquals(8192, writes.get(index).bytes().length);
    }

    assertArrayEquals(new byte[] {input[65536]}, writes.getLast().bytes());
    assertTrue(writes.getLast().last());

    var emitted = new ByteArrayOutputStream();
    for (var write : writes) {
      emitted.write(write.bytes());
    }

    assertArrayEquals(input, emitted.toByteArray());
  }

  @Test
  void streamRetainsCopiedBytesWhenCallerMutatesItsArray() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(8192, writes, -1);
    var stream = response.startStream("application/octet-stream");
    var input = new byte[] {1, 2, 3};

    stream.write(input);
    input[0] = 9;
    stream.flush();
    response.complete();

    assertArrayEquals(new byte[] {1, 2, 3}, writes.get(1).bytes());
    assertEquals(List.of(0, 3, 0), writes.stream().map(write -> write.bytes().length).toList());
  }

  @ParameterizedTest
  @CsvSource({"8,5", "8192,4097", "8,4", "8192,4096"})
  void preservesShortReadsWhenFlushHooksReuseTheInputBuffer(int capacity, int fragmentSize)
      throws Exception {
    var bytes = new byte[capacity + 2];
    Arrays.fill(bytes, (byte) 7);
    bytes[capacity] = 8;
    bytes[capacity + 1] = 9;
    var source = new FragmentedInput(bytes, fragmentSize);

    var writes = new ArrayList<Write>();
    var response = response(capacity, writes, -1);
    response.flushHooks(source::overwriteBuffer, null);

    response.input(source, "application/octet-stream");
    response.complete();

    assertEquals(3, writes.size());
    assertArrayEquals(Arrays.copyOf(bytes, capacity), writes.get(1).bytes());
    assertArrayEquals(new byte[] {8, 9}, writes.getLast().bytes());
    assertTrue(writes.getLast().last());
  }

  private static final class FragmentedInput extends ByteArrayInputStream {
    private final int fragmentSize;
    private byte[] target;

    private FragmentedInput(byte[] bytes, int fragmentSize) {
      super(bytes);
      this.fragmentSize = fragmentSize;
    }

    @Override
    public synchronized int read(byte[] bytes, int offset, int length) {
      target = bytes;
      return super.read(bytes, offset, Math.min(fragmentSize, length));
    }

    private void overwriteBuffer() {
      if (target != null) {
        Arrays.fill(target, (byte) 0);
      }
    }
  }

  @Test
  void successiveFlushesUseOnlyTheirPendingBytesAcrossStorageGrowth() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(1024, writes, -1);
    var stream = response.startStream("application/octet-stream");

    stream
        .write(new byte[] {1, 2, 3})
        .flush()
        .write(new byte[300])
        .flush()
        .write(new byte[] {4})
        .flush();
    response.complete();

    assertEquals(
        List.of(0, 3, 300, 1, 0), writes.stream().map(write -> write.bytes().length).toList());
    assertArrayEquals(new byte[] {1, 2, 3}, writes.get(1).bytes());
    assertArrayEquals(new byte[300], writes.get(2).bytes());
    assertArrayEquals(new byte[] {4}, writes.get(3).bytes());
    assertEquals(
        List.of(false, false, false, false, true), writes.stream().map(Write::last).toList());
  }

  @Test
  void emptyExplicitFlushAndPendingFinalWritePreserveBytesAndHooks() throws Exception {
    var writes = new ArrayList<Write>();
    var calls = new ArrayList<String>();
    var response = response(128, writes, -1);
    response.flushHooks(() -> calls.add("before"), () -> calls.add("after"));
    var stream = response.startStream("application/octet-stream");

    stream.flush();
    stream.write(new byte[] {5, 6});
    response.complete();

    assertEquals(List.of(0, 0, 2), writes.stream().map(write -> write.bytes().length).toList());
    assertArrayEquals(new byte[] {5, 6}, writes.getLast().bytes());
    assertEquals(List.of(false, false, true), writes.stream().map(Write::last).toList());
    assertEquals(List.of("before", "after", "before", "after", "before", "after"), calls);
  }

  @Test
  void interleavedResponsesKeepTheirStreamBytesIndependent() throws Exception {
    var firstWrites = new ArrayList<Write>();
    var secondWrites = new ArrayList<Write>();
    var first = response(128, firstWrites, -1);
    var second = response(128, secondWrites, -1);
    var firstStream = first.startStream("application/octet-stream");
    var secondStream = second.startStream("application/octet-stream");

    firstStream.write(new byte[] {1, 2}).flush();
    secondStream.write(new byte[] {9}).flush();
    firstStream.write(new byte[] {3});
    secondStream.write(new byte[] {8, 7});
    first.complete();
    second.complete();

    assertArrayEquals(new byte[] {1, 2}, firstWrites.get(1).bytes());
    assertArrayEquals(new byte[] {3}, firstWrites.getLast().bytes());
    assertArrayEquals(new byte[] {9}, secondWrites.get(1).bytes());
    assertArrayEquals(new byte[] {8, 7}, secondWrites.getLast().bytes());
  }

  @Test
  void explicitAndTerminalFlushesEachRunHooksOnce() throws Exception {
    var writes = new ArrayList<Write>();
    var calls = new ArrayList<String>();
    var response = response(8192, writes, -1);
    response.flushHooks(() -> calls.add("before"), () -> calls.add("after"));
    var stream = response.startStream("application/octet-stream");

    stream.write(new byte[128]);
    stream.flush();
    response.complete();

    assertEquals(List.of("before", "after", "before", "after", "before", "after"), calls);
  }

  @Test
  void failedAutomaticFlushMakesStreamTerminal() throws Exception {
    var writes = new ArrayList<Write>();
    var response = response(3, writes, 2);
    var stream = response.startStream("application/octet-stream");

    assertThrows(IOException.class, () -> stream.write(new byte[] {1, 2, 3}));
    assertThrows(IllegalStateException.class, () -> stream.write(new byte[] {4}));
    assertEquals(List.of(0, 3), writes.stream().map(write -> write.bytes().length).toList());
  }

  @Test
  void synchronousTransportFailureMakesExplicitFlushTerminal() throws Exception {
    var writes = new ArrayList<Write>();
    var calls = new ArrayList<String>();
    var response = sendResponseForSynchronousTransportFailureMakesExplicitFlushTerminal(writes);
    response.flushHooks(() -> calls.add("before"), () -> calls.add("after"));
    var stream = response.startStream("application/octet-stream");
    stream.write(new byte[] {1});

    assertThrows(IllegalArgumentException.class, stream::flush);
    assertThrows(IllegalStateException.class, () -> stream.write(new byte[] {2}));
    assertThrows(IllegalStateException.class, stream::flush);
    assertEquals(List.of("before", "after", "before"), calls);
  }

  private Response sendResponseForSynchronousTransportFailureMakesExplicitFlushTerminal(
      List<Write> writes) {
    return response(
        128,
        writes,
        -1,
        (index, callback) -> {
          if (index == 2) {
            throw new IllegalArgumentException("synchronous transport failure");
          }

          callback.succeeded();
        });
  }

  @Test
  void delayedAsynchronousTransportFailureMakesStreamTerminal() throws Exception {
    var writes = new ArrayList<Write>();
    var pending = new ArrayBlockingQueue<Callback>(1);
    var outcome = new CompletableFuture<Throwable>();
    Thread.ofVirtual()
        .start(() -> {
          try {
            var response =
                sendResponseForDelayedAsynchronousTransportFailureMakesStreamTerminal(
                    writes, pending);
            var stream = response.startStream("application/octet-stream");
            stream.write(new byte[] {1, 2, 3});

            var failure = assertThrows(IOException.class, stream::flush);
            assertThrows(IllegalStateException.class, () -> stream.write(new byte[] {4}));

            outcome.complete(failure);
          } catch (Throwable failure) {
            outcome.complete(failure);
          }
        });

    var callback = pending.poll(3, TimeUnit.SECONDS);

    assertNotNull(callback);
    assertFalse(outcome.isDone());

    callback.failed(new IOException("delayed transport failure"));

    assertInstanceOf(IOException.class, outcome.get(3, TimeUnit.SECONDS));
    assertEquals(List.of(0, 3), writes.stream().map(write -> write.bytes().length).toList());
  }

  private Response sendResponseForDelayedAsynchronousTransportFailureMakesStreamTerminal(
      List<Write> writes, ArrayBlockingQueue<Callback> pending) {
    return response(
        128,
        writes,
        -1,
        (index, callback) -> {
          if (index == 2) {
            pending.add(callback);
          } else {
            callback.succeeded();
          }
        });
  }

  @ParameterizedTest
  @CsvSource({"3, true", "6000, true", "6000, false"})
  void interruptedFlushKeepsSubmittedBytesUntilTheTransportCompletes(int size, boolean success)
      throws Exception {
    pool.acquire(8192, true).release();
    var expected = new byte[size];
    Arrays.fill(expected, (byte) 7);
    var writes = new ArrayList<Write>();
    var pending = new ArrayBlockingQueue<Callback>(1);
    var submitted = new ArrayBlockingQueue<ByteBuffer>(1);
    var outcome = new CompletableFuture<Throwable>();
    final var writer = startInterruptedWriter(writes, submitted, pending, outcome, expected);

    var source = submitted.poll(3, TimeUnit.SECONDS);
    var callback = pending.poll(3, TimeUnit.SECONDS);

    assertNotNull(source);
    assertNotNull(callback);
    assertFalse(outcome.isDone());

    final int position = source.position();
    final int limit = source.limit();
    assertEquals(size == 3 ? 0 : 8192, leasedBytes());
    var before = new byte[source.remaining()];
    source.duplicate().get(before);

    assertArrayEquals(expected, before);

    writer.interrupt();

    assertInstanceOf(IOException.class, outcome.get(3, TimeUnit.SECONDS));
    assertEquals(size == 3 ? 0 : 8192, leasedBytes());
    assertEquals(position, source.position());
    assertEquals(limit, source.limit());

    var after = new byte[source.remaining()];
    source.duplicate().get(after);

    assertArrayEquals(expected, after);

    var consumed = new byte[source.remaining()];
    source.get(consumed);
    writes.add(new Write(false, consumed));
    if (success) {
      callback.succeeded();
    } else {
      callback.failed(new IOException("late failure"));
    }

    assertEquals(0, leasedBytes());

    assertArrayEquals(expected, writes.get(1).bytes());
  }

  private Thread startInterruptedWriter(
      List<Write> writes,
      ArrayBlockingQueue<ByteBuffer> submitted,
      ArrayBlockingQueue<Callback> pending,
      CompletableFuture<Throwable> outcome,
      byte[] input) {
    return Thread.ofVirtual()
        .start(() -> {
          try {
            var response = sendResponseForInterruptedTransport(writes, submitted, pending);
            var stream = response.startStream("application/octet-stream");
            stream.write(input);

            var failure = assertThrows(IOException.class, stream::flush);
            assertThrows(IllegalStateException.class, () -> stream.write(new byte[] {4}));

            outcome.complete(failure);
          } catch (Throwable failure) {
            outcome.complete(failure);
          }
        });
  }

  private Response sendResponseForInterruptedTransport(
      List<Write> writes,
      ArrayBlockingQueue<ByteBuffer> submitted,
      ArrayBlockingQueue<Callback> pending) {
    return response(
        8192,
        writes,
        -1,
        (ignored, callback) -> callback.succeeded(),
        2,
        (source, callback) -> {
          submitted.add(source);
          pending.add(callback);
        });
  }

  @Test
  void explicitFlushWaitsForDelayedTransportCompletionBeforeReusingStorage() throws Exception {
    var writes = new ArrayList<Write>();
    var calls = new CopyOnWriteArrayList<String>();
    var pending = new ArrayBlockingQueue<Callback>(1);
    var completed = new CompletableFuture<Void>();
    Thread.ofVirtual()
        .start(() -> {
          try {
            var response = sendResponseForDelayedFlush(writes, pending);
            response.flushHooks(() -> calls.add("before"), () -> calls.add("after"));
            var stream = response.startStream("application/octet-stream");
            stream.write(new byte[] {1, 2, 3});
            stream.flush();
            stream.write(new byte[] {4});
            response.complete();
            completed.complete(null);
          } catch (Exception failure) {
            completed.completeExceptionally(failure);
          }
        });

    var callback = pending.poll(3, TimeUnit.SECONDS);

    assertNotNull(callback);
    assertFalse(completed.isDone());
    assertEquals(List.of("before", "after", "before"), calls);

    await("response completion waits for the pending write callback")
        .pollDelay(Duration.ZERO)
        .pollInterval(Duration.ofMillis(10))
        .during(Duration.ofMillis(100))
        .atMost(Duration.ofMillis(1100))
        .failFast("response completed before the write callback", completed::isDone)
        .until(() -> !completed.isDone());
    callback.succeeded();
    completed.get(3, TimeUnit.SECONDS);

    assertArrayEquals(new byte[] {1, 2, 3}, writes.get(1).bytes());
    assertArrayEquals(new byte[] {4}, writes.getLast().bytes());
    assertEquals(List.of("before", "after", "before", "after", "before", "after"), calls);
  }

  private Response sendResponseForDelayedFlush(
      List<Write> writes, ArrayBlockingQueue<Callback> pending) {
    return response(
        128,
        writes,
        -1,
        (index, callback) -> {
          if (index == 2) {
            pending.add(callback);
          } else {
            callback.succeeded();
          }
        });
  }

  private Response response(int capacity, List<Write> writes, int failureWrite) {
    return response(
        capacity, writes, failureWrite, (ignoredInteger, callback) -> callback.succeeded());
  }

  private Response response(
      int capacity,
      List<Write> writes,
      int failureWrite,
      BiConsumer<Integer, Callback> completeWrite) {
    return response(
        capacity,
        writes,
        failureWrite,
        completeWrite,
        -1,
        (ignoredByteBuffer, ignoredCallback) -> {});
  }

  private Response response(
      int capacity,
      List<Write> writes,
      int failureWrite,
      BiConsumer<Integer, Callback> completeWrite,
      int deferredWrite,
      BiConsumer<ByteBuffer, Callback> deferWrite) {
    var headers = HttpFields.build();
    final var delegate =
        createDelegateForResponse(
            headers, writes, deferredWrite, deferWrite, failureWrite, completeWrite);
    var defaults = new Options();
    var options = new Options();
    options.setMaxRequestBytes(defaults.getMaxRequestBytes());
    options.setMaxResponseBytes(defaults.getMaxResponseBytes());
    options.setStreamBufferBytes(capacity);
    options.setMaxParameters(1000);
    options.setMultipart(new MultipartOptions());
    var nativeRequest = createNativeRequestForResponse();

    return io.github.suppierk.shoostr.Request.create(
            nativeRequest, delegate, options, Callback.NOOP)
        .response();
  }

  private org.eclipse.jetty.server.Response createDelegateForResponse(
      Mutable headers,
      List<Write> writes,
      int deferredWrite,
      BiConsumer<ByteBuffer, Callback> deferWrite,
      int failureWrite,
      BiConsumer<Integer, Callback> completeWrite) {
    return (org.eclipse.jetty.server.Response)
        Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {org.eclipse.jetty.server.Response.class},
            (ignoredObject, method, arguments) ->
                switch (method.getName()) {
                  case "getStatus" -> 200;
                  case "getHeaders" -> headers;
                  case "isCommitted" -> !writes.isEmpty();
                  case "write" -> {
                    var source = (ByteBuffer) arguments[1];
                    var callback = (Callback) arguments[2];
                    if (writes.size() + 1 == deferredWrite) {
                      deferWrite.accept(source, callback);
                      yield null;
                    }

                    var bytes = new byte[source.remaining()];
                    source.get(bytes);
                    writes.add(new Write((boolean) arguments[0], bytes));
                    if (writes.size() == failureWrite) {
                      callback.failed(new IOException("transport failed"));
                    } else {
                      completeWrite.accept(writes.size(), callback);
                    }

                    yield null;
                  }
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  private Request createNativeRequestForResponse() {
    var components = components();

    return (Request)
        Proxy.newProxyInstance(
            StreamBufferTest.class.getClassLoader(),
            new Class<?>[] {Request.class},
            (ignoredObject, method, ignoredObjectValues) ->
                switch (method.getName()) {
                  case "getMethod" -> "GET";
                  case "getConnectionMetaData" -> HttpContractTest.HTTP_1_1_CONNECTION;
                  case "getComponents" -> components;
                  case "getHeaders" -> HttpFields.EMPTY;
                  case "addHttpStreamWrapper" -> null;
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  private static final class Write {
    private final boolean last;
    private final byte[] bytes;

    private Write(boolean last, byte[] bytes) {
      this.last = last;
      this.bytes = bytes;
    }

    private boolean last() {
      return last;
    }

    private byte[] bytes() {
      return bytes;
    }
  }

  private Components components() {
    return (Components)
        Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {Components.class},
            (ignored, method, arguments) -> {
              if ("getByteBufferPool".equals(method.getName())) {
                return pool;
              }

              throw new UnsupportedOperationException(method.getName());
            });
  }
}
