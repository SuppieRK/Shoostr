package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.suppierk.shoostr.testing.TestServer;
import java.io.Closeable;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class LocalRequestObservationTest {
  private static Shoostr withExecutionMode(Options options, boolean virtualApplication) {
    options.setVirtualThreads(virtualApplication);

    return new Shoostr(options)
        .onRequestHeaders((request, response) ->
            assertEquals(virtualApplication, Thread.currentThread().isVirtual()));
  }

  @Test
  void completesSuccessfulScopesInOrderAcrossApplicationAndRouteFactories() throws Exception {
    var events = new CopyOnWriteArrayList<String>();
    var done = new CompletableFuture<Void>();
    var app = new Shoostr();

    try (Closeable cleanup = app::close) {
      app.observe(request -> {
        throw new IllegalStateException("factory");
      });
      app.observe(request -> recordingScope(events, "app"));
      app.afterRequest(outcome -> {
        events.add("app observer");
        done.complete(null);
      });
      app.routes()
          .get(
              "/scopes",
              (request, response) -> response.text("ok"),
              lifecycle -> {
                lifecycle.observe(request -> recordingScope(events, "first"));
                lifecycle.observe(request -> null);
                lifecycle.observe(request -> recordingScope(events, "second"));
                lifecycle.afterRequest(outcome -> events.add("local observer"));
              });

      try (var test = TestServer.start(app)) {
        assertEquals(200, test.send(request -> request.path("/scopes")).statusCode());
        done.get(3, TimeUnit.SECONDS);
        assertEquals(
            List.of(
                "close second",
                "close first",
                "close app",
                "complete app",
                "complete first",
                "complete second",
                "local observer",
                "app observer"),
            events);
      }
    }
  }

  private static RequestObservation recordingScope(List<String> events, String name) {
    return new RequestObservation() {
      @Override
      public void close() {
        events.add("close " + name);
      }

      @Override
      public void complete(RequestOutcome outcome) {
        events.add("complete " + name);
      }
    };
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false"})
  void preservesErrorHandlerFailureWhenObservationIsConfigured(boolean global, boolean sibling)
      throws Exception {
    var original = new IllegalArgumentException("handler");
    var rendering = new IllegalStateException("renderer");
    var app = new Shoostr();

    try (Closeable cleanup = app::close) {
      if (global) {
        app.afterRequest(ignored -> {});
      }

      if (sibling) {
        app.routes()
            .post(
                "/error",
                (request, response) -> response.text("unused"),
                lifecycle -> lifecycle.observe(request -> outcome -> {}));
      }

      app.exception(
          IllegalArgumentException.class,
          (failure, request, response) -> {
            throw rendering;
          });
      app.routes()
          .get(
              "/error",
              (request, response) -> {
                throw original;
              });

      try (var test = TestServer.start(app)) {
        assertEquals(500, test.send(request -> request.path("/error")).statusCode());
        assertEquals(global || sibling ? 1 : 0, original.getSuppressed().length);
        if (global || sibling) {
          assertSame(rendering, original.getSuppressed()[0]);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void inheritsTheSameFactoryOnceAndCompletesWithoutAppObservers(boolean virtualApplication)
      throws Exception {
    var started = new AtomicInteger();
    var closed = new AtomicInteger();
    var completed = new CompletableFuture<RequestOutcome>();
    Function<Request, RequestObservation> factory =
        createFactoryForInheritsTheSameFactoryOnceAndCompletesWithoutAppObservers(
            started, closed, completed);

    {
      var app = withExecutionMode(new Options(), virtualApplication);

      try (Closeable appCleanup = app::close) {
        app.routes()
            .path(
                "/api",
                routes ->
                    routes.get(
                        "/ok",
                        (ignored, response) -> response.text("ok"),
                        lifecycle -> lifecycle.observe(factory).observe(factory)),
                lifecycle -> lifecycle.observe(factory));

        try (var test = TestServer.start(app)) {
          assertEquals(200, test.send(request -> request.path("/api/ok")).statusCode());
          assertEquals(200, completed.get(5, TimeUnit.SECONDS).statusCode());
          assertEquals(1, started.get());
          assertEquals(1, closed.get());
        }
      }
    }
  }

  private Function<Request, RequestObservation>
      createFactoryForInheritsTheSameFactoryOnceAndCompletesWithoutAppObservers(
          AtomicInteger started,
          AtomicInteger closed,
          CompletableFuture<RequestOutcome> completed) {
    return request -> {
      assertEquals("/api/ok", request.routePattern().orElseThrow());

      started.incrementAndGet();

      return new RequestObservation() {
        @Override
        public void close() {
          closed.incrementAndGet();
        }

        @Override
        public void complete(RequestOutcome outcome) {
          completed.complete(outcome);
        }
      };
    };
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void isolatesLocalObservationFailuresWithoutRejectingTheEndpoint(boolean virtualApplication)
      throws Exception {
    var completed = new CompletableFuture<RequestOutcome>();
    var current = new ThreadLocal<String>();

    {
      var app = withExecutionMode(new Options(), virtualApplication);

      try (Closeable appCleanup1 = app::close) {
        app.routes()
            .get(
                "/ok",
                (ignoredRequest, response) -> response.text(current.get()),
                lifecycle -> {
                  lifecycle.observe(ignoredRequest -> {
                    throw new IllegalStateException("factory");
                  });
                  lifecycle.observe(ignoredRequest ->
                      new RequestObservation() {
                        @Override
                        public void close() {
                          throw new IllegalStateException("scope");
                        }

                        @Override
                        public void complete(RequestOutcome outcome) {
                          throw new IllegalStateException("completion");
                        }
                      });
                  lifecycle.observe(ignoredRequest -> {
                    current.set("observed");

                    return new RequestObservation() {
                      @Override
                      public void close() {
                        current.remove();
                      }

                      @Override
                      public void complete(RequestOutcome outcome) {
                        completed.complete(outcome);
                      }
                    };
                  });
                });

        try (var test = TestServer.start(app)) {
          var result =
              test.send(request -> request.path("/ok"), HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("observed", result.body());
          assertNull(completed.get(5, TimeUnit.SECONDS).applicationFailure());
        }
      }
    }
  }

  @Test
  void rejectsObservationRegistrationAfterTheCallbackReturns() throws Exception {
    var retained = new AtomicReference<Lifecycle>();
    var retainedLifecycle = new AtomicReference<Lifecycle>();

    {
      var app = new Shoostr();

      try (Closeable appCleanup2 = app::close) {
        app.routes()
            .get(
                "/ok",
                (ignoredRequest, ignoredResponse) -> {},
                extensions -> {
                  retained.set(extensions);
                  retainedLifecycle.set(extensions);
                });
        var configuration = retained.get();
        var lifecycle = retainedLifecycle.get();

        assertThrows(
            IllegalStateException.class,
            () -> configuration.beforeRouteHandler((request, response) -> {}));
        assertThrows(
            IllegalStateException.class,
            () -> lifecycle.observe(ignoredRequest -> ignoredRequestOutcome -> {}));
      }
    }
  }
}
