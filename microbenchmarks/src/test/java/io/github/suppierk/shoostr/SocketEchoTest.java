package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SocketEchoTest {
  @Test
  void waitsForTheFinalFragmentAndRejectsDuplicatesBetweenExchanges() {
    var peer = new SocketEcho(0, 64, 1);
    var result = peer.expect();
    peer.onBinary(null, ByteBuffer.allocate(15), false);
    assertFalse(result.isDone());
    peer.onBinary(null, ByteBuffer.allocate(49), true);
    assertTrue(result.isDone());
    assertFalse(result.isCompletedExceptionally());

    peer.onBinary(null, ByteBuffer.allocate(64), true);
    assertThrows(IllegalStateException.class, peer::expect);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 4, 63})
  void rejectsWrongConnectionSequenceOrLastByte(int offset) {
    var peer = new SocketEcho(0, 64, 1);
    var result = peer.expect();
    peer.onBinary(null, ByteBuffer.allocate(64).put(offset, (byte) 1), true);
    assertTrue(result.isCompletedExceptionally());
    assertThrows(IllegalStateException.class, peer::expect);
  }

  @ParameterizedTest
  @ValueSource(ints = {63, 65})
  void rejectsShortAndOverlongEchoes(int size) {
    var peer = new SocketEcho(0, 64, 1);
    var result = peer.expect();
    peer.onBinary(null, ByteBuffer.allocate(size), true);
    assertTrue(result.isCompletedExceptionally());
  }

  @Test
  void prematureNormalCloseFailsThePendingExchangeEvenIfBytesArriveLate() {
    var peer = new SocketEcho(0, 64, 1);
    var result = peer.expect();
    peer.onClose(null, 1000, "");
    peer.onBinary(null, ByteBuffer.allocate(64), true);
    assertTrue(result.isCompletedExceptionally());
    assertThrows(IllegalStateException.class, peer::expect);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ws-jetty", "ws-native", "ws-managed"})
  void verifiesLargeBinaryMessagesOnLiveConnections(String scenario) throws Exception {
    try (var server = new ReferenceServer(false)) {
      server.start(scenario, 70625);
      SocketEcho.main(arguments(server.port, 4));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void abortsAllOpenConnectionsOnInvalidOrMissingMessages(boolean missing) throws Exception {
    int connections = missing ? 1 : 4;
    var closed = new CountDownLatch(connections);
    var options = new Options();
    options.setHost("127.0.0.1");
    options.setPort(0);
    var app = new Shoostr(options);

    try {
      app.routes()
          .websocket(
              "/echo",
              ws ->
                  ws.onBinary(
                          (connection, bytes) -> {
                            if (!missing) {
                              connection.send(new byte[1]);
                            }
                          })
                      .onClose((connection, code, reason) -> closed.countDown()));
      app.start();

      var failure =
          assertThrows(
              ExecutionException.class, () -> SocketEcho.main(arguments(app.port(), connections)));
      if (missing) {
        assertInstanceOf(TimeoutException.class, failure.getCause());
      } else {
        assertInstanceOf(IllegalStateException.class, failure.getCause().getCause());
      }

      assertTrue(closed.await(5, TimeUnit.SECONDS));
    } finally {
      app.close();
    }
  }

  private static String[] arguments(int port, int connections) {
    return new String[] {
      Integer.toString(port), "16384", Integer.toString(connections), "70625", "1"
    };
  }
}
