package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.testing.TestServer;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.server.Components;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Handler.Wrapper;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class MatchedTaskOwnershipTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void retiresTaskOwnershipWhenWorkerObservationCleanupFailsFatally(boolean handlerFailure)
      throws Exception {
    var fatal = new LinkageError("attached cleanup failed");
    var terminal = new CompletableFuture<RequestOutcome>();
    var completions = new AtomicInteger();
    var invoked = new AtomicInteger();

    try (var workers = Executors.newSingleThreadExecutor()) {
      var executor = new TrackingExecutor(workers, false);
      var app = new Shoostr();

      try (Closeable appCleanup = app::close;
          var drivers = Executors.newVirtualThreadPerTaskExecutor()) {
        configureApplication(
            app, executor, handlerFailure ? "failure" : "success", terminal, completions, invoked);
        app.observe(ignored -> fatalAttachedCleanup(fatal));

        try (var test = TestServer.start(app)) {
          var response = submitRequest(test, drivers);

          try {
            var task = executor.submitted.get(3, TimeUnit.SECONDS);
            assertSame(fatal, executor.executed.get(3, TimeUnit.SECONDS));
            retiredReferences(task).forEach((field, retired) -> assertTrue(retired, field));
            assertEquals(0, pendingMatches(app));
            assertEquals(1, invoked.get());
          } finally {
            response.cancel(true);
          }
        }
      }
    }
  }

  private RequestObservation fatalAttachedCleanup(Error fatal) {
    return new RequestObservation() {
      @Override
      public AutoCloseable attach() {
        return () -> {
          throw fatal;
        };
      }

      @Override
      public void complete(RequestOutcome outcome) {
        // This observation only exercises request ownership during application execution.
      }
    };
  }

  @Test
  void submissionErrorAfterWorkerClaimPreservesTheRunningExchange() throws Exception {
    var entered = new CountDownLatch(1);
    var releaseHandler = new CountDownLatch(1);
    var admissionFinished = new CompletableFuture<Throwable>();
    var nativeCompletions = new AtomicInteger();
    var terminal = new CompletableFuture<RequestOutcome>();
    var completions = new AtomicInteger();
    var invoked = new AtomicInteger();
    var replayReturned = new CompletableFuture<Void>();

    try (var workers = Executors.newSingleThreadExecutor()) {
      var executor =
          new TrackingExecutor(workers, true, startThenFail(workers, entered, replayReturned));
      var app = new Shoostr();

      try (Closeable appCleanup = app::close;
          var drivers = Executors.newVirtualThreadPerTaskExecutor()) {
        app.modifyServer(server -> server.setStopTimeout(0));
        app.afterRequest(outcome -> {
          completions.incrementAndGet();
          terminal.complete(outcome);
        });
        app.routes()
            .get(
                "/selected",
                executor,
                (request, response) -> {
                  invoked.incrementAndGet();
                  entered.countDown();
                  assertTrue(releaseHandler.await(5, TimeUnit.SECONDS));
                  response.text("success");
                });
        app.modifyServer(server ->
            server.setHandler(
                trackNativeCompletion(server.getHandler(), nativeCompletions, admissionFinished)));

        try (var test = TestServer.start(app)) {
          var response = submitRequest(test, drivers);

          try {
            final var task = executor.submitted.get(3, TimeUnit.SECONDS);
            assertNull(admissionFinished.get(3, TimeUnit.SECONDS));
            assertTrue(replayReturned.isDone());
            assertEquals(1L, releaseHandler.getCount());
            assertEquals(0, nativeCompletions.get());
            retiredReferences(task)
                .forEach(
                    (field, retired) -> assertEquals("admission".equals(field), retired, field));
            assertEquals(1, pendingMatches(app));

            releaseHandler.countDown();
            var result = response.get(5, TimeUnit.SECONDS);
            assertEquals(200, result.statusCode());
            assertEquals("success", result.body());
            terminal.get(3, TimeUnit.SECONDS);
            workers.submit(() -> {}).get(3, TimeUnit.SECONDS);

            assertEquals(1, nativeCompletions.get());
            assertEquals(1, completions.get());
            assertEquals(1, invoked.get());
            retiredReferences(task).forEach((field, retired) -> assertTrue(retired, field));
            assertEquals(0, pendingMatches(app));
          } finally {
            releaseHandler.countDown();
            response.cancel(true);
          }
        }
      } finally {
        releaseHandler.countDown();
      }
    }
  }

  private Consumer<Runnable> startThenFail(
      ExecutorService workers, CountDownLatch entered, CompletableFuture<Void> replayReturned) {
    return command -> {
      workers.execute(command);
      awaitRelease(entered);

      command.run();
      replayReturned.complete(null);
      throw new LinkageError("executor hook failed after delegation");
    };
  }

  private Handler trackNativeCompletion(
      Handler delegate, AtomicInteger completions, CompletableFuture<Throwable> admissionFinished) {
    return new Wrapper(delegate) {
      @Override
      public boolean handle(Request request, Response response, Callback callback)
          throws Exception {
        try {
          return super.handle(request, response, countCompletion(callback, completions));
        } catch (Exception | Error failure) {
          admissionFinished.complete(failure);
          throw failure;
        } finally {
          admissionFinished.complete(null);
        }
      }
    };
  }

  private Callback countCompletion(Callback callback, AtomicInteger completions) {
    return Callback.from(
        () -> {
          completions.incrementAndGet();
          callback.succeeded();
        },
        failure -> {
          completions.incrementAndGet();
          callback.failed(failure);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"success", "failure", "rejected", "cancelled"})
  void retiresTheActualSubmittedTaskAndRegistryEntry(String mode) throws Exception {
    var releaseWorker = new CountDownLatch(1);
    var terminal = new CompletableFuture<RequestOutcome>();
    var completions = new AtomicInteger();
    var invoked = new AtomicInteger();

    try (var workers = Executors.newSingleThreadExecutor()) {
      var executor = new TrackingExecutor(workers, "rejected".equals(mode));
      var app = new Shoostr();

      try (Closeable appCleanup = app::close;
          var drivers = Executors.newVirtualThreadPerTaskExecutor()) {
        if ("cancelled".equals(mode)) {
          occupyWorker(workers, releaseWorker);
        }

        configureApplication(app, executor, mode, terminal, completions, invoked);

        try (var test = TestServer.start(app)) {
          var response = submitRequest(test, drivers);

          try {
            var task = executor.submitted.get(3, TimeUnit.SECONDS);
            if ("cancelled".equals(mode)) {
              retiredReferences(task).forEach((field, retired) -> assertFalse(retired, field));
              app.close();
            } else {
              var result = response.get(5, TimeUnit.SECONDS);
              assertEquals(expectedStatus(mode), result.statusCode());
              assertEquals(mode, result.body());
            }

            terminal.get(3, TimeUnit.SECONDS);

            if (!"rejected".equals(mode) && !"cancelled".equals(mode)) {
              assertNull(executor.executed.get(3, TimeUnit.SECONDS));
            }

            assertEquals(1, completions.get());
            retiredReferences(task).forEach((field, retired) -> assertTrue(retired, field));
            assertEquals(0, pendingMatches(app));

            releaseWorker.countDown();
            if ("cancelled".equals(mode)) {
              assertNull(executor.executed.get(3, TimeUnit.SECONDS));

              try {
                response.get(3, TimeUnit.SECONDS);
              } catch (ExecutionException expectedTransportClosure) {
                // Native shutdown can close the transport before an HTTP response is written.
              }
            }

            assertEquals("success".equals(mode) || "failure".equals(mode) ? 1 : 0, invoked.get());
            assertEquals(1, completions.get());
            assertFalse(workers.isShutdown());
          } finally {
            releaseWorker.countDown();
            response.cancel(true);
          }
        }
      } finally {
        releaseWorker.countDown();
      }
    }
  }

  @Test
  void shutdownCancelsEveryQueuedExchangeAfterConcurrentAdmissionAndOverflow() throws Exception {
    var releaseWorker = new CountDownLatch(1);
    var completed = new AtomicInteger();
    var invoked = new AtomicInteger();
    var nativeCompletions = new AtomicInteger();
    var queue = new ArrayBlockingQueue<Runnable>(12);

    try (var workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue)) {
      var app = new Shoostr();

      try (Closeable appCleanup = app::close;
          var drivers = Executors.newVirtualThreadPerTaskExecutor()) {
        configureApplication(
            app, workers, "success", new CompletableFuture<>(), completed, invoked);
        app.routes().post("/queued", workers, (request, response) -> invoked.incrementAndGet());
        app.modifyServer(server ->
            server.setHandler(
                trackNativeCompletion(
                    server.getHandler(), nativeCompletions, new CompletableFuture<>())));
        occupyWorker(workers, releaseWorker);

        try (var test = TestServer.start(app)) {
          var requests = new ArrayList<Future<HttpResponse<String>>>();

          try {
            for (int i = 0; i < 12; i++) {
              requests.add(
                  drivers.submit(() ->
                      test.send(
                          request -> request.path("/queued").method("POST"),
                          HttpResponse.BodyHandlers.ofString())));
            }
            await().atMost(Duration.ofSeconds(3)).until(() -> queue.remainingCapacity() == 0);

            var overflow = submitRequest(test, drivers).get(3, TimeUnit.SECONDS);
            assertEquals(503, overflow.statusCode());
            assertEquals("rejected", overflow.body());

            app.close();
            assertEquals(13, completed.get());
            assertEquals(13, nativeCompletions.get());

            releaseWorker.countDown();
            await().atMost(Duration.ofSeconds(3)).until(queue::isEmpty);
            workers.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertEquals(0, invoked.get());
            assertEquals(13, completed.get());
            assertEquals(13, nativeCompletions.get());
          } finally {
            releaseWorker.countDown();
            requests.forEach(request -> request.cancel(true));
          }
        }
      } finally {
        releaseWorker.countDown();
      }
    }
  }

  @Test
  void shutdownRacingWorkerEntryFinalizesOnceAndIgnoresLaterExecution() throws Exception {
    var releaseWorker = new CountDownLatch(1);
    var terminal = new CompletableFuture<RequestOutcome>();
    var completions = new AtomicInteger();
    var admissionFinished = new CompletableFuture<Throwable>();
    var nativeCompletions = new AtomicInteger();
    var invoked = new AtomicInteger();

    try (var workers = Executors.newSingleThreadExecutor()) {
      var executor = new TrackingExecutor(workers, false);
      var app = new Shoostr();

      try (Closeable appCleanup = app::close;
          var drivers = Executors.newVirtualThreadPerTaskExecutor()) {
        configureApplication(app, executor, "success", terminal, completions, invoked);
        app.beforeClose(releaseWorker::countDown);
        app.modifyServer(server ->
            server.setHandler(
                trackNativeCompletion(server.getHandler(), nativeCompletions, admissionFinished)));
        occupyWorker(workers, releaseWorker);

        try (var test = TestServer.start(app)) {
          var response = submitRequest(test, drivers);

          try {
            final var task = executor.submitted.get(3, TimeUnit.SECONDS);
            assertNull(admissionFinished.get(3, TimeUnit.SECONDS));

            app.close();

            assertNull(executor.executed.get(5, TimeUnit.SECONDS));
            var outcome = terminal.get(5, TimeUnit.SECONDS);
            workers.submit(task).get(3, TimeUnit.SECONDS);

            if (invoked.get() == 0) {
              assertInstanceOf(RejectedExecutionException.class, outcome.applicationFailure());
            } else {
              assertEquals(1, invoked.get());
            }

            assertEquals(1, nativeCompletions.get());
            assertEquals(1, completions.get());
          } finally {
            response.cancel(true);
          }
        }
      } finally {
        releaseWorker.countDown();
      }
    }
  }

  @Test
  void doesNotSubmitSelectedWorkAfterShutdownStopsAdmission() throws Exception {
    var headersEntered = new CountDownLatch(1);
    var releaseHeaders = new CountDownLatch(1);
    var closeEntered = new CountDownLatch(1);
    var releaseClose = new CountDownLatch(1);
    var terminal = new CompletableFuture<RequestOutcome>();
    var completions = new AtomicInteger();
    var invoked = new AtomicInteger();

    try (var workers = Executors.newSingleThreadExecutor()) {
      var executor = new TrackingExecutor(workers, false);
      var app = new Shoostr();

      try (Closeable appCleanup = app::close;
          var drivers = Executors.newVirtualThreadPerTaskExecutor()) {
        configureApplication(app, executor, "success", terminal, completions, invoked);
        app.onRequestHeaders((request, response) -> {
          headersEntered.countDown();
          assertTrue(releaseHeaders.await(5, TimeUnit.SECONDS));
        });
        app.beforeClose(() -> {
          closeEntered.countDown();
          awaitRelease(releaseClose);
        });

        try (var test = TestServer.start(app)) {
          var response = submitRequest(test, drivers);
          Future<?> closing = null;

          try {
            assertTrue(headersEntered.await(3, TimeUnit.SECONDS));
            closing =
                drivers.submit(() -> {
                  app.close();
                  return null;
                });
            assertTrue(closeEntered.await(3, TimeUnit.SECONDS));
            releaseHeaders.countDown();

            var result = response.get(5, TimeUnit.SECONDS);
            assertEquals(503, result.statusCode());
            assertEquals("rejected", result.body());
            terminal.get(3, TimeUnit.SECONDS);
            assertEquals(1, completions.get());
            assertEquals(0, invoked.get());
            assertFalse(executor.submitted.isDone());
            assertEquals(0, pendingMatches(app));
          } finally {
            releaseHeaders.countDown();
            releaseClose.countDown();
            if (closing != null) {
              closing.get(5, TimeUnit.SECONDS);
            }

            response.cancel(true);
          }
        }
      } finally {
        releaseHeaders.countDown();
        releaseClose.countDown();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void cancelsEveryQueuedExchangeWhenSnapshotReleaseFails(boolean failResponse) throws Exception {
    var releaseWorker = new CountDownLatch(1);
    var requests = new AtomicInteger();
    var responses = new AtomicInteger();
    var aborts = new AtomicInteger();
    var invoked = new AtomicInteger();
    var completed = new AtomicInteger();
    var closed = new AtomicInteger();
    var app = new Shoostr();

    try (var workers = Executors.newSingleThreadExecutor();
        Closeable cleanup = app::close;
        var drivers = Executors.newVirtualThreadPerTaskExecutor()) {
      var earlier = new IllegalStateException("before stop");
      var buffers = throwingBuffers(failResponse, requests, responses);
      app.modifyServer(server -> {
        server.setStopTimeout(0);
        server.setHandler(countAborts(server.getHandler(), buffers, aborts));
      });
      app.withExtension(countCleanup(closed, failResponse ? null : earlier));
      app.onRequestHeaders((request, response) -> {
        assertEquals(30000, request.bodyBytes().length);
        response.body("application/octet-stream", new byte[16384]);
      });
      app.afterRequest(outcome -> completed.incrementAndGet());
      app.routes().post("/queued", workers, (request, response) -> invoked.incrementAndGet());

      try (var test = TestServer.start(app)) {
        occupyWorker(workers, releaseWorker);

        var clients = new ArrayList<Future<?>>();

        try {
          for (int i = 0; i < 2; i++) {
            clients.add(
                drivers.submit(() ->
                    test.send(
                        request -> request.path("/queued").method("POST").body(new byte[30000]))));
          }
          await().atMost(Duration.ofSeconds(5)).until(() -> pendingMatches(app) == 2);

          if (failResponse) {
            var failure = assertThrows(IOException.class, app::close);
            assertInstanceOf(IllegalStateException.class, failure.getCause());
          } else {
            var fatal = assertThrows(LinkageError.class, app::close);
            assertEquals("request page 1", fatal.getMessage());
            assertEquals("request page 2", fatal.getSuppressed()[0].getMessage());
            assertEquals("request page 3", fatal.getSuppressed()[1].getMessage());
            assertEquals(
                "request page 4", fatal.getSuppressed()[1].getSuppressed()[0].getMessage());
            assertEquals(3, fatal.getSuppressed().length);
            var prior = assertInstanceOf(IOException.class, fatal.getSuppressed()[2]);
            assertSame(earlier, prior.getCause());
          }

          assertEquals(0, pendingMatches(app));
          assertEquals(2, aborts.get());
          assertEquals(2, completed.get());
          assertEquals(2, responses.get());
          assertEquals(4, requests.get());
          assertEquals(1, closed.get());
        } finally {
          clients.forEach(client -> client.cancel(true));
          releaseWorker.countDown();
        }

        workers.submit(() -> {}).get(3, TimeUnit.SECONDS);
        assertEquals(0, invoked.get());
      }
    }
  }

  private static ApplicationExtension<Object> countCleanup(
      AtomicInteger closed, RuntimeException earlier) {
    return new ApplicationExtension<>() {
      @Override
      public Object configure(Lifecycle lifecycle, Object inherited) {
        return new Object();
      }

      @Override
      public void beforeStop() {
        if (earlier != null) {
          throw earlier;
        }
      }

      @Override
      public void close() {
        closed.incrementAndGet();
      }
    };
  }

  private static ByteBufferPool throwingBuffers(
      boolean failResponse, AtomicInteger requests, AtomicInteger responses) {
    return new ByteBufferPool.Wrapper(ByteBufferPool.NON_POOLING) {
      @Override
      public RetainableByteBuffer.Mutable acquire(int size, boolean direct) {
        var page = super.acquire(size, direct);
        return RetainableByteBuffer.wrap(
            page.getByteBuffer(),
            () -> {
              page.release();
              if (direct) {
                responses.incrementAndGet();
                if (failResponse) {
                  throw new IllegalStateException("response snapshot");
                }
              } else {
                int released = requests.incrementAndGet();
                if (!failResponse) {
                  throw new LinkageError("request page " + released);
                }
              }
            });
      }
    };
  }

  private static Handler countAborts(
      Handler delegate, ByteBufferPool buffers, AtomicInteger aborts) {
    return new Wrapper(delegate) {
      @Override
      public boolean handle(Request request, Response response, Callback callback)
          throws Exception {
        return super.handle(
            withBuffers(request, buffers),
            response,
            Callback.from(
                callback::succeeded,
                failure -> {
                  if (failure instanceof Request.Handler.AbortException
                      && failure.getCause() instanceof RejectedExecutionException) {
                    aborts.incrementAndGet();
                  }

                  callback.failed(failure);
                }));
      }
    };
  }

  private static Request withBuffers(Request request, ByteBufferPool buffers) {
    return new Request.Wrapper(request) {
      @Override
      public Components getComponents() {
        return (Components)
            Proxy.newProxyInstance(
                Components.class.getClassLoader(),
                new Class<?>[] {Components.class},
                (proxy, method, args) -> {
                  if ("getByteBufferPool".equals(method.getName())) {
                    return buffers;
                  }

                  return method.invoke(request.getComponents(), args);
                });
      }
    };
  }

  private Future<HttpResponse<String>> submitRequest(TestServer test, ExecutorService drivers) {
    return drivers.submit(() ->
        test.send(
            request -> request.path("/selected").timeout(Duration.ofSeconds(3)),
            HttpResponse.BodyHandlers.ofString()));
  }

  private void awaitRelease(CountDownLatch release) {
    try {
      assertTrue(release.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(failure);
    }
  }

  private void occupyWorker(ExecutorService workers, CountDownLatch release) throws Exception {
    var entered = new CountDownLatch(1);
    workers.execute(() -> {
      entered.countDown();

      try {
        release.await();
      } catch (InterruptedException failure) {
        Thread.currentThread().interrupt();
      }
    });
    assertTrue(entered.await(3, TimeUnit.SECONDS));
  }

  private void configureApplication(
      Shoostr app,
      ExecutorService executor,
      String mode,
      CompletableFuture<RequestOutcome> terminal,
      AtomicInteger completions,
      AtomicInteger invoked) {
    app.modifyServer(server -> server.setStopTimeout(0));
    app.afterRequest(outcome -> {
      completions.incrementAndGet();
      terminal.complete(outcome);
    });
    app.exception(
        RejectedExecutionException.class,
        (ignoredFailure, ignoredRequest, response) -> response.status(503).text("rejected"));
    app.exception(
        IllegalArgumentException.class,
        (ignoredFailure, ignoredRequest, response) -> response.status(409).text("failure"));
    app.routes()
        .get(
            "/selected",
            executor,
            (request, response) -> {
              invoked.incrementAndGet();
              if ("failure".equals(mode)) {
                throw new IllegalArgumentException("handler failed");
              }

              response.text("success");
            });
  }

  private int expectedStatus(String mode) {
    return switch (mode) {
      case "failure" -> 409;
      case "rejected" -> 503;
      default -> 200;
    };
  }

  private Map<String, Boolean> retiredReferences(Runnable task)
      throws ReflectiveOperationException {
    // Callers hold the worker at a known phase or await the owner's cleanup before reading.
    var result = new LinkedHashMap<String, Boolean>();
    for (var name :
        List.of(
            "owner", "endpoint", "request", "response", "callback", "observation", "admission")) {
      var field = task.getClass().getDeclaredField(name);
      field.setAccessible(true);
      result.put(name, field.get(task) == null);
    }
    return result;
  }

  private int pendingMatches(Shoostr app) throws ReflectiveOperationException {
    var snapshot = Shoostr.class.getDeclaredMethod("pendingTasks");
    snapshot.setAccessible(true);
    return ((List<?>) snapshot.invoke(app)).size();
  }

  private static final class TrackingExecutor extends AbstractExecutorService {
    private final ExecutorService delegate;
    private final boolean rejected;
    private final Consumer<Runnable> beforeRejection;
    private final CompletableFuture<Runnable> submitted;
    private final CompletableFuture<Throwable> executed;

    private TrackingExecutor(ExecutorService delegate, boolean rejected) {
      this(delegate, rejected, ignored -> {});
    }

    private TrackingExecutor(
        ExecutorService delegate, boolean rejected, Consumer<Runnable> beforeRejection) {
      this.delegate = Objects.requireNonNull(delegate);
      this.rejected = rejected;
      this.beforeRejection = Objects.requireNonNull(beforeRejection);
      this.submitted = new CompletableFuture<>();
      this.executed = new CompletableFuture<>();
    }

    @Override
    public void execute(Runnable command) {
      submitted.complete(command);
      if (rejected) {
        beforeRejection.accept(command);
        throw new RejectedExecutionException("selected executor rejected");
      }

      delegate.execute(() -> {
        try {
          command.run();
        } catch (RuntimeException | Error failure) {
          executed.complete(failure);
          throw failure;
        } finally {
          executed.complete(null);
        }
      });
    }

    @Override
    public void shutdown() {
      delegate.shutdown();
    }

    @Override
    public List<Runnable> shutdownNow() {
      return delegate.shutdownNow();
    }

    @Override
    public boolean isShutdown() {
      return delegate.isShutdown();
    }

    @Override
    public boolean isTerminated() {
      return delegate.isTerminated();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
      return delegate.awaitTermination(timeout, unit);
    }
  }
}
