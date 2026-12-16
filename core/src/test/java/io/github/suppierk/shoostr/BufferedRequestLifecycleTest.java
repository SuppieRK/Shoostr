package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.http.HttpHeaders;
import io.github.suppierk.shoostr.http.HttpStatusCodes;
import io.github.suppierk.shoostr.http.MediaType;
import io.github.suppierk.shoostr.http.exceptions.AuthenticationRequiredException;
import io.github.suppierk.shoostr.http.exceptions.BadRequestException;
import io.github.suppierk.shoostr.http.exceptions.ContentTooLargeException;
import io.github.suppierk.shoostr.testing.TestServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.api.Session;
import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.client.HTTP2Client;
import org.eclipse.jetty.http2.frames.DataFrame;
import org.eclipse.jetty.http2.frames.HeadersFrame;
import org.eclipse.jetty.http2.frames.ResetFrame;
import org.eclipse.jetty.io.QuietException;
import org.eclipse.jetty.server.HttpStream;
import org.eclipse.jetty.server.Request.Wrapper;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class BufferedRequestLifecycleTest {
  private static final String PAYLOAD = "01234567890123456789012345678901";
  @TempDir Path temporaryDirectory;

  private static Http2Response http2Request(
      Session connection, Shoostr app, String method, String path, byte[] body) throws Exception {
    var response = new Http2Response();
    var request = createRequestForHttp2Request(method, app, path);
    var stream =
        connection
            .newStream(new HeadersFrame(request, null, body.length == 0), response)
            .get(3, TimeUnit.SECONDS);
    if (body.length > 0) {
      stream
          .data(new DataFrame(stream.getId(), ByteBuffer.wrap(body), true))
          .get(3, TimeUnit.SECONDS);
    }

    return response;
  }

  private static org.eclipse.jetty.http.MetaData.Request createRequestForHttp2Request(
      String method, Shoostr app, String path) {
    return new MetaData.Request(
        method,
        HttpURI.from("http://127.0.0.1:" + app.port() + path),
        HttpVersion.HTTP_2,
        HttpFields.EMPTY);
  }

  private static Shoostr app() {
    return app(false);
  }

  private static Shoostr app(boolean http2) {
    var configuredOptions = new Options();
    configuredOptions.setMaxRequestBytes(16);
    configuredOptions.setMaxResponseBytes(1024);
    configuredOptions.setStreamBufferBytes(64);
    configuredOptions.setMaxParameters(1000);
    configuredOptions.setMultipart(new MultipartOptions());
    configuredOptions.setHttp2(http2);

    return new Shoostr(configuredOptions)
        .modifyServer(nativeServer -> {
          var nativeConnector = (ServerConnector) nativeServer.getConnectors()[0];
          nativeConnector.setHost("127.0.0.1");
          nativeConnector.setPort(0);
          nativeConnector.setIdleTimeout(30_000);
        });
  }

  private static void routes(
      Shoostr app,
      LinkedBlockingQueue<RequestOutcome> outcomes,
      LinkedBlockingQueue<ContentTooLargeException> rejections) {
    app.afterRequest(outcomes::add);
    app.exception(
        ContentTooLargeException.class,
        (failure, request, response) -> {
          rejections.add(failure);

          assertThrows(ContentTooLargeException.class, request::bodyBytes);

          response.setHeader("X-Peer-Port", peerPort(request));
          response.text("too large");
        });
    app.routes().post("/body", (request, response) -> response.text(request.bodyText()));
    app.routes().get("/ok", (request, response) -> response.text(peerPort(request)));
  }

  private static String peerPort(Request request) {
    return Integer.toString(((InetSocketAddress) request.remoteAddress().orElseThrow()).getPort());
  }

  private static void connect(Socket socket, int port) throws IOException {
    socket.setSoTimeout(3000);
    socket.connect(new InetSocketAddress(InetAddress.getAllByName("127.0.0.1")[0], port), 3000);
  }

  private static HttpTester.Response receive(HttpTester.Input input) throws IOException {
    var response = HttpTester.parseResponse(input);

    assertNotNull(response);

    return response;
  }

  private static RequestOutcome completed(LinkedBlockingQueue<RequestOutcome> outcomes)
      throws InterruptedException {
    var outcome = outcomes.poll(3, TimeUnit.SECONDS);

    assertNotNull(outcome);

    return outcome;
  }

  private static void assertSuccessfulCompletion(LinkedBlockingQueue<RequestOutcome> outcomes)
      throws InterruptedException {
    var outcome = completed(outcomes);

    assertEquals(200, outcome.statusCode());
    assertNull(outcome.applicationFailure());
    assertNull(outcome.transportFailure());
  }

  @Test
  void preservesCustomizedInputDisposalForAnEmptyRequest() throws Exception {
    var app = app();
    var discarded = new CompletableFuture<Boolean>();

    try (Closeable cleanup = app::close) {
      app.modifyHttpConfiguration(config ->
          config.addCustomizer((request, headers) ->
              new Wrapper(request) {
                @Override
                public boolean consumeAvailable() {
                  var consumed = super.consumeAvailable();
                  discarded.complete(consumed);
                  return consumed;
                }
              }));
      app.routes().get("/empty", (request, response) -> response.text("ok"));

      try (var test = TestServer.start(app)) {
        var result = test.send(request -> request.path("/empty"));

        assertEquals(200, result.statusCode());
        assertTrue(discarded.getNow(false));
      }
    }
  }

  @Test
  void advertisesClosureEvenForEmptyInputWhenJettyDisablesDiscardReads() throws Exception {
    var app = app();

    try (Closeable cleanup = app::close) {
      app.modifyHttpConfiguration(config -> config.setMaxUnconsumedRequestContentReads(0));
      app.routes().get("/empty", (request, response) -> response.text("ok"));

      try (var test = TestServer.start(app);
          var socket = new Socket()) {
        connect(socket, test.baseUri().getPort());
        var request = "GET /empty HTTP/1.1\r\nHost: localhost\r\n\r\n";
        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        var result = receive(HttpTester.from(socket.getInputStream()));

        assertEquals(200, result.getStatus());
        assertEquals("ok", result.getContent());
        assertEquals("close", result.get(HttpHeaders.CONNECTION.value()));
        assertEquals(-1, socket.getInputStream().read());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "200, false, HTTP/1.1",
    "307, false, HTTP/1.1",
    "200, true, HTTP/1.1",
    "307, true, HTTP/1.1",
    "200, true, HTTP/1.0"
  })
  void advertisesConnectionClosureWhenFiniteOutputLeavesRequestBytesUnavailable(
      int status, boolean afterFlush, String protocol) throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup = app::close) {
        if (afterFlush) {
          app.afterResponseFlush((request, response) -> {});
        }

        app.routes()
            .post(
                "/finite",
                (request, response) -> {
                  if (status == 307) {
                    response.redirect("/next", HttpStatusCodes.TEMPORARY_REDIRECT);
                  } else {
                    response.text("ok");
                  }
                });

        try (var test = TestServer.start(app);
            var socket = new Socket()) {
          connect(socket, test.baseUri().getPort());
          socket
              .getOutputStream()
              .write(
                  ("POST /finite "
                          + protocol
                          + "\r\nHost: localhost\r\nContent-Length: 32\r\n"
                          + "Connection: keep-alive\r\n\r\n")
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var result = receive(HttpTester.from(socket.getInputStream()));

          assertEquals(status, result.getStatus());
          assertEquals("close", result.get(HttpHeaders.CONNECTION.value()));
          assertEquals(-1, socket.getInputStream().read());
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void advertisesConnectionClosureBeforeSendingFileWithUnavailableRequestBytes(boolean afterFlush)
      throws Exception {
    var file = temporaryDirectory.resolve("finite.txt");
    Files.writeString(file, "file content");

    {
      var app = new Shoostr();

      try (Closeable appCleanup1 = app::close) {
        if (afterFlush) {
          app.afterResponseFlush((request, response) -> {});
        }

        app.routes().post("/file", (request, response) -> response.file(file, "text/plain"));

        try (var test = TestServer.start(app);
            var socket = new Socket()) {
          connect(socket, test.baseUri().getPort());
          socket
              .getOutputStream()
              .write(
                  "POST /file HTTP/1.1\r\nHost: localhost\r\nContent-Length: 32\r\n\r\n"
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var result = receive(HttpTester.from(socket.getInputStream()));

          assertEquals(200, result.getStatus());
          assertEquals("file content", result.getContent());
          assertEquals("close", result.get(HttpHeaders.CONNECTION.value()));
          assertEquals(-1, socket.getInputStream().read());
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "false, true", "true, true"})
  void leavesTheFirstBodyReadAvailableToPostFlushCallbacks(boolean streamed, boolean chunked)
      throws Exception {
    var observed = new CompletableFuture<String>();

    {
      var app = new Shoostr();

      try (Closeable appCleanup2 = app::close) {
        app.afterResponseFlush((request, response) -> {
          if (streamed) {
            try (var input = request.input()) {
              observed.complete(new String(input.readAllBytes(), StandardCharsets.US_ASCII));
            }
          } else {
            observed.complete(request.bodyText());
          }
        });
        app.routes().post("/body", (request, response) -> response.text("ok"));

        try (var test = TestServer.start(app);
            var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
          var bytes = PAYLOAD.getBytes(StandardCharsets.US_ASCII);

          var publisher =
              chunked
                  ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))
                  : HttpRequest.BodyPublishers.ofByteArray(bytes);
          var result =
              sendResultForLeavesTheFirstBodyReadAvailableToPostFlushCallbacks(
                  client, test, publisher);

          assertEquals(200, result.statusCode());
          assertEquals("ok", result.body());
          assertEquals("close", result.headers().firstValue("Connection").orElseThrow());
          assertEquals(PAYLOAD, observed.get(3, TimeUnit.SECONDS));
        }
      }
    }
  }

  private HttpResponse<String> sendResultForLeavesTheFirstBodyReadAvailableToPostFlushCallbacks(
      HttpClient client, TestServer test, BodyPublisher publisher)
      throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(test.baseUri().resolve("body"))
            .timeout(Duration.ofSeconds(3))
            .POST(publisher)
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "false, true", "true, true"})
  void reusesConnectionsForBodylessOrConsumedFiniteRequests(boolean afterFlush, boolean post)
      throws Exception {
    var before = new CompletableFuture<String>();
    var after = new CompletableFuture<String>();

    {
      var app = new Shoostr();

      try (Closeable appCleanup3 = app::close) {
        app.beforeResponseFlush((request, response) -> before.complete(request.bodyText()));
        if (afterFlush) {
          app.afterResponseFlush((request, response) -> after.complete(request.bodyText()));
        }

        app.routes()
            .post("/first", (request, response) -> response.text(peerPort(request)))
            .get("/first", (request, response) -> response.text(peerPort(request)))
            .get("/next", (request, response) -> response.text(peerPort(request)));

        try (var test = TestServer.start(app);
            var socket = new Socket()) {
          connect(socket, test.baseUri().getPort());
          var input = HttpTester.from(socket.getInputStream());
          var outgoing =
              post
                  ? "POST /first HTTP/1.1\r\nHost: localhost\r\nContent-Length: 32\r\n\r\n"
                      + PAYLOAD
                  : "GET /first HTTP/1.1\r\nHost: localhost\r\n\r\n";
          socket.getOutputStream().write(outgoing.getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var first = receive(input);

          assertEquals(200, first.getStatus());
          assertNull(first.get(HttpHeaders.CONNECTION.value()));
          assertEquals(post ? PAYLOAD : "", before.get(3, TimeUnit.SECONDS));

          if (afterFlush) {
            assertEquals(post ? PAYLOAD : "", after.get(3, TimeUnit.SECONDS));
          }

          socket
              .getOutputStream()
              .write(
                  "GET /next HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var next = receive(input);

          assertEquals(200, next.getStatus());
          assertEquals(first.getContent(), next.getContent());
          assertEquals(Integer.toString(socket.getLocalPort()), next.getContent());
        }
      }
    }
  }

  @Test
  void closesConsumedChunkedInputWhenPostFlushCallbacksRetainRequestAccess() throws Exception {
    var observed = new CompletableFuture<String>();

    {
      var app = new Shoostr();

      try (Closeable appCleanup4 = app::close) {
        app.beforeResponseFlush((request, response) -> request.bodyText());
        app.afterResponseFlush((request, response) -> observed.complete(request.bodyText()));
        app.routes().post("/body", (request, response) -> response.text("ok"));

        try (var test = TestServer.start(app);
            var socket = new Socket()) {
          connect(socket, test.baseUri().getPort());
          socket
              .getOutputStream()
              .write(
                  ("POST /body HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n"
                          + "20\r\n"
                          + PAYLOAD
                          + "\r\n0\r\n\r\n")
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var result = receive(HttpTester.from(socket.getInputStream()));

          assertEquals(200, result.getStatus());
          assertEquals("ok", result.getContent());
          assertEquals("close", result.get(HttpHeaders.CONNECTION.value()));
          assertEquals(PAYLOAD, observed.get(3, TimeUnit.SECONDS));
          assertEquals(-1, socket.getInputStream().read());
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void leavesRequestInputReadableAfterAnEarlyStreamingFlush(boolean afterFlush) throws Exception {
    var flushed = new CompletableFuture<Void>();

    {
      var app = new Shoostr();

      try (Closeable appCleanup5 = app::close) {
        if (afterFlush) {
          app.afterResponseFlush((request, response) -> {});
        }

        app.routes()
            .post(
                "/stream",
                (request, response) -> {
                  var output = response.startStream("text/plain");
                  output.write("A");
                  output.flush();
                  flushed.complete(null);

                  try (var input = request.input()) {
                    output.write(input.readAllBytes());
                  }
                });

        try (var test = TestServer.start(app);
            var socket = new Socket()) {
          connect(socket, test.baseUri().getPort());
          socket
              .getOutputStream()
              .write(
                  """
                  POST /stream HTTP/1.1\r
                  Host: localhost\r
                  Transfer-Encoding: chunked\r
                  \r
                  1\r
                  x\r
                  """
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          flushed.get(3, TimeUnit.SECONDS);
          socket.getOutputStream().write("1\r\ny\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var result = receive(HttpTester.from(socket.getInputStream()));

          assertEquals(200, result.getStatus());
          assertEquals("Axy", result.getContent());
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false,32", "true,32", "false,0", "true,0", "false,-1", "true,-1"})
  void keepsHttp2ConnectionsAvailableAfterFiniteResponsesWithUnreadInput(
      boolean afterFlush, int declaredLength) throws Exception {
    var configuredOptions = new Options();
    configuredOptions.setHttp2(true);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup6 = app::close;
          var client = new HTTP2Client()) {

        if (afterFlush) {
          app.afterResponseFlush((request, response) -> {});
        }

        app.routes()
            .post(
                "/early",
                (request, response) ->
                    response.setHeader("X-Peer-Port", peerPort(request)).text("ok"))
            .get("/next", (request, response) -> response.text(peerPort(request)));

        try (var test = TestServer.start(app)) {
          client.setConnectTimeout(3000);
          client.setIdleTimeout(3000);
          client.start();
          var connection =
              createConnectionForKeepsHttp2ConnectionsAvailableAfterFiniteResponsesWithUnreadInput(
                  client, app);
          var response = new Http2Response();
          var request =
              createRequestForKeepsHttp2ConnectionsAvailableAfterFiniteResponsesWithUnreadInput(
                  test, declaredLength);
          connection
              .newStream(new HeadersFrame(request, null, false), response)
              .get(3, TimeUnit.SECONDS);
          var headers = response.headers.get(3, TimeUnit.SECONDS);

          assertEquals(200, headers.getStatus());
          assertEquals(HttpVersion.HTTP_2, headers.getHttpVersion());
          assertNull(headers.getHttpFields().get(HttpHeaders.CONNECTION.value()));
          assertEquals("ok", response.body.get(3, TimeUnit.SECONDS));

          var next = http2Request(connection, app, "GET", "/next", new byte[0]);

          assertEquals(200, next.headers.get(3, TimeUnit.SECONDS).getStatus());
          assertEquals(
              headers.getHttpFields().get("X-Peer-Port"), next.body.get(3, TimeUnit.SECONDS));
        }
      }
    }
  }

  private Session
      createConnectionForKeepsHttp2ConnectionsAvailableAfterFiniteResponsesWithUnreadInput(
          HTTP2Client client, Shoostr app)
          throws InterruptedException, ExecutionException, TimeoutException, UnknownHostException {
    return client
        .connect(
            null,
            new InetSocketAddress(InetAddress.getAllByName("127.0.0.1")[0], app.port()),
            new Session.Listener() {})
        .get(3, TimeUnit.SECONDS);
  }

  private org.eclipse.jetty.http.MetaData.Request
      createRequestForKeepsHttp2ConnectionsAvailableAfterFiniteResponsesWithUnreadInput(
          TestServer test, int declaredLength) {
    var fields = HttpFields.build();
    if (declaredLength >= 0) {
      fields.put(HttpHeaders.CONTENT_LENGTH.value(), Integer.toString(declaredLength));
    }

    return new MetaData.Request(
        "POST",
        HttpURI.from(test.baseUri().resolve("early").toString()),
        HttpVersion.HTTP_2,
        fields);
  }

  @ParameterizedTest
  @CsvSource({"404,false", "404,true", "405,false", "405,true"})
  void advertisesConnectionClosureWhenRoutingRejectsAnUnavailableBody(int status, boolean streaming)
      throws Exception {
    {
      var app =
          new Shoostr()
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup7 = app::close) {
        if (streaming) {
          app.status(
              status, (request, response) -> response.startStream("text/plain").write("missing"));
        }

        app.routes().get("/get-only", (ignored, response) -> response.text("unexpected"));
        app.start();

        try (var socket = new Socket()) {
          connect(socket, app.port());
          var path = status == 404 ? "/missing" : "/get-only";
          socket
              .getOutputStream()
              .write(
                  ("POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 32\r\n\r\n")
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var rejected = receive(HttpTester.from(socket.getInputStream()));

          assertEquals(status, rejected.getStatus());
          assertEquals("close", rejected.get(HttpHeaders.CONNECTION.value()));
          assertEquals(-1, socket.getInputStream().read());
        }
      }
    }
  }

  @Test
  void leavesRejectedBodyReadableByBeforeFlushCallbacks() throws Exception {
    var observedBody = new AtomicReference<String>();
    var authentication = createAuthenticationForLeavesRejectedBodyReadableByBeforeFlushCallbacks();

    {
      var app = new Shoostr();

      try (Closeable appCleanup8 = app::close) {
        app.beforeResponseFlush((request, ignoredResponse) -> observedBody.set(request.bodyText()))
            .routes()
            .post(
                "/body",
                (ignoredRequest, response) -> response.text("unexpected"),
                extensions -> extensions.withExtension(authentication));

        try (var test = TestServer.start(app)) {
          var result = sendResultForLeavesRejectedBodyReadableByBeforeFlushCallbacks(test);

          assertEquals(401, result.statusCode());
          assertEquals(PAYLOAD, observedBody.get());
        }
      }
    }
  }

  private AuthenticationExtension
      createAuthenticationForLeavesRejectedBodyReadableByBeforeFlushCallbacks() {
    return new AuthenticationExtension() {
      @Override
      public void handle(Request request, Response response) {
        throw new AuthenticationRequiredException("Basic realm=\"test\"");
      }
    };
  }

  private HttpResponse<byte[]> sendResultForLeavesRejectedBodyReadableByBeforeFlushCallbacks(
      TestServer test) throws IOException, InterruptedException {
    return test.send(request ->
        request.path("/body").method("POST").body(PAYLOAD.getBytes(StandardCharsets.US_ASCII)));
  }

  @Test
  void leavesRejectedBodyReadableByCustomAuthenticationErrorRenderer() throws Exception {
    var authentication =
        createAuthenticationForLeavesRejectedBodyReadableByCustomAuthenticationErrorRenderer();

    {
      var app = new Shoostr();

      try (Closeable appCleanup9 = app::close) {
        app.exception(
                AuthenticationRequiredException.class,
                (ignoredFailure, request, response) -> response.text(request.bodyText()))
            .routes()
            .post(
                "/body",
                (ignoredRequest, response) -> response.text("unexpected"),
                extensions -> extensions.withExtension(authentication));

        try (var test = TestServer.start(app)) {
          var result =
              sendResultForLeavesRejectedBodyReadableByCustomAuthenticationErrorRenderer(test);

          assertEquals(401, result.statusCode());
          assertEquals(PAYLOAD, result.body());
        }
      }
    }
  }

  private AuthenticationExtension
      createAuthenticationForLeavesRejectedBodyReadableByCustomAuthenticationErrorRenderer() {
    return new AuthenticationExtension() {
      @Override
      public void handle(Request request, Response response) {
        throw new AuthenticationRequiredException("Basic realm=\"test\"");
      }
    };
  }

  private HttpResponse<String>
      sendResultForLeavesRejectedBodyReadableByCustomAuthenticationErrorRenderer(TestServer test)
          throws IOException, InterruptedException {
    return test.send(
        request ->
            request.path("/body").method("POST").body(PAYLOAD.getBytes(StandardCharsets.US_ASCII)),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void reusesHttp1ConnectionAfterAuthenticationRejectsAnAvailableBody() throws Exception {
    var authentication =
        createAuthenticationForReusesHttp1ConnectionAfterAuthenticationRejectsAnAvailableBody();

    {
      var app =
          new Shoostr()
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup10 = app::close) {
        app.routes()
            .post(
                "/body",
                (request, response) -> response.text(request.bodyText()),
                extensions -> extensions.withExtension(authentication));
        app.start();

        try (var socket = new Socket()) {
          connect(socket, app.port());
          var input = HttpTester.from(socket.getInputStream());
          socket
              .getOutputStream()
              .write(
                  ("POST /body HTTP/1.1\r\nHost: localhost\r\nContent-Length: 32\r\n\r\n" + PAYLOAD)
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var rejected = receive(input);

          assertEquals(401, rejected.getStatus());
          assertNull(rejected.get(HttpHeaders.CONNECTION.value()));

          socket
              .getOutputStream()
              .write(
                  ("POST /body HTTP/1.1\r\nHost: localhost\r\nAuthorization: present\r\n"
                          + "Content-Length: 32\r\n\r\n"
                          + PAYLOAD)
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var accepted = receive(input);

          assertEquals(200, accepted.getStatus());
          assertEquals(PAYLOAD, accepted.getContent());
        }
      }
    }
  }

  private AuthenticationExtension
      createAuthenticationForReusesHttp1ConnectionAfterAuthenticationRejectsAnAvailableBody() {
    return new AuthenticationExtension() {
      @Override
      public void handle(Request request, Response response) {
        if (request.header("Authorization").isEmpty()) {
          throw new AuthenticationRequiredException("Basic realm=\"test\"");
        }
      }
    };
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void advertisesConnectionClosureWhenAuthenticationRejectsAnUnavailableBody(
      boolean streamingRenderer) throws Exception {
    var authentication = createAuthenticationForRejectedUnavailableBody();

    {
      var app =
          new Shoostr()
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup11 = app::close) {
        if (streamingRenderer) {
          app.exception(
              AuthenticationRequiredException.class,
              (ignoredFailure, ignoredRequest, response) ->
                  response
                      .startStream(MediaType.TEXT_PLAIN)
                      .write("rejected".getBytes(StandardCharsets.US_ASCII)));
        }

        app.routes()
            .post(
                "/body",
                (ignoredRequest, response) -> response.text("unexpected"),
                extensions -> extensions.withExtension(authentication));
        app.start();

        try (var socket = new Socket()) {
          connect(socket, app.port());
          socket
              .getOutputStream()
              .write(
                  "POST /body HTTP/1.1\r\nHost: localhost\r\nContent-Length: 32\r\n\r\n"
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var rejected = receive(HttpTester.from(socket.getInputStream()));

          assertEquals(401, rejected.getStatus());
          assertEquals("Basic realm=\"test\"", rejected.get("WWW-Authenticate"));
          assertEquals("close", rejected.get(HttpHeaders.CONNECTION.value()));
          assertEquals(-1, socket.getInputStream().read());
        }
      }
    }
  }

  private AuthenticationExtension createAuthenticationForRejectedUnavailableBody() {
    return new AuthenticationExtension() {
      @Override
      public void handle(Request request, Response response) {
        throw new AuthenticationRequiredException("Basic realm=\"test\"");
      }
    };
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void acceptsAnExactDefaultLimitBodyAtTheLiveListener(boolean knownLength) throws Exception {
    var payload = new byte[1_048_576];
    Arrays.fill(payload, (byte) 0x5A);

    {
      var app =
          new Shoostr()
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup12 = app::close;
          var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
        app.routes()
            .post(
                "/body",
                (request, response) -> {
                  assertArrayEquals(payload, request.bodyBytes());

                  response.text("accepted");
                });
        app.start();

        var publisher =
            knownLength
                ? HttpRequest.BodyPublishers.ofByteArray(payload)
                : HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(payload));
        var result =
            sendResultForAcceptsAnExactDefaultLimitBodyAtTheLiveListener(client, app, publisher);

        assertEquals(200, result.statusCode());
        assertEquals("accepted", result.body());
      }
    }
  }

  private HttpResponse<String> sendResultForAcceptsAnExactDefaultLimitBodyAtTheLiveListener(
      HttpClient client, Shoostr app, BodyPublisher publisher)
      throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/body"))
            .timeout(Duration.ofSeconds(3))
            .POST(publisher)
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rejectsOneByteBeyondTheDefaultLimitAtTheLiveListener(boolean knownLength) throws Exception {
    var payload = new byte[1_048_577];
    Arrays.fill(payload, (byte) 0x5A);

    {
      var app =
          new Shoostr()
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup13 = app::close;
          var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
        app.routes().post("/body", (request, response) -> response.text(request.bodyText()));
        app.start();

        var publisher =
            knownLength
                ? HttpRequest.BodyPublishers.ofByteArray(payload)
                : HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(payload));
        var result =
            sendResultForRejectsOneByteBeyondTheDefaultLimitAtTheLiveListener(
                client, app, knownLength, publisher);

        assertEquals(413, result.statusCode());
        assertEquals("Content Too Large", result.body());
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsOneByteBeyondTheDefaultLimitAtTheLiveListener(
      HttpClient client, Shoostr app, boolean knownLength, BodyPublisher publisher)
      throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/body"))
            .timeout(Duration.ofSeconds(3))
            // Await header-based rejection instead of racing it with the upload.
            .expectContinue(knownLength)
            .POST(publisher)
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsAnOversizedContentLengthWithoutWaitingForTheBody() throws Exception {
    {
      var app =
          new Shoostr()
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup14 = app::close) {
        app.routes().post("/body", (request, response) -> response.text(request.bodyText()));
        app.start();

        try (var socket = new Socket()) {
          connect(socket, app.port());
          socket
              .getOutputStream()
              .write(
                  "POST /body HTTP/1.1\r\nHost: localhost\r\nContent-Length: 1048577\r\n\r\n"
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var rejected = receive(HttpTester.from(socket.getInputStream()));

          assertEquals(413, rejected.getStatus());
          assertEquals("Content Too Large", rejected.getContent());
        }
      }
    }
  }

  @Test
  void mapsOversizedChunkedBodyAndReusesHttp1Connection() throws Exception {
    var outcomes = new LinkedBlockingQueue<RequestOutcome>();
    var rejections = new LinkedBlockingQueue<ContentTooLargeException>();

    {
      var app = app();

      try (Closeable appCleanup15 = app::close) {
        routes(app, outcomes, rejections);
        app.start();

        try (var socket = new Socket()) {
          connect(socket, app.port());
          var input = HttpTester.from(socket.getInputStream());
          socket
              .getOutputStream()
              .write(
                  ("POST /body HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n"
                          + "20\r\n"
                          + PAYLOAD
                          + "\r\n0\r\n\r\n")
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var rejected = receive(input);

          assertEquals(413, rejected.getStatus());
          assertEquals("too large", rejected.getContent());

          var outcome = completed(outcomes);

          assertEquals(413, outcome.statusCode());
          assertSame(rejections.poll(3, TimeUnit.SECONDS), outcome.applicationFailure());
          assertInstanceOf(ContentTooLargeException.class, outcome.applicationFailure());
          assertNull(outcome.transportFailure());

          socket
              .getOutputStream()
              .write(
                  "GET /ok HTTP/1.1\r\nHost: localhost\r\n\r\n"
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var accepted = receive(input);

          assertEquals(200, accepted.getStatus());
          assertEquals(Integer.toString(socket.getLocalPort()), accepted.getContent());
          assertSuccessfulCompletion(outcomes);
          assertNull(outcomes.poll());
        }
      }
    }
  }

  @Test
  void rejectsOverflowWithoutWaitingForTerminatingChunk() throws Exception {
    var outcomes = new LinkedBlockingQueue<RequestOutcome>();
    var rejections = new LinkedBlockingQueue<ContentTooLargeException>();

    {
      var app = app();

      try (Closeable appCleanup16 = app::close) {
        routes(app, outcomes, rejections);
        app.start();

        try (var socket = new Socket()) {
          connect(socket, app.port());
          socket
              .getOutputStream()
              .write(
                  ("POST /body HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n"
                          + "11\r\n"
                          + PAYLOAD.substring(0, 17)
                          + "\r\n")
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var rejected = receive(HttpTester.from(socket.getInputStream()));

          assertEquals(413, rejected.getStatus());
          assertEquals("too large", rejected.getContent());
          assertEquals("close", rejected.get(HttpHeaders.CONNECTION.value()));

          var outcome = completed(outcomes);

          assertEquals(413, outcome.statusCode());
          assertSame(rejections.poll(3, TimeUnit.SECONDS), outcome.applicationFailure());
          assertInstanceOf(ContentTooLargeException.class, outcome.applicationFailure());
          assertNotNull(outcome.transportFailure());
          assertEquals(-1, socket.getInputStream().read());
          assertNull(outcomes.poll());
        }
      }
    }
  }

  @Test
  void mapsCustomizedLengthMismatchAndReusesHttp1Connection() throws Exception {
    var outcomes = new LinkedBlockingQueue<RequestOutcome>();
    var rejections = new LinkedBlockingQueue<BadRequestException>();

    {
      var app = app();

      try (Closeable appCleanup17 = app::close) {
        app.modifyHttpConfiguration(configuration ->
            configuration.addCustomizer((nativeRequest, ignoredMutable) -> {
              if (!"/bad".equals(nativeRequest.getHttpURI().getPath())) {
                return nativeRequest;
              }

              return new Wrapper(nativeRequest) {
                @Override
                public long getLength() {
                  return 3;
                }
              };
            }));
        app.afterRequest(outcomes::add);
        app.exception(
            BadRequestException.class,
            (failure, ignoredRequest, response) -> {
              rejections.add(failure);
              response.text("bad length");
            });
        app.routes().post("/bad", (request, response) -> response.text(request.bodyText()));
        app.routes().get("/ok", (request, response) -> response.text(peerPort(request)));
        app.start();

        try (var socket = new Socket()) {
          connect(socket, app.port());
          var input = HttpTester.from(socket.getInputStream());
          socket
              .getOutputStream()
              .write(
                  ("POST /bad HTTP/1.1\r\nHost: localhost\r\nContent-Length: 32\r\n\r\n" + PAYLOAD)
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();
          var rejected = receive(input);

          assertEquals(400, rejected.getStatus());
          assertEquals("bad length", rejected.getContent());

          var outcome = completed(outcomes);

          assertEquals(400, outcome.statusCode());
          assertSame(rejections.poll(3, TimeUnit.SECONDS), outcome.applicationFailure());
          assertInstanceOf(BadRequestException.class, outcome.applicationFailure());
          assertNull(outcome.transportFailure());

          socket
              .getOutputStream()
              .write(
                  "GET /ok HTTP/1.1\r\nHost: localhost\r\n\r\n"
                      .getBytes(StandardCharsets.US_ASCII));
          socket.getOutputStream().flush();

          assertEquals(200, receive(input).getStatus());
          assertSuccessfulCompletion(outcomes);
          assertNull(outcomes.poll());
        }
      }
    }
  }

  @Test
  void mapsConsumedOversizeWithCompleteFramingAndReusesHttp2Connection() throws Exception {
    var outcomes = new LinkedBlockingQueue<RequestOutcome>();
    var rejections = new LinkedBlockingQueue<ContentTooLargeException>();

    {
      var app = app(true);

      try (Closeable appCleanup18 = app::close;
          var client = new HTTP2Client()) {
        routes(app, outcomes, rejections);
        app.start();
        client.setConnectTimeout(3000);
        client.setIdleTimeout(3000);
        client.start();
        var connection =
            createConnectionForMapsConsumedOversizeWithCompleteFramingAndReusesHttp2Connection(
                client, app);
        var warmup = http2Request(connection, app, "GET", "/ok", new byte[0]);
        var warmupHeaders = warmup.headers.get(3, TimeUnit.SECONDS);
        final var peer = warmup.body.get(3, TimeUnit.SECONDS);

        assertEquals(200, warmupHeaders.getStatus());
        assertEquals(HttpVersion.HTTP_2, warmupHeaders.getHttpVersion());
        assertSuccessfulCompletion(outcomes);

        // No Content-Length: exercise consumed-byte rejection, with END_STREAM on the payload
        // frame.
        // An unfinished JDK publisher can instead lose the response to a native stream
        // cancellation.
        var rejected =
            http2Request(
                connection, app, "POST", "/body", PAYLOAD.getBytes(StandardCharsets.US_ASCII));
        var rejectedHeaders = rejected.headers.get(3, TimeUnit.SECONDS);

        assertEquals(413, rejectedHeaders.getStatus());
        assertEquals(HttpVersion.HTTP_2, rejectedHeaders.getHttpVersion());
        assertEquals("too large", rejected.body.get(3, TimeUnit.SECONDS));
        assertEquals(peer, rejectedHeaders.getHttpFields().get("X-Peer-Port"));

        var outcome = completed(outcomes);

        assertEquals(413, outcome.statusCode());
        assertSame(rejections.poll(3, TimeUnit.SECONDS), outcome.applicationFailure());
        assertInstanceOf(ContentTooLargeException.class, outcome.applicationFailure());
        // Native unread-content cleanup must not close the shared HTTP/2 connection.
        var transportFailure = outcome.transportFailure();
        if (transportFailure != null) {
          assertSame(
              HttpStream.CONTENT_NOT_CONSUMED,
              assertInstanceOf(QuietException.RuntimeException.class, transportFailure).getCause());
        }

        var accepted = http2Request(connection, app, "GET", "/ok", new byte[0]);
        var acceptedHeaders = accepted.headers.get(3, TimeUnit.SECONDS);

        assertEquals(200, acceptedHeaders.getStatus());
        assertEquals(HttpVersion.HTTP_2, acceptedHeaders.getHttpVersion());
        assertEquals(peer, accepted.body.get(3, TimeUnit.SECONDS));
        assertSuccessfulCompletion(outcomes);
        assertNull(outcomes.poll());
      }
    }
  }

  private Session
      createConnectionForMapsConsumedOversizeWithCompleteFramingAndReusesHttp2Connection(
          HTTP2Client client, Shoostr app)
          throws InterruptedException, ExecutionException, TimeoutException, UnknownHostException {
    return client
        .connect(
            null,
            new InetSocketAddress(InetAddress.getAllByName("127.0.0.1")[0], app.port()),
            new Session.Listener() {})
        .get(3, TimeUnit.SECONDS);
  }

  private static final class Http2Response implements Stream.Listener {
    private final CompletableFuture<MetaData.Response> headers;
    private final CompletableFuture<String> body;
    private final ByteArrayOutputStream content;

    private Http2Response() {
      this.headers = new CompletableFuture<>();
      this.body = new CompletableFuture<>();
      this.content = new ByteArrayOutputStream();
    }

    @Override
    public void onHeaders(Stream stream, HeadersFrame frame) {
      if (frame.getMetaData() instanceof MetaData.Response response) {
        headers.complete(response);
        if (frame.isEndStream()) {
          body.complete(content.toString(StandardCharsets.UTF_8));
        } else {
          stream.demand();
        }
      } else {
        fail(new IOException("Expected HTTP/2 response headers"));
      }
    }

    @Override
    public void onDataAvailable(Stream stream) {
      var data = stream.readData();
      if (data == null) {
        stream.demand();
        return;
      }

      try {
        var buffer = data.frame().getByteBuffer();
        var bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        content.writeBytes(bytes);
        if (data.frame().isEndStream()) {
          body.complete(content.toString(StandardCharsets.UTF_8));
        } else {
          stream.demand();
        }
      } finally {
        data.release();
      }
    }

    @Override
    public void onReset(Stream stream, ResetFrame frame, Callback callback) {
      fail(new IOException("HTTP/2 stream reset: " + frame.getError()));

      callback.succeeded();
    }

    @Override
    public void onFailure(
        Stream stream, int error, String reason, Throwable failure, Callback callback) {
      fail(failure);

      callback.succeeded();
    }

    private void fail(Throwable failure) {
      headers.completeExceptionally(failure);
      body.completeExceptionally(failure);
    }
  }
}
