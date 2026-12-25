package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.http.exceptions.BadRequestException;
import io.github.suppierk.shoostr.testing.TestRequest;
import io.github.suppierk.shoostr.testing.TestServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.http.UriCompliance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class ProtocolConformanceTest {
  @TempDir private Path temporary;

  private static Options options(boolean compression) {
    var options = new Options();
    options.setPort(0);
    options.setHttp2(true);
    options.setCompression(compression);

    return options;
  }

  private static TestServer start(Shoostr app, HttpClient.Version version) throws Exception {
    return TestServer.start(app, client -> client.version(version));
  }

  private static HttpResponse<byte[]> exchange(
      TestServer server, String method, String path, Consumer<TestRequest> fields)
      throws IOException, InterruptedException {
    return server.send(request -> {
      request.path(path).method(method).header("Accept-Encoding", "gzip");
      fields.accept(request);
    });
  }

  private static HttpTester.Response exchange(Shoostr app, String request) throws IOException {
    try (var socket = connect(app)) {
      socket.setSoTimeout(3000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));

      return HttpTester.parseResponse(HttpTester.from(socket.getInputStream()));
    }
  }

  private static Socket connect(Shoostr app) throws IOException {
    return new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), app.port());
  }

  @ParameterizedTest
  @CsvSource({
    "HTTP_1_1, false, GET",
    "HTTP_1_1, false, HEAD",
    "HTTP_1_1, true, GET",
    "HTTP_1_1, true, HEAD",
    "HTTP_2, false, GET",
    "HTTP_2, false, HEAD",
    "HTTP_2, true, GET",
    "HTTP_2, true, HEAD"
  })
  void notModifiedResponsesNeverClaimAnEmptyRepresentation(
      HttpClient.Version version, boolean compression, String method) throws Exception {
    var file = Files.writeString(temporary.resolve("file.txt"), "0123456789".repeat(300));
    var outcomes = new LinkedBlockingQueue<RequestOutcome>();
    var app = new Shoostr(options(compression));

    try (Closeable appCleanup = app::close) {
      app.afterRequest(outcomes::add)
          .routes()
          .get("/file", (request, response) -> response.file(file, "text/plain"))
          .head("/file", (request, response) -> response.file(file, "text/plain"))
          .get("/chosen", (request, response) -> response.status(304))
          .head("/chosen", (request, response) -> response.status(304));

      try (var server = start(app, version)) {
        var selected = exchange(server, "GET", "/file", request -> {});
        var tag = selected.headers().firstValue("ETag").orElseThrow();

        var revalidated =
            exchange(server, method, "/file", request -> request.header("If-None-Match", tag));

        assertEquals(version, revalidated.version());
        assertEquals(304, revalidated.statusCode());
        assertEquals(Optional.empty(), revalidated.headers().firstValue("Content-Length"));

        var chosen = exchange(server, method, "/chosen", request -> {});

        assertEquals(304, chosen.statusCode());
        assertEquals(Optional.empty(), chosen.headers().firstValue("Content-Length"));

        var next = exchange(server, "GET", "/file", request -> {});

        assertEquals(200, next.statusCode());
        assertEquals(List.of(200, 304, 304, 200), awaitStatuses(outcomes, 4));
      }
    }

    assertEquals(List.of(), List.copyOf(outcomes));
  }

  @Test
  void requiredWebSocketUpgradeIsAlsoNamedInConnection() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.onRouteMatched((request, response) -> response.addHeader("Connection", "X-Trace"))
          .routes()
          .websocket("/socket", socket -> socket.onText(WebSocketConnection::send));
      app.start();

      var refused = exchange(app, createWebSocketRequest("HTTP/1.1", 12));

      assertUpgradeRequired(refused);
      assertTrue(refused.getCSV("Connection", false).contains("X-Trace"));
    }
  }

  @Test
  void customUpgradeRequiredRendererCannotDropTheRequiredFields() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.status(
              426,
              (request, response) ->
                  response.removeHeader("Upgrade").removeHeader("Connection").text("custom"))
          .routes()
          .websocket("/socket", socket -> socket.onText(WebSocketConnection::send));
      app.start();

      var refused = exchange(app, createWebSocketRequest("HTTP/1.1", 12));

      assertUpgradeRequired(refused);
      assertEquals("custom", refused.getContent());
    }
  }

  @Test
  void http10UpgradeFieldIsIgnored() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.routes()
          .get("/socket", (request, response) -> response.text("ordinary"))
          .websocket("/socket", socket -> socket.onText(WebSocketConnection::send));
      app.start();

      var ordinary = exchange(app, createWebSocketRequest("HTTP/1.0", 12));

      assertEquals(200, ordinary.getStatus());
      assertEquals("ordinary", ordinary.getContent());
      assertNull(ordinary.getField(HttpHeader.UPGRADE));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void acceptedWebSocketsNeverNameTheIdentityCoding(boolean compression) throws Exception {
    var app = new Shoostr(options(compression));

    try (Closeable appCleanup = app::close) {
      app.onRequestHeaders((request, response) -> response.disableCompression())
          .routes()
          .websocket("/socket", socket -> socket.onText(WebSocketConnection::send));
      app.start();

      var upgraded = exchange(app, createWebSocketRequest("HTTP/1.1", 13));

      assertEquals(101, upgraded.getStatus());
      assertNull(upgraded.getField(HttpHeader.CONTENT_ENCODING));

      try (var client = new RawHttp2Client(app.port())) {
        assertTrue(client.extendedConnectEnabled());

        var connected =
            client.open(
                RawHttp2Client.connect("/socket"),
                List.of(Map.entry("sec-websocket-version", "13")));

        assertEquals(200, connected.status());
        assertNull(connected.fields().getField(HttpHeader.CONTENT_ENCODING));
      }
    }
  }

  private static void assertUpgradeRequired(HttpTester.Response refused) {
    assertEquals(426, refused.getStatus());
    assertEquals(List.of("websocket"), refused.getValuesList("Upgrade"));
    assertTrue(refused.getCSV("Connection", false).contains("Upgrade"), refused.toString());
  }

  private static String createWebSocketRequest(String version, int protocol) {
    return "GET /socket "
        + version
        + "\r\nHost: localhost\r\n"
        + "Connection: Upgrade\r\n"
        + "Upgrade: websocket\r\n"
        + "Sec-WebSocket-Version: "
        + protocol
        + "\r\n"
        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n";
  }

  @ParameterizedTest
  @CsvSource({"/echo, 200", "/failure, 500", "/missing, 404"})
  void http10TransferCodingClosesTheConnectionAfterItsResponse(String path, int status)
      throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.routes()
          .post("/echo", (request, response) -> response.text(request.bodyText()))
          .post(
              "/failure",
              (request, response) -> {
                throw new IllegalStateException("expected");
              });
      app.start();

      var responses = readUntilClosed(app, createPipelinedHttp10Request(path));

      assertEquals(1, responses.size());
      assertEquals(status, responses.getFirst().getStatus());
      if (status == 200) {
        assertEquals("text", responses.getFirst().getContent());
      }
    }
  }

  private static String createPipelinedHttp10Request(String path) {
    return "POST "
        + path
        + " HTTP/1.0\r\nHost: localhost\r\n"
        + "Connection: keep-alive\r\n"
        + "Transfer-Encoding: chunked\r\n\r\n"
        + "4\r\ntext\r\n0\r\n\r\n"
        + "GET /leftover HTTP/1.0\r\nHost: localhost\r\n\r\n";
  }

  private static List<HttpTester.Response> readUntilClosed(Shoostr app, String requests)
      throws IOException {
    try (var socket = connect(app)) {
      socket.setSoTimeout(3000);
      socket.getOutputStream().write(requests.getBytes(StandardCharsets.ISO_8859_1));
      var received = HttpTester.from(new ByteArrayInputStream(readAll(socket)));
      var responses = new ArrayList<HttpTester.Response>();
      for (var response = HttpTester.parseResponse(received);
          response != null;
          response = HttpTester.parseResponse(received)) {
        responses.add(response);
      }

      return responses;
    }
  }

  private static byte[] readAll(Socket socket) throws IOException {
    var received = new ByteArrayOutputStream();

    try {
      socket.getInputStream().transferTo(received);
    } catch (SocketException ignoredReset) {
      // The server can reset a connection that still has unread input. The response came first.
    }

    return received.toByteArray();
  }

  @ParameterizedTest
  @CsvSource({
    "connection, TE",
    "keep-alive, timeout=5",
    "proxy-connection, keep-alive",
    "transfer-encoding, chunked",
    "upgrade, websocket"
  })
  void http2RejectsConnectionSpecificFieldsLikeOtherMalformedRequests(String name, String value)
      throws Exception {
    var outcomes = new LinkedBlockingQueue<RequestOutcome>();
    var admissions = new AtomicInteger();
    var applicationCalls = new AtomicInteger();
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.afterRequest(outcomes::add)
          .observe(request -> {
            admissions.incrementAndGet();
            return outcome -> {};
          })
          .onRequestHeaders((request, response) -> applicationCalls.incrementAndGet())
          .exception(
              Exception.class, (failure, request, response) -> applicationCalls.incrementAndGet())
          .routes()
          .get("/value", (request, response) -> response.text("value"));
      app.start();

      try (var client = new RawHttp2Client(app.port())) {
        var rejected =
            client.exchange(RawHttp2Client.get("/value"), List.of(Map.entry(name, value)));

        assertEquals(400, rejected.status());
        assertEquals(0, admissions.get());
        assertEquals(0, applicationCalls.get());

        var outcome = Objects.requireNonNull(outcomes.poll(3, TimeUnit.SECONDS));
        assertEquals(400, outcome.statusCode());
        assertInstanceOf(
            org.eclipse.jetty.http.HttpException.RuntimeException.class,
            outcome.applicationFailure());
        assertNull(outcome.routePattern());

        var accepted =
            client.exchange(RawHttp2Client.get("/value"), List.of(Map.entry("te", "trailers")));

        assertEquals(200, accepted.status());
        assertEquals("value", accepted.body());
        assertEquals(List.of(), client.terminations());
        assertEquals(List.of(200), awaitStatuses(outcomes, 1));
        assertEquals(1, admissions.get());
      }
    }

    assertEquals(List.of(), List.copyOf(outcomes));
  }

  private static List<Integer> awaitStatuses(BlockingQueue<RequestOutcome> outcomes, int count)
      throws InterruptedException {
    var statuses = new ArrayList<Integer>();
    for (var index = 0; index < count; index++) {
      statuses.add(Objects.requireNonNull(outcomes.poll(3, TimeUnit.SECONDS)).statusCode());
    }

    return statuses;
  }

  @Test
  void http2AcceptsTheHttp11RequestThatUpgradedItsConnection() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.routes().get("/value", (request, response) -> response.text("value"));

      try (var server = start(app, HttpClient.Version.HTTP_2)) {
        var upgraded = exchange(server, "GET", "/value", request -> {});

        assertEquals(HttpClient.Version.HTTP_2, upgraded.version());
        assertEquals(200, upgraded.statusCode());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/two words",
        "/tab\there",
        "/control\u0001",
        "/delete\u007f",
        "/value?q=two words",
        "/value?q=\u007f",
        "/value#fragment",
        "/value?q=1#fragment"
      })
  void http2RejectsPathsContainingCharactersOutsideTheUriGrammar(String path) throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.modifyHttpConfiguration(
              configuration -> configuration.setUriCompliance(UriCompliance.UNSAFE))
          .routes()
          .get(
              "/{name}",
              (request, response) -> response.text(request.pathParam("name").orElseThrow()));
      app.start();

      try (var client = new RawHttp2Client(app.port())) {
        var rejected = client.exchange(RawHttp2Client.get(path), List.of());
        var accepted = client.exchange(RawHttp2Client.get("/two%20words?q=%23%7F"), List.of());

        assertEquals(400, rejected.status());
        assertEquals(200, accepted.status());
        assertEquals("two words", accepted.body());
      }
    }
  }

  @ParameterizedTest
  @MethodSource("malformedHttp2Requests")
  void malformedHttp2RequestsAreRejectedWithOneDate(
      List<Map.Entry<String, String>> pseudoFields, List<Map.Entry<String, String>> fields)
      throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.start();

      try (var client = new RawHttp2Client(app.port())) {
        var rejected = client.exchange(pseudoFields, fields);

        assertEquals(400, rejected.status());
        assertEquals(1, rejected.fields().getValuesList(HttpHeader.DATE).size());
      }
    }
  }

  private static Stream<Arguments> malformedHttp2Requests() {
    return Stream.of(
        Arguments.of(RawHttp2Client.get("/value"), List.of(Map.entry("X-Uppercase", "value"))),
        Arguments.of(RawHttp2Client.get("/value"), List.of(Map.entry("connection", "close"))),
        Arguments.of(RawHttp2Client.get("/%zz"), List.of()),
        Arguments.of(RawHttp2Client.get("/value").subList(0, 3), List.of()),
        Arguments.of(RawHttp2Client.get("/two words"), List.of()));
  }

  @Test
  void malformedHttp2RequestsAreRejectedWithoutDateWhenTheApplicationDisablesIt() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.modifyHttpConfiguration(configuration -> configuration.setSendDateHeader(false));
      app.start();

      try (var client = new RawHttp2Client(app.port())) {
        var rejected = client.exchange(RawHttp2Client.get("/%zz"), List.of());

        assertEquals(400, rejected.status());
        assertFalse(rejected.fields().contains(HttpHeader.DATE));
      }
    }
  }

  @Test
  void nativeErrorHandlerReplacesTheDefaultForMalformedHttp2Requests() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.modifyServer(server ->
          server.setErrorHandler((request, response, callback) -> {
            response.getHeaders().put("X-Handler", "native");
            callback.succeeded();

            return true;
          }));
      app.start();

      try (var client = new RawHttp2Client(app.port())) {
        var rejected = client.exchange(RawHttp2Client.get("/%zz"), List.of());

        assertEquals(400, rejected.status());
        assertEquals("native", rejected.fields().get("X-Handler"));
      }
    }
  }

  @Test
  void http2CookieFieldsReachTheApplicationAsOneField() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.routes()
          .get(
              "/cookies",
              (request, response) ->
                  response.text(
                      String.join(
                          " | ",
                          request.header("Cookie").orElseThrow(),
                          request.headers("cookie").toString(),
                          request.headerMap().get("COOKIE").toString(),
                          request.header("X-After").orElseThrow(),
                          request.cookie("second").orElseThrow())));
      app.start();

      try (var client = new RawHttp2Client(app.port())) {
        var reply = client.exchange(RawHttp2Client.get("/cookies"), createSplitCookieFields());

        assertEquals(
            "first=1; second=2; third=3 | [first=1; second=2; third=3] "
                + "| [first=1; second=2; third=3] | kept | 2",
            reply.body());
      }
    }
  }

  private static List<Map.Entry<String, String>> createSplitCookieFields() {
    return List.of(
        Map.entry("cookie", "first=1"),
        Map.entry("cookie", "second=2"),
        Map.entry("x-after", "kept"),
        Map.entry("cookie", "third=3"));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "gzip, chunked; 501; 0; 1",
        "example, gzip, chunked; 501; 0; 1",
        "chunked, gzip; 400; 0; 0",
        "Chunked; 200; 1; 2"
      })
  void http1TransferCodingsOtherThanChunkedAreNotImplemented(
      String codings, int status, int expectedCalls, int expectedOutcomes) throws Exception {
    var outcomes = new LinkedBlockingQueue<RequestOutcome>();
    var handlerCalls = new AtomicInteger();
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.afterRequest(outcomes::add)
          .routes()
          .post(
              "/upload",
              (request, response) -> {
                handlerCalls.incrementAndGet();
                response.text(request.bodyText());
              });
      app.start();

      var responses = readUntilClosed(app, createPipelinedHttp11Request(codings));

      assertEquals(status, responses.getFirst().getStatus());
      assertEquals(status == 200 ? 2 : 1, responses.size());
      assertEquals(expectedCalls, handlerCalls.get());
      assertEquals(
          List.of(status, 404).subList(0, expectedOutcomes),
          awaitStatuses(outcomes, expectedOutcomes));
      if (status != 200) {
        assertTrue(responses.getFirst().getCSV("Connection", false).contains("close"));
      }
    }

    assertEquals(List.of(), List.copyOf(outcomes));
  }

  private static String createPipelinedHttp11Request(String codings) {
    return "POST /upload HTTP/1.1\r\nHost: localhost\r\n"
        + "Transfer-Encoding: "
        + codings
        + "\r\n\r\n"
        + "4\r\ntext\r\n0\r\n\r\n"
        + "GET /leftover HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
  }

  @ParameterizedTest
  @CsvSource({
    "/bytes, Content-Length: 10",
    "/bytes, Content-Length: 10000",
    "/bytes, Content-Length: 100000",
    "/bytes, Transfer-Encoding: chunked",
    "/text, Content-Length: 10",
    "/stream, Content-Length: 10",
    "/stream, Transfer-Encoding: chunked",
    "/typed, Content-Length: 10",
    "/multipart, Content-Length: 10",
    "/multipart, Transfer-Encoding: chunked"
  })
  void requestBodyEndingEarlyReturnsBadRequest(String path, String framing) throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.codec(new TestCodec())
          .routes()
          .post("/bytes", (request, response) -> response.text("" + request.bodyBytes().length))
          .post("/text", (request, response) -> response.text(request.bodyText()))
          .post("/typed", (request, response) -> response.text(request.body(String.class)))
          .post(
              "/multipart",
              (request, response) -> response.text("" + request.file("a").isPresent()))
          .post(
              "/stream",
              (request, response) -> response.text("" + request.input().readAllBytes().length));
      app.start();

      try (var socket = connect(app)) {
        socket.setSoTimeout(3000);
        socket
            .getOutputStream()
            .write(createTruncatedRequest(path, framing).getBytes(StandardCharsets.US_ASCII));
        socket.shutdownOutput();

        var response = HttpTester.parseResponse(HttpTester.from(socket.getInputStream()));

        assertEquals(400, response.getStatus());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {10, 10_000, 100_000})
  void bufferedBodyEndingEarlyReachesTheBadRequestHandler(int declaredLength) throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.exception(
              BadRequestException.class,
              (failure, request, response) ->
                  response.text(failure.getCause().getClass().getSimpleName()))
          .routes()
          .post("/bytes", (request, response) -> response.body("text/plain", request.bodyBytes()));
      app.start();

      try (var socket = connect(app)) {
        socket.setSoTimeout(3000);
        var request = createTruncatedRequest("/bytes", "Content-Length: " + declaredLength);
        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        socket.shutdownOutput();

        var response = HttpTester.parseResponse(HttpTester.from(socket.getInputStream()));

        assertEquals(400, response.getStatus());
        assertTrue(response.getContent().contains("Eof"), response.getContent());
      }
    }
  }

  @Test
  void applicationEndOfFileFailureReturnsServerError() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.routes()
          .get(
              "/broken",
              (request, response) -> {
                throw new EOFException("application file");
              });
      app.start();

      var response = exchange(app, "GET /broken HTTP/1.1\r\nHost: localhost\r\n\r\n");

      assertEquals(500, response.getStatus());
    }
  }

  private static String createTruncatedRequest(String path, String framing) {
    return "POST "
        + path
        + " HTTP/1.1\r\nHost: localhost\r\n"
        + "Content-Type: multipart/form-data; boundary=part\r\n"
        + framing
        + "\r\n\r\n"
        + (framing.startsWith("Transfer") ? "a\r\ntext" : "text");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "true | /file | gzip;q=0, *;q=1 | ''",
        "true | /file | gzip | bytes=0-1999",
        "true | /disabled | gzip | ''",
        "true | /disabled-stream | gzip | ''",
        "false | /disabled | gzip | ''"
      })
  void uncompressedResponsesNeverNameTheIdentityCoding(
      boolean compression, String path, String acceptEncoding, String range) throws Exception {
    var content = "0123456789".repeat(300);
    var file = Files.writeString(temporary.resolve("identity.txt"), content);
    var app = new Shoostr(options(compression));

    try (Closeable appCleanup = app::close) {
      app.routes()
          .get("/file", (request, response) -> response.file(file, "text/plain"))
          .get("/disabled", (request, response) -> response.disableCompression().text(content))
          .get(
              "/disabled-stream",
              (request, response) -> {
                var stream = response.disableCompression().startStream("text/plain");
                stream.write(content.getBytes(StandardCharsets.US_ASCII));
                stream.flush();
                stream.write("!");
              });

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var response = send(server, "GET", path, "Accept-Encoding", acceptEncoding, "Range", range);

        assertEquals(List.of(), response.headers().allValues("Content-Encoding"));
        assertTrue(new String(response.body(), StandardCharsets.US_ASCII).startsWith("0123456789"));
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "FOO, /resource, 501, ''",
    "FOO, /absent, 501, ''",
    "get, /resource, 501, ''",
    "DELETE, /resource, 405, GET",
    "DELETE, /absent, 404, ''"
  })
  void unknownMethodsAreNotImplementedWhileKnownMethodsKeepAllow(
      String method, String path, int status, String allow) throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.routes().get("/resource", (request, response) -> response.text("ok"));

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var response = server.send(request -> request.path(path).method(method));

        assertEquals(status, response.statusCode());
        assertEquals(allow, response.headers().firstValue("Allow").orElse(""));
      }
    }
  }

  @Test
  void customNotImplementedRendererNamesNoAllowedMethods() throws Exception {
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.status(501, (request, response) -> response.text("custom " + request.method()))
          .routes()
          .get("/resource", (request, response) -> response.text("ok"));

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var response = server.send(request -> request.path("/resource").method("FOO"));

        assertEquals(501, response.statusCode());
        assertEquals("custom FOO", new String(response.body(), StandardCharsets.US_ASCII));
        assertTrue(response.headers().firstValue("Allow").isEmpty());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"small.txt, GET", "small.txt, HEAD", "large.png, GET", "large.png, HEAD"})
  void filesLeftUncompressedAreRefusedWhenIdentityIsUnacceptable(String name, String method)
      throws Exception {
    Files.writeString(temporary.resolve("large.png"), "0123456789".repeat(300));
    Files.writeString(temporary.resolve("small.txt"), "tiny");
    var app = new Shoostr(options(true));

    try (Closeable appCleanup = app::close) {
      app.routes().staticFiles("/assets", temporary);

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var path = "/assets/" + name;
        var fields =
            representationFields(server, method, path, "Accept-Encoding", "gzip, identity;q=0");

        assertEquals(List.of("406"), fields.get(":status"));
        assertEquals(List.of(), fields.get("ETag"));
        assertEquals(List.of("Accept-Encoding"), fields.get("Vary"));
      }
    }
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "large.txt | gzip | gzip",
        "large.txt | * | gzip",
        "large.txt | gzip;q=0, *;q=1 | ''",
        "large.txt | identity | ''",
        "large.txt | '' | ''",
        "small.txt | gzip | ''",
        "large.txt | gzip, identity;q=0 | gzip",
        "large.png | gzip | ''",
        "large.svgz | gzip | ''"
      })
  void headOnStaticFilesSendsTheFieldsOfGet(String name, String acceptEncoding, String coding)
      throws Exception {
    Files.writeString(temporary.resolve("large.txt"), "0123456789".repeat(300));
    Files.writeString(temporary.resolve("large.png"), "0123456789".repeat(300));
    Files.writeString(temporary.resolve("large.svgz"), "0123456789".repeat(300));
    Files.writeString(temporary.resolve("small.txt"), "tiny");
    var app = new Shoostr(options(true));

    try (Closeable appCleanup = app::close) {
      app.routes().staticFiles("/assets", temporary);

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var path = "/assets/" + name;
        var get = representationFields(server, "GET", path, "Accept-Encoding", acceptEncoding);
        var head = representationFields(server, "HEAD", path, "Accept-Encoding", acceptEncoding);

        assertEquals(coding.isEmpty() ? List.of() : List.of(coding), get.get("Content-Encoding"));
        assertEquals(get, head);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"/plain", "/disabled", "/encoded", "/missing", "/plain.svgz"})
  void headOnFileRoutesSendsTheFieldsOfGet(String path) throws Exception {
    var file = Files.writeString(temporary.resolve("route.txt"), "0123456789".repeat(300));
    var app = new Shoostr(options(true));

    try (Closeable appCleanup = app::close) {
      registerFile(app, "/plain", response -> {}, file);
      registerFile(app, "/plain.svgz", response -> {}, file);
      registerFile(app, "/disabled", Response::disableCompression, file);
      registerFile(app, "/encoded", response -> response.setHeader("Content-Encoding", "br"), file);
      registerFile(app, "/missing", response -> response.status(404), file);

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var get = representationFields(server, "GET", path, "Accept-Encoding", "gzip");
        var head = representationFields(server, "HEAD", path, "Accept-Encoding", "gzip");

        assertEquals(get, head);
      }
    }
  }

  private static void registerFile(
      Shoostr app, String path, Consumer<Response> configuration, Path file) {
    Handler handler =
        (request, response) -> {
          configuration.accept(response);
          response.file(file, "text/plain");
        };

    app.routes().get(path, handler);
    app.routes().head(path, handler);
  }

  @ParameterizedTest
  @CsvSource({
    "GET, If-None-Match, *, 304, ''",
    "HEAD, If-None-Match, *, 304, ''",
    "GET, If-Match, '\"other\"', 412, text/plain"
  })
  void notModifiedOmitsTheContentType(
      String method, String condition, String value, int status, String contentType)
      throws Exception {
    Files.writeString(temporary.resolve("cached.txt"), "cached");
    var app = new Shoostr(options(false));

    try (Closeable appCleanup = app::close) {
      app.routes().staticFiles("/assets", temporary);

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var fields = representationFields(server, method, "/assets/cached.txt", condition, value);

        assertEquals(List.of(Integer.toString(status)), fields.get(":status"));
        assertEquals(contentType, String.join(", ", fields.get("Content-Type")));
        assertEquals(1, fields.get("ETag").size());
        assertEquals(1, fields.get("Last-Modified").size());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false, GET", "false, HEAD", "true, GET", "true, HEAD"})
  void applicationSelectedNotModifiedKeepsNoFileLengthOrType(boolean compression, String method)
      throws Exception {
    var file = Files.writeString(temporary.resolve("chosen.txt"), "0123456789".repeat(300));
    var app = new Shoostr(options(compression));

    try (Closeable appCleanup = app::close) {
      Handler handler = (request, response) -> response.file(file, "text/plain").status(304);
      app.routes().get("/chosen", handler).head("/chosen", handler);

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var fields = representationFields(server, method, "/chosen", "Accept-Encoding", "gzip");

        assertEquals(List.of("304"), fields.get(":status"));
        assertEquals(List.of(), fields.get("Content-Length"));
        assertEquals(List.of(), fields.get("Content-Type"));
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"GET, large.txt", "HEAD, large.txt", "GET, large.png", "HEAD, large.png"})
  void notModifiedKeepsTheEntityTagOfTheSelectedFile(String method, String name) throws Exception {
    Files.writeString(temporary.resolve(name), "0123456789".repeat(300));
    var app = new Shoostr(options(true));

    try (Closeable appCleanup = app::close) {
      app.routes().staticFiles("/assets", temporary);

      try (var server = start(app, HttpClient.Version.HTTP_1_1)) {
        var path = "/assets/" + name;
        var full = representationFields(server, method, path, "Accept-Encoding", "gzip");
        var tag = full.get("ETag").getFirst();
        var conditional =
            representationFields(
                server, method, path, "Accept-Encoding", "gzip", "If-None-Match", tag);

        assertEquals(List.of("304"), conditional.get(":status"));
        assertEquals(List.of(tag), conditional.get("ETag"));
        assertEquals(List.of(), conditional.get("Content-Length"));
        assertEquals(List.of(), conditional.get("Transfer-Encoding"));
        assertTrue(conditional.get("Vary").contains("Accept-Encoding"));
      }
    }
  }

  private static HttpResponse<byte[]> send(
      TestServer server, String method, String path, String... fields)
      throws IOException, InterruptedException {
    return server.send(request -> {
      request.path(path).method(method);
      for (var index = 0; index < fields.length; index += 2) {
        if (!fields[index + 1].isEmpty()) {
          request.header(fields[index], fields[index + 1]);
        }
      }
    });
  }

  private static Map<String, List<String>> representationFields(
      TestServer server, String method, String path, String... fields) throws Exception {
    var response = send(server, method, path, fields);
    var received = new TreeMap<String, List<String>>();
    received.put(":status", List.of(Integer.toString(response.statusCode())));
    for (var name :
        List.of(
            "Accept-Ranges",
            "Content-Encoding",
            "Content-Length",
            "Content-Type",
            "ETag",
            "Last-Modified",
            "Transfer-Encoding",
            "Vary")) {
      received.put(name, response.headers().allValues(name));
    }

    return received;
  }
}
