package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.testing.TestServer;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class TypedEventStreamTest {
  private static Codec countingCodec(AtomicInteger writes) {
    return new TextCodec() {
      @Override
      public byte[] write(Object value) throws Exception {
        writes.incrementAndGet();

        return super.write(value);
      }
    };
  }

  @Test
  void protectsUnsentCodecBytesAndRejectsNestedEventsDuringAutomaticFlush() throws Exception {
    assertSnapshotSurvivesFlush("0123456789abcdef", "data: 0123456789abcdef\n\n");
  }

  @Test
  void preservesLaterFieldsWhenFlushHooksOverwriteTheCodecBuffer() throws Exception {
    assertSnapshotSurvivesFlush("0123456\r\n9abcdef", "data: 0123456\ndata: 9abcdef\n\n");
  }

  private void assertSnapshotSurvivesFlush(String payload, String expected) throws Exception {
    var options = new Options();
    options.setStreamBufferBytes(8);
    var app = new Shoostr(options);
    var bytes = payload.getBytes(StandardCharsets.UTF_8);
    var calls = new AtomicInteger();
    var events = new AtomicReference<Response.EventStream.Typed>();
    var flushes = new StringBuilder();
    var completed = new CountDownLatch(6);

    app.beforeResponseFlush((request, response) -> {
      flushes.append('B');
      if (flushes.length() == 3) {
        bytes[9] = '\r';
        bytes[10] = '\n';
        bytes[11] = (byte) 0xff;

        var activeEvents = events.get();
        assertThrows(IllegalStateException.class, () -> activeEvents.sendObject("nested"));
      }
    });
    app.afterResponseFlush((request, response) -> {
      flushes.append('A');
      completed.countDown();
    });
    app.codec(reusingCodec(bytes, calls))
        .routes(routes ->
            routes.sse(
                "/events",
                (request, response) -> {
                  events.set(response.startEventStream());
                  events.get().sendObject("value");
                }));

    try (var server = TestServer.start(app)) {
      var result =
          server.send(request -> request.path("/events"), HttpResponse.BodyHandlers.ofString());

      assertEquals(expected, result.body());
      assertEquals(1, calls.get());
      assertTrue(completed.await(3, TimeUnit.SECONDS));
      assertEquals("BABABABABABA", flushes.toString());
    }
  }

  private Codec reusingCodec(byte[] bytes, AtomicInteger calls) {
    return new TextCodec() {
      @Override
      public byte[] write(Object value) {
        calls.incrementAndGet();
        return bytes;
      }
    };
  }

  @Test
  void framesTypedEmptyControlAndMultilineDataWithoutInjectingFields() throws Exception {
    var app = new Shoostr();
    app.codec(new TextCodec())
        .routes(routes ->
            routes.sse(
                "/events",
                (request, response) -> {
                  var events = response.startEventStream();
                  events
                      .sendObject("")
                      .sendObject("  \0\177")
                      .sendObject("a\rid: b\r\n\n")
                      .sendObject("🍵");
                }));

    try (var server = TestServer.start(app)) {
      var result =
          server.send(request -> request.path("/events"), HttpResponse.BodyHandlers.ofString());

      assertEquals(
          "data: \n\ndata:   \0\177\n\ndata: a\ndata: id: b\ndata: \ndata: \n\ndata: 🍵\n\n",
          result.body());
    }
  }

  @Test
  void rejectsMalformedTailBeforeWritingAnyPartOfAnOversizedEvent() throws Exception {
    var bytes = "a".repeat(16384).getBytes(StandardCharsets.UTF_8);
    bytes[bytes.length - 1] = (byte) 0xc3;
    var app = new Shoostr();
    app.codec(reusingCodec(bytes, new AtomicInteger()))
        .routes(routes ->
            routes.sse(
                "/events",
                (request, response) -> {
                  var events = response.startEventStream();
                  events.send("before");
                  assertThrows(CharacterCodingException.class, () -> events.sendObject("invalid"));
                  events.send("after");
                }));

    try (var server = TestServer.start(app)) {
      var result =
          server.send(request -> request.path("/events"), HttpResponse.BodyHandlers.ofString());

      assertEquals("data: before\n\ndata: after\n\n", result.body());
    }
  }

  @Test
  void deliversEachTypedFrameBeforeTheHandlerCanProduceTheNextOne() throws Exception {
    var received = new Semaphore(0);
    var app = new Shoostr();
    app.codec(new TextCodec())
        .routes(routes ->
            routes.sse(
                "/events",
                (request, response) -> {
                  var events = response.startEventStream();
                  for (var value : new String[] {"one", "two", "three"}) {
                    events.sendObject(value);
                    assertTrue(received.tryAcquire(3, TimeUnit.SECONDS));
                  }
                }));

    try (var server = TestServer.start(app)) {
      var result =
          server.send(
              request -> request.path("/events"), HttpResponse.BodyHandlers.ofInputStream());

      try (var input = result.body()) {
        for (var frame : new String[] {"data: one\n\n", "data: two\n\n", "data: three\n\n"}) {
          assertEquals(frame, new String(input.readNBytes(frame.length()), StandardCharsets.UTF_8));
          received.release();
        }

        assertEquals(-1, input.read());
      }
    }
  }

  @Test
  void distinguishesLiteralReplacementCharactersFromInvalidBytesInTheSameEvent() throws Exception {
    var bytes = HexFormat.of().parseHex("efbfbdefbfbd");
    var app = new Shoostr();
    app.codec(reusingCodec(bytes, new AtomicInteger()))
        .routes(routes ->
            routes.sse(
                "/events",
                (request, response) -> {
                  var events = response.startEventStream();
                  events.sendObject("valid");
                  bytes[5] = (byte) 0xff;
                  assertThrows(CharacterCodingException.class, () -> events.sendObject("invalid"));
                  events.send("after");
                }));

    try (var server = TestServer.start(app)) {
      var result =
          server.send(request -> request.path("/events"), HttpResponse.BodyHandlers.ofString());

      assertEquals("data: ��\n\ndata: after\n\n", result.body());
    }
  }

  @Test
  void encodesObjectEventsAlongsideRawMetadataCommentsAndHeartbeats() throws Exception {
    var app = createAppForEncodesObjectEventsAlongsideRawMetadataCommentsAndHeartbeats();

    try (var server = TestServer.start(app)) {
      var result =
          server.send(request -> request.path("/events"), HttpResponse.BodyHandlers.ofString());

      assertEquals(200, result.statusCode());
      assertEquals(
          "text/event-stream; charset=utf-8",
          result.headers().firstValue("content-type").orElseThrow());
      assertEquals(
          """
          : ready

          data: héllo
          data: world

          event: notice
          id: 1
          data: raw

          :

          data: done

          """,
          result.body());
    }
  }

  private Shoostr createAppForEncodesObjectEventsAlongsideRawMetadataCommentsAndHeartbeats() {
    return new Shoostr()
        .codec(new TextCodec())
        .routes(routes ->
            routes.sse(
                "/events",
                (ignored, response) ->
                    response
                        .startEventStream()
                        .comment("ready")
                        .sendObject("héllo\nworld")
                        .send(SseEvent.of("raw").withEvent("notice").withId("1"))
                        .heartbeat()
                        .sendObject("done")));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 2})
  void writesNoFailingEventAndCanContinueAfterCaughtConversionFailures(int mode) throws Exception {
    var failure = new IOException("conversion failed");
    var writes = new AtomicInteger();
    var codec =
        createCodecForWritesNoFailingEventAndCanContinueAfterCaughtConversionFailures(
            writes, mode, failure);
    var app =
        createAppForWritesNoFailingEventAndCanContinueAfterCaughtConversionFailures(
            codec, mode, failure);

    try (var server = TestServer.start(app)) {
      var result =
          server.send(request -> request.path("/recover"), HttpResponse.BodyHandlers.ofString());

      assertEquals(200, result.statusCode());
      assertEquals("data: before\n\ndata: after\n\n", result.body());
      assertEquals(2, writes.get());
    }
  }

  private TextCodec createCodecForWritesNoFailingEventAndCanContinueAfterCaughtConversionFailures(
      AtomicInteger writes, int mode, IOException failure) {
    return new TextCodec() {
      @Override
      @SuppressWarnings("NullAway")
      public byte[] write(Object value) throws Exception {
        writes.incrementAndGet();
        if ("bad".equals(value)) {
          if (mode == 0) {
            throw failure;
          }

          if (mode == 1) {
            return new byte[] {(byte) 0xc3, 0x28};
          }

          return null;
        }

        return super.write(value);
      }
    };
  }

  private Shoostr createAppForWritesNoFailingEventAndCanContinueAfterCaughtConversionFailures(
      TextCodec codec, int mode, IOException failure) {
    return new Shoostr()
        .codec(codec)
        .routes(routes ->
            routes.sse(
                "/recover",
                (ignoredTypedRequest, response) -> {
                  var events = response.startEventStream();
                  events.send("before");

                  var observed = assertThrows(Exception.class, () -> events.sendObject("bad"));

                  if (mode == 0) {
                    assertSame(failure, observed);
                  } else if (mode == 1) {
                    assertInstanceOf(CharacterCodingException.class, observed);
                  } else {
                    assertInstanceOf(NullPointerException.class, observed);
                  }

                  events.sendObject("after");
                }));
  }

  @Test
  void rejectsChildThreadOutputBeforeInvokingTheCodec() throws Exception {
    var writes = new AtomicInteger();
    var codec = countingCodec(writes);

    try (var children = Executors.newVirtualThreadPerTaskExecutor()) {
      var app = createAppForRejectsChildThreadOutputBeforeInvokingTheCodec(codec, children);

      try (var server = TestServer.start(app)) {
        assertEquals(
            "data: owner\n\n",
            server
                .send(request -> request.path("/owner"), HttpResponse.BodyHandlers.ofString())
                .body());
        assertEquals(0, writes.get());
      }
    }
  }

  private Shoostr createAppForRejectsChildThreadOutputBeforeInvokingTheCodec(
      Codec codec, ExecutorService children) {
    return new Shoostr()
        .codec(codec)
        .routes(routes ->
            routes.sse(
                "/owner",
                (ignoredTypedRequest, response) -> {
                  var events = response.startEventStream();
                  children
                      .submit(() ->
                          assertThrows(
                              IllegalStateException.class, () -> events.sendObject("child")))
                      .get(3, TimeUnit.SECONDS);
                  events.send("owner");
                }));
  }

  @Test
  void rejectsCompletedOutputOnTheOriginalHandlerThreadBeforeInvokingTheCodec() throws Exception {
    var writes = new AtomicInteger();
    var stream = new AtomicReference<Response.EventStream.Typed>();
    var owner = new AtomicReference<Thread>();

    try (var executor = Executors.newSingleThreadExecutor()) {
      var app =
          createAppForRejectsCompletedOutputOnTheOriginalHandlerThreadBeforeInvokingTheCodec(
              writes, executor, owner, stream);

      try (var server = TestServer.start(app)) {
        assertEquals(
            "data: done\n\n",
            server
                .send(request -> request.path("/retain"), HttpResponse.BodyHandlers.ofString())
                .body());

        executor
            .submit(() -> {
              assertSame(owner.get(), Thread.currentThread());

              var completedStream = stream.get();

              assertThrows(IllegalStateException.class, () -> completedStream.sendObject("late"));
            })
            .get(3, TimeUnit.SECONDS);

        assertEquals(0, writes.get());
      }
    }
  }

  private Shoostr
      createAppForRejectsCompletedOutputOnTheOriginalHandlerThreadBeforeInvokingTheCodec(
          AtomicInteger writes,
          ExecutorService executor,
          AtomicReference<Thread> owner,
          AtomicReference<Response.EventStream.Typed> stream) {
    return new Shoostr()
        .codec(countingCodec(writes))
        .routes(routes ->
            routes.sse(
                "/retain",
                executor,
                (ignoredTypedRequest, response) -> {
                  owner.set(Thread.currentThread());
                  stream.set(response.startEventStream().send("done"));
                }));
  }

  @Test
  @SuppressWarnings("NullAway")
  void rejectsNullValuesWithoutInvokingTheCodec() throws Exception {
    var writes = new AtomicInteger();
    var app = createAppForRejectsNullValuesWithoutInvokingTheCodec(writes);

    try (var server = TestServer.start(app)) {
      assertEquals(
          "data: valid\n\n",
          server
              .send(request -> request.path("/null"), HttpResponse.BodyHandlers.ofString())
              .body());
      assertEquals(0, writes.get());
    }
  }

  private Shoostr createAppForRejectsNullValuesWithoutInvokingTheCodec(AtomicInteger writes) {
    return new Shoostr()
        .codec(countingCodec(writes))
        .routes(routes ->
            routes.sse(
                "/null",
                (ignoredTypedRequest, response) -> {
                  var events = response.startEventStream();

                  assertThrows(NullPointerException.class, () -> events.sendObject(null));

                  events.send("valid");
                }));
  }

  private static class TextCodec implements Codec {
    @Override
    public <T> T read(byte[] source, Class<T> type) {
      throw new UnsupportedOperationException("Output-only fixture");
    }

    @Override
    public byte[] write(Object value) throws Exception {
      return value.toString().getBytes(StandardCharsets.UTF_8);
    }
  }
}
