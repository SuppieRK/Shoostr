package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.http.HttpMethods;
import io.github.suppierk.shoostr.testing.TestServer;
import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class RouteCompositionTest {
  private final AtomicReference<Routes> retainedScope;
  private final AtomicReference<Request> retainedRequest;
  private Shoostr app;
  private TestServer test;

  RouteCompositionTest() {
    this.retainedScope = new AtomicReference<>();
    this.retainedRequest = new AtomicReference<>();
  }

  private static void orders(Routes orders) {
    orders.get((ignoredRequest, response) -> response.text("list"));
    orders.post((ignoredRequest, response) -> response.text("create"));
    orders.get("/", (ignoredRequest, response) -> response.text("slash"));
    orders.path(
        "/{id}",
        order -> {
          order.get((request, response) -> response.text(request.pathParam("id").orElseThrow()));
          order.patch((request, response) ->
              response.text("update:" + request.pathParam("id").orElseThrow()));
          order.delete((ignoredRequest, response) -> response.status(204));
        });
  }

  @BeforeEach
  void start() throws Exception {
    var configuredOptions = new Options();
    configuredOptions.setMaxRequestBytes(1024);
    configuredOptions.setMaxResponseBytes(1024);
    configuredOptions.setStreamBufferBytes(128);
    configuredOptions.setMaxParameters(1000);
    configuredOptions.setMultipart(new MultipartOptions());

    app =
        new Shoostr(configuredOptions)
            .modifyServer(nativeServer -> {
              var nativeConnector = (ServerConnector) nativeServer.getConnectors()[0];
              nativeConnector.setHost("127.0.0.1");
              nativeConnector.setPort(0);
              nativeConnector.setIdleTimeout(5000);
            });
    app.onRequestHeaders((request, ignored) -> {
      assertTrue(request.pathParam("id").isEmpty());
      assertTrue(request.routePattern().isEmpty());
    });
    app.routes()
        .path(
            "/api",
            api -> {
              retainedScope.set(api);
              api.path("orders", RouteCompositionTest::orders);
              api.path(
                  "/accounts/{accountId}",
                  account ->
                      account.path(
                          "orders/{id}",
                          order ->
                              order.get((routeRequest, response) -> {
                                retainedRequest.set(routeRequest);
                                response.text(
                                    routeRequest.pathParam("accountId").orElseThrow()
                                        + ":"
                                        + routeRequest.pathParam("id").orElseThrow());
                              })));
            });
    app.routes().path("v2/orders/", RouteCompositionTest::orders);
    app.routes()
        .get(
            "/flat/{id}",
            (routeRequest, response) -> {
              assertTrue(routeRequest.pathParam("missing").isEmpty());

              response.text(routeRequest.pathParam("id").orElseThrow());
            });
    app.routes()
        .path(
            "/order",
            group -> {
              group.get(
                  "/{id}",
                  (routeRequest, response) ->
                      response.text("parameter:" + routeRequest.pathParam("id").orElseThrow()));
              group.get("/latest", (ignoredRequest, response) -> response.text("literal"));
              group.post("/latest", (ignoredRequest, response) -> response.text("post"));
            });
    app.routes()
        .path(
            "/reverse-order",
            group -> {
              group.get("/latest", (ignoredRequest, response) -> response.text("literal"));
              group.get(
                  "/{id}",
                  (routeRequest, response) ->
                      response.text("parameter:" + routeRequest.pathParam("id").orElseThrow()));
            });
    app.routes().get("/fallback/fixed/x", (ignoredRequest, response) -> response.text("x"));
    app.routes()
        .get(
            "/fallback/{name}/y",
            (routeRequest, response) ->
                response.text(routeRequest.pathParam("name").orElseThrow()));
    app.routes()
        .route(
            HttpMethods.PROPFIND,
            "/properties",
            (routeRequest, response) -> response.text(routeRequest.method()));
    app.routes()
        .route(
            "PROPFIND",
            "/string-properties",
            (routeRequest, response) -> response.text(routeRequest.method()));
    app.routes()
        .path(
            "/string",
            group -> {
              group.route("GET", (ignoredRequest, response) -> response.text("group"));
              group.route(
                  "POST",
                  "/{id}",
                  (routeRequest, response) ->
                      response.text(routeRequest.pathParam("id").orElseThrow()));
              group.route(HttpMethods.DELETE, (ignoredRequest, response) -> response.status(204));
            });
    app.routes().path("/", root -> root.get((ignoredRequest, response) -> response.text("root")));
    app.routes()
        .get(
            "/unknown-param",
            (routeRequest, response) -> {
              assertEquals(Optional.empty(), routeRequest.pathParam("missing"));

              response.text("checked");
            });
    app.routes().route(HttpMethods.VERSION_CONTROL, "/items/{*rest}", (request, response) -> {});
    app.routes().post("/items/{id}", (request, response) -> {});
    app.routes().get("/items/42", (request, response) -> {});
    app.routes()
        .when(
            () -> false, routes -> routes.delete("/items/{id:[0-9]+}", (request, response) -> {}));
    test = TestServer.start(app);
  }

  @AfterEach
  void close() throws Exception {
    if (test != null) {
      test.close();
    } else if (app != null) {
      app.close();
    }
  }

  @Test
  void composesAndReusesGroupsWithOptionalBoundarySlashes() throws Exception {
    assertEquals(
        "root",
        test.send(request -> request.path("/"), HttpResponse.BodyHandlers.ofString()).body());

    for (String prefix : new String[] {"/api/orders", "/v2/orders"}) {
      assertEquals(
          "list",
          test.send(request -> request.path(prefix), HttpResponse.BodyHandlers.ofString()).body());
      assertEquals(
          "create",
          test.send(
                  request -> request.path(prefix).method(HttpMethods.POST),
                  HttpResponse.BodyHandlers.ofString())
              .body());
      assertEquals(
          "7",
          test.send(request -> request.path(prefix + "/7"), HttpResponse.BodyHandlers.ofString())
              .body());
      assertEquals(
          "update:7",
          test.send(
                  request -> request.path(prefix + "/7").method(HttpMethods.PATCH),
                  HttpResponse.BodyHandlers.ofString())
              .body());
      assertEquals(
          204,
          test.send(request -> request.path(prefix + "/7").method(HttpMethods.DELETE))
              .statusCode());
      assertEquals(
          "slash",
          test.send(request -> request.path(prefix + "/"), HttpResponse.BodyHandlers.ofString())
              .body());
    }
  }

  @Test
  void exposesParametersFromParentAndChildScopesWithHandlerLifetime() throws Exception {
    assertEquals(
        "a:42",
        test.send(
                request -> request.path("/api/accounts/a/orders/42"),
                HttpResponse.BodyHandlers.ofString())
            .body());

    var closedRequest = retainedRequest.get();

    assertThrows(IllegalStateException.class, () -> closedRequest.pathParam("id"));
    assertEquals(
        "checked",
        test.send(request -> request.path("/unknown-param"), HttpResponse.BodyHandlers.ofString())
            .body());
  }

  @Test
  void groupedAndFlatRoutesExposeTheSameDecodedValues() throws Exception {
    for (String value : new String[] {"abc", "a+b", "a%2Bb", "hello%20world", "caf%C3%A9"}) {
      var flat =
          test.send(
              request -> request.path("/flat/" + value), HttpResponse.BodyHandlers.ofString());
      var grouped =
          test.send(
              request -> request.path("/api/orders/" + value),
              HttpResponse.BodyHandlers.ofString());

      assertEquals(200, flat.statusCode());
      assertEquals(200, grouped.statusCode());
      assertEquals(flat.body(), grouped.body());
    }

    assertEquals(
        "hello world",
        test.send(
                request -> request.path("/flat/hello%20world"),
                HttpResponse.BodyHandlers.ofString())
            .body());
    assertEquals(
        "a+b",
        test.send(request -> request.path("/flat/a+b"), HttpResponse.BodyHandlers.ofString())
            .body());
    assertEquals(
        "café",
        test.send(request -> request.path("/flat/caf%C3%A9"), HttpResponse.BodyHandlers.ofString())
            .body());
  }

  @Test
  void retainsTransportRejectionOfAmbiguousPaths() throws Exception {
    // An independent client preserves the exact target spelling under transport rejection tests.
    try (var client = HttpClient.newHttpClient()) {
      for (var path : new String[] {"/flat/%252F", "/api/accounts//orders/42"}) {
        var reply = sendReplyRequestForRetainsTransportRejectionOfAmbiguousPaths(client, path);

        assertEquals(400, reply.statusCode());
      }
    }
  }

  private HttpResponse<String> sendReplyRequestForRetainsTransportRejectionOfAmbiguousPaths(
      HttpClient client, String path) throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .timeout(Duration.ofSeconds(5))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void prefersLiteralRoutesAndContinuesAfterPathOrMethodMismatch() throws Exception {
    assertEquals(
        "literal",
        test.send(request -> request.path("/order/latest"), HttpResponse.BodyHandlers.ofString())
            .body());
    assertEquals(
        "literal",
        test.send(
                request -> request.path("/reverse-order/latest"),
                HttpResponse.BodyHandlers.ofString())
            .body());
    assertEquals(
        "post",
        test.send(
                request -> request.path("/order/latest").method(HttpMethods.POST),
                HttpResponse.BodyHandlers.ofString())
            .body());
    assertEquals(
        "fixed",
        test.send(
                request -> request.path("/fallback/fixed/y"), HttpResponse.BodyHandlers.ofString())
            .body());
  }

  @Test
  void distinguishesNotFoundFromMethodNotAllowedAndIncludesAllMatchingMethods() throws Exception {
    assertEquals(404, test.send(request -> request.path("/api/accounts/a/orders")).statusCode());

    var result = test.send(request -> request.path("/order/latest").method(HttpMethods.DELETE));

    assertEquals(405, result.statusCode());
    assertEquals("GET, POST", result.headers().firstValue("Allow").orElseThrow());

    var unknown =
        test.send(
            request -> request.path("/order/latest").method("CUSTOM"),
            HttpResponse.BodyHandlers.ofString());

    assertEquals(405, unknown.statusCode());
    assertEquals("GET, POST", unknown.headers().firstValue("Allow").orElseThrow());
    assertEquals(
        "PROPFIND",
        test.send(
                request -> request.path("/properties").method(HttpMethods.PROPFIND),
                HttpResponse.BodyHandlers.ofString())
            .body());
  }

  @Test
  void ordersAllowedMethodsAcrossOverlappingRoutesIncludingUnavailableEndpoints() throws Exception {
    var denied = test.send(request -> request.path("/items/42").method(HttpMethods.DELETE));

    assertEquals(404, denied.statusCode());
    assertTrue(denied.headers().firstValue("Allow").isEmpty());

    var numeric = test.send(request -> request.path("/items/42").method(HttpMethods.PUT));

    assertEquals(405, numeric.statusCode());
    assertEquals(
        "DELETE, GET, POST, VERSION-CONTROL", numeric.headers().firstValue("Allow").orElseThrow());

    var other = test.send(request -> request.path("/items/book").method(HttpMethods.PUT));

    assertEquals(405, other.statusCode());
    assertEquals("POST, VERSION-CONTROL", other.headers().firstValue("Allow").orElseThrow());
  }

  @Test
  void freezesRetainedScopesAndRejectsEvenEmptyGroupsAfterStartup() {
    var scope = retainedScope.get();
    var routes = app.routes();

    assertThrows(
        IllegalStateException.class,
        () -> scope.get("later", (ignoredRequest, ignoredResponse) -> {}));
    assertThrows(IllegalStateException.class, () -> scope.path("later", ignoredRoutes -> {}));
    assertThrows(IllegalStateException.class, () -> routes.path("later", ignoredRoutes -> {}));
    assertThrows(
        IllegalStateException.class,
        () -> routes.route("GET", "/later", (ignoredRequest, ignoredResponse) -> {}));
  }

  @Test
  void exposesOneRootAndRoutesStringMethodsThroughGroupedAndFlatPaths() throws Exception {
    var rootRoutes = app.routes();

    assertSame(rootRoutes, app.routes());
    assertEquals(
        "PROPFIND",
        test.send(
                request -> request.path("/string-properties").method(HttpMethods.PROPFIND),
                HttpResponse.BodyHandlers.ofString())
            .body());
    assertEquals(
        "group",
        test.send(request -> request.path("/string"), HttpResponse.BodyHandlers.ofString()).body());
    assertEquals(
        "42",
        test.send(
                request -> request.path("/string/42").method(HttpMethods.POST),
                HttpResponse.BodyHandlers.ofString())
            .body());
    assertEquals(
        204, test.send(request -> request.path("/string").method(HttpMethods.DELETE)).statusCode());

    var rejected = test.send(request -> request.path("/string").method(HttpMethods.PUT));

    assertEquals(405, rejected.statusCode());
    assertEquals("DELETE, GET", rejected.headers().firstValue("Allow").orElseThrow());
  }

  @Test
  void rootCallbackRegistersFlatAndComposedRoutesAndReturnsApplication() throws Exception {
    {
      var candidate = new Shoostr();

      try (Closeable candidateCleanup = candidate::close) {
        assertSame(
            candidate,
            candidate.routes(routes -> {
              assertSame(candidate.routes(), routes);

              routes.get("/health", (ignoredRequest, response) -> response.text("ok"));
              routes.path(
                  "/orders",
                  orders -> {
                    orders.get(
                        "/{id}",
                        (request, response) ->
                            response.text("order:" + request.pathParam("id").orElseThrow()));
                    orders.get("/latest", (ignoredRequest, response) -> response.text("latest"));
                  });
            }));

        try (var fixture = TestServer.start(candidate)) {
          assertEquals(
              "ok",
              fixture
                  .send(request -> request.path("/health"), HttpResponse.BodyHandlers.ofString())
                  .body());
          assertEquals(
              "latest",
              fixture
                  .send(
                      request -> request.path("/orders/latest"),
                      HttpResponse.BodyHandlers.ofString())
                  .body());
          assertEquals(
              "order:42",
              fixture
                  .send(request -> request.path("/orders/42"), HttpResponse.BodyHandlers.ofString())
                  .body());
        }
      }
    }
  }

  @Test
  void rootCallbackPropagatesFailureAndKeepsEarlierRegistrations() throws Exception {
    {
      var candidate = new Shoostr();

      try (Closeable candidateCleanup1 = candidate::close) {
        var failure = new IllegalArgumentException("registration failed");

        assertSame(
            failure,
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    candidate.routes(routes -> {
                      routes.get("/before", (ignoredRequest, response) -> response.text("before"));
                      throw failure;
                    })));

        assertSame(
            candidate,
            candidate.routes(routes ->
                routes.get("/after", (ignoredRequest, response) -> response.text("after"))));

        try (var fixture = TestServer.start(candidate)) {
          assertEquals(
              "before",
              fixture
                  .send(request -> request.path("/before"), HttpResponse.BodyHandlers.ofString())
                  .body());
          assertEquals(
              "after",
              fixture
                  .send(request -> request.path("/after"), HttpResponse.BodyHandlers.ofString())
                  .body());
          assertThrows(IllegalStateException.class, () -> candidate.routes(ignoredRoutes -> {}));
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/}id",
        "/<id",
        "/>id",
        "/before{after",
        "/before}after",
        "/before*after",
        "/before<after",
        "/before>after",
        "/before?after",
        "/before#after"
      })
  void rejectsReservedSymbolsDuringRouteRegistration(String pattern) throws Exception {
    {
      var candidate = new Shoostr();

      try (Closeable candidateCleanup2 = candidate::close) {
        var routes = candidate.routes();

        assertThrows(
            IllegalArgumentException.class,
            () -> routes.get(pattern, (ignoredRequest, ignoredResponse) -> {}));
      }
    }
  }

  @Test
  void rejectsEveryAsciiControlCharacterEmbeddedInLiteralSegments() throws Exception {
    var candidate = new Shoostr();

    try (Closeable candidateCleanup = candidate::close) {
      var routes = candidate.routes();
      for (var character = 0; character < 32; character++) {
        var pattern = "/before" + (char) character + "after";
        assertThrows(
            IllegalArgumentException.class,
            () -> routes.get(pattern, (request, response) -> {}),
            "ASCII character " + character);
      }

      assertThrows(
          IllegalArgumentException.class,
          () -> routes.get("/before\u007fafter", (request, response) -> {}));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/before after", "/before~after", "/before\u0080after", "/before\u009fafter",
        "/before\u00a0after", "/beforeéafter", "/before%7Bafter", "/before%00after",
        "/before%7Fafter"
      })
  void acceptsLiteralCharactersOutsideTheAsciiControlAndReservedSets(String pattern)
      throws Exception {
    var candidate = new Shoostr();

    try (Closeable candidateCleanup = candidate::close) {
      assertDoesNotThrow(() -> candidate.routes().get(pattern, (request, response) -> {}));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"a", "_", "a0_-"})
  void acceptsAndCapturesAsciiParameterNamesInPlainAndConstrainedRoutes(String name)
      throws Exception {
    var candidate = new Shoostr();

    try (Closeable candidateCleanup = candidate::close) {
      candidate
          .routes()
          .get(
              "/plain/{" + name + "}",
              (request, response) -> response.text(request.pathParam(name).orElseThrow()))
          .get(
              "/constrained/{" + name + ":[0-9]+}",
              (request, response) -> response.text(request.pathParam(name).orElseThrow()));

      try (var fixture = TestServer.start(candidate)) {
        assertEquals(
            "7",
            fixture
                .send(request -> request.path("/plain/7"), HttpResponse.BodyHandlers.ofString())
                .body());
        assertEquals(
            "7",
            fixture
                .send(
                    request -> request.path("/constrained/7"), HttpResponse.BodyHandlers.ofString())
                .body());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "0a", "-a", "a.b", "é"})
  void rejectsInvalidParameterNamesInPlainAndConstrainedRoutes(String name) throws Exception {
    var candidate = new Shoostr();

    try (Closeable candidateCleanup = candidate::close) {
      var routes = candidate.routes();
      assertThrows(
          IllegalArgumentException.class,
          () -> routes.get("/plain/{" + name + "}", (request, response) -> {}));
      assertThrows(
          IllegalArgumentException.class,
          () -> routes.get("/constrained/{" + name + ":[0-9]+}", (request, response) -> {}));
    }
  }

  @ParameterizedTest
  @EnumSource(HttpMethods.class)
  void treatsStringAndEnumRegistrationsAsTheSameMethod(HttpMethods method) throws Exception {
    {
      var candidate = new Shoostr();

      try (Closeable candidateCleanup3 = candidate::close) {
        var routes = candidate.routes();

        assertSame(
            routes, routes.route(method.value(), "/{id}", (ignoredRequest, ignoredResponse) -> {}));
        assertThrows(
            IllegalArgumentException.class,
            () -> routes.route(method, "/{name}", (ignoredRequest, ignoredResponse) -> {}));
      }
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"", "get", "Get", " GET", "GET ", "CUSTOM", "*", "BASELINE_CONTROL", "GET\r\n"})
  void rejectsUnrecognizedWireMethodsDuringRegistration(String method) throws Exception {
    {
      var candidate = new Shoostr();

      try (Closeable candidateCleanup4 = candidate::close) {
        var routes = candidate.routes();

        assertThrows(
            IllegalArgumentException.class,
            () -> routes.route(method, "/", (ignoredRequest, ignoredResponse) -> {}));
      }
    }
  }

  @ParameterizedTest
  @NullSource
  void rejectsNullStringMethod(String method) throws Exception {
    {
      var candidate = new Shoostr();

      try (Closeable candidateCleanup5 = candidate::close) {
        var routes = candidate.routes();

        assertThrows(
            NullPointerException.class,
            () -> routes.route(method, "/", (ignoredRequest, ignoredResponse) -> {}));
      }
    }
  }

  @Test
  void validatesComposedParametersAndEquivalentRouteShapes() throws Exception {
    {
      var candidate = new Shoostr();

      try (Closeable candidateCleanup6 = candidate::close) {
        var routes = candidate.routes();
        Consumer<Routes> duplicateParameter =
            group -> group.get("/{id}", (ignoredRequest, ignoredResponse) -> {});

        assertThrows(
            IllegalArgumentException.class, () -> routes.path("/{id}", duplicateParameter));

        routes.path("/api", group -> group.get("/{id}", (ignoredRequest, ignoredResponse) -> {}));

        assertThrows(
            IllegalArgumentException.class,
            () -> routes.get("/api/{name}", (ignoredRequest, ignoredResponse) -> {}));

        routes.post("/api/{name}", (ignoredRequest, ignoredResponse) -> {});
        candidate
            .routes()
            .path(
                "/api",
                ignoredRoutes -> assertThrows(IllegalStateException.class, candidate::start));
        candidate.routes().get("/after", (ignoredRequest, ignoredResponse) -> {});
      }
    }
  }

  @Test
  void rejectsPathParameterAccessFromAnotherThread() throws Exception {
    var configuredOptions = new Options();
    configuredOptions.setMaxRequestBytes(1024);
    configuredOptions.setMaxResponseBytes(1024);
    configuredOptions.setStreamBufferBytes(128);
    configuredOptions.setMaxParameters(1000);
    configuredOptions.setMultipart(new MultipartOptions());

    {
      var candidate =
          createCandidateForRejectsPathParameterAccessFromAnotherThread(configuredOptions);

      try (Closeable candidateCleanup7 = candidate::close) {
        candidate
            .routes()
            .get(
                "/{id}",
                (routeRequest, response) -> {
                  var failure = new AtomicReference<Throwable>();
                  var thread =
                      createThreadForRejectsPathParameterAccessFromAnotherThread(
                          routeRequest, failure);
                  thread.join();

                  assertInstanceOf(IllegalStateException.class, failure.get());

                  response.text("checked");
                });

        try (var candidateTest = TestServer.start(candidate)) {
          var result =
              candidateTest.send(
                  request -> request.path("/42").timeout(Duration.ofSeconds(5)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals("checked", result.body());
        }
      }
    }
  }

  private Shoostr createCandidateForRejectsPathParameterAccessFromAnotherThread(
      Options configuredOptions) {
    return new Shoostr(configuredOptions)
        .modifyServer(nativeServer -> {
          var nativeConnector = (ServerConnector) nativeServer.getConnectors()[0];
          nativeConnector.setHost("127.0.0.1");
          nativeConnector.setPort(0);
          nativeConnector.setIdleTimeout(5000);
        });
  }

  private Thread createThreadForRejectsPathParameterAccessFromAnotherThread(
      Request request, AtomicReference<Throwable> failure) {
    return Thread.startVirtualThread(() -> {
      try {
        request.pathParam("id");
      } catch (Throwable error) {
        failure.set(error);
      }
    });
  }
}
