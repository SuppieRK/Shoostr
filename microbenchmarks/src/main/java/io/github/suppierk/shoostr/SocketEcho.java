package io.github.suppierk.shoostr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.HdrHistogram.Histogram;

/** Bounded JDK WebSocket round trips on warmed connections. */
final class SocketEcho implements WebSocket.Listener {
  private final ReentrantLock lock;
  private final CompletableFuture<Void> closed;
  private final ByteBuffer received;
  private final byte[] payload;
  private final Random random;
  private final int id;
  private WebSocket socket;
  private CompletableFuture<Long> pending;
  private boolean closing;
  private long lastReceipt;

  /**
   * Allocates connection-local data before connecting.
   *
   * @param id connection index
   * @param size message bytes
   * @param seed replay seed
   * @throws IllegalArgumentException if the payload cannot carry the identifiers
   */
  SocketEcho(int id, int size, long seed) {
    if (size < 12) {
      throw new IllegalArgumentException("Need 12 bytes for connection and sequence");
    }

    this.lock = new ReentrantLock();
    this.id = id;
    this.payload = new byte[size];
    this.random = new Random(seed + id);
    this.received = ByteBuffer.allocate(size);
    this.closed = new CompletableFuture<>();
  }

  /**
   * Runs a bounded sample and prints one JSON record after every connection closes normally.
   *
   * @param args port, message bytes, connections, seed and measurement seconds
   * @throws Exception if a connection, validation or timing check fails
   * @throws IllegalArgumentException if the trial dimensions are invalid
   */
  public static void main(String[] args) throws Exception {
    int port = Integer.parseInt(args[0]);
    int size = Integer.parseInt(args[1]);
    int connections = Integer.parseInt(args[2]);
    long seed = Long.parseLong(args[3]);
    int seconds = Integer.parseInt(args[4]);
    if ((connections != 1 && connections != 4) || (size != 64 && size != 16384) || seconds < 1) {
      throw new IllegalArgumentException("Invalid echo trial");
    }

    URI target = URI.create("ws://127.0.0.1:" + port + "/echo");
    List<SocketEcho> peers = new ArrayList<>(connections);

    try (HttpClient client = HttpClient.newHttpClient()) {
      try {
        for (int i = 0; i < connections; i++) {
          var peer = new SocketEcho(i, size, seed);
          peers.add(peer);
          peer.socket =
              client
                  .newWebSocketBuilder()
                  .connectTimeout(Duration.ofSeconds(5))
                  .buildAsync(target, peer)
                  .get(6, TimeUnit.SECONDS);
        }
        measure(peers, seconds);
      } finally {
        for (var peer : peers) {
          if (peer.socket != null) {
            peer.socket.abort();
          }
        }
      }
    }
  }

  /**
   * Synchronizes warm connections and aggregates native histograms after the final response.
   *
   * @param peers established connections
   * @param seconds measurement window
   * @throws Exception if a worker fails or times out
   * @throws IllegalStateException if any connection delivers no samples
   */
  private static void measure(List<SocketEcho> peers, int seconds) throws Exception {
    var start = new AtomicLong();
    var ready = new CyclicBarrier(peers.size(), () -> start.set(System.nanoTime()));
    var total = new Histogram(3);
    var samples = new ArrayList<Future<Histogram>>();
    long end = 0;

    try (var workers = Executors.newFixedThreadPool(peers.size())) {
      for (var peer : peers) {
        samples.add(
            workers.submit(() -> peer.sample(ready, start, TimeUnit.SECONDS.toNanos(seconds))));
      }
      for (var result : samples) {
        var histogram = result.get(seconds + 30L, TimeUnit.SECONDS);
        if (histogram.getTotalCount() == 0) {
          throw new IllegalStateException("Empty connection");
        }

        total.add(histogram);
      }
      for (var peer : peers) {
        end = Math.max(end, peer.lastReceipt);
      }
    }

    for (var peer : peers) {
      peer.finish();
    }
    report(total, end - start.get());
  }

  /**
   * Measures exactly one outstanding request per connection.
   *
   * @param ready barrier after warmup
   * @param start common start in nanoseconds
   * @param duration trial length in nanoseconds
   * @return validated message latencies in nanoseconds
   * @throws Exception if synchronization or an exchange fails
   */
  private Histogram sample(CyclicBarrier ready, AtomicLong start, long duration) throws Exception {
    var histogram = new Histogram(3);
    for (long i = -2000; i < 0; i++) {
      exchange(i);
    }
    ready.await(10, TimeUnit.SECONDS);
    long sequence = 0;
    while (System.nanoTime() - start.get() < duration) {
      histogram.recordValue(exchange(sequence++));
    }
    return histogram;
  }

  /**
   * Sends one seeded payload and waits for both send completion and the verified echo.
   *
   * @param sequence message index
   * @return elapsed nanoseconds
   * @throws Exception if the echo fails or times out
   */
  private long exchange(long sequence) throws Exception {
    random.nextBytes(payload);
    ByteBuffer.wrap(payload).putInt(id).putLong(sequence);
    var response = expect();
    var input = ByteBuffer.wrap(payload);
    long sent = System.nanoTime();
    socket.sendBinary(input, true).get(5, TimeUnit.SECONDS);
    lastReceipt = response.get(5, TimeUnit.SECONDS);
    return lastReceipt - sent;
  }

  /**
   * Arms one receive before sending.
   *
   * @return completion with the final fragment timestamp
   * @throws IllegalStateException if the connection cannot accept another exchange
   */
  CompletableFuture<Long> expect() {
    lock.lock();

    try {
      if (pending != null || closed.isDone() || closing) {
        throw new IllegalStateException("Invalid echo state");
      }

      received.clear();
      pending = new CompletableFuture<>();
      return pending;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Enables callbacks throughout the connection, including while closing.
   *
   * @param webSocket established socket
   */
  @Override
  public void onOpen(WebSocket webSocket) {
    webSocket.request(Long.MAX_VALUE);
  }

  /**
   * Matches assembled bytes, including connection identity and sequence.
   *
   * @param webSocket sender
   * @param data next fragment
   * @param last true for the last fragment
   * @return null after synchronous consumption
   */
  @Override
  public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
    long arrival = System.nanoTime();
    lock.lock();

    try {
      if (pending == null || data.remaining() > received.remaining()) {
        fail(new IllegalStateException("Unexpected echo fragment"));
      } else {
        received.put(data);
        if (last) {
          if (!received.flip().equals(ByteBuffer.wrap(payload))) {
            fail(new IllegalStateException("Echo payload or order mismatch"));
          } else {
            pending.complete(arrival);
            pending = null;
          }
        }
      }
    } finally {
      lock.unlock();
    }

    return null;
  }

  /**
   * Rejects unexpected text messages.
   *
   * @param webSocket sender
   * @param data incoming text
   * @param last final fragment indicator
   * @return null after rejecting the message
   */
  @Override
  public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
    fail(new IllegalStateException("Expected binary echo"));
    return null;
  }

  /**
   * Fails outstanding work on transport errors.
   *
   * @param webSocket failed socket
   * @param error transport failure
   */
  @Override
  public void onError(WebSocket webSocket, Throwable error) {
    fail(error);
  }

  /**
   * Accepts a normal close only after the last verified exchange.
   *
   * @param webSocket closing socket
   * @param statusCode close code
   * @param reason peer explanation
   * @return null after processing the close
   */
  @Override
  public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
    lock.lock();

    try {
      if (!closing || statusCode != WebSocket.NORMAL_CLOSURE) {
        fail(new IllegalStateException("Unexpected close " + statusCode + " " + reason));
      } else {
        closed.complete(null);
      }
    } finally {
      lock.unlock();
    }

    return null;
  }

  /**
   * Preserves failures between exchanges and during shutdown.
   *
   * @param error first detected failure
   */
  private void fail(Throwable error) {
    lock.lock();

    try {
      closed.completeExceptionally(error);
      if (pending != null) {
        pending.completeExceptionally(error);
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Waits for the peer to acknowledge normal closure.
   *
   * @throws Exception if closing fails or times out
   */
  private void finish() throws Exception {
    lock.lock();

    try {
      closing = true;
    } finally {
      lock.unlock();
    }

    socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
    closed.get(5, TimeUnit.SECONDS);
  }

  /**
   * Reports HdrHistogram percentiles and achieved verified throughput.
   *
   * @param samples nanosecond observations
   * @param elapsed nanoseconds through the last complete receipt
   */
  private static void report(Histogram samples, long elapsed) {
    System.out.printf(
        Locale.ROOT,
        "{\"messages\":%d,\"elapsed_ns\":%d,\"messages_per_sec\":%.3f,"
            + "\"failures\":0,\"p50_us\":%.3f,\"p99_us\":%.3f,\"p99_9_us\":%.3f}%n",
        samples.getTotalCount(),
        elapsed,
        samples.getTotalCount() * 1e9 / elapsed,
        samples.getValueAtPercentile(50) / 1e3,
        samples.getValueAtPercentile(99) / 1e3,
        samples.getValueAtPercentile(99.9) / 1e3);
  }
}
