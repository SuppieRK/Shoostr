package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.testing.TestServer;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.server.Server;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class ResponseSnapshotTest {
  @ParameterizedTest
  @ValueSource(ints = {16383, 16384, 16385, 20480, 65535, 65536, 65537})
  void keepsTheSnapshotUntilFlushAndReturnsEligibleStorageAfterWriting(int size) throws Exception {
    var server = new AtomicReference<Server>();
    var staged = new AtomicLong();
    var app = new Shoostr().modifyServer(server::set);

    try (Closeable cleanup = app::close) {
      app.routes()
          .get(
              "/body",
              (request, response) -> {
                var bytes = new byte[size];
                var pool = buffers(server.get());
                // Jetty accounts a new buffer in its pool after the first return.
                pool.acquire(size, true).release();
                var before = inUse(pool);
                response.body("application/octet-stream", bytes);
                staged.set(inUse(pool) - before);

                bytes[0] = 1;
                assertThrows(IllegalArgumentException.class, () -> response.body("bad\r\n", bytes));
              });

      try (var test = TestServer.start(app)) {
        var result = test.send(request -> request.path("/body"));

        assertEquals(200, result.statusCode());
        assertArrayEquals(new byte[size], result.body());
        if (size >= 16384 && size <= 65536) {
          assertTrue(staged.get() >= size);
        } else {
          assertEquals(0, staged.get());
        }

        assertReleased(server.get());
      }
    }
  }

  @Test
  void releasesSupersededBytesOnReplacementRedirectAndError() throws Exception {
    var server = new AtomicReference<Server>();
    var app = new Shoostr().modifyServer(server::set);

    try (Closeable cleanup = app::close) {
      stageBeforeRoute(app, server);
      app.routes().get("/replace", (request, response) -> response.text("ok"));
      app.routes().get("/redirect", (request, response) -> response.redirect("/replace"));
      app.routes().get("/error", (request, response) -> response.status(204));

      try (var test = TestServer.start(app)) {
        var replaced = test.send(request -> request.path("/replace"));
        assertArrayEquals(new byte[] {'o', 'k'}, replaced.body());
        assertReleased(server.get());

        var redirect = test.send(request -> request.path("/redirect"));
        assertEquals(302, redirect.statusCode());
        assertEquals(0, redirect.body().length);
        assertReleased(server.get());

        var error = test.send(request -> request.path("/error"));
        assertEquals(500, error.statusCode());
        assertReleased(server.get());
      }
    }
  }

  @Test
  void releasesHttpBytesAfterNativeWebSocketUpgrade() throws Exception {
    var server = new AtomicReference<Server>();
    var app = new Shoostr().modifyServer(server::set);

    try (Closeable cleanup = app::close) {
      stageBeforeRoute(app, server);
      app.routes()
          .websocket("/socket", (request, upgrade) -> new WebSocketRoutesTest.EchoListener());

      try (var test = TestServer.start(app)) {
        try (var socket = test.openWebSocket("/socket")) {
          socket.sendText("ok");
          assertEquals("ok", socket.receiveText(Duration.ofSeconds(3)));
          socket.sendClose(1000, "done");
          assertEquals(1000, socket.receiveClose(Duration.ofSeconds(3)).code());
        }

        assertReleased(server.get());
      }
    }
  }

  @Test
  void compressesCodecSnapshotsAndOmitsTheUncompressedLengthOnHead() throws Exception {
    var options = new Options();
    options.setCompression(true);
    var server = new AtomicReference<Server>();
    var app = new Shoostr(options).modifyServer(server::set);
    var bytes = new byte[65536];

    try (Closeable cleanup = app::close) {
      app.codec(retainedBytes(bytes))
          .routes()
          .get(
              "/body",
              (request, response) -> {
                response.body("text/plain", "payload");
                bytes[0] = 1;
              });
      app.routes().head("/body", (request, response) -> response.body("text/plain", bytes));

      try (var test = TestServer.start(app)) {
        var result = test.send(request -> request.path("/body").header("Accept-Encoding", "gzip"));
        assertEquals("gzip", result.headers().firstValue("Content-Encoding").orElseThrow());

        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(result.body()))) {
          assertArrayEquals(new byte[65536], gzip.readAllBytes());
        }

        assertReleased(server.get());

        var head =
            test.send(
                request -> request.path("/body").method("HEAD").header("Accept-Encoding", "gzip"));
        assertTrue(head.headers().firstValue("Content-Length").isEmpty());
        assertEquals(0, head.body().length);
        assertReleased(server.get());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void releasesPendingBytesWhenTheClientDisconnectsBeforeSubmission(boolean streaming)
      throws Exception {
    var server = new AtomicReference<Server>();
    var staged = new CountDownLatch(1);
    var disconnected = new CountDownLatch(1);
    var completed = new CountDownLatch(1);
    var app = new Shoostr().modifyServer(server::set);

    try (Closeable cleanup = app::close) {
      app.afterRequest(outcome -> completed.countDown());
      app.routes()
          .get(
              "/body",
              (request, response) -> {
                buffers(server.get()).acquire(streaming ? 8192 : 65536, true).release();
                if (streaming) {
                  response.startStream("application/octet-stream").write(new byte[6000]);
                } else {
                  response.body("application/octet-stream", new byte[65536]);
                }

                staged.countDown();
                assertTrue(disconnected.await(5, TimeUnit.SECONDS));
              });

      try (var test = TestServer.start(app)) {
        var uri = test.baseUri();

        try (var peer = new Socket(uri.getHost(), uri.getPort())) {
          peer.setSoLinger(true, 0);
          var get = "GET /body HTTP/1.1\r\nHost: localhost\r\n\r\n";
          peer.getOutputStream().write(get.getBytes(StandardCharsets.US_ASCII));
          assertTrue(staged.await(5, TimeUnit.SECONDS));
        } finally {
          disconnected.countDown();
        }

        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertReleased(server.get());
      }
    }
  }

  @Test
  void releasesPendingStreamStorageWhenTheHandlerFails() throws Exception {
    var server = new AtomicReference<Server>();
    var staged = new AtomicLong();
    var app = new Shoostr().modifyServer(server::set);

    try (Closeable cleanup = app::close) {
      app.routes()
          .get(
              "/fail",
              (request, response) -> {
                var stream = response.startStream("application/octet-stream");
                var pool = buffers(server.get());
                pool.acquire(8192, true).release();
                var before = inUse(pool);
                stream.write(new byte[6000]);
                staged.set(inUse(pool) - before);
                throw new IOException("abandon pending bytes");
              });

      try (var test = TestServer.start(app)) {
        assertThrows(IOException.class, () -> test.send(request -> request.path("/fail")));
        assertEquals(8192, staged.get());
        assertReleased(server.get());
      }
    }
  }

  private static Codec retainedBytes(byte[] bytes) {
    return new TestCodec() {
      @Override
      public byte[] write(Object value) {
        return bytes;
      }
    };
  }

  private static void stageBeforeRoute(Shoostr app, AtomicReference<Server> server) {
    app.beforeRouteHandler((request, response) -> {
      buffers(server.get()).acquire(65536, true).release();
      response.body("application/octet-stream", new byte[65536]);
    });
  }

  private static ArrayByteBufferPool buffers(Server server) {
    return assertInstanceOf(ArrayByteBufferPool.class, server.getByteBufferPool());
  }

  private static long inUse(ArrayByteBufferPool pool) {
    return pool.getDirectMemory() - pool.getAvailableDirectMemory();
  }

  private static void assertReleased(Server server) {
    var pool = buffers(server);
    await()
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(() -> {
          assertEquals(0L, pool.getReserved());
          assertEquals(0L, inUse(pool));
        });
  }
}
