package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.Closeable;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.CloseState;
import org.eclipse.jetty.http2.HTTP2Connection;
import org.eclipse.jetty.http2.HTTP2Session;
import org.eclipse.jetty.http2.api.Session;
import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.client.HTTP2Client;
import org.eclipse.jetty.http2.frames.HeadersFrame;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.ManagedSelector;
import org.eclipse.jetty.io.SocketChannelEndPoint;
import org.eclipse.jetty.io.ssl.SslConnection;
import org.eclipse.jetty.server.ConnectionFactory;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(20)
class Http2ShutdownTest {
  private static final String PASSWORD = "changeit";

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closesWithoutFailureWhenAnHttp2ConnectionIsLostDuringAnUpload(boolean secure)
      throws Exception {
    var responseFlushed = new CountDownLatch(1);
    var connectionClosing = new CountDownLatch(1);
    var shutdownRequested = new CountDownLatch(1);
    var sessionClosedFirst = new CountDownLatch(1);
    var connector = new AtomicReference<ServerConnector>();
    var options = new Options();
    options.setPort(0);
    options.setHttp2(true);
    var app = new Shoostr(options);

    try (Closeable appCleanup = app::close;
        var client = new HTTP2Client()) {
      app.modifyServer(
              server -> {
                connector.set(
                    delayedCloseConnector(
                        server, secure, connectionClosing, shutdownRequested, sessionClosedFirst));
                server.addConnector(connector.get());
              })
          .routes()
          .post(
              "/upload",
              (request, response) -> {
                response.startStream("text/plain").flush();
                responseFlushed.countDown();

                try {
                  request.input().readAllBytes();
                } finally {
                  await(shutdownRequested);
                }
              });
      app.start();

      var tls = secure ? trustingTls() : null;
      if (tls != null) {
        client.addBean(tls);
      }

      client.start();

      var session = connect(client, tls, connector.get().getLocalPort());
      assertEquals(200, startUpload(session, secure).getStatus());

      // The delayed close can hold Jetty's HTTP/2 writer, which an unfinished flush would wait for.
      await(responseFlushed);
      ((HTTP2Session) session).disconnect();
      await(connectionClosing);

      assertDoesNotThrow(app::close);
      await(sessionClosedFirst);
    }
  }

  @Test
  void waitsForRunningRequestWhenAnotherHttp2ConnectionIsLost() throws Exception {
    var requestRunning = new CountDownLatch(1);
    var requestReleased = new CountDownLatch(1);
    var uploadLost = new CountDownLatch(1);
    var closeStarted = new CountDownLatch(1);
    var options = new Options();
    options.setPort(0);
    options.setHttp2(true);
    var app = new Shoostr(options);

    try (Closeable appCleanup = app::close;
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      // Jetty otherwise resets streams that stay silent for a second during shutdown.
      app.modifyServer(
              server -> ((ServerConnector) server.getConnectors()[0]).setShutdownIdleTimeout(-1))
          .beforeClose(closeStarted::countDown)
          .routes()
          .get(
              "/running",
              (request, response) -> {
                requestRunning.countDown();
                await(requestReleased);

                response.text("done");
              })
          .post(
              "/upload",
              (request, response) -> {
                try {
                  response.startStream("text/plain").flush();
                  request.input().readAllBytes();
                } finally {
                  uploadLost.countDown();
                }
              });
      app.start();

      try (var running = new RawHttp2Client(app.port());
          var lost = new RawHttp2Client(app.port())) {
        final var reply =
            executor.submit(() -> running.exchange(RawHttp2Client.get("/running"), List.of()));
        await(requestRunning);
        lost.open(RawHttp2Client.request("POST", "/upload"), List.of());
        lost.close();
        await(uploadLost);

        var closing =
            executor.submit(() -> {
              app.close();

              return null;
            });
        await(closeStarted);
        assertThrows(TimeoutException.class, () -> closing.get(300, TimeUnit.MILLISECONDS));
        requestReleased.countDown();

        assertEquals("done", reply.get(3, TimeUnit.SECONDS).body());
        running.close();
        assertNull(closing.get(3, TimeUnit.SECONDS));
      } finally {
        requestReleased.countDown();
      }
    }
  }

  // Holds a lost connection half closed until shutdown has asked its session to stop.
  private static ServerConnector delayedCloseConnector(
      Server server,
      boolean secure,
      CountDownLatch connectionClosing,
      CountDownLatch shutdownRequested,
      CountDownLatch sessionClosedFirst) {
    return new ServerConnector(server, connectionFactories(secure)) {
      @Override
      protected SocketChannelEndPoint newEndPoint(
          SocketChannel channel, ManagedSelector selector, SelectionKey key) {
        return new SocketChannelEndPoint(channel, selector, key, getScheduler()) {
          @Override
          public void doClose() {
            connectionClosing.countDown();

            try {
              await(shutdownRequested);
              awaitClosedSession(getConnection());
              sessionClosedFirst.countDown();
            } finally {
              super.doClose();
            }
          }
        };
      }

      @Override
      public CompletableFuture<Void> shutdown() {
        // Jetty asks the sessions of a connector to stop before the connector itself.
        shutdownRequested.countDown();

        return super.shutdown();
      }
    };
  }

  // Finishing the request before the connection leaves no later event that could complete shutdown.
  private static void awaitClosedSession(Connection connection) {
    var http2 =
        connection instanceof SslConnection tls ? tls.getSslEndPoint().getConnection() : connection;
    var session = ((HTTP2Connection) http2).getSession();
    Awaitility.await()
        .atMost(Duration.ofSeconds(10))
        .until(() -> session.getCloseState() == CloseState.CLOSED);
  }

  private static ConnectionFactory[] connectionFactories(boolean secure) {
    var http = new HttpConfiguration();
    if (!secure) {
      return new ConnectionFactory[] {new HTTP2CServerConnectionFactory(http)};
    }

    var http2 = new HTTP2ServerConnectionFactory(http);
    var alpn = new ALPNServerConnectionFactory();
    alpn.setDefaultProtocol(http2.getProtocol());
    var tls = new SslContextFactory.Server();
    tls.setKeyStore(testKeyStore());
    tls.setKeyStorePassword(PASSWORD);

    return new ConnectionFactory[] {new SslConnectionFactory(tls, alpn.getProtocol()), alpn, http2};
  }

  private static KeyStore testKeyStore() {
    try {
      return TransportTest.testKeyStore();
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static SslContextFactory.Client trustingTls() {
    var tls = new SslContextFactory.Client();
    tls.setTrustStore(testKeyStore());
    tls.setEndpointIdentificationAlgorithm(null);

    return tls;
  }

  private static Session connect(HTTP2Client client, SslContextFactory.Client tls, int port)
      throws Exception {
    var address = new InetSocketAddress(InetAddress.getAllByName("127.0.0.1")[0], port);

    return client.connect(tls, address, new Session.Listener() {}).get(3, TimeUnit.SECONDS);
  }

  private static MetaData.Response startUpload(Session session, boolean secure) throws Exception {
    var started = new CompletableFuture<MetaData.Response>();
    var uri = HttpURI.from((secure ? "https" : "http") + "://localhost/upload");
    var request = new MetaData.Request("POST", uri, HttpVersion.HTTP_2, HttpFields.EMPTY);
    session
        .newStream(new HeadersFrame(request, null, false), responseListener(started))
        .get(3, TimeUnit.SECONDS);

    return started.get(3, TimeUnit.SECONDS);
  }

  private static Stream.Listener responseListener(CompletableFuture<MetaData.Response> started) {
    return new Stream.Listener() {
      @Override
      public void onHeaders(Stream stream, HeadersFrame frame) {
        started.complete((MetaData.Response) frame.getMetaData());
      }
    };
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(failure);
    }
  }
}
