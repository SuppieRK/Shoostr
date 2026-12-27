package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.suppierk.shoostr.testing.TestServer;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class ShoostrThreadPoolTest {
  @Test
  @SuppressWarnings("removal")
  void suppliedPoolServesHttpAndManagedWebSocketsWithoutNativeConfiguration() throws Exception {
    final var app = new Shoostr();
    final var calls = new AtomicInteger();
    final var jobs = new ConcurrentLinkedBlockingQueue<Runnable>();
    final var pool = new QueuedThreadPool(200, 8, jobs);

    try (Closeable cleanup = app::close) {
      final var configured =
          app.threadPool(() -> {
            calls.incrementAndGet();
            return pool;
          });
      assertSame(app, configured);
      assertEquals(0, calls.get());
      app.routes().get("/hello", (request, response) -> response.text("hello"));
      app.routes().websocket("/echo", events -> events.onText(WebSocketConnection::send));

      try (var test = TestServer.start(app)) {
        assertEquals(1, calls.get());
        assertTrue(pool.isStarted());
        assertThrows(IllegalStateException.class, () -> app.threadPool(QueuedThreadPool::new));
        final var reply =
            test.send(request -> request.path("/hello"), HttpResponse.BodyHandlers.ofString());
        assertEquals("hello", reply.body());

        try (var socket = test.openWebSocket("/echo")) {
          socket.sendText("message");
          assertEquals("message", socket.receiveText(Duration.ofSeconds(3)));
        }
      }
    }

    assertTrue(pool.isStopped());
    assertTrue(jobs.isEmpty());
  }

  @Test
  void registersOnceAndDiscardsUnusedFactoryOnClose() throws Exception {
    final var app = new Shoostr();

    try (Closeable cleanup = app::close) {
      assertThrows(NullPointerException.class, () -> app.threadPool(null));
      app.threadPool(() -> fail("Closed before startup"));
      assertThrows(IllegalStateException.class, () -> app.threadPool(QueuedThreadPool::new));
    }

    assertThrows(IllegalStateException.class, () -> app.threadPool(QueuedThreadPool::new));
    assertThrows(IllegalStateException.class, app::start);
  }

  @Test
  void rejectsInvalidFactoriesAndPreservesStartupFailure() {
    final var missing = new Shoostr().threadPool(() -> null);
    assertThrows(NullPointerException.class, missing::start);
    assertThrows(IllegalStateException.class, missing::start);

    final var failure = new IllegalArgumentException("factory");
    final var app = new Shoostr();
    app.threadPool(() -> {
      throw failure;
    });
    assertSame(failure, assertThrows(IllegalArgumentException.class, app::start));
    assertThrows(IllegalStateException.class, app::start);
  }

  @Test
  void refusesToTakeOverAnotherApplicationsPool() throws Exception {
    final var pool = new QueuedThreadPool();
    final var owner = new Shoostr().threadPool(() -> pool);
    final var other = new Shoostr().threadPool(() -> pool);

    try (var test = TestServer.start(owner);
        Closeable cleanup = other::close) {
      assertThrows(IllegalStateException.class, other::start);
      assertTrue(pool.isStarted());
    }

    assertTrue(pool.isStopped());
  }

  @Test
  void rejectsReentrantCloseBeforeAcquiringResources() {
    final var pool = new QueuedThreadPool();
    final var app = virtualApplication();
    app.threadPool(() -> {
      try {
        app.close();
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }

      return pool;
    });
    assertThrows(IllegalStateException.class, app::start);
    assertTrue(pool.isStopped());
    assertNull(pool.getVirtualThreadsExecutor());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void existingNativeCallbacksSeeTheChosenPoolInEitherOrder(boolean first) throws Exception {
    final var pool = new QueuedThreadPool();
    final var app = new Shoostr();
    final Consumer<Server> callback =
        server -> {
          assertSame(pool, server.getThreadPool());
          pool.setMaxThreads(64);
        };
    if (first) {
      app.modifyServer(callback).threadPool(() -> pool);
    } else {
      app.threadPool(() -> pool).modifyServer(callback);
    }

    try (var test = TestServer.start(app)) {
      assertEquals(64, pool.getMaxThreads());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void preservesBorrowedExecutorRegardlessOfVirtualOption(boolean enabled) throws Exception {
    final var pool = new QueuedThreadPool();
    final var options = new Options();
    options.setVirtualThreads(enabled);
    final var app = new Shoostr(options).threadPool(() -> pool);

    try (var borrowed = Executors.newVirtualThreadPerTaskExecutor()) {
      pool.setVirtualThreadsExecutor(borrowed);

      try (var test = TestServer.start(app)) {
        assertSame(borrowed, pool.getVirtualThreadsExecutor());
      }

      assertFalse(borrowed.isShutdown());
    }
  }

  @Test
  void detachesAndStopsOwnedExecutor() throws Exception {
    final var pool = new QueuedThreadPool();
    final var app = virtualApplication().threadPool(() -> pool);
    final ExecutorService owned;

    try (var test = TestServer.start(app)) {
      owned = assertInstanceOf(ExecutorService.class, pool.getVirtualThreadsExecutor());
      assertFalse(owned.isShutdown());
    }

    assertTrue(owned.isShutdown());
    assertNull(pool.getVirtualThreadsExecutor());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ownedExecutorStopsEvenWhenPoolRefusesDetachmentDuringFailedStartup(boolean fatal) {
    final var pool = new RefusingPool(fatal);
    final var app = virtualApplication().threadPool(() -> pool);
    final var failure = new IllegalArgumentException("startup");
    final var owned = new AtomicReference<ExecutorService>();
    app.modifyServer(server -> {
      owned.set(assertInstanceOf(ExecutorService.class, pool.getVirtualThreadsExecutor()));
      throw failure;
    });

    if (fatal) {
      final var cleanup = assertThrows(LinkageError.class, app::start);
      assertEquals("detach", cleanup.getMessage());
      assertEquals(1, cleanup.getSuppressed().length);
      assertSame(failure, cleanup.getSuppressed()[0]);
    } else {
      assertSame(failure, assertThrows(IllegalArgumentException.class, app::start));
      assertEquals(1, failure.getSuppressed().length);
      assertInstanceOf(IOException.class, failure.getSuppressed()[0]);
    }

    assertTrue(owned.get().isShutdown());
    assertTrue(pool.isStopped());
  }

  @Test
  void preservesFirstErrorAndClosesExtensionsAfterFatalDetachment() {
    final var pool = new RefusingPool(true);
    final var extension = new TrackingExtension();
    final var app = virtualApplication().withExtension(extension).threadPool(() -> pool);
    final var failure = new LinkageError("startup");
    final var owned = new AtomicReference<ExecutorService>();
    app.modifyServer(server -> {
      owned.set(assertInstanceOf(ExecutorService.class, pool.getVirtualThreadsExecutor()));
      throw failure;
    });

    final var primary = assertThrows(LinkageError.class, app::start);
    assertTrue(owned.get().isShutdown());
    assertTrue(extension.closed);
    assertSame(failure, primary);
    assertEquals(1, primary.getSuppressed().length);
    assertInstanceOf(LinkageError.class, primary.getSuppressed()[0]);
    assertEquals("detach", primary.getSuppressed()[0].getMessage());
  }

  private static Shoostr virtualApplication() {
    final var options = new Options();
    options.setVirtualThreads(true);
    return new Shoostr(options);
  }

  private static final class TrackingExtension implements ApplicationExtension<Object> {
    private boolean closed;

    @Override
    public Object configure(Lifecycle lifecycle, Object inherited) {
      return new Object();
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  private static final class RefusingPool extends QueuedThreadPool {
    private final boolean fatal;

    private RefusingPool(boolean fatal) {
      this.fatal = fatal;
    }

    @Override
    public void setVirtualThreadsExecutor(Executor executor) {
      if (executor == null) {
        if (fatal) {
          throw new LinkageError("detach");
        }

        throw new IllegalStateException("detach");
      }

      super.setVirtualThreadsExecutor(executor);
    }
  }
}
