package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;

import io.github.suppierk.shoostr.testing.TestServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.session.ManagedSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class EarlyReplyTest {
  private static final int BODY_BYTES = 200_000;
  private static final String FIXED_LENGTH = "Content-Length: " + BODY_BYTES;

  private final CompletableFuture<RequestOutcome> replied;

  EarlyReplyTest() {
    this.replied = new CompletableFuture<>();
  }

  @ParameterizedTest
  @CsvSource({
    "/multipart, multipart/form-data; boundary=x, 200000, 413",
    "/buffered, text/plain, 400000, 413",
    "/missing, text/plain, 200000, 404"
  })
  void deliversTheRejectionWhenTheClientKeepsSendingItsBody(
      String path, String contentType, int length, int expectedStatus) throws Exception {
    try (var server = TestServer.start(earlyReplyApplication());
        var socket = connect(server)) {
      sendHeaders(socket, path, contentType, "Content-Length: " + length);
      sendBodyAfterTheReply(socket, new byte[length]);

      assertEquals(expectedStatus, replyBeforeTheEnd(socket).getStatus());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"/ignored", "/streamed", "/streamed-with-flush-hook"})
  void deliversTheWholeReplyWhenTheHandlerIgnoresTheBody(String path) throws Exception {
    try (var server = TestServer.start(earlyReplyApplication());
        var socket = connect(server)) {
      sendHeaders(socket, path, "text/plain", FIXED_LENGTH);
      sendBodyAfterTheReply(socket, new byte[BODY_BYTES]);

      assertEquals("early", replyBeforeTheEnd(socket).getContent());
    }
  }

  @Test
  void deliversTheReplyWhenTheClientKeepsSendingChunks() throws Exception {
    try (var server = TestServer.start(earlyReplyApplication());
        var socket = connect(server)) {
      sendHeaders(socket, "/ignored", "text/plain", "Transfer-Encoding: chunked");
      var chunks = "a\r\n0123456789\r\n".repeat(5_000) + "0\r\n\r\n";
      sendBodyAfterTheReply(socket, chunks.getBytes(StandardCharsets.US_ASCII));

      assertEquals("early", replyBeforeTheEnd(socket).getContent());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"/ignored", "/streamed"})
  void deliversTheReplyOverTls(String path) throws Exception {
    var store = TransportTest.testKeyStore();

    try (var server = TestServer.start(tlsApplication(store));
        var socket =
            TransportTest.trustedClientContext(store)
                .getSocketFactory()
                .createSocket(connect(server), "localhost", server.baseUri().getPort(), true)) {
      sendHeaders(socket, path, "text/plain", FIXED_LENGTH);
      sendBodyAfterTheReply(socket, new byte[BODY_BYTES]);

      assertEquals("early", replyBeforeTheEnd(socket).getContent());
    }
  }

  @Test
  void abortsWithoutWaitingWhenStreamFailsMidway() throws Exception {
    try (var server = TestServer.start(earlyReplyApplication());
        var socket = connect(server)) {
      sendHeaders(socket, "/failing-stream", "text/plain", FIXED_LENGTH);
      replied.get(3, TimeUnit.SECONDS);

      assertThrows(IOException.class, () -> keepSending(socket, Duration.ofSeconds(1)));
    }
  }

  @Test
  void closesTheConnectionWhenTheClientStopsSending() throws Exception {
    try (var server = TestServer.start(earlyReplyApplication());
        var socket = connect(server)) {
      sendHeaders(socket, "/ignored", "text/plain", FIXED_LENGTH);
      replyBeforeTheEnd(socket);

      // Any byte sent earlier would count as progress and keep the connection open.
      pause(Duration.ofMillis(2500));

      assertThrows(IOException.class, () -> keepSending(socket, Duration.ofSeconds(1)));
    }
  }

  @Test
  void keepsTheConnectionOpenWhileTheClientSendsWithinTheLimit() throws Exception {
    try (var server = TestServer.start(earlyReplyApplication());
        var socket = connect(server)) {
      sendHeaders(socket, "/ignored", "text/plain", FIXED_LENGTH);
      replied.get(3, TimeUnit.SECONDS);

      // Outlasts the first progress check, which runs after a second.
      assertDoesNotThrow(() -> keepSending(socket, Duration.ofMillis(1500)));
    }
  }

  @Test
  void disconnectsClientThatKeepsSendingPastTheConfiguredLimit() throws Exception {
    var options = new Options();
    options.setEarlyReplyTimeout(Duration.ofMillis(100));

    try (var server = TestServer.start(earlyReplyApplication(options));
        var socket = connect(server)) {
      sendHeaders(socket, "/ignored", "text/plain", FIXED_LENGTH);
      replied.get(3, TimeUnit.SECONDS);

      assertThrows(IOException.class, () -> keepSending(socket, Duration.ofMillis(900)));
    }
  }

  @Test
  void deliversTheReplyUnderTheLongestConfigurableLimit() throws Exception {
    var options = new Options();
    options.setEarlyReplyTimeout(Duration.ofMillis(Long.MAX_VALUE));

    try (var server = TestServer.start(earlyReplyApplication(options));
        var socket = connect(server)) {
      sendHeaders(socket, "/ignored", "text/plain", FIXED_LENGTH);
      sendBodyAfterTheReply(socket, new byte[BODY_BYTES]);

      assertEquals("early", replyBeforeTheEnd(socket).getContent());
    }
  }

  @Test
  void shutsDownPromptlyWhileRejectedClientKeepsSending() throws Exception {
    try (var server = TestServer.start(earlyReplyApplication());
        var socket = connect(server);
        var senderExecutor = Executors.newSingleThreadExecutor()) {
      sendHeaders(socket, "/ignored", "text/plain", FIXED_LENGTH);
      replyBeforeTheEnd(socket);
      var sending =
          senderExecutor.submit(() -> {
            keepSending(socket, Duration.ofSeconds(10));
            return null;
          });

      try {
        assertTimeout(Duration.ofSeconds(3), server::close);
      } finally {
        socket.close();
        sending.cancel(true);
      }
    }
  }

  @Test
  void releasesTheSessionBeforeLingeringClientFinishes() throws Exception {
    var used = new CompletableFuture<ManagedSession>();
    var app = earlyReplyApplication().sessions();
    app.routes()
        .post(
            "/session",
            (request, response) -> {
              used.complete((ManagedSession) request.getOrCreateSession());
              response.text("early");
            });

    try (var server = TestServer.start(app);
        var socket = connect(server)) {
      sendHeaders(socket, "/session", "text/plain", FIXED_LENGTH);
      replyBeforeTheEnd(socket);

      // A silent client keeps the connection for at least a second.
      var session = used.get(3, TimeUnit.SECONDS);
      await()
          .pollInterval(Duration.ofMillis(10))
          .atMost(Duration.ofMillis(500))
          .until(() -> session.getRequests() == 0);
    }
  }

  private Shoostr tlsApplication(KeyStore store) {
    return earlyReplyApplication()
        .tls(tls -> {
          tls.setKeyStore(store);
          tls.setKeyStorePassword("changeit");
        });
  }

  private Shoostr earlyReplyApplication() {
    return earlyReplyApplication(new Options());
  }

  private Shoostr earlyReplyApplication(Options options) {
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(100L);
    multipart.setMaxBytes(1000L);

    options.setMaxRequestBytes(300_000);
    options.setMultipart(multipart);

    return new Shoostr(options)
        .afterRequest(replied::complete)
        .routes(routes ->
            routes
                .post("/multipart", (request, response) -> request.files())
                .post("/buffered", (request, response) -> request.bodyBytes())
                .post("/ignored", (request, response) -> response.text("early"))
                .post("/streamed", EarlyReplyTest::stream)
                .post("/failing-stream", EarlyReplyTest::failMidway)
                .post(
                    "/streamed-with-flush-hook",
                    EarlyReplyTest::stream,
                    lifecycle -> lifecycle.afterResponseFlush((request, response) -> {})));
  }

  private static void stream(Request request, Response response) throws IOException {
    response.startStream("text/plain").write("early");
  }

  private static void failMidway(Request request, Response response) throws IOException {
    response.startStream("text/plain").write("partial").flush();
    throw new IOException("Source failed");
  }

  private static Socket connect(TestServer server) throws IOException {
    var socket = new Socket();
    var port = server.baseUri().getPort();
    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 3000);
    socket.setSoTimeout(3000);

    return socket;
  }

  private static void sendHeaders(Socket socket, String path, String contentType, String framing)
      throws IOException {
    var headers = requestHeaders(path, contentType, framing);
    socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
  }

  private static String requestHeaders(String path, String contentType, String framing) {
    return String.join(
        "\r\n",
        "POST " + path + " HTTP/1.1",
        "Host: localhost",
        "Content-Type: " + contentType,
        framing,
        "",
        "");
  }

  private void sendBodyAfterTheReply(Socket socket, byte[] body) throws Exception {
    replied.get(3, TimeUnit.SECONDS);

    // A premature close answers the first half with a reset, which discards the unread reply.
    var half = body.length / 2;
    socket.getOutputStream().write(body, 0, half);
    pause(Duration.ofMillis(100));
    socket.getOutputStream().write(body, half, body.length - half);
  }

  private static HttpTester.Response replyBeforeTheEnd(Socket socket) throws IOException {
    var reply = HttpTester.parseResponse(HttpTester.from(socket.getInputStream()));

    assertNotNull(reply);
    assertEquals(-1, socket.getInputStream().read());

    return reply;
  }

  private static void keepSending(Socket socket, Duration duration) throws IOException {
    var end = System.nanoTime() + duration.toNanos();
    while (System.nanoTime() < end) {
      socket.getOutputStream().write(0);
      pause(Duration.ofMillis(20));
    }
  }

  private static void pause(Duration duration) {
    await().pollDelay(duration).until(() -> true);
  }
}
