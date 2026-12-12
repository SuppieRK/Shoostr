package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.testing.TestServer;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class RequestCacheTest {
  @ParameterizedTest
  @ValueSource(ints = {8192, 8193, 16384, 16385, 65536, 65537})
  void keepsIndependentCopiesThroughFlushAndReturnsStorageAtCompletion(int size) throws Exception {
    var payload = new byte[size];
    Arrays.fill(payload, (byte) 'a');
    payload[size - 1] = 'z';
    var server = new AtomicReference<Server>();
    var retained = new AtomicLong();
    var app = new Shoostr().modifyServer(server::set);

    try (Closeable cleanup = app::close) {
      app.routes()
          .post(
              "/body",
              (request, response) -> {
                var pool = buffers(server.get());
                warmPages(pool, Math.min(size, 16384));
                var before = pool.getAvailableHeapMemory();
                var copy = request.bodyBytes();
                retained.set(before - pool.getAvailableHeapMemory());
                assertArrayEquals(payload, copy);

                copy[0] = 0;
                assertThrows(IllegalStateException.class, request::input);
                response.text("ok");
              });
      app.beforeResponseFlush(
          (request, response) -> assertArrayEquals(payload, request.bodyBytes()));

      try (var test = TestServer.start(app)) {
        var result = test.send(request -> request.path("/body").method("POST").body(payload));

        assertEquals(200, result.statusCode());
        assertTrue(retained.get() >= size);
        assertReleased(server.get());
      }
    }
  }

  @Test
  void returnsPagesAfterFormDecodingAndPreservesTheOriginalBytes() throws Exception {
    var value = "a".repeat(32768);
    var payload = ("x=" + value + "%2B").getBytes(StandardCharsets.US_ASCII);
    var held = new AtomicLong();
    var server = new AtomicReference<Server>();
    var app = new Shoostr().modifyServer(server::set);

    try (Closeable cleanup = app::close) {
      app.routes()
          .post(
              "/form",
              (request, response) -> {
                var pool = buffers(server.get());
                warmPages(pool, 16384);
                var before = pool.getAvailableHeapMemory();

                assertEquals(value + "+", request.formParam("x").orElseThrow());
                held.set(before - pool.getAvailableHeapMemory());
                request.bodyBytes()[0] = 0;
                assertArrayEquals(payload, request.bodyBytes());
                response.text("ok");
              });

      try (var test = TestServer.start(app)) {
        assertEquals(200, sendForm(test, payload));
        assertTrue(held.get() <= 0, "Bytes still retained: " + held.get());
        assertReleased(server.get());
      }
    }
  }

  private static int sendForm(TestServer test, byte[] payload)
      throws IOException, InterruptedException {
    return test.send(request ->
            request
                .path("/form")
                .method("POST")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .body(payload))
        .statusCode();
  }

  @Test
  void transfersCachedBytesFromAdmissionToWorkerAndReleasesThemAfterFailure() throws Exception {
    var payload = new byte[32769];
    var server = new AtomicReference<Server>();
    var app = new Shoostr().modifyServer(server::set);

    try (var workers = Executors.newSingleThreadExecutor();
        Closeable cleanup = app::close) {
      app.onRequestHeaders((request, response) -> request.bodyBytes()[0] = 1);
      app.routes()
          .post(
              "/worker",
              workers,
              (request, response) -> {
                assertArrayEquals(payload, request.bodyBytes());
                throw new IllegalArgumentException("rejected");
              });
      app.exception(
          IllegalArgumentException.class,
          (failure, request, response) -> response.status(409).text("failed"));

      try (var test = TestServer.start(app)) {
        var result = test.send(request -> request.path("/worker").method("POST").body(payload));

        assertEquals(409, result.statusCode());
        assertReleased(server.get());
      }
    }
  }

  @Test
  void returnsPartiallyFilledPagesWhenTheClientDisconnects() throws Exception {
    var server = new AtomicReference<Server>();
    var app = new Shoostr().modifyServer(server::set);
    var reading = new CountDownLatch(1);
    var finished = new CountDownLatch(1);

    try (Closeable cleanup = app::close) {
      app.afterRequest(outcome -> finished.countDown());
      app.routes()
          .post(
              "/body",
              (request, response) -> {
                warmPages(buffers(server.get()), 16384);
                reading.countDown();
                request.bodyBytes();
                response.text("unexpected");
              });

      try (var test = TestServer.start(app)) {
        try (var socket =
            new Socket(InetAddress.getAllByName("127.0.0.1")[0], test.baseUri().getPort())) {
          var output = socket.getOutputStream();
          output.write(
              "POST /body HTTP/1.1\r\nHost: localhost\r\nContent-Length: 65536\r\n\r\n"
                  .getBytes(StandardCharsets.US_ASCII));
          output.write(new byte[24000]);
          output.flush();

          assertTrue(reading.await(3, TimeUnit.SECONDS));
          var pool = buffers(server.get());
          await()
              .atMost(Duration.ofSeconds(3))
              .until(() -> pool.getHeapMemory() - pool.getAvailableHeapMemory() >= 32768);
        }

        assertTrue(finished.await(3, TimeUnit.SECONDS));
        assertReleased(server.get());
      }
    }
  }

  private static ArrayByteBufferPool buffers(Server server) {
    return assertInstanceOf(ArrayByteBufferPool.class, server.getByteBufferPool());
  }

  private static void warmPages(ArrayByteBufferPool pool, int capacity) {
    // Jetty accounts a new buffer in the pool on its first return.
    var pages = new RetainableByteBuffer[6];
    Arrays.setAll(pages, index -> pool.acquire(capacity, false));
    for (var page : pages) {
      page.release();
    }
  }

  private static void assertReleased(Server server) {
    var pool = buffers(server);
    await()
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(() -> {
          assertEquals(0, pool.getReserved());
          assertEquals(pool.getHeapMemory(), pool.getAvailableHeapMemory());
        });
  }
}
