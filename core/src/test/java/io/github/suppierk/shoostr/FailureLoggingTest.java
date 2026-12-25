package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.suppierk.shoostr.http.exceptions.BadRequestException;
import io.github.suppierk.shoostr.testing.TestServer;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.eclipse.jetty.io.EofException;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class FailureLoggingTest {
  private static final Logger LOGGER = Logger.getLogger(Shoostr.class.getName());

  private RecordingLogHandler recorded;
  private Shoostr app;

  @BeforeEach
  void prepare() {
    recorded = new RecordingLogHandler();
    LOGGER.addHandler(recorded);
    app =
        new Shoostr()
            .modifyServer(
                nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));
  }

  @AfterEach
  void close() throws Exception {
    try {
      app.close();
    } finally {
      LOGGER.removeHandler(recorded);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void logsAnUnhandledExceptionWithItsMethodAndRoutePatternButNotTheRequestUrl(boolean observed)
      throws Exception {
    if (observed) {
      app.afterRequest(outcome -> {});
    }

    var failure = new IllegalStateException("inventory unavailable");
    app.routes()
        .get(
            "/items/{id}",
            (request, response) -> {
              throw failure;
            });

    try (var test = TestServer.start(app)) {
      var result = test.send(request -> request.path("/items/7?token=private"));

      assertEquals(500, result.statusCode());
      var entry = recorded.entriesFor(failure).getFirst();
      assertEquals(1, recorded.entriesFor(failure).size());
      assertEquals(Level.SEVERE, entry.getLevel());
      assertEquals("Unhandled failure in GET /items/{id}", entry.getMessage());
      assertSame(failure, entry.getThrown());
    }
  }

  @Test
  void logsBothTheOriginalFailureAndTheRendererThatFailedToPresentIt() throws Exception {
    var failure = new IllegalStateException("inventory unavailable");
    var rendererFailure = new BadRequestException("renderer failed");
    app.exception(
        IllegalStateException.class,
        (ignored, request, response) -> {
          throw rendererFailure;
        });
    app.routes()
        .get(
            "/items",
            (request, response) -> {
              throw failure;
            });

    try (var test = TestServer.start(app)) {
      assertEquals(500, test.send(request -> request.path("/items")).statusCode());
      assertEquals(List.of("Unhandled failure in GET /items"), recorded.messagesFor(failure));
      assertEquals(
          List.of("Exception renderer failed in GET /items"),
          recorded.messagesFor(rendererFailure));
    }
  }

  @Test
  void logsFailureThatTruncatesStartedResponse() throws Exception {
    var failure = new IllegalStateException("source failed");
    app.routes()
        .get(
            "/export",
            (request, response) -> {
              response.startStream("text/plain").write(new byte[] {1}).flush();
              throw failure;
            });

    try (var test = TestServer.start(app)) {
      assertThrows(IOException.class, () -> test.send(request -> request.path("/export")));
      assertEquals(List.of("Unhandled failure in GET /export"), recorded.messagesFor(failure));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void logsAnErrorThatClosesTheConnection(boolean inRenderer) throws Exception {
    var original = new IllegalStateException("inventory unavailable");
    var failure = new IllegalAccessError("broken invariant");
    app.exception(
        IllegalStateException.class,
        (ignored, request, response) -> {
          throw failure;
        });
    app.routes()
        .post(
            "/items",
            (request, response) -> {
              if (inRenderer) {
                throw original;
              }

              throw failure;
            });

    try (var test = TestServer.start(app)) {
      assertThrows(
          IOException.class, () -> test.send(request -> request.path("/items").method("POST")));
      assertEquals(1, recorded.entriesFor(failure).size());
      assertEquals(inRenderer ? 1 : 0, recorded.entriesFor(original).size());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"rethrown", "wrapped", "ignored"})
  void staysSilentWhenTheClientLeavesDuringResponse(String handling) throws Exception {
    var outcome = new CompletableFuture<RequestOutcome>();
    app.afterRequest(outcome::complete);
    app.routes()
        .get(
            "/feed",
            (request, response) -> {
              var stream = response.startStream("text/plain");

              try {
                writeForever(stream);
              } catch (IOException disconnected) {
                if ("wrapped".equals(handling)) {
                  throw new UncheckedIOException(disconnected);
                }

                if ("rethrown".equals(handling)) {
                  throw disconnected;
                }
              }
            });
    app.start();

    try (var client = new Socket(InetAddress.getLoopbackAddress(), app.port())) {
      requestFeed(client);
      assertEquals('H', client.getInputStream().read());
    }

    assertClientFailureIsNotLogged(outcome);
  }

  @Test
  void staysSilentForAnHttpExceptionAfterTheResponseStarts() throws Exception {
    var failure = new BadRequestException("upload ended early");
    app.routes()
        .get(
            "/export",
            (request, response) -> {
              response.startStream("text/plain").write(new byte[] {1}).flush();
              throw failure;
            });

    try (var test = TestServer.start(app)) {
      assertThrows(IOException.class, () -> test.send(request -> request.path("/export")));
      assertEquals(List.of(), recorded.messagesFor(failure));
    }
  }

  @Test
  void logsAnAfterFlushFailureThatTheClientCannotSee() throws Exception {
    var failure = new IllegalStateException("audit failed");
    var finished = new CompletableFuture<RequestOutcome>();
    app.afterResponseFlush((request, response) -> {
      throw failure;
    });
    app.afterRequest(finished::complete);
    app.routes().get("/items", (request, response) -> response.text("sent"));

    try (var test = TestServer.start(app)) {
      assertEquals(200, test.send(request -> request.path("/items")).statusCode());
      finished.get(5, TimeUnit.SECONDS);
      assertEquals(
          List.of("After-flush callback failed in GET /items"), recorded.messagesFor(failure));
    }
  }

  @Test
  void staysSilentWhenAnHttp2ClientCancelsResponse() throws Exception {
    var outcome = new CompletableFuture<RequestOutcome>();
    var options = new Options();
    options.setHttp2(true);
    var http2App = new Shoostr(options);

    try (Closeable appCleanup = http2App::close) {
      http2App.afterRequest(outcome::complete);
      http2App
          .routes()
          .get("/feed", (request, response) -> writeForever(response.startStream("text/plain")));

      try (var test =
          TestServer.start(http2App, client -> client.version(HttpClient.Version.HTTP_2))) {
        var result =
            test.send(request -> request.path("/feed"), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(HttpClient.Version.HTTP_2, result.version());
        result.body().close();

        assertClientFailureIsNotLogged(outcome);
      }
    }
  }

  private void writeForever(Response.Stream stream) throws IOException {
    while (true) {
      stream.write(new byte[1024]).flush();
    }
  }

  @Test
  void logsHookFailureThatPreventsAnErrorResponse() throws Exception {
    var failure = new IllegalStateException("signing key unavailable");
    app.beforeResponseFlush((request, response) -> {
      throw failure;
    });
    app.routes()
        .post(
            "/items",
            (request, response) -> {
              throw new BadRequestException("invalid item");
            });

    try (var test = TestServer.start(app)) {
      assertThrows(
          IOException.class, () -> test.send(request -> request.path("/items").method("POST")));
      assertEquals(List.of("Error response failed in POST /items"), recorded.messagesFor(failure));
    }
  }

  @Test
  void logsFailureBeforeTheRouteBecomesActiveWithoutClaimingThePathIsUnmatched() throws Exception {
    var failure = new IllegalStateException("policy unavailable");
    app.onRequestHeaders((request, response) -> {
      throw failure;
    });
    app.routes().get("/items/{id}", (request, response) -> response.text("item"));

    try (var test = TestServer.start(app)) {
      assertEquals(500, test.send(request -> request.path("/items/7")).statusCode());
      assertEquals(List.of("Unhandled failure in GET request"), recorded.messagesFor(failure));
    }
  }

  @Test
  void logsAnUpstreamDisconnectThatInterruptsStartedResponse() throws Exception {
    var failure = new EofException("upstream closed");
    app.routes()
        .get(
            "/proxy",
            (request, response) -> {
              response.startStream("text/plain").write(new byte[] {1}).flush();
              throw failure;
            });

    try (var test = TestServer.start(app)) {
      assertThrows(IOException.class, () -> test.send(request -> request.path("/proxy")));
      assertEquals(List.of("Unhandled failure in GET /proxy"), recorded.messagesFor(failure));
    }
  }

  @Test
  void staysSilentWhenTheClientStopsReadingUntilTheIdleTimeout() throws Exception {
    var outcome = new CompletableFuture<RequestOutcome>();
    app.modifyServer(
        nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setIdleTimeout(500));
    app.afterRequest(outcome::complete);
    app.routes()
        .get("/feed", (request, response) -> writeForever(response.startStream("text/plain")));
    app.start();

    try (var client = new Socket(InetAddress.getLoopbackAddress(), app.port())) {
      requestFeed(client);

      assertClientFailureIsNotLogged(outcome);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void logsWebSocketFactoryFailure(boolean fatal) throws Exception {
    var exception = new IllegalStateException("session store unavailable");
    var error = new IllegalAccessError("broken session store");
    app.routes()
        .websocket(
            "/socket",
            (request, response) -> {
              if (fatal) {
                throw error;
              }

              throw exception;
            });
    app.start();
    var socketUri = URI.create("ws://127.0.0.1:" + app.port() + "/socket");

    try (var client = HttpClient.newHttpClient()) {
      var connection =
          client.newWebSocketBuilder().buildAsync(socketUri, new WebSocket.Listener() {});

      assertThrows(ExecutionException.class, () -> connection.get(5, TimeUnit.SECONDS));
      assertEquals(
          List.of("Unhandled failure in GET /socket"),
          recorded.messagesFor(fatal ? error : exception));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void staysSilentWhenTheClientLeavesDuringUpload(boolean http2) throws Exception {
    var outcome = new CompletableFuture<RequestOutcome>();
    var options = new Options();
    options.setHttp2(true);
    var uploadApp = new Shoostr(options);

    try (Closeable appCleanup = uploadApp::close) {
      uploadApp.afterRequest(outcome::complete);
      uploadApp
          .routes()
          .post(
              "/upload",
              (request, response) -> {
                response.startStream("text/plain");
                request.input().readAllBytes();
              });
      uploadApp.start();

      if (http2) {
        // The open connection keeps the cancelled stream separate from server shutdown.
        try (var client = new RawHttp2Client(uploadApp.port())) {
          client.open(RawHttp2Client.request("POST", "/upload"), List.of());
          client.cancelLatestStream();
          assertClientFailureIsNotLogged(outcome);
        }
      } else {
        startUploadAndLeave(uploadApp.port());
        assertClientFailureIsNotLogged(outcome);
      }
    }
  }

  @Test
  void staysSilentWhenAnHttp2ClientCancelsUploadBeforeTheResponseStarts() throws Exception {
    var reading = new CompletableFuture<Void>();
    var outcome = new CompletableFuture<RequestOutcome>();
    var options = new Options();
    options.setHttp2(true);
    var uploadApp = new Shoostr(options);

    try (Closeable appCleanup = uploadApp::close) {
      uploadApp.afterRequest(outcome::complete);
      uploadApp
          .routes()
          .post(
              "/upload",
              (request, response) -> {
                reading.complete(null);
                request.input().readAllBytes();
              });
      uploadApp.start();

      try (var client = new RawHttp2Client(uploadApp.port())) {
        client.openWithoutReply(RawHttp2Client.request("POST", "/upload"));
        reading.get(5, TimeUnit.SECONDS);
        client.cancelLatestStream();
        assertClientFailureIsNotLogged(outcome);
      }
    }
  }

  private void startUploadAndLeave(int port) throws IOException {
    try (var client = new Socket(InetAddress.getLoopbackAddress(), port)) {
      client
          .getOutputStream()
          .write(
              "POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: 9\r\n\r\npart"
                  .getBytes(StandardCharsets.US_ASCII));
      assertEquals('H', client.getInputStream().read());
    }
  }

  private void assertClientFailureIsNotLogged(CompletableFuture<RequestOutcome> outcome)
      throws Exception {
    var failure = outcome.get(10, TimeUnit.SECONDS).applicationFailure();
    assertNotNull(failure);
    assertEquals(List.of(), recorded.messagesFor(failure));
  }

  private void requestFeed(Socket client) throws IOException {
    client
        .getOutputStream()
        .write("GET /feed HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
  }

  private static final class RecordingLogHandler extends Handler {
    private final List<LogRecord> entries;

    private RecordingLogHandler() {
      this.entries = new CopyOnWriteArrayList<>();
    }

    @SuppressWarnings("ReferenceEquality") // Other tests can log through the same logger.
    private List<LogRecord> entriesFor(Throwable failure) {
      return entries.stream().filter(entry -> entry.getThrown() == failure).toList();
    }

    private List<String> messagesFor(Throwable failure) {
      return entriesFor(failure).stream().map(LogRecord::getMessage).toList();
    }

    @Override
    public void publish(LogRecord entry) {
      entries.add(entry);
    }

    @Override
    public void flush() {
      /* Captures records immediately. */
    }

    @Override
    public void close() {
      /* Holds no resources. */
    }
  }
}
