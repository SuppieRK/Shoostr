package io.github.suppierk.shoostr;

import java.nio.ByteBuffer;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;

/** Echoes one borrowed message at a time for both native registrations. */
public final class EchoListener implements Session.Listener {
  private Session session;

  /**
   * Requests the first message.
   *
   * @param opened connection for this listener
   */
  @Override
  public void onWebSocketOpen(Session opened) {
    session = opened;
    opened.demand();
  }

  /**
   * Retains the received bytes until Jetty completes the write.
   *
   * @param payload borrowed input
   * @param callback releases the message
   */
  @Override
  public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
    session.sendBinary(
        payload,
        Callback.from(
            () -> {
              callback.succeed();
              session.demand();
            },
            callback::fail));
  }
}
