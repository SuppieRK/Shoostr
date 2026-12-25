package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.suppierk.shoostr.http.ForwardedHeaders;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.server.ForwardedRequestCustomizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class SecuredTargetTest {
  private final AtomicInteger handled;

  SecuredTargetTest() {
    this.handled = new AtomicInteger();
  }

  @ParameterizedTest
  @CsvSource({
    "GET, https://shop.example/value",
    "GET, HTTPS://shop.example/value",
    "GET, wss://shop.example/value",
    "GET, https://shop.example/missing",
    "GET, https://shop.example",
    "DELETE, https://shop.example/value"
  })
  void refusesHttpsTargetsOnPlainHttp1Connections(String method, String target) throws Exception {
    var app = application();

    try (Closeable appCleanup = app::close) {
      app.start();

      assertEquals(421, exchange(app, method, target, "").getStatus());
      assertEquals(0, handled.get());
    }
  }

  @Test
  void refusesHttpsTargetsOnPlainHttp2Connections() throws Exception {
    var app = application();

    try (Closeable appCleanup = app::close;
        var client = new RawHttp2Client(started(app).port())) {
      assertEquals(421, client.exchange(request("https", "/value"), List.of()).status());
      assertEquals(0, handled.get());

      assertEquals(200, client.exchange(request("http", "/value"), List.of()).status());
    }
  }

  @Test
  void refusesWebSocketHandshakesForHttpsTargetsOnPlainConnections() throws Exception {
    var app = application();

    try (Closeable appCleanup = app::close) {
      app.start();

      assertEquals(
          421, exchange(app, "GET", "https://shop.example/socket", upgradeFields()).getStatus());
      assertEquals(101, exchange(app, "GET", "/socket", upgradeFields()).getStatus());
    }
  }

  @Test
  void refusesPreflightsForHttpsTargetsOnPlainConnections() throws Exception {
    var app = application();

    try (Closeable appCleanup = app::close) {
      app.start();

      assertEquals(
          421,
          exchange(app, "OPTIONS", "https://shop.example/value", preflightFields()).getStatus());
      assertEquals(204, exchange(app, "OPTIONS", "/value", preflightFields()).getStatus());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"/value", "http://shop.example/value"})
  void servesOtherTargetsOnPlainConnections(String target) throws Exception {
    var app = application();

    try (Closeable appCleanup = app::close) {
      app.start();

      assertEquals(200, exchange(app, "GET", target, "").getStatus());
    }
  }

  @ParameterizedTest
  @EnumSource(ForwardedHeaders.class)
  void servesHttpsTargetsFromTrustedProxies(ForwardedHeaders family) throws Exception {
    var app = application().trustedProxies(InetAddress::isLoopbackAddress, family);

    try (Closeable appCleanup = app::close) {
      app.start();

      assertEquals(200, exchange(app, "GET", "https://shop.example/value", "").getStatus());
    }
  }

  @Test
  void servesHttpsTargetsFromTrustedProxiesOverHttp2() throws Exception {
    var app = application().trustedProxies(InetAddress::isLoopbackAddress);

    try (Closeable appCleanup = app::close;
        var client = new RawHttp2Client(started(app).port())) {
      assertEquals(200, client.exchange(request("https", "/value"), List.of()).status());
    }
  }

  @Test
  void refusesHttp2WebSocketHandshakesForHttpsTargetsOnPlainConnections() throws Exception {
    var app = application();

    try (Closeable appCleanup = app::close;
        var client = new RawHttp2Client(started(app).port())) {
      var fields = List.of(Map.entry("sec-websocket-version", "13"));

      assertEquals(421, client.open(connect("https"), fields).status());
      assertEquals(200, client.open(connect("http"), fields).status());
    }
  }

  @Test
  void ignoresForwardingClaimsFromUntrustedPeers() throws Exception {
    var app = application().trustedProxies(address -> false);

    try (Closeable appCleanup = app::close) {
      app.start();

      var claims = "Forwarded: for=203.0.113.7;proto=https\r\n";

      assertEquals(421, exchange(app, "GET", "https://shop.example/value", claims).getStatus());
    }
  }

  // Jetty's customizer trusts every peer and derives security from the scheme that the client
  // names.
  @ParameterizedTest
  @ValueSource(strings = {"https", "http"})
  void refusesHttpsTargetsThatOnlyNativeForwardingVouchesFor(String protocol) throws Exception {
    var app =
        application()
            .modifyHttpConfiguration(http -> http.addCustomizer(new ForwardedRequestCustomizer()));

    try (Closeable appCleanup = app::close) {
      app.start();

      var claims = "X-Forwarded-Proto: " + protocol + "\r\n";

      assertEquals(421, exchange(app, "GET", "https://shop.example/value", claims).getStatus());
    }
  }

  @Test
  void servesRequestsThatNativeForwardingMarksAsSecured() throws Exception {
    var app =
        application()
            .modifyHttpConfiguration(http -> http.addCustomizer(new ForwardedRequestCustomizer()));

    try (Closeable appCleanup = app::close) {
      app.start();

      var claims = "X-Forwarded-Proto: https\r\n";

      assertEquals(200, exchange(app, "GET", "/value", claims).getStatus());
    }
  }

  @ParameterizedTest
  @CsvSource({
    "https, https://shop.example/target",
    "wss, wss://shop.example/target",
    "http, http://shop.example/target"
  })
  void servesMismatchedSchemesOnHttp1WhenAllowedWithoutTrustingThem(String scheme, String target)
      throws Exception {
    var app = application(mismatchAllowed());

    try (Closeable appCleanup = app::close) {
      app.start();

      var claims = "Forwarded: for=203.0.113.7;proto=https\r\nX-Forwarded-Proto: https\r\n";
      var response = exchange(app, "GET", target, claims);

      assertEquals(200, response.getStatus());
      assertEquals(scheme + " " + target + " false false false", response.getContent());
    }
  }

  @Test
  void servesMismatchedSchemesOnHttp2WhenAllowedWithoutTrustingThem() throws Exception {
    var app = application(mismatchAllowed());

    try (Closeable appCleanup = app::close;
        var client = new RawHttp2Client(started(app).port())) {
      var claims = List.of(Map.entry("forwarded", "for=203.0.113.7;proto=https"));
      var reply = client.exchange(request("https", "/target"), claims);

      assertEquals(200, reply.status());
      assertEquals("https https://shop.example/target false false false", reply.body());
    }
  }

  @ParameterizedTest
  @CsvSource({"true, false true true", "false, false false false"})
  void appliesForwardingOnlyFromTrustedProxiesWhenMismatchedSchemesAreAllowed(
      boolean trusted, String security) throws Exception {
    var app = application(mismatchAllowed()).trustedProxies(address -> trusted);

    try (Closeable appCleanup = app::close) {
      app.start();

      var claims = "Forwarded: for=203.0.113.7;proto=https\r\n";
      var response = exchange(app, "GET", "https://shop.example/target", claims);

      assertEquals(200, response.getStatus());
      assertEquals("https https://shop.example/target " + security, response.getContent());
    }
  }

  @ParameterizedTest
  @CsvSource({"https://shop.example/target, 200", "http://shop.example/target, 403"})
  void comparesOriginsWithTheNamedSchemeWhenMismatchedSchemesAreAllowed(String target, int status)
      throws Exception {
    var app = application(mismatchAllowed());

    try (Closeable appCleanup = app::close) {
      app.start();

      var origin = "Origin: https://shop.example\r\n";

      assertEquals(status, exchange(app, "GET", target, origin).getStatus());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://shop.example/socket", "wss://shop.example/socket"})
  void opensWebSocketsWithMismatchedSchemesOnHttp1WhenAllowed(String target) throws Exception {
    var app = application(mismatchAllowed());

    try (Closeable appCleanup = app::close) {
      app.start();

      assertEquals(101, exchange(app, "GET", target, upgradeFields()).getStatus());
    }
  }

  @Test
  void opensWebSocketsWithMismatchedSchemesOnHttp2WhenAllowed() throws Exception {
    var app = application(mismatchAllowed());

    try (Closeable appCleanup = app::close;
        var client = new RawHttp2Client(started(app).port())) {
      var fields = List.of(Map.entry("sec-websocket-version", "13"));

      assertEquals(200, client.open(connect("https"), fields).status());
    }
  }

  @Test
  void answersPreflightsWithMismatchedSchemesWhenAllowed() throws Exception {
    var app = application(mismatchAllowed());

    try (Closeable appCleanup = app::close) {
      app.start();

      assertEquals(
          204,
          exchange(app, "OPTIONS", "https://shop.example/value", preflightFields()).getStatus());
    }
  }

  private static Options mismatchAllowed() {
    var options = new Options();
    options.setAllowSchemeMismatch(true);

    return options;
  }

  private Shoostr application() {
    return application(new Options());
  }

  private Shoostr application(Options options) {
    options.setPort(0);
    options.setHttp2(true);
    var cors = new Cors(CorsPolicy.builder().origins(Set.of("https://client.example")).build());

    return new Shoostr(options)
        .withExtension(cors)
        .routes(routes ->
            routes
                .get("/value", (request, response) -> handled.incrementAndGet())
                .get("/target", (request, response) -> response.text(describe(request)))
                .websocket("/socket", events -> {}));
  }

  private static String describe(Request request) {
    return String.join(
        " ",
        request.scheme().orElseThrow(),
        request.url(),
        String.valueOf(request.isSecure()),
        String.valueOf(request.isEffectivelySecure()),
        String.valueOf(request.isForwarded()));
  }

  private static Shoostr started(Shoostr app) throws Exception {
    app.start();

    return app;
  }

  private static HttpTester.Response exchange(
      Shoostr app, String method, String target, String fields) throws IOException {
    try (var socket = new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), app.port())) {
      socket.setSoTimeout(3000);
      var message = method + " " + target + " HTTP/1.1\r\nHost: shop.example\r\n" + fields + "\r\n";
      socket.getOutputStream().write(message.getBytes(StandardCharsets.US_ASCII));
      var response = HttpTester.parseResponse(HttpTester.from(socket.getInputStream()));

      assertNotNull(response);

      return response;
    }
  }

  private static List<Map.Entry<String, String>> request(String scheme, String path) {
    return List.of(
        Map.entry(":method", "GET"),
        Map.entry(":scheme", scheme),
        Map.entry(":authority", "shop.example"),
        Map.entry(":path", path));
  }

  private static List<Map.Entry<String, String>> connect(String scheme) {
    return List.of(
        Map.entry(":method", "CONNECT"),
        Map.entry(":protocol", "websocket"),
        Map.entry(":scheme", scheme),
        Map.entry(":authority", "shop.example"),
        Map.entry(":path", "/socket"));
  }

  private static String upgradeFields() {
    return
        """
        Connection: Upgrade\r
        Upgrade: websocket\r
        Sec-WebSocket-Version: 13\r
        Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r
        """;
  }

  private static String preflightFields() {
    return
        """
        Origin: https://client.example\r
        Access-Control-Request-Method: GET\r
        """;
  }
}
