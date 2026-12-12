package io.github.suppierk.shoostr;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.GracefulHandler;
import org.eclipse.jetty.server.handler.ResourceHandler;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.resource.ResourceFactory;
import org.eclipse.jetty.util.thread.Invocable.InvocationType;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.runner.IterationType;

/** Measures one complete binary-safe HTTP/1.1 exchange on a local connector. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(
    value = 3,
    jvmArgsAppend = {"-Xms512m", "-Xmx512m", "-XX:+UseG1GC"})
@Threads(1)
public class JettyReferenceBenchmark {
  private static final byte[] OK = "HTTP/1.1 200 ".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] PLAIN = "Hello, World!".getBytes(StandardCharsets.UTF_8);

  /** One valid workload and server pairing. */
  @Param({
    "plain-jetty",
    "plain-shoostr",
    "smallEcho-jetty",
    "smallEcho-shoostr",
    "largeEcho-jetty",
    "largeEcho-shoostr",
    "receipt-jetty",
    "receipt-shoostr",
    "smallFile-jetty",
    "smallFile-shoostr",
    "largeFile-jetty",
    "largeFile-shoostr",
    "plain-nonblocking",
    "plain-graceful"
  })
  public String scenario;

  /** Reproducible client corpus seed. */
  @Param("70625")
  public long seed;

  private ReferenceExchange[] examples;
  private int first;
  private int next;
  private LocalConnector connector;
  private AutoCloseable transport;
  private Path root;
  private Path file;

  /**
   * Starts and verifies the selected server before measurement.
   *
   * @throws Exception if setup or response verification fails
   * @throws IllegalArgumentException if the scenario is unknown
   */
  @Setup
  public void setup() throws Exception {
    int separator = scenario.indexOf('-');
    if (separator < 1) {
      throw new IllegalArgumentException(scenario);
    }

    String workload = scenario.substring(0, separator);
    String arm = scenario.substring(separator + 1);
    if (!"jetty".equals(arm)
        && !"shoostr".equals(arm)
        && !"plain-graceful".equals(scenario)
        && !"plain-nonblocking".equals(scenario)) {
      throw new IllegalArgumentException(scenario);
    }

    examples = ReferenceExchange.corpus(workload, seed);

    try {
      if (workload.endsWith("File")) {
        root = Files.createTempDirectory("jetty-reference-");
        Path directory = Files.createDirectory(root.resolve("static"));
        file = directory.resolve("smallFile".equals(workload) ? "small.bin" : "large.bin");
        Files.write(file, examples[0].fileBytes());
      }

      if ("shoostr".equals(arm)) {
        startShoostr(workload);
      } else {
        startJetty(workload, arm);
      }

      verifyResponses(connector, root);
    } catch (Exception | Error failure) {
      try {
        close();
      } catch (Exception | Error cleanup) {
        failure.addSuppressed(cleanup);
      }

      throw failure;
    }
  }

  /**
   * Validates the trial corpus and warms any file data.
   *
   * @param local trial connector
   * @param directory temporary root for file trials, otherwise null
   * @throws Exception if a response fails verification
   */
  void verifyResponses(LocalConnector local, Path directory) throws Exception {
    for (var example : examples) {
      example.verify(local.getResponse(example.request()));
    }
  }

  /**
   * Registers only the route under test.
   *
   * @param workload selected HTTP case
   * @throws Exception if startup fails
   */
  private void startShoostr(String workload) throws Exception {
    Options options = new Options();
    options.setPort(0);
    options.setHost("127.0.0.1");
    var app = new Shoostr(options);
    transport = app::close;
    app.modifyServer(this::attach);
    switch (workload) {
      case "plain" ->
          app.routes()
              .get(
                  "/plaintext",
                  (request, response) -> response.body(ReferenceExchange.TEXT, PLAIN));
      case "receipt" ->
          app.routes()
              .post(
                  "/receipt",
                  (request, response) ->
                      response.body(
                          ReferenceExchange.JSON, ReferenceExchange.receipt(request.bodyBytes())));
      case "smallEcho", "largeEcho" ->
          app.routes()
              .post(
                  "/echo",
                  (request, response) ->
                      response.body(ReferenceExchange.BINARY, request.bodyBytes()));
      default -> app.routes().staticFiles("/static", file.getParent());
    }
    app.start();
  }

  /**
   * Adds the in-memory connector alongside the loopback connector.
   *
   * @param server server that owns both connectors
   */
  private void attach(Server server) {
    connector = new LocalConnector(server);
    server.addConnector(connector);
  }

  /**
   * Starts Jetty with the handler for one workload.
   *
   * @param workload selected HTTP case
   * @param arm raw baseline or plaintext control
   * @throws Exception if startup fails
   * @throws IllegalStateException if the dynamic handler has unexpected dispatch
   */
  private void startJetty(String workload, String arm) throws Exception {
    Server server = new Server();
    transport = server::stop;
    var socket = new ServerConnector(server);
    socket.setHost("127.0.0.1");
    socket.setPort(0);
    server.addConnector(socket);
    attach(server);

    var invocation =
        "nonblocking".equals(arm) ? InvocationType.NON_BLOCKING : InvocationType.BLOCKING;
    Handler handler = file == null ? handler(workload, invocation) : files(server);
    if ("graceful".equals(arm)) {
      var graceful = new GracefulHandler();
      graceful.setHandler(handler);
      handler = graceful;
    }

    server.setHandler(handler);
    server.start();
    if (file == null && handler.getInvocationType() != invocation) {
      throw new IllegalStateException("Unexpected dispatch: " + handler);
    }
  }

  /**
   * Creates a raw handler for a single dynamic case.
   *
   * @param workload selected HTTP case
   * @param invocation Jetty dispatch mode
   * @return direct Jetty handler
   */
  private static Handler handler(String workload, InvocationType invocation) {
    return new Handler.Abstract(invocation) {
      /**
       * Handles the prepared request.
       *
       * @param request incoming exchange
       * @param response outgoing response
       * @param callback Jetty completion callback
       * @return true for the fixture route
       * @throws Exception if reading or encoding fails
       */
      @Override
      public boolean handle(Request request, Response response, Callback callback)
          throws Exception {
        var headers = response.getHeaders();
        byte[] body = PLAIN;
        if ("plain".equals(workload)) {
          headers.put(HttpHeader.CONTENT_TYPE, ReferenceExchange.TEXT);
        } else {
          try (var input = Content.Source.asInputStream(request)) {
            body = input.readAllBytes();
          }

          if ("receipt".equals(workload)) {
            headers.put(HttpHeader.CONTENT_TYPE, ReferenceExchange.JSON);
            body = ReferenceExchange.receipt(body);
          } else {
            headers.put(HttpHeader.CONTENT_TYPE, ReferenceExchange.BINARY);
          }
        }

        response.write(true, ByteBuffer.wrap(body), callback);
        return true;
      }
    };
  }

  /**
   * Uses Jetty defaults for static serving.
   *
   * @param server resource owner
   * @return handler rooted above the static directory
   */
  private ResourceHandler files(Server server) {
    var handler = new ResourceHandler();
    handler.setBaseResource(ResourceFactory.of(server).newResource(root));
    return handler;
  }

  /**
   * Replays separate warmup and measurement inputs in deterministic order.
   *
   * @param params JMH iteration settings
   */
  @Setup(Level.Iteration)
  public void iteration(IterationParams params) {
    first = examples.length == 1 || params.getType() == IterationType.WARMUP ? 0 : 2;
    next = first;
  }

  /**
   * Runs one complete local exchange.
   *
   * @return full wire response for consumption by JMH
   * @throws Exception if the exchange fails
   */
  @Benchmark
  public ByteBuffer exchange() throws Exception {
    var example = examples[next++];
    if (next == examples.length || first == 0 && next == 2) {
      next = first;
    }

    return requireSuccess(connector.getResponse(example.request()));
  }

  /**
   * Rejects transport failures and error responses without consuming the measured response.
   *
   * @param wire connector output, or null on timeout or early close
   * @return the original successful response
   * @throws IllegalStateException if the exchange did not return HTTP/1.1 200
   */
  static ByteBuffer requireSuccess(ByteBuffer wire) {
    if (wire == null || wire.remaining() < OK.length) {
      throw new IllegalStateException("Missing or short local response");
    }

    for (int i = 0; i < OK.length; i++) {
      if (wire.get(wire.position() + i) != OK[i]) {
        throw new IllegalStateException("Unexpected local response status");
      }
    }

    return wire;
  }

  /**
   * Stops the transport before deleting its static root, including after setup failure.
   *
   * @throws Exception if cleanup fails
   */
  @TearDown
  public void close() throws Exception {
    try (AutoCloseable directory = this::deleteFiles;
        AutoCloseable server = transport) {
      transport = null;
    }
  }

  /**
   * Removes only files and directories created by this trial.
   *
   * @throws Exception if deletion fails
   */
  private void deleteFiles() throws Exception {
    if (root != null) {
      if (file != null) {
        Files.deleteIfExists(file);
      }

      Files.deleteIfExists(root.resolve("static"));
      Files.deleteIfExists(root);
      root = null;
      file = null;
    }
  }
}
