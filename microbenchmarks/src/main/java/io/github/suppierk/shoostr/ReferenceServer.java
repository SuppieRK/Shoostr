package io.github.suppierk.shoostr;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler;

/** Owns one loopback server and any files used by its selected route. */
final class ReferenceServer implements AutoCloseable {
  private static final byte[] PLAIN = "Hello, World!".getBytes(StandardCharsets.UTF_8);
  private final boolean local;
  private AutoCloseable transport;
  private Path file;
  Path root;
  int port;
  LocalConnector connector;
  ReferenceExchange[] examples;

  /**
   * Selects whether the trial also needs a JMH connector.
   *
   * @param local enable in-memory exchanges
   */
  ReferenceServer(boolean local) {
    this.local = local;
  }

  /**
   * Serves one workload until the caller closes standard input.
   *
   * @param args scenario, seed and output directory for zrk fixtures
   * @throws Exception if setup, export or shutdown fails
   */
  public static void main(String[] args) throws Exception {
    String scenario = args[0];
    long seed = Long.parseLong(args[1]);
    Path corpus = Path.of(args[2]);

    try (var server = new ReferenceServer(false)) {
      server.start(scenario, seed);
      if (server.examples != null) {
        for (int i = 0; i < server.examples.length; i++) {
          server.examples[i].export(corpus, i);
        }
      }

      System.out.println("PORT " + server.port);
      System.in.read();
    }
  }

  /**
   * Starts one trial inside the caller’s cleanup scope.
   *
   * @param scenario workload and arm
   * @param seed input seed
   * @throws Exception if startup fails
   * @throws IllegalArgumentException if the scenario is unknown
   */
  void start(String scenario, long seed) throws Exception {
    int separator = scenario.indexOf('-');
    if (separator < 1) {
      throw new IllegalArgumentException(scenario);
    }

    String workload = scenario.substring(0, separator);
    String arm = scenario.substring(separator + 1);
    if ("ws".equals(workload) && !local) {
      switch (arm) {
        case "jetty" -> startJetty(workload, arm);
        case "native", "managed" -> startShoostr(arm);
        default -> throw new IllegalArgumentException(scenario);
      }
      return;
    }

    if (!"jetty".equals(arm)
        && !"shoostr".equals(arm)
        && !"plain-graceful".equals(scenario)
        && !"plain-nonblocking".equals(scenario)) {
      throw new IllegalArgumentException(scenario);
    }

    examples = ReferenceExchange.corpus(workload, seed);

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
    if (local) {
      app.modifyServer(this::attach);
    }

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
      case "native" -> app.routes().websocket("/echo", (request, upgrade) -> new EchoListener());
      case "managed" ->
          app.routes().websocket("/echo", ws -> ws.onBinary(WebSocketConnection::send));
      default -> app.routes().staticFiles("/static", file.getParent());
    }
    app.start();
    port = app.port();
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
    if (local) {
      attach(server);
    }

    var invocation =
        "nonblocking".equals(arm) ? InvocationType.NON_BLOCKING : InvocationType.BLOCKING;
    Handler handler;
    if ("ws".equals(workload)) {
      handler =
          WebSocketUpgradeHandler.from(
              server,
              container ->
                  container.addMapping(
                      "/echo", (request, response, callback) -> new EchoListener()));
    } else {
      handler = file == null ? handler(workload, invocation) : files(server);
    }

    if ("graceful".equals(arm)) {
      var graceful = new GracefulHandler();
      graceful.setHandler(handler);
      handler = graceful;
    }

    server.setHandler(handler);
    server.start();
    port = socket.getLocalPort();
    if (!"ws".equals(workload) && file == null && handler.getInvocationType() != invocation) {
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
   * Stops the transport before deleting the file root.
   *
   * @throws Exception if cleanup fails
   */
  @Override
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
