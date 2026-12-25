package io.github.suppierk.shoostr;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.HttpStream;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.Invocable;
import org.eclipse.jetty.util.thread.Scheduler;
import org.jspecify.annotations.Nullable;

/**
 * Delivers an HTTP/1 reply sent before the whole request body arrived. Closing a socket while the
 * client still sends resets the connection, which can discard the reply before the client reads it.
 * This keeps the input open after the reply, discards late bytes, and closes the connection once
 * the client finishes, pauses, exceeds the configured time limit, or the server shuts down (RFC
 * 9112, section 9.6).
 */
final class LingeringClose extends HttpStream.Wrapper {
  private static final long PAUSE_NANOS = TimeUnit.SECONDS.toNanos(1);
  private static final int BUFFER_BYTES = 32_768;

  private final EndPoint endPoint;
  private final Connector connector;
  private final ByteBufferPool buffers;
  private final Scheduler scheduler;
  private final Callback readable;
  private final long limitNanos;
  private final AtomicReference<@Nullable Throwable> postponedFailure;
  private volatile boolean replied;
  private volatile boolean received;
  private volatile long started;

  /**
   * Captures the transport while the exchange is still active.
   *
   * @param stream wrapped transport stream
   * @param request native exchange
   * @param limitNanos longest time to discard late input
   */
  private LingeringClose(HttpStream stream, Request request, long limitNanos) {
    super(stream);
    this.endPoint = request.getConnectionMetaData().getConnection().getEndPoint();
    this.connector = request.getConnectionMetaData().getConnector();
    this.buffers = request.getComponents().getByteBufferPool();
    this.scheduler = request.getComponents().getScheduler();
    this.readable =
        Callback.from(Invocable.InvocationType.NON_BLOCKING, this::discard, ignored -> finish());
    this.limitNanos = limitNanos;
    this.postponedFailure = new AtomicReference<>();
    this.replied = false;
    this.received = false;
    this.started = 0;
  }

  /**
   * Covers HTTP/1 requests that declare a body. HTTP/2 ends single streams instead of connections.
   * Wraps the transport's own request because GracefulHandler counts wrappers added to its request.
   *
   * @param request native exchange before other handlers add stream wrappers
   * @param limitNanos longest time to discard late input after a complete reply
   */
  static void register(Request request, long limitNanos) {
    final var version = request.getConnectionMetaData().getHttpVersion();
    final var headers = request.getHeaders();
    final var body =
        headers.getLongField(HttpHeader.CONTENT_LENGTH) > 0
            || headers.contains(HttpHeader.TRANSFER_ENCODING);
    if (body && (version == HttpVersion.HTTP_1_1 || version == HttpVersion.HTTP_1_0)) {
      Request.unWrap(request)
          .addHttpStreamWrapper(stream -> new LingeringClose(stream, request, limitNanos));
    }
  }

  /**
   * Records when the transport has accepted the complete reply.
   *
   * @param request native request metadata
   * @param response native response metadata, or null after commitment
   * @param last whether this write ends the reply
   * @param content bytes to send
   * @param callback completion for this write
   */
  @Override
  public void send(
      MetaData.Request request,
      MetaData.@Nullable Response response,
      boolean last,
      ByteBuffer content,
      Callback callback) {
    super.send(request, response, last, content, last ? new ReplyCompletion(callback) : callback);
  }

  /**
   * Postpones the abort that Jetty requests for unread input. Truncated replies still abort
   * immediately, so the client can tell them from complete ones.
   *
   * @param failure reason for closing the connection
   */
  @Override
  public void failed(Throwable failure) {
    if (!replied || !endPoint.isOpen() || endPoint.isFillInterested()) {
      super.failed(failure);
      return;
    }

    // Jetty finds input left by a streaming handler too late to end the output itself.
    endPoint.shutdownOutput();

    postponedFailure.set(failure);
    started = System.nanoTime();
    scheduleCheck(limitNanos);

    discard();
  }

  /**
   * Closes the connection if its client paused or used up its time, or the server shuts down.
   * Otherwise checks again later.
   */
  private void checkProgress() {
    if (postponedFailure.get() == null) {
      return;
    }

    final var remaining = limitNanos - (System.nanoTime() - started);
    if (!received || remaining <= 0 || connector.isShutdown()) {
      finish();
      return;
    }

    received = false;
    scheduleCheck(remaining);
  }

  /**
   * Schedules the next check after a possible pause, or at the time limit if that comes first.
   *
   * @param remaining nanoseconds left before the time limit
   */
  private void scheduleCheck(long remaining) {
    scheduler.schedule(this::checkProgress, Math.min(PAUSE_NANOS, remaining), TimeUnit.NANOSECONDS);
  }

  /**
   * Discards one buffer of late bytes, then waits for more without holding a thread. One read per
   * turn keeps a fast client from occupying a selector thread.
   */
  private void discard() {
    final var buffer = buffers.acquire(BUFFER_BYTES, true);

    try {
      final var bytes = buffer.getByteBuffer();
      BufferUtil.clear(bytes);
      final var filled = endPoint.fill(bytes);
      if (filled >= 0) {
        if (filled > 0) {
          received = true;
        }

        endPoint.fillInterested(readable);
        return;
      }
    } catch (IOException ignored) {
      // The client left, so nothing remains to deliver.
    } finally {
      buffer.release();
    }

    finish();
  }

  /** Closes the connection once through Jetty's original failure path. */
  private void finish() {
    final var failure = postponedFailure.getAndSet(null);
    if (failure != null) {
      super.failed(failure);
    }
  }

  /** Marks the reply as complete before Jetty continues the exchange. */
  private final class ReplyCompletion extends Callback.Nested {
    /**
     * Wraps the completion of the last write.
     *
     * @param callback Jetty's completion
     */
    private ReplyCompletion(Callback callback) {
      super(callback);
    }

    /** {@inheritDoc} */
    @Override
    public void succeeded() {
      replied = true;
      super.succeeded();
    }
  }
}
