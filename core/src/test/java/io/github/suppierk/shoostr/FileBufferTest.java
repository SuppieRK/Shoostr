package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.LocalConnector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileBufferTest {
  @Test
  void returnsTheConnectorBufferAfterAnUncachedRangeWithOneTrailingByte(@TempDir Path root)
      throws Exception {
    var content = "0123456789abcdef".repeat(5000);
    Files.writeString(root.resolve("sample.txt"), content);
    var acquisitions = new AtomicInteger();
    var pool = trackFileBuffers(acquisitions, 32_768);
    var connector = new AtomicReference<LocalConnector>();
    var options = new Options();
    options.setPort(0);
    var app = new Shoostr(options);

    try (Closeable cleanup = app::close) {
      attachConnector(app, pool, connector);
      app.routes().staticFiles("/assets", root);
      app.start();

      var request = "GET /assets/sample.txt HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n";
      var result = connector.get().getResponse(request + "Range: bytes=17-65553\r\n\r\n");

      assertTrue(result.startsWith("HTTP/1.1 206"));
      assertEquals(content.substring(17, 65554), result.substring(result.indexOf("\r\n\r\n") + 4));
      assertEquals(1, acquisitions.get());
      await().until(() -> pool.getLeaks().isEmpty());
    }
  }

  @Test
  void borrowsFileStorageForFullDownloadsAndLeavesPathRangeProbesToJetty(@TempDir Path root)
      throws Exception {
    var content = "abcdefgh".repeat(9000);
    var file = Files.writeString(root.resolve("sample.txt"), content);
    var acquisitions = new AtomicInteger();
    var pool = trackFileBuffers(acquisitions, 8192);
    var connector = new AtomicReference<LocalConnector>();
    var options = new Options();
    options.setPort(0);
    var app = new Shoostr(options);

    try (Closeable cleanup = app::close) {
      attachConnector(app, pool, connector);
      app.routes()
          .get(
              "/download",
              (request, response) -> response.attachment(file, "text/plain", "report.txt"));
      app.start();

      var request = "GET /download HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n";
      var full = connector.get().getResponse(request + "\r\n");

      assertTrue(full.startsWith("HTTP/1.1 200"));
      assertTrue(full.contains("report.txt"));
      assertEquals(content, full.substring(full.indexOf("\r\n\r\n") + 4));
      assertEquals(1, acquisitions.get());

      var partial = connector.get().getResponse(request + "Range: bytes=3-5\r\n\r\n");

      assertTrue(partial.startsWith("HTTP/1.1 206"));
      assertEquals("def", partial.substring(partial.indexOf("\r\n\r\n") + 4));
      assertEquals(1, acquisitions.get());
      await().until(() -> pool.getLeaks().isEmpty());
    }
  }

  private static ArrayByteBufferPool.Tracking trackFileBuffers(
      AtomicInteger acquisitions, int expectedSize) {
    return new ArrayByteBufferPool.Tracking() {
      @Override
      public RetainableByteBuffer.Mutable acquire(int size, boolean direct) {
        if (size == 1 || (direct && size == expectedSize)) {
          acquisitions.incrementAndGet();
        }

        return super.acquire(size, direct);
      }
    };
  }

  private static void attachConnector(
      Shoostr app, ArrayByteBufferPool pool, AtomicReference<LocalConnector> connector) {
    app.modifyServer(server -> {
      // Separate HTTP input and header allocations from the file sizes under test.
      var factory = new HttpConnectionFactory();
      factory.setInputBufferSize(4096);
      factory.getHttpConfiguration().setResponseHeaderSize(4096);

      var local = new LocalConnector(server, null, null, pool, 1, factory);
      server.addConnector(local);
      connector.set(local);
    });
  }
}
