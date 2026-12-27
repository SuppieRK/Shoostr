package io.github.suppierk.shoostr;

import io.github.suppierk.shoostr.http.ForwardedHeaders;
import io.github.suppierk.shoostr.http.HttpCharacters;
import io.github.suppierk.shoostr.http.HttpHeaders;
import io.github.suppierk.shoostr.http.HttpMethods;
import io.github.suppierk.shoostr.http.HttpStatusCodes;
import io.github.suppierk.shoostr.http.exceptions.ContentTooLargeException;
import io.github.suppierk.shoostr.http.exceptions.ForbiddenException;
import io.github.suppierk.shoostr.http.exceptions.HttpException;
import io.github.suppierk.shoostr.http.exceptions.MisdirectedRequestException;
import java.io.EOFException;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory;
import org.eclipse.jetty.compression.server.CompressionConfig;
import org.eclipse.jetty.compression.server.CompressionHandler;
import org.eclipse.jetty.http.HttpCookie;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpScheme;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.QuotedQualityCSV;
import org.eclipse.jetty.http2.HTTP2Connection;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.server.Handler.Wrapper;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request.Handler.AbortException;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.server.handler.ErrorHandler;
import org.eclipse.jetty.server.handler.GracefulHandler;
import org.eclipse.jetty.session.SessionHandler;
import org.eclipse.jetty.session.SessionIdManager;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.VirtualThreads;
import org.eclipse.jetty.util.component.LifeCycle;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.eclipse.jetty.websocket.core.WebSocketConstants;
import org.eclipse.jetty.websocket.server.ServerWebSocketContainer;
import org.jspecify.annotations.Nullable;

/**
 * HTTP application with explicit startup and automatic JVM shutdown cleanup.
 *
 * <p>S6539 is suppressed because this entry-point class composes the framework's modules and owns
 * their application lifecycle; those dependencies are part of its responsibility.
 */
@SuppressWarnings("java:S6539")
public final class Shoostr {
  private static final int DEFAULT_WEBSOCKET_MAX_OUTGOING_FRAMES = 32;
  private static final String WEBSOCKET_PROTOCOL = "websocket";
  private static final String UNHANDLED_FAILURE = "Unhandled failure";

  private static final byte[] NOT_FOUND = "Not found".getBytes(StandardCharsets.UTF_8);
  private static final byte[] METHOD_NOT_ALLOWED =
      "Method not allowed".getBytes(StandardCharsets.UTF_8);
  private static final byte[] NOT_IMPLEMENTED = "Not implemented".getBytes(StandardCharsets.UTF_8);
  private static final byte[] UPGRADE_REQUIRED =
      "Upgrade required".getBytes(StandardCharsets.UTF_8);

  private final ReentrantLock lock;
  private final Options options;
  private final PendingTasks[] pendingMatches;
  private final Routes routes;
  private final List<Extension> extensions;
  private final Map<Class<? extends Exception>, ExceptionHandler<Exception>> exceptionHandlers;
  private final Map<Integer, Handler> statusHandlers;
  private final List<Handler> requestHeaderHandlers;
  private final List<Handler> routeMatchedHandlers;
  private final List<Handler> beforeHandlers;
  private final List<Handler> afterRouteHandlers;
  private final List<Handler> beforeFlushHandlers;
  private final List<Handler> afterFlushHandlers;
  private final List<Consumer<RequestOutcome>> afterHandlers;
  private final List<Function<Request, RequestObservation>> observationFactories;
  private final List<Consumer<Server>> serverConfigurations;
  private final List<Consumer<HttpConfiguration>> httpConfigurations;
  private final List<Runnable> beforeCloseCallbacks;
  private final List<Runnable> afterCloseCallbacks;

  private volatile boolean stoppingMatches;
  private @Nullable Codec codec;
  private boolean installing;
  private @Nullable TrustedProxy trustedProxy;
  private @Nullable Supplier<? extends QueuedThreadPool> threadPoolFactory;
  private @Nullable Consumer<SslContextFactory.Server> tlsConfiguration;
  private @Nullable Consumer<SessionHandler> sessionConfiguration;
  private @Nullable Server server;
  private @Nullable ServerConnector connector;
  private @Nullable RadixRoutes router;
  private @Nullable RadixRoutes websocketRouter;
  private @Nullable ExecutorService ownedVirtualThreads;
  private @Nullable WebSocketRuntime managedWebSockets;
  private @Nullable Thread shutdownHook;
  private boolean started;
  private boolean closed;

  /**
   * Creates an application with default limits and one JVM shutdown hook, even before startup.
   *
   * @throws IllegalStateException if JVM shutdown has begun
   */
  public Shoostr() {
    this(new Options());
  }

  /**
   * Creates an application with explicit serving settings. Its unstarted JVM hook retains the
   * application until explicit close or JVM shutdown.
   *
   * @param options serving configuration captured before application resources are acquired
   * @throws NullPointerException if options is null
   * @throws IllegalStateException if JVM shutdown has begun
   */
  public Shoostr(Options options) {
    this.lock = new ReentrantLock();
    this.options = new Options(Objects.requireNonNull(options));
    this.pendingMatches = new PendingTasks[8];
    Arrays.setAll(pendingMatches, ignored -> new PendingTasks());
    this.routes = new Routes(this::ensureExtension);
    this.extensions = new ArrayList<>();
    this.exceptionHandlers = new HashMap<>();
    this.statusHandlers = new HashMap<>();
    this.requestHeaderHandlers = new ArrayList<>();
    this.routeMatchedHandlers = new ArrayList<>();
    this.beforeHandlers = new ArrayList<>();
    this.afterRouteHandlers = new ArrayList<>();
    this.beforeFlushHandlers = new ArrayList<>();
    this.afterFlushHandlers = new ArrayList<>();
    this.afterHandlers = new ArrayList<>();
    this.observationFactories = new ArrayList<>();
    this.serverConfigurations = new ArrayList<>();
    this.httpConfigurations = new ArrayList<>();
    this.beforeCloseCallbacks = new ArrayList<>();
    this.afterCloseCallbacks = new ArrayList<>();
    this.shutdownHook = new Thread(this::shutdown, "web-shutdown");
    Runtime.getRuntime().addShutdownHook(shutdownHook);
  }

  /**
   * Runs and releases ordered application callbacks, collecting ordinary failures independently.
   *
   * @param callbacks callbacks in invocation order, owned by this shutdown operation
   * @param failure previously collected shutdown failure, or null
   * @param message context for a callback failure
   * @return aggregated failure, or null if shutdown has not failed
   */
  @SuppressWarnings("java:S1181") // An Error stops this phase while its caller performs cleanup.
  private static @Nullable Throwable runCloseCallbacks(
      List<Runnable> callbacks, @Nullable Throwable failure, String message) {
    try {
      for (final var callback : callbacks) {
        try {
          callback.run();
        } catch (RuntimeException callbackFailure) {
          failure =
              failure instanceof Error
                  ? mergeCloseFailure(failure, callbackFailure)
                  : appendCloseFailure((IOException) failure, message, callbackFailure);
        } catch (Error callbackFailure) {
          failure = mergeCloseFailure(failure, callbackFailure);
          break;
        }
      }
      return failure;
    } finally {
      callbacks.clear();
    }
  }

  /**
   * Signals one extension while retaining an ordinary failure for the enclosing phase.
   *
   * @param extension owned extension being signalled
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  private static @Nullable IOException signalExtensionBeforeStop(
      Extension extension, @Nullable IOException failure) {
    try {
      extension.beforeStop();

      return failure;
    } catch (RuntimeException stopFailure) {
      return appendCloseFailure(failure, "Could not signal extension shutdown", stopFailure);
    }
  }

  /**
   * Cancels one queued exchange while retaining an ordinary failure for the enclosing phase.
   *
   * @param task pending matched request
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  @SuppressWarnings("java:S1181") // Continue cancelling the other tasks after a fatal failure.
  private static @Nullable Throwable cancelPendingMatch(
      ApplicationHandler.MatchedTask task, @Nullable IOException failure) {
    try {
      return task.cancel(failure);
    } catch (Error fatal) {
      return fatal;
    }
  }

  /**
   * Closes one extension while retaining an ordinary failure for the enclosing phase.
   *
   * @param extension owned extension being closed
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  private static @Nullable IOException closeExtension(
      Extension extension, @Nullable IOException failure) {
    try {
      extension.close();

      return failure;
    } catch (IOException | RuntimeException closeFailure) {
      return appendCloseFailure(failure, "Could not close extension", closeFailure);
    }
  }

  /**
   * Preserves earlier ordinary shutdown failures when a phase fails fatally.
   *
   * @param fatal fatal phase failure
   * @param failure earlier ordinary failures, if any
   * @return the fatal failure with any ordinary failures suppressed
   */
  private static Error retainCloseFailure(Error fatal, @Nullable IOException failure) {
    return failure == null ? fatal : (Error) mergeCloseFailure(fatal, failure);
  }

  /**
   * Keeps the first Error primary, or preserves the first ordinary failure.
   *
   * @param current earlier failure, or null
   * @param additional next observed failure
   * @return primary failure retaining the other distinct failure as suppressed
   */
  @SuppressWarnings("ReferenceEquality") // One Throwable instance cannot suppress itself.
  private static Throwable mergeCloseFailure(@Nullable Throwable current, Throwable additional) {
    if (current == null || current == additional) {
      return additional;
    }

    if (additional instanceof Error && !(current instanceof Error)) {
      final var earlier = current;
      current = additional;
      additional = earlier;
    }

    for (final var retained : current.getSuppressed()) {
      if (retained == additional) {
        return current;
      }
    }
    current.addSuppressed(additional);

    return current;
  }

  /**
   * Adds one independent shutdown failure without skipping later cleanup.
   *
   * @param current previously observed cleanup failure, or null
   * @param message context for the first failure
   * @param additional subsequent cleanup failure
   * @return aggregated failure
   */
  private static IOException appendCloseFailure(
      @Nullable IOException current, String message, Exception additional) {
    if (current == null) {
      return new IOException(message, additional);
    }

    current.addSuppressed(additional);

    return current;
  }

  /**
   * Hands a matched upgrade to Jetty while keeping factory rejection inside its creator callback.
   * Jetty owns the response callback whenever this method returns true.
   *
   * <p>ReferenceEquality is suppressed because an exception cannot suppress itself.
   *
   * @param container context's WebSocket container
   * @param endpoint matched WebSocket route
   * @param request live framework request for handshake decisions
   * @param response framework response for mapped handshake errors
   * @param errors registered application exception handlers
   * @param observation optional terminal request observation
   * @param rawRequest Jetty request
   * @param rawResponse Jetty response
   * @param callback HTTP response callback
   * @param runtime app-owned WebSocket message dispatch
   * @return whether Jetty handled the exchange
   */
  @SuppressWarnings({
    "java:S107",
    "java:S1181",
    "ReferenceEquality"
  }) // Report fatal failures and keep the hot handshake path free of a per-request argument holder.
  private static boolean upgradeWebSocket(
      ServerWebSocketContainer container,
      RadixRoutes.Endpoint endpoint,
      Request request,
      Response response,
      Map<Class<? extends Exception>, ExceptionHandler<Exception>> errors,
      @Nullable Completion observation,
      org.eclipse.jetty.server.Request rawRequest,
      org.eclipse.jetty.server.Response rawResponse,
      Callback callback,
      WebSocketRuntime runtime) {
    final var factory = Objects.requireNonNull(endpoint.websocketFactory());

    return container.upgrade(
        (upgradeRequest, upgradeResponse, upgradeCallback) -> {
          try {
            request.webSocketProtocols(upgradeRequest.getSubProtocols());
            final var listener =
                Objects.requireNonNull(factory.create(request, upgradeResponse, runtime));
            response.protectRequiredHeaders();
            response.hideIdentityCoding();

            return listener;
          } catch (Exception failure) {
            if (observation != null) {
              observation.recordApplicationFailure(failure);
            }

            try {
              renderFailure(errors, failure, request, response, observation != null);
            } catch (Throwable writeFailure) {
              if (observation != null && writeFailure != failure) {
                failure.addSuppressed(writeFailure);
              }

              response.fail();

              upgradeCallback.failed(new AbortException(writeFailure));
            }

            return null;
          } catch (Error failure) {
            logFailure(UNHANDLED_FAILURE, failure, request);
            throw failure;
          }
        },
        rawRequest,
        rawResponse,
        callback);
  }

  /**
   * Applies the same application-wide exception policy to ordinary HTTP handlers and failed
   * WebSocket listener factories, preserving session cookies through response reset. Schedules
   * non-blocking input disposal before the first error flush so Jetty can advertise a
   * non-persistent HTTP/1 connection while custom renderers and pre-flush callbacks retain body
   * access.
   *
   * @param errors registered exception handlers
   * @param failure initiating application failure
   * @param request live request for custom handlers
   * @param response uncommitted response to complete
   * @param retainFailures whether to retain secondary failures for diagnostics
   * @throws Throwable if error response submission fails after commitment
   */
  @SuppressWarnings("java:S112") // Transport aborts preserve the original failure, including Error.
  private static void renderFailure(
      Map<Class<? extends Exception>, ExceptionHandler<Exception>> errors,
      Throwable failure,
      Request request,
      Response response,
      boolean retainFailures)
      throws Throwable {
    final var status = failureStatus(failure);
    final var local = request.behavior();

    var errorHandler = local == null ? null : exceptionHandler(local.errors(), failure);
    if (errorHandler == null) {
      errorHandler = exceptionHandler(errors, failure);
    }

    response.discardInputBeforeFlush();

    response.requiredChallenge(failure);

    if (errorHandler == null || response.encodingRejected()) {
      if (status == HttpStatusCodes.INTERNAL_SERVER_ERROR
          && !(failure instanceof HttpException)
          && !response.causedByLostClient(failure)) {
        logFailure(UNHANDLED_FAILURE, failure, request);
      }

      sendErrorResponse(status, request, response);
      return;
    }

    response.reset(status);
    renderCustomFailure(errorHandler, failure, request, response, retainFailures);
  }

  /**
   * Selects the default status for a failure. Jetty marks a request body that ends early with both
   * types below. An application's own end-of-file failure remains a server error.
   *
   * @param failure initiating failure
   * @return status before any custom rendering
   */
  private static HttpStatusCodes failureStatus(Throwable failure) {
    if (failure instanceof HttpException httpFailure) {
      return httpFailure.statusCode();
    }

    if (failure instanceof EOFException
        && failure instanceof org.eclipse.jetty.http.HttpException inputFailure
        && inputFailure.getCode() == HttpStatusCodes.BAD_REQUEST.value()) {
      return HttpStatusCodes.BAD_REQUEST;
    }

    return HttpStatusCodes.INTERNAL_SERVER_ERROR;
  }

  /**
   * Runs an application error handler with the framework's safe fallback on handler failure.
   *
   * <p>ReferenceEquality is suppressed because an exception cannot suppress itself.
   *
   * @param errorHandler selected application handler
   * @param failure initiating application failure
   * @param request live request
   * @param response uncommitted response
   * @param retainFailures whether to retain secondary failures for diagnostics
   * @throws Throwable if error response submission fails after commitment
   */
  @SuppressWarnings({
    "java:S112",
    "java:S1181",
    "ReferenceEquality"
  }) // Report fatal failures; a committed response propagates its original transport failure.
  private static void renderCustomFailure(
      ExceptionHandler<Exception> errorHandler,
      Throwable failure,
      Request request,
      Response response,
      boolean retainFailures)
      throws Throwable {
    try {
      errorHandler.handle((Exception) failure, request, response);
      response.complete();
    } catch (Exception handlerFailure) {
      final var originalHandlerFailure = flushFailure(handlerFailure);
      response.disableFlushHooksAfterBeforeFailure();
      if (!response.encodingRejected() && !response.causedByLostClient(originalHandlerFailure)) {
        logRendererFailure(originalHandlerFailure, failure, request);
      }

      if (response.committed()) {
        throw originalHandlerFailure;
      }

      if (retainFailures && originalHandlerFailure != failure) {
        failure.addSuppressed(originalHandlerFailure);
      }

      sendErrorResponse(HttpStatusCodes.INTERNAL_SERVER_ERROR, request, response);
    } catch (Error rendererFailure) {
      logRendererFailure(rendererFailure, failure, request);
      throw rendererFailure;
    }
  }

  /**
   * Sends the built-in error response and reports a callback that prevents it.
   *
   * @param status selected error status
   * @param request live request
   * @param response uncommitted response
   * @throws IOException if the transport cannot complete the response
   */
  @SuppressWarnings("java:S1181") // Report fatal callback failures before aborting the exchange.
  private static void sendErrorResponse(HttpStatusCodes status, Request request, Response response)
      throws IOException {
    try {
      if (response.encodingRejected()) {
        response.emptyEncodingError();
      } else {
        response.error(status);
      }
    } catch (IOException | RuntimeException | Error failure) {
      final var originalFailure = flushFailure(failure);
      if (!response.causedByLostClient(originalFailure)) {
        logFailure("Error response failed", originalFailure, request);
      }

      throw failure;
    }
  }

  /**
   * Reports a failed renderer together with the unexpected failure it did not present.
   *
   * <p>ReferenceEquality is suppressed because a renderer can rethrow the failure it received.
   *
   * @param rendererFailure failure thrown by the renderer
   * @param failure initiating failure passed to the renderer
   * @param request live request
   */
  @SuppressWarnings("ReferenceEquality")
  private static void logRendererFailure(
      Throwable rendererFailure, Throwable failure, Request request) {
    if (rendererFailure != failure && !(failure instanceof HttpException)) {
      logFailure(UNHANDLED_FAILURE, failure, request);
    }

    logFailure("Exception renderer failed", rendererFailure, request);
  }

  /**
   * Reports a failure that no application callback presents. Names the active route pattern, if
   * any, because the requested URL can contain private values.
   *
   * @param description what failed
   * @param failure failure to report with its stack trace
   * @param request live request
   */
  private static void logFailure(String description, Throwable failure, Request request) {
    final var route = request.routePattern().orElse("request");

    System.getLogger(Shoostr.class.getName())
        .log(
            System.Logger.Level.ERROR,
            description + " in " + request.method() + " " + route,
            failure);
  }

  /**
   * Finds the closest registered class without unwrapping causes or depending on map order.
   *
   * @param errors immutable application-wide callbacks
   * @param failure directly thrown failure
   * @return closest matching callback, or null for built-in handling
   */
  private static @Nullable ExceptionHandler<Exception> exceptionHandler(
      Map<Class<? extends Exception>, ExceptionHandler<Exception>> errors, Throwable failure) {
    for (Class<?> type = failure.getClass(); type != null; type = type.getSuperclass()) {
      final var handler = errors.get(type);
      if (handler != null) {
        return handler;
      }
    }

    return null;
  }

  /**
   * Resolves gzip and identity availability using explicit quality values before Jetty's wildcard
   * negotiation. A response with another explicitly chosen content coding remains
   * application-owned.
   *
   * @param response framework response to configure
   * @param request incoming transport request
   */
  private static void configureEncoding(
      Response response, org.eclipse.jetty.server.Request request) {
    final var values = request.getHeaders().getValuesList(HttpHeader.ACCEPT_ENCODING);
    if (!requiresEncodingChecks(values)) {
      return;
    }

    final var parser = new QuotedQualityCSV();
    for (final var value : values) {
      parser.addValue(value);
    }

    var gzipSpecified = false;
    var gzipAccepted = false;
    var identitySpecified = false;
    var identityAccepted = false;
    var wildcardSpecified = false;
    var wildcardAccepted = false;
    for (final var value : parser.getQualityValues()) {
      if ("gzip".equalsIgnoreCase(value.getValue())) {
        gzipSpecified = true;
        gzipAccepted |= value.isAcceptable();
      } else if ("identity".equalsIgnoreCase(value.getValue())) {
        identitySpecified = true;
        identityAccepted |= value.isAcceptable();
      } else if (HttpCharacters.ASTERISK_STRING.equals(value.getValue())) {
        wildcardSpecified = true;
        wildcardAccepted |= value.isAcceptable();
      }
    }

    final var gzipAllowed = gzipSpecified ? gzipAccepted : wildcardAccepted;
    final var identityAllowed =
        identitySpecified ? identityAccepted : !wildcardSpecified || wildcardAccepted;

    response.gzipExcludedByAccept(gzipSpecified && !gzipAccepted && wildcardAccepted);
    response.identityUnacceptable(!identityAllowed);
    response.encodingUnacceptable(!gzipAllowed && !identityAllowed);
  }

  /**
   * Simple coding lists have implicit quality one and cannot set any rejection flags.
   *
   * @param values all Accept-Encoding field lines
   * @return whether the quality parser must inspect the complete list
   */
  private static boolean requiresEncodingChecks(List<String> values) {
    for (var index = 0; index < values.size(); index++) {
      final var value = values.get(index);
      // Jetty also checks misplaced quotes and whitespace around equals without a semicolon.
      if (value.indexOf(HttpCharacters.SEMICOLON_SIGN) >= 0
          || value.indexOf(HttpCharacters.DOUBLE_QUOTE) >= 0
          || value.indexOf(HttpCharacters.EQUALS_SIGN) >= 0) {
        return true;
      }
    }

    return false;
  }

  /**
   * Renders a router-generated status through its optional application-wide customization.
   *
   * @param handlers immutable status callbacks
   * @param status generated status code
   * @param fallback shared UTF-8 bytes for the built-in response
   * @param request live request
   * @param response live uncommitted response
   * @throws Exception if the configured callback fails
   */
  private static void generated(
      Map<Integer, Handler> handlers,
      int status,
      byte[] fallback,
      Request request,
      Response response)
      throws Exception {
    response.discardInputBeforeFlush();
    final var local = request.behavior();
    var handler = local == null ? null : local.statuses().get(status);
    if (handler == null) {
      handler = handlers.get(status);
    }

    if (handler == null) {
      response.status(status).generated(fallback);
      return;
    }

    response.status(status);
    handler.handle(request, response);
  }

  /**
   * Runs one ordered flush stage and converts checked callback failures into request failures.
   *
   * @param handlers immutable callbacks for one boundary
   * @param request live request
   * @param response live response
   * @throws FlushFailure if a callback throws a checked exception
   */
  private static void flush(List<Handler> handlers, Request request, Response response) {
    try {
      for (final var handler : handlers) {
        handler.handle(request, response);
      }
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new FlushFailure(failure);
    }
  }

  /**
   * Recovers the checked callback exception used for existing global error-handler selection.
   *
   * @param failure callback or framework failure
   * @return original checked callback failure when wrapped for a Runnable boundary
   */
  private static Throwable flushFailure(Throwable failure) {
    return failure instanceof FlushFailure wrapped
        ? Objects.requireNonNull(wrapped.getCause())
        : failure;
  }

  /**
   * Selects the Jetty worker pool for this application. The factory runs once during startup,
   * before the server is constructed. Without a factory, Jetty's default pool is used.
   *
   * <p>Supply a fresh, stopped pool dedicated to this application with an empty, unbounded job
   * queue. Shoostr manages the accepted pool through Jetty, including shutdown after failed
   * startup. A null result or a pool that is not stopped fails startup. The factory remains
   * responsible for resources it creates but does not successfully transfer.
   *
   * <p>A virtual executor already configured on the pool stays caller-owned and takes precedence
   * over {@link Options#getVirtualThreads()}. A later {@link #modifyServer(Consumer)} callback sees
   * this same pool regardless of registration order.
   *
   * @param factory supplier of a dedicated Jetty pool
   * @return this application
   * @throws IllegalStateException if already configured, startup has begun or the app is closed
   * @throws NullPointerException if the factory is null
   */
  public Shoostr threadPool(Supplier<? extends QueuedThreadPool> factory) {
    lock.lock();

    try {
      if (started || closed || threadPoolFactory != null) {
        throw new IllegalStateException("Thread pool must be configured once before startup");
      }

      threadPoolFactory = Objects.requireNonNull(factory);
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Registers native Jetty configuration before startup. Callbacks run in registration order after
   * HTTP configuration, the default connector and application handler have been installed. Native
   * settings override defaults. Shoostr owns startup and shutdown; callbacks must preserve its
   * handler and default connector and must not start or stop the server or enable Jetty's separate
   * JVM hook. Wrapping the installed handler is supported. Additional connectors are owned by
   * Shoostr; {@link #port()} continues to identify the default connector.
   *
   * @param configuration callback for the unstarted server, including native connectors and pool
   * @return this application
   * @throws IllegalStateException if startup has begun or the app is closed
   * @throws NullPointerException if configuration is null
   */
  public Shoostr modifyServer(Consumer<Server> configuration) {
    lock.lock();

    try {
      if (started || closed) {
        throw new IllegalStateException("Jetty must be configured before startup");
      }

      serverConfigurations.add(Objects.requireNonNull(configuration));
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Registers native HTTP configuration for the default connector before startup. Callbacks run in
   * registration order after HTTP defaults and before all {@link #modifyServer(Consumer)}
   * callbacks. Further connectors can reuse this configuration through their native connection
   * factories.
   *
   * @param configuration callback for native parsing, header, output and compliance settings
   * @return this application
   * @throws IllegalStateException if startup has begun or the app is closed
   * @throws NullPointerException if configuration is null
   */
  public Shoostr modifyHttpConfiguration(Consumer<HttpConfiguration> configuration) {
    lock.lock();

    try {
      if (started || closed) {
        throw new IllegalStateException("HTTP must be configured before startup");
      }

      httpConfigurations.add(Objects.requireNonNull(configuration));
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Enables TLS on the default listener. The callback configures Jetty's native, unstarted TLS
   * context, including its key store. Shoostr owns the context and connector lifecycle. Configure
   * before startup; the default listener remains HTTP/1.1 unless HTTP/2 is also enabled.
   *
   * @param configuration callback supplying the server key material and optional native TLS
   *     settings
   * @return this application
   * @throws IllegalStateException if startup has begun, Shoostr is closed, or TLS is already
   *     enabled
   * @throws NullPointerException if configuration is null
   */
  public Shoostr tls(Consumer<SslContextFactory.Server> configuration) {
    lock.lock();

    try {
      if (started || closed || tlsConfiguration != null) {
        throw new IllegalStateException("TLS must be configured once before startup");
      }

      tlsConfiguration = Objects.requireNonNull(configuration);
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Returns the pre-created root registration scope.
   *
   * @return the same routes instance on every call; register before starting the app
   */
  public Routes routes() {
    return routes;
  }

  /**
   * Registers routes through the pre-created root scope and returns this application for fluent
   * startup. The callback runs synchronously on the calling thread while holding the shared
   * registration lock. Concurrent registrations wait until it finishes. The callback must not wait
   * for another thread to register routes or close this application. Starting from the callback is
   * rejected; an exception propagates without undoing routes already registered.
   *
   * @param registration callback receiving the same scope as {@link #routes()}
   * @return this application
   * @throws IllegalStateException if registration has ended
   * @throws NullPointerException if registration is null
   */
  public Shoostr routes(Consumer<Routes> registration) {
    routes.register(registration);
    return this;
  }

  /**
   * Selects the app's one caller-owned codec and returns an opt-in typed registration view.
   * Ordinary routes retain their byte-level handler types. Configure the shared, thread-safe codec
   * before startup; the application never closes it or infers representation metadata.
   *
   * @param codec application-provided finite conversion
   * @return typed route registration over this same app
   * @throws IllegalStateException if already configured or application setup has ended
   * @throws NullPointerException if codec is null
   */
  public Typed codec(Codec codec) {
    lock.lock();

    try {
      if (started || closed || installing || this.codec != null) {
        throw new IllegalStateException("Configure one codec before starting or closing the app");
      }

      this.codec = Objects.requireNonNull(codec);

      return new Typed(this, codec);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Activates inherited endpoint defaults and eagerly establishes shared infrastructure. Configure
   * application extensions before registering routes. Selection is by exact instance; another
   * instance of the same type remains independent. Unmatched requests are not selected.
   *
   * @param extension application capability
   * @return this application
   * @throws IllegalArgumentException if this instance was already activated on the application
   * @throws IllegalStateException if route registration, startup or closure has begun
   */
  public Shoostr withExtension(ApplicationExtension<?> extension) {
    return withExtension(extension, ignored -> {});
  }

  /**
   * Activates typed application defaults before routes, without an installation prerequisite.
   * Provider setup is application-owned; supplied SDKs and registries remain caller-owned.
   *
   * @param extension application capability
   * @param configuration typed inherited defaults
   * @param <C> provider configuration
   * @return this application
   * @throws IllegalArgumentException if this instance was already activated on the application
   * @throws IllegalStateException if route registration, startup or closure has begun
   */
  public <C> Shoostr withExtension(
      ApplicationExtension<C> extension, Consumer<? super C> configuration) {
    routes.activate(Objects.requireNonNull(extension), Objects.requireNonNull(configuration));
    return this;
  }

  /**
   * Completes infrastructure setup once before a selected instance can configure a scope. The
   * application lock serializes claims and setup; scoped configuration runs after return.
   *
   * @param extension exact selected instance
   * @throws IllegalStateException if startup, closure or another setup callback has begun
   */
  private void ensureExtension(Extension extension) {
    lock.lock();

    try {
      if (started || closed || installing) {
        throw new IllegalStateException("Configure extensions before starting or closing the app");
      }

      if (routes.installed(extension)) {
        return;
      }

      installExtension(extension);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Claims one instance, completes shared setup and publishes its infrastructure callbacks.
   *
   * @param extension exact capability to install
   * @throws IllegalStateException if setup closes the application
   */
  @SuppressWarnings("java:S1181") // Provider setup must clean resources even on Error.
  private void installExtension(Extension extension) {
    routes.validateInstallation(extension);
    installing = true;

    try {
      claimExtension(extension);
      final var callbacks = new ApplicationCallbacks();

      try {
        extension.install(callbacks);
      } finally {
        callbacks.freeze();
      }

      if (closed) {
        throw new IllegalStateException("Provider setup closed the application");
      }

      requestHeaderHandlers.addAll(callbacks.headers);
      routeMatchedHandlers.addAll(callbacks.matched);
      beforeHandlers.addAll(callbacks.before);
      afterRouteHandlers.addAll(callbacks.after);
      beforeFlushHandlers.addAll(callbacks.beforeFlush);
      afterFlushHandlers.addAll(callbacks.afterFlush);
      afterHandlers.addAll(callbacks.completed);
      observationFactories.addAll(callbacks.observations);
      routes.install(extension);
    } catch (RuntimeException | Error failure) {
      Throwable primary = failure;

      try {
        close();
      } catch (IOException | Error cleanup) {
        primary = mergeCloseFailure(primary, cleanup);
      }

      final var cleanup =
          runCloseCallbacks(
              afterCloseCallbacks.reversed(), null, "Could not run afterClose callback");
      if (cleanup != null) {
        primary = mergeCloseFailure(primary, cleanup);
      }

      if (primary instanceof Error fatal) {
        throw fatal;
      }

      throw (RuntimeException) primary;
    } finally {
      installing = false;
    }
  }

  /**
   * Transfers cleanup responsibility after a successful claim, including reentrant app closure.
   *
   * @param extension capability to claim
   * @throws IllegalStateException if the claim closes the application
   */
  private void claimExtension(Extension extension) {
    extension.claimOwnership();
    if (closed) {
      final var failure =
          new IllegalStateException("Provider ownership claim closed the application");

      try {
        extension.beforeStop();
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }

      try {
        extension.close();
      } catch (IOException | RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }

      throw failure;
    }

    extensions.add(extension);
  }

  /**
   * Enables RFC7239 forwarding from explicitly trusted IP peers. Configure before startup. The
   * shared predicate must be thread-safe and nonblocking; it must identify actual proxy addresses.
   * Proxies must remove untrusted input or append truthful forwarding entries. A trusted peer may
   * also send {@code https} or {@code wss} targets over a plain connection. Shoostr refuses such
   * targets from any other peer with {@code 421}, including when no proxy trust is configured,
   * unless {@link Options#setAllowSchemeMismatch(Boolean)} accepts them.
   *
   * @param trusted predicate evaluated against the physical peer and preceding proxy addresses
   * @return this application
   * @throws IllegalStateException if startup has begun, the app is closed, or already configured
   * @throws NullPointerException if trusted is null
   */
  public Shoostr trustedProxies(Predicate<InetAddress> trusted) {
    return trustedProxies(trusted, ForwardedHeaders.RFC7239);
  }

  /**
   * Enables one explicit forwarding header family from trusted IP peers. Configure before startup.
   * The shared predicate must be thread-safe and nonblocking; it must identify actual proxy
   * addresses. The selected family exclusively controls effective metadata. A trusted peer may also
   * send {@code https} or {@code wss} targets over a plain connection. Shoostr refuses such targets
   * from any other peer with {@code 421}, including when no proxy trust is configured, unless
   * {@link Options#setAllowSchemeMismatch(Boolean)} accepts them.
   *
   * @param trusted predicate evaluated against the physical peer and preceding proxy addresses
   * @param headers accepted forwarding header family
   * @return this application
   * @throws IllegalStateException if startup has begun, the app is closed, or already configured
   * @throws NullPointerException if trusted or headers is null
   */
  public Shoostr trustedProxies(Predicate<InetAddress> trusted, ForwardedHeaders headers) {
    lock.lock();

    try {
      if (started || closed || trustedProxy != null) {
        throw new IllegalStateException("Proxy trust must be configured once before startup");
      }

      trustedProxy =
          new TrustedProxy(Objects.requireNonNull(trusted), Objects.requireNonNull(headers));
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Registers an ordered application-wide gate for matched routes before startup. Setting finite
   * output does not skip the endpoint; throw an exception to reject a request. Gates cannot start
   * streams or close output. They run after the known request-size check.
   *
   * @param handler shared callback invoked on the route's thread
   * @return this application
   * @throws IllegalStateException if startup has begun or the app is closed
   * @throws NullPointerException if handler is null
   */
  public Shoostr beforeRouteHandler(Handler handler) {
    return register(beforeHandlers, handler, "Route gates");
  }

  /**
   * Registers an admission callback after request headers are available and before matched-route
   * processing.
   *
   * @param handler callback on the request thread
   * @return this application
   */
  public Shoostr onRequestHeaders(Handler handler) {
    return register(requestHeaderHandlers, handler, "Request-header hooks");
  }

  /**
   * Registers a callback after a route has matched and before route gates run.
   *
   * @param handler callback on the request thread
   * @return this application
   */
  public Shoostr onRouteMatched(Handler handler) {
    return register(routeMatchedHandlers, handler, "Route-match hooks");
  }

  /**
   * Registers a callback after a matched route handler returns successfully.
   *
   * @param handler callback on the request thread
   * @return this application
   */
  public Shoostr afterRouteHandler(Handler handler) {
    return register(afterRouteHandlers, handler, "Post-route hooks");
  }

  /**
   * Registers a callback immediately before each framework-owned response flush.
   *
   * @param handler callback on the request thread
   * @return this application
   */
  public Shoostr beforeResponseFlush(Handler handler) {
    return register(beforeFlushHandlers, handler, "Before-flush hooks");
  }

  /**
   * Registers a read-only callback after each committed framework-owned response flush.
   *
   * @param handler callback on the request thread
   * @return this application
   */
  public Shoostr afterResponseFlush(Handler handler) {
    return register(afterFlushHandlers, handler, "After-flush hooks");
  }

  /**
   * Enables Jetty's in-memory HTTP sessions with its default configuration.
   *
   * @return this application
   * @throws IllegalStateException if startup has begun, the app is closed, or sessions are enabled
   */
  public Shoostr sessions() {
    return sessions(ignored -> {});
  }

  /**
   * Enables Jetty HTTP sessions and lets the application configure its session handler after native
   * server callbacks and before startup, including cookie settings and a Jetty session cache and
   * data store.
   *
   * @param configuration callback for the unstarted session handler
   * @return this application
   * @throws IllegalStateException if startup has begun, the app is closed, or sessions are enabled
   * @throws NullPointerException if configuration is null
   */
  public Shoostr sessions(Consumer<SessionHandler> configuration) {
    lock.lock();

    try {
      if (started || closed || sessionConfiguration != null) {
        throw new IllegalStateException("Sessions must be configured once before startup");
      }

      sessionConfiguration = Objects.requireNonNull(configuration);
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Registers instrumentation before startup. Factories run at admission before application hooks,
   * including unmatched requests. Returned scopes close in reverse order on the invocation thread;
   * completion follows transport termination. Runtime failures are logged without changing
   * responses. A factory that fails must clean up any resources it acquired before returning.
   *
   * @param factory creates independent instrumentation for each request
   * @return this application
   * @throws IllegalStateException if startup has begun or the app is closed
   */
  public Shoostr observe(Function<Request, RequestObservation> factory) {
    return register(observationFactories, factory, "Instrumentation");
  }

  /**
   * Registers an ordered read-only observer of terminal requests before startup. Callbacks may run
   * on transport threads and must not block. They receive no live request or response.
   * RuntimeException failures are logged and later observers still run. Requests rejected by the
   * transport before reaching this application are outside this observer's scope.
   *
   * @param observer shared callback receiving one completion summary per admitted exchange
   * @return this application
   * @throws IllegalStateException if startup has begun or the app is closed
   * @throws NullPointerException if observer is null
   */
  public Shoostr afterRequest(Consumer<RequestOutcome> observer) {
    return register(afterHandlers, observer, "Completion observers");
  }

  /**
   * Registers an application-wide safety net before startup. Business logic should handle
   * recoverable failures directly; these handlers do not have route or group scope.
   *
   * @param type directly thrown exception class
   * @param handler callback receiving the live request and a clean error response
   * @param <E> exception family
   * @return this application
   * @throws IllegalStateException if startup has begun or the application is closed
   * @throws IllegalArgumentException if this exact class already has a registered callback or the
   *     callback requires a typed registration view
   * @throws NullPointerException if type or handler is null
   */
  public <E extends Exception> Shoostr exception(
      Class<E> type, ExceptionHandler<? super E> handler) {
    lock.lock();

    try {
      if (started || closed) {
        throw new IllegalStateException("Exception handlers must be registered before startup");
      }

      Objects.requireNonNull(type);
      Objects.requireNonNull(handler);
      if (handler instanceof ExceptionHandler.Typed<?>) {
        throw new IllegalArgumentException(
            "Register typed exception handlers through Routes.Typed");
      }

      if (exceptionHandlers.containsKey(type)) {
        throw new IllegalArgumentException(
            "An exception handler is already registered for " + type.getName());
      }

      exceptionHandlers.put(
          type,
          (failure, request, response) -> handler.handle(type.cast(failure), request, response));
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Registers one application-wide renderer for a router-generated HTTP status before startup. The
   * renderer applies only before response commitment and does not catch application failures.
   *
   * @param status generated status code to customize
   * @param handler callback receiving the live request and response
   * @return this application
   * @throws IllegalStateException if startup has begun or the app is closed
   * @throws IllegalArgumentException if this status already has a renderer
   * @throws NullPointerException if handler is null
   */
  public Shoostr status(int status, Handler handler) {
    lock.lock();

    try {
      if (started || closed) {
        throw new IllegalStateException("Status handlers must be registered before startup");
      }

      if (statusHandlers.putIfAbsent(status, Objects.requireNonNull(handler)) != null) {
        throw new IllegalArgumentException("A status handler is already registered for " + status);
      }
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Registers prompt application-work signalling before framework shutdown, once per registration
   * in written order. The application is already marked closed and matched admission has stopped.
   * Callbacks execute synchronously on the closing thread, including close before startup. Do not
   * wait for handlers or dispose dependencies used by draining requests; use {@link
   * #afterClose(Runnable)} for final cleanup. Register before startup. Runtime callback failures
   * are collected as {@link IOException} by {@link #close()} without skipping subsequent callbacks
   * or ordinary shutdown.
   *
   * @param callback prompt application shutdown signal
   * @return this application
   * @throws NullPointerException if callback is null
   * @throws IllegalStateException if startup has begun or the application is closed
   */
  public Shoostr beforeClose(Runnable callback) {
    return register(beforeCloseCallbacks, callback, "Shutdown callbacks");
  }

  /**
   * Registers application-owned resource cleanup after framework shutdown and extension cleanup.
   * Callbacks execute synchronously on the closing thread in reverse registration order, once per
   * registration, including when the application never started. Repeated registrations are not
   * deduplicated. Running caller-owned tasks may outlive shutdown; coordinate their completion
   * before releasing dependencies they still use. Register before startup. Runtime callback
   * failures are collected as {@link IOException} by {@link #close()} without skipping subsequent
   * callbacks. If provider setup closes the app reentrantly, final callbacks wait until setup
   * unwinds and cleanup of any successfully claimed provider has finished.
   *
   * @param callback final application cleanup
   * @return this application
   * @throws NullPointerException if callback is null
   * @throws IllegalStateException if startup has begun or the application is closed
   */
  public Shoostr afterClose(Runnable callback) {
    return register(afterCloseCallbacks, callback, "Cleanup callbacks");
  }

  /**
   * Validates and appends one callback while holding the application lock.
   *
   * @param <T> callback type
   * @param callbacks ordered callback collection
   * @param callback callback to add without invoking it
   * @param name stage description used in validation messages
   * @return this application
   * @throws IllegalStateException if startup has begun or the app is closed
   * @throws NullPointerException if callback is null
   */
  private <T> Shoostr register(List<T> callbacks, T callback, String name) {
    lock.lock();

    try {
      if (started || closed) {
        throw new IllegalStateException(name + " must be registered before startup");
      }

      callbacks.add(Objects.requireNonNull(callback));
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Compiles and closes route registration and starts the HTTP listener without adding another
   * shutdown hook. Failure after compilation closes acquired resources and prevents restart.
   * Rejected compilation leaves registration open for retry once the problem is corrected.
   *
   * @return this application
   * @throws Exception if startup fails
   * @throws IllegalStateException if started, closed, or route registration is in progress
   * @throws Error if startup or cleanup fails fatally, retaining the other failure if present
   */
  @SuppressWarnings(
      "java:S1181") // Startup cleanup must also run when Jetty or a callback throws Error.
  public Shoostr start() throws Exception {
    lock.lock();

    try {
      if (started || closed || installing) {
        throw new IllegalStateException("Shoostr can only start once and cannot start after close");
      }

      router = routes.compile(sessionConfiguration != null);
      websocketRouter = routes.websocketRouter();

      try {
        started = true;
        routes.prepare();
        for (final var extension : extensions) {
          extension.beforeStart();
        }
        startServer();
      } catch (Exception | Error failure) {
        try {
          close();
        } catch (IOException cleanup) {
          failure.addSuppressed(cleanup);
        } catch (Error cleanup) {
          throw (Error) mergeCloseFailure(failure, cleanup);
        }

        throw failure;
      }
    } finally {
      lock.unlock();
    }

    return this;
  }

  /**
   * Creates the configured native transport, installs dispatch, and binds the listener. Fields
   * retain each acquired resource so start's failure path can clean it up.
   *
   * @throws Exception if transport initialization or listener binding fails
   * @throws IllegalStateException if configuration closes Shoostr or changes its owned wiring
   */
  private void startServer() throws Exception {
    final var dispatch = DispatchConfiguration.capture(this);
    final var pool = createThreadPool();

    server = new Server(pool);
    server.setStopTimeout(options.getShutdownTimeout().toMillis());
    server.setErrorHandler(datedErrorHandler());

    final var proxy = trustedProxy;
    final var websocketRoutes = websocketRouter;
    managedWebSockets =
        websocketRoutes == null
            ? null
            : new WebSocketRuntime(task -> VirtualThreads.execute(pool, task));

    // Native callbacks can depend on the root context. Capture this before consuming them.
    final var nativeConfiguration =
        !serverConfigurations.isEmpty()
            || !httpConfigurations.isEmpty()
            || tlsConfiguration != null;
    final var http = configureHttp();
    connector = createConnector(Objects.requireNonNull(server), http);
    tlsConfiguration = null;
    connector.setHost(options.getHost());
    connector.setPort(options.getPort());
    connector.setIdleTimeout(options.getIdleTimeout().toMillis());
    server.addConnector(connector);

    final var graceful = new GracefulHandler();
    server.setHandler(graceful);

    final var compressionHandler =
        Boolean.TRUE.equals(options.getCompression()) ? new CompressionHandler() : null;

    final var applicationHandler =
        new ApplicationHandler(
            dispatch, proxy, websocketRoutes, compressionHandler, managedWebSockets);

    installHandlers(
        Objects.requireNonNull(server),
        graceful,
        applicationHandler,
        websocketRoutes,
        nativeConfiguration,
        compressionHandler);

    configureNativeServer(
        Objects.requireNonNull(server),
        graceful,
        applicationHandler,
        Objects.requireNonNull(connector));

    for (final var listener : server.getConnectors()) {
      listener.addEventListener(
          new LifeCycle.Listener() {
            /** {@inheritDoc} */
            @Override
            public void lifeCycleStarting(LifeCycle event) {
              applicationHandler.validateSessions(true);
            }
          });
      listener.addEventListener(lostHttp2SessionListener());
    }

    server.start();
  }

  /**
   * Consumes the pool factory before Jetty takes ownership and supplies a missing virtual executor
   * when requested. A factory can call back into this application's lifecycle under the same lock.
   *
   * @return the dedicated stopped pool
   * @throws IllegalStateException if the pool is not stopped or the application closed
   * @throws NullPointerException if the factory returned null
   */
  private QueuedThreadPool createThreadPool() {
    final var factory = threadPoolFactory;
    threadPoolFactory = null;
    final var pool =
        factory == null
            ? new QueuedThreadPool()
            : Objects.requireNonNull(factory.get(), "Thread pool factory returned null");
    if (!pool.isStopped()) {
      throw new IllegalStateException("Startup requires a stopped thread pool");
    }

    checkPoolStartupOpen();
    if (Boolean.TRUE.equals(options.getVirtualThreads())
        && pool.getVirtualThreadsExecutor() == null) {
      checkPoolStartupOpen();
      ownedVirtualThreads = Executors.newVirtualThreadPerTaskExecutor();
      pool.setVirtualThreadsExecutor(ownedVirtualThreads);
    }

    checkPoolStartupOpen();
    return pool;
  }

  /**
   * Checks for reentrant closure after calling application-supplied pool code.
   *
   * @throws IllegalStateException if the application has closed
   */
  private void checkPoolStartupOpen() {
    if (closed) {
      throw new IllegalStateException("Application closed while configuring the thread pool");
    }
  }

  /**
   * Creates Jetty's default error handler, adding a missing {@code Date} field unless native HTTP
   * configuration disables it.
   *
   * <p>Works around a gap in Jetty 12.1.16: a malformed HTTP/2 request fails before Jetty adds its
   * default response fields, so the {@code 400} lacks the {@code Date} that RFC 9110 section 6.6.1
   * requires. Remove this once Jetty adds the field itself.
   *
   * @return error handler that native server configuration can replace
   */
  private static ErrorHandler datedErrorHandler() {
    return new ErrorHandler() {
      /** {@inheritDoc} */
      @Override
      public boolean handle(
          org.eclipse.jetty.server.Request request,
          org.eclipse.jetty.server.Response response,
          Callback callback)
          throws Exception {
        final var connection = request.getConnectionMetaData();
        final var headers = response.getHeaders();
        if (connection.getHttpConfiguration().getSendDateHeader()
            && !headers.contains(HttpHeader.DATE)) {
          headers.add(connection.getConnector().getServer().getDateField());
        }

        return super.handle(request, response, callback);
      }
    };
  }

  /**
   * Creates a listener that lets shutdown finish when an HTTP/2 connection was lost just before.
   *
   * <p>Works around a Jetty 12.1.16 race: a session asked to stop while its lost connection is
   * closing returns a future that Jetty never completes, so stopping waits for the whole shutdown
   * timeout and fails. A closed connection has nothing left to send, and running requests are
   * tracked separately. Remove this once Jetty completes that future itself.
   *
   * @return listener for every connection of a connector
   */
  private static Connection.Listener lostHttp2SessionListener() {
    return new Connection.Listener() {
      /** {@inheritDoc} */
      @Override
      public void onClosed(Connection connection) {
        if (connection instanceof HTTP2Connection http2) {
          // Returns the future already given to a stopping server, or a completed one.
          http2.getSession().shutdown().complete(null);
        }
      }
    };
  }

  /**
   * Applies native HTTP parsing configuration before the listener is constructed.
   *
   * @return configured Jetty HTTP settings
   * @throws IllegalStateException if a configuration callback closes Shoostr
   */
  private HttpConfiguration configureHttp() {
    final var http = new HttpConfiguration();
    http.setRequestHeaderSize(options.getMaxRequestHeaderBytes());
    http.setSendServerVersion(false);

    final var tls = tlsConfiguration;
    if (tls != null) {
      http.addCustomizer(new SecureRequestCustomizer());
    }

    for (final var configuration : List.copyOf(httpConfigurations)) {
      configuration.accept(http);
      if (closed) {
        throw new IllegalStateException("Shoostr was closed during HTTP configuration");
      }
    }

    httpConfigurations.clear();

    return http;
  }

  /**
   * Creates the default cleartext or TLS connector with the selected HTTP versions.
   *
   * @param server unstarted transport server
   * @param http configured HTTP settings
   * @return unbound default connector
   * @throws IllegalStateException if TLS configuration closes Shoostr
   */
  private ServerConnector createConnector(Server server, HttpConfiguration http) {
    final var tls = tlsConfiguration;
    final var http11 = new HttpConnectionFactory(http);
    if (tls == null) {
      return Boolean.TRUE.equals(options.getHttp2())
          ? new ServerConnector(server, http11, new HTTP2CServerConnectionFactory(http))
          : new ServerConnector(server, http11);
    }

    final var context = new SslContextFactory.Server();
    tls.accept(context);
    if (closed) {
      throw new IllegalStateException("Shoostr was closed during TLS configuration");
    }

    if (Boolean.TRUE.equals(options.getHttp2())) {
      final var h2 = new HTTP2ServerConnectionFactory(http);
      final var alpn = new ALPNServerConnectionFactory();
      alpn.setDefaultProtocol(http11.getProtocol());

      return new ServerConnector(
          server, new SslConnectionFactory(context, alpn.getProtocol()), alpn, h2, http11);
    }

    return new ServerConnector(
        server, new SslConnectionFactory(context, http11.getProtocol()), http11);
  }

  /**
   * Installs session, upgrade and compression handlers around the request dispatcher.
   *
   * @param server unstarted transport server
   * @param graceful root graceful-shutdown handler
   * @param applicationHandler request dispatcher
   * @param websocketRoutes compiled WebSocket routes, or null
   * @param nativeConfiguration whether the application registered native transport callbacks
   * @param compressionHandler native compression wrapper, or null
   */
  private void installHandlers(
      Server server,
      GracefulHandler graceful,
      org.eclipse.jetty.server.Handler applicationHandler,
      @Nullable RadixRoutes websocketRoutes,
      boolean nativeConfiguration,
      @Nullable CompressionHandler compressionHandler) {
    ContextHandler context = null;
    if (sessionConfiguration != null || (websocketRoutes != null && nativeConfiguration)) {
      context = new ContextHandler(HttpCharacters.PATH_SEPARATOR_STRING);
      context.setHandler(applicationHandler);
    }

    graceful.setHandler(Objects.requireNonNullElse(context, applicationHandler));

    if (websocketRoutes != null) {
      ServerWebSocketContainer.ensure(server, context)
          .setMaxOutgoingFrames(DEFAULT_WEBSOCKET_MAX_OUTGOING_FRAMES);
    }

    if (compressionHandler != null) {
      compressionHandler.setHandler(graceful.getHandler());
      compressionHandler.putConfiguration(
          "/*", CompressionConfig.builder().defaults().decompressExcludePath("/*").build());
      graceful.setHandler(compressionHandler);
    }
  }

  /**
   * Runs native server and session customization, then verifies Shoostr still owns the listener.
   *
   * @param server unstarted transport server
   * @param graceful root graceful-shutdown handler
   * @param applicationHandler request dispatcher
   * @param connector default listener owned by Shoostr
   * @throws IllegalStateException if native configuration changes owned wiring or closes Shoostr
   */
  private void configureNativeServer(
      Server server,
      GracefulHandler graceful,
      org.eclipse.jetty.server.Handler applicationHandler,
      ServerConnector connector) {
    final var installedHandler = Objects.requireNonNull(graceful.getHandler());
    for (final var configuration : List.copyOf(serverConfigurations)) {
      configuration.accept(server);
      if (closed) {
        throw new IllegalStateException("Shoostr was closed during Jetty configuration");
      }
    }

    serverConfigurations.clear();

    final var application = (ApplicationHandler) applicationHandler;
    application.validateApplicationWiring();
    if (application.applicationSessions != null) {
      Objects.requireNonNull(sessionConfiguration).accept(application.applicationSessions);
      sessionConfiguration = null;
      if (closed) {
        throw new IllegalStateException("Shoostr was closed during session configuration");
      }
    }

    ((ApplicationHandler) applicationHandler).validateSessions(false);

    if (!server.isStopped()
        || server.getStopAtShutdown()
        || !graceful.equals(server.getDescendant(GracefulHandler.class))
        || !installedHandler.equals(graceful.getHandler())
        || !List.of(server.getConnectors()).contains(connector)) {
      throw new IllegalStateException(
          "Jetty configuration must preserve Shoostr lifecycle, handler and default connector");
    }
  }

  /**
   * Returns the bound port, including an ephemeral port selected by the OS.
   *
   * @return listening port
   * @throws IllegalStateException if the application is not running
   */
  public int port() {
    lock.lock();

    try {
      if (closed || connector == null || server == null || !server.isStarted()) {
        throw new IllegalStateException("Shoostr is not running");
      }

      return connector.getLocalPort();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Signals installed extensions before draining and stopping Jetty using its configured native
   * timeouts, then interrupts remaining framework-created virtual tasks and removes the shutdown
   * hook. Does not wait indefinitely for application code that ignores interruption. Repeated calls
   * are harmless, including a call before startup. Caller-owned endpoint executors are never closed
   * or interrupted. Unstarted selected requests are canceled after draining; running handlers may
   * finish and release their resources after this method returns. The caller must coordinate their
   * completion before closing supplied dependencies. Final extension resource cleanup follows
   * native drain; ordinary signaling failures are collected without skipping subsequent shutdown or
   * cleanup.
   *
   * <p>Closure first waits for any registration callback on another thread to finish, then ends
   * registration before acquiring the application lock for shutdown. This ordering permits an
   * active registration callback to finish extension setup. Reentrant closure from a registration
   * callback remains supported.
   *
   * <p>Application beforeClose callbacks run in written order after closure guards are established
   * and before framework resource disposal. Application afterClose callbacks run in reverse order
   * after extension cleanup. Both run synchronously while shutdown holds the application lock; do
   * not wait on another thread that needs an application operation that acquires this lock. Runtime
   * callback failures join the collected IOException without skipping remaining callbacks. An Error
   * stops its callback list, but framework cleanup and the separate afterClose phase still run. The
   * first Error is rethrown after cleanup; other failures remain suppressed. During provider
   * installation, an Error takes precedence over an ordinary installation failure. Reentrant
   * closure during provider setup defers final callbacks until that setup unwinds and completes
   * provider cleanup.
   *
   * @throws IOException if resources cannot be closed without an Error
   * @throws Error if a shutdown callback or cleanup fails fatally
   */
  public void close() throws IOException {
    routes.endRegistration();
    closeApplication();
  }

  /**
   * Completes shutdown under the application lock after route registration has ended.
   *
   * @throws IOException if resources cannot be closed without an Error
   * @throws Error if a shutdown callback or cleanup fails fatally
   */
  private void closeApplication() throws IOException {
    lock.lock();

    try {
      if (closed) {
        return;
      }

      closed = true;
      stoppingMatches = true;
      Throwable failure = null;

      try {
        failure =
            runCloseCallbacks(beforeCloseCallbacks, null, "Could not run beforeClose callback");
      } finally {
        try {
          failure = closeResourcesAfterCallbacks(failure);
        } finally {
          if (!installing) {
            failure =
                runCloseCallbacks(
                    afterCloseCallbacks.reversed(), failure, "Could not run afterClose callback");
          }
        }
      }

      if (failure instanceof Error fatal) {
        throw fatal;
      }

      if (failure instanceof IOException ordinary) {
        throw ordinary;
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Closes framework resources while preserving an earlier callback Error as the primary failure.
   *
   * @param failure earlier callback failure, or null
   * @return accumulated shutdown failure, or null
   */
  @SuppressWarnings("java:S1181") // Retain fatal failures while completing the shutdown phases.
  private @Nullable Throwable closeResourcesAfterCallbacks(@Nullable Throwable failure) {
    try {
      final var cleanup = closeResources(failure instanceof IOException ordinary ? ordinary : null);
      if (failure instanceof Error) {
        return cleanup == null ? failure : mergeCloseFailure(failure, cleanup);
      }

      return cleanup;
    } catch (Error cleanup) {
      // closeResources already retains its ordinary aggregate, including an incoming IOException.
      return mergeCloseFailure(failure, cleanup);
    }
  }

  /**
   * Disposes framework-owned resources while retaining ordinary failures before an Error.
   *
   * @param failure earlier ordinary callback failures, or null
   * @return accumulated ordinary failure, or null
   * @throws Error if resource disposal fails fatally, with earlier ordinary failures suppressed
   */
  @SuppressWarnings("java:S1181") // Preserve earlier ordinary failures when disposal throws Error.
  private @Nullable IOException closeResources(@Nullable IOException failure) {
    Error fatal = null;

    try {
      exceptionHandlers.clear();
      statusHandlers.clear();
      requestHeaderHandlers.clear();
      routeMatchedHandlers.clear();
      beforeHandlers.clear();
      afterRouteHandlers.clear();
      beforeFlushHandlers.clear();
      afterFlushHandlers.clear();
      afterHandlers.clear();
      observationFactories.clear();

      try {
        failure = closeRouteResources(failure);
      } finally {
        serverConfigurations.clear();
        httpConfigurations.clear();
        threadPoolFactory = null;
        tlsConfiguration = null;
        sessionConfiguration = null;
      }

      failure = signalManagedWebSocketsBeforeStop(failure);

      failure = signalExtensionsBeforeStop(failure);

    } catch (Error signallingFailure) {
      fatal = retainCloseFailure(signallingFailure, failure);
      failure = null;
    } finally {
      try {
        stopServer();
      } catch (Exception stopFailure) {
        if (stopFailure instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }

        failure = appendCloseFailure(failure, "Could not stop HTTP server", stopFailure);
      } catch (Error stopFailure) {
        final var stopCause = retainCloseFailure(stopFailure, failure);
        failure = null;

        fatal = (Error) mergeCloseFailure(fatal, stopCause);
      } finally {
        try {
          failure = finishManagedWebSocketDispatch(failure);
          failure = closeStaticResources(failure);

          final var cancellation = stopExecutorAndCancelMatches(failure);
          if (cancellation instanceof Error cancellationFailure) {
            fatal = (Error) mergeCloseFailure(fatal, cancellationFailure);
            failure = null;
          } else {
            failure = (IOException) cancellation;
          }

          removeShutdownHook();
          failure = closeExtensions(failure);
        } catch (Error cleanupFailure) {
          final var cleanupCause = retainCloseFailure(cleanupFailure, failure);
          failure = null;

          fatal = (Error) mergeCloseFailure(fatal, cleanupCause);
        }
      }
    }

    if (fatal != null) {
      throw retainCloseFailure(fatal, failure);
    }

    return failure;
  }

  /**
   * Releases pending route resources without skipping subsequent shutdown phases on failure.
   *
   * @param failure previously collected shutdown failure, or null
   * @return aggregated failure, or null if shutdown has not failed
   */
  private @Nullable IOException closeRouteResources(@Nullable IOException failure) {
    try {
      routes.disposeRegistration();

      return failure;
    } catch (RuntimeException closeFailure) {
      return appendCloseFailure(failure, "Could not close route resources", closeFailure);
    }
  }

  /**
   * Stops managed WebSocket work without skipping subsequent shutdown on signalling failure.
   *
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  private @Nullable IOException signalManagedWebSocketsBeforeStop(@Nullable IOException failure) {
    if (managedWebSockets != null) {
      try {
        managedWebSockets.stop();
      } catch (IOException | RuntimeException stopFailure) {
        return appendCloseFailure(failure, "Could not signal managed WebSockets", stopFailure);
      }
    }

    return failure;
  }

  /**
   * Signals extensions in reverse ownership order without skipping subsequent shutdown on failure.
   *
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  @SuppressWarnings("java:S1181") // Retain ordinary failures before propagating Error.
  private @Nullable IOException signalExtensionsBeforeStop(@Nullable IOException failure) {
    try {
      for (var index = extensions.size() - 1; index >= 0; index--) {
        failure = signalExtensionBeforeStop(extensions.get(index), failure);
      }
      return failure;
    } catch (Error fatal) {
      throw retainCloseFailure(fatal, failure);
    }
  }

  /**
   * Stops the native server when startup acquired one.
   *
   * @throws Exception if native shutdown fails
   */
  private void stopServer() throws Exception {
    if (server != null) {
      server.stop();
    }
  }

  /**
   * Permanently closes managed dispatch after native stop, including failed shutdown.
   *
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  private @Nullable IOException finishManagedWebSocketDispatch(@Nullable IOException failure) {
    if (managedWebSockets != null) {
      try {
        managedWebSockets.finishStop();
      } catch (IOException | RuntimeException stopFailure) {
        return appendCloseFailure(
            failure, "Could not finish managed WebSocket dispatch", stopFailure);
      }
    }

    return failure;
  }

  /**
   * Closes static resources without preventing later shutdown cleanup.
   *
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  private @Nullable IOException closeStaticResources(@Nullable IOException failure) {
    if (router != null) {
      try {
        router.close();
      } catch (RuntimeException closeFailure) {
        failure = appendCloseFailure(failure, "Could not close static resources", closeFailure);
      } finally {
        router = null;
      }
    }

    return failure;
  }

  /**
   * Cancels pending exchanges even when a supplied pool fails during executor detachment.
   *
   * @param failure earlier shutdown failure, or null
   * @return accumulated failure with the first fatal error taking precedence, or null
   */
  @SuppressWarnings("java:S1181") // Keep cancellation and later cleanup reachable on fatal errors.
  private @Nullable Throwable stopExecutorAndCancelMatches(@Nullable IOException failure) {
    try {
      failure = closeOwnedVirtualThreads(failure);
    } catch (Error executorFailure) {
      final var fatal = retainCloseFailure(executorFailure, failure);
      final var cancellation = cancelPendingMatches(null);
      return cancellation == null ? fatal : mergeCloseFailure(fatal, cancellation);
    }

    return cancelPendingMatches(failure);
  }

  /**
   * Detaches and interrupts the owned executor while leaving borrowed executors untouched.
   *
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  private @Nullable IOException closeOwnedVirtualThreads(@Nullable IOException failure) {
    final var owned = ownedVirtualThreads;
    if (owned != null) {
      try {
        if (server != null
            && server.getThreadPool() instanceof QueuedThreadPool pool
            && owned.equals(pool.getVirtualThreadsExecutor())) {
          // Let native late cleanup use Jetty's policy instead of a closed virtual delegate.
          pool.setVirtualThreadsExecutor(null);
        }
      } catch (RuntimeException executorFailure) {
        failure = appendCloseFailure(failure, "Could not detach HTTP executor", executorFailure);
      } finally {
        try {
          owned.shutdownNow();
        } catch (RuntimeException executorFailure) {
          failure = appendCloseFailure(failure, "Could not close HTTP executor", executorFailure);
        }
      }
    }

    return failure;
  }

  /**
   * Cancels unstarted exchanges independently of executor queue wrappers, leaving workers alone.
   *
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  @SuppressWarnings("java:S1181") // Even a failed snapshot must allow extension cleanup.
  private @Nullable Throwable cancelPendingMatches(@Nullable IOException failure) {
    Error first = null;

    try {
      for (final var task : pendingTasks()) {
        final var result = cancelPendingMatch(task, failure);
        if (result instanceof Error cancellation) {
          first = (Error) mergeCloseFailure(first, cancellation);
        } else {
          failure = (IOException) result;
        }
      }
    } catch (Error fatal) {
      return retainCloseFailure(fatal, failure);
    }

    return first == null ? failure : retainCloseFailure(first, failure);
  }

  /**
   * Collects pending work before cancellation. Taking each lock after stopping admission covers
   * insertions that already observed an open application. Only claimed tasks can disappear.
   *
   * @return detached tasks for cancellation outside the registry locks
   */
  private List<ApplicationHandler.MatchedTask> pendingTasks() {
    var tasks = new ArrayList<ApplicationHandler.MatchedTask>();
    for (var stripe : pendingMatches) {
      stripe.lock.lock();

      try {
        tasks.addAll(stripe.tasks);
      } finally {
        stripe.lock.unlock();
      }
    }
    return tasks;
  }

  /** One independently locked subset of the application's pending executor work. */
  private static final class PendingTasks {
    private final ReentrantLock lock;
    private final Set<ApplicationHandler.MatchedTask> tasks;

    /** Creates an empty identity set without per-entry nodes. */
    private PendingTasks() {
      this.lock = new ReentrantLock();
      this.tasks = Collections.newSetFromMap(new IdentityHashMap<>());
    }
  }

  /**
   * Releases the runtime's reference to this app after explicit cleanup. During JVM shutdown the
   * runtime rejects hook removal; the already-running hook will observe the closed app instead.
   */
  private void removeShutdownHook() {
    if (shutdownHook == null) {
      return;
    }

    try {
      Runtime.getRuntime().removeShutdownHook(shutdownHook);
    } catch (IllegalStateException ignoredFailure) {
      // Hooks cannot be removed once JVM shutdown has begun.
    } finally {
      shutdownHook = null;
    }
  }

  /**
   * Closes and releases owned extensions in reverse order without skipping ordinary failures.
   *
   * @param failure earlier shutdown failure, or null
   * @return accumulated shutdown failure, or null
   */
  @SuppressWarnings("java:S1181") // Preserve earlier extension failures before propagating Error.
  private @Nullable IOException closeExtensions(@Nullable IOException failure) {
    try {
      for (var index = extensions.size() - 1; index >= 0; index--) {
        failure = closeExtension(extensions.get(index), failure);
      }
      return failure;
    } catch (Error fatal) {
      throw retainCloseFailure(fatal, failure);
    } finally {
      extensions.clear();
    }
  }

  /** Runs idempotent cleanup from the JVM hook and logs failures that cannot reach a caller. */
  private void shutdown() {
    try {
      close();
    } catch (IOException failure) {
      System.getLogger(Shoostr.class.getName())
          .log(System.Logger.Level.ERROR, "Shoostr shutdown failed", failure);
    }
  }

  /** Carries a checked lifecycle callback failure through a Runnable flush boundary. */
  private static final class FlushFailure extends RuntimeException {
    /**
     * Creates a wrapper for one checked callback failure.
     *
     * @param cause original callback failure
     */
    private FlushFailure(Exception cause) {
      super(cause);
    }
  }

  /** Immutable registration snapshot published before the listener accepts requests. */
  private record DispatchConfiguration(
      RadixRoutes router,
      Map<Class<? extends Exception>, ExceptionHandler<Exception>> errors,
      Map<Integer, Handler> statuses,
      List<Handler> gates,
      List<Handler> headerHooks,
      List<Handler> matchedHooks,
      List<Handler> postRouteHooks,
      List<Handler> beforeFlushHooks,
      List<Handler> afterFlushHooks,
      List<Consumer<RequestOutcome>> observers,
      List<Function<Request, RequestObservation>> instrumentation,
      boolean localObservers) {
    /**
     * Copies registrations so clearing the mutable builders cannot affect live requests.
     *
     * @param router compiled route lookup
     * @param errors application exception handlers
     * @param statuses generated-status handlers
     * @param gates route admission gates
     * @param headerHooks request-header callbacks
     * @param matchedHooks route-match callbacks
     * @param postRouteHooks callbacks after a successful route
     * @param beforeFlushHooks callbacks before response submission
     * @param afterFlushHooks callbacks after response submission
     * @param observers terminal completion observers
     * @param instrumentation per-request observation factories
     * @param localObservers whether any route requires terminal completion
     */
    private DispatchConfiguration {
      Objects.requireNonNull(router);
      errors = Map.copyOf(errors);
      statuses = Map.copyOf(statuses);
      gates = List.copyOf(gates);
      headerHooks = List.copyOf(headerHooks);
      matchedHooks = List.copyOf(matchedHooks);
      postRouteHooks = List.copyOf(postRouteHooks);
      beforeFlushHooks = List.copyOf(beforeFlushHooks);
      afterFlushHooks = List.copyOf(afterFlushHooks);
      observers = List.copyOf(observers);
      instrumentation = List.copyOf(instrumentation);
    }

    /**
     * Freezes registrations before native startup and releases their mutable construction state.
     *
     * @param app application whose registrations have finished
     * @return immutable request-dispatch configuration
     */
    private static DispatchConfiguration capture(Shoostr app) {
      final var dispatch = captureExtendedDispatch(app);
      app.observationFactories.clear();
      app.afterHandlers.clear();
      app.beforeHandlers.clear();
      app.requestHeaderHandlers.clear();
      app.routeMatchedHandlers.clear();
      app.afterRouteHandlers.clear();
      app.beforeFlushHandlers.clear();
      app.afterFlushHandlers.clear();
      app.exceptionHandlers.clear();
      app.statusHandlers.clear();

      return dispatch;
    }

    /**
     * Snapshots the completed route registrations and their lifecycle callbacks.
     *
     * @param app application whose completed registrations are captured
     * @return immutable dispatch configuration
     */
    private static DispatchConfiguration captureExtendedDispatch(Shoostr app) {
      return new DispatchConfiguration(
          Objects.requireNonNull(app.router),
          app.exceptionHandlers,
          app.statusHandlers,
          app.beforeHandlers,
          app.requestHeaderHandlers,
          app.routeMatchedHandlers,
          app.afterRouteHandlers,
          app.beforeFlushHandlers,
          app.afterFlushHandlers,
          app.afterHandlers,
          app.observationFactories,
          app.routes.localObservers());
    }
  }

  /**
   * Coordinates application finalization with transport termination without retaining live input.
   */
  private static final class Completion implements Consumer<@Nullable Throwable> {
    private static final RequestObservation[] NO_SCOPES = new RequestObservation[0];
    private static final int APPLICATION = 1;
    private static final int TRANSPORT = 2;
    private static final VarHandle ARRIVALS_HANDLE;
    private static final VarHandle TRANSPORT_FAILURE;

    static {
      try {
        final var lookup = MethodHandles.lookup();
        ARRIVALS_HANDLE = lookup.findVarHandle(Completion.class, "arrivals", int.class);
        TRANSPORT_FAILURE =
            lookup.findVarHandle(Completion.class, "transportFailure", Throwable.class);
      } catch (ReflectiveOperationException failure) {
        throw new ExceptionInInitializerError(failure);
      }
    }

    private final String method;
    private final long started;
    private final List<Consumer<RequestOutcome>> observers;
    private final @Nullable RequestObservation[] scopes;

    private List<Consumer<RequestOutcome>> localObservers;
    private @Nullable List<AutoCloseable> attachedScopes;
    private boolean scopesClosed;
    private @Nullable String routePattern;
    private int status;

    @SuppressWarnings("java:S3077") // Publish the failure reference without mutating its contents.
    private volatile @Nullable Throwable transportFailure;

    private @Nullable Throwable applicationFailure;

    @SuppressWarnings("java:S1068") // ARRIVALS_HANDLE atomically sets and reads these bits.
    private int arrivals;

    /**
     * Starts timing only when completion observers are configured.
     *
     * @param method wire method
     * @param observers immutable registration snapshot
     * @param scopeCapacity maximum scopes across admission and the selected route
     */
    private Completion(String method, List<Consumer<RequestOutcome>> observers, int scopeCapacity) {
      this.method = method;
      this.observers = observers;
      this.localObservers = List.of();
      this.scopes = scopeCapacity == 0 ? NO_SCOPES : new RequestObservation[scopeCapacity];
      this.started = System.nanoTime();
    }

    /**
     * Creates scopes before their app-wide or matched phase; a faulty observer cannot reject
     * traffic.
     *
     * @param request invocation input, not retained
     * @param factories instrumentation snapshot
     * @param offset first slot reserved for this phase
     */
    private void begin(
        Request request, List<Function<Request, RequestObservation>> factories, int offset) {
      for (var index = 0; index < factories.size(); index++) {
        final RequestObservation scope;

        try {
          scope = Objects.requireNonNull(factories.get(index).apply(request));
        } catch (RuntimeException failure) {
          System.getLogger(Shoostr.class.getName())
              .log(System.Logger.Level.ERROR, "Request instrumentation failed", failure);
          continue;
        }

        scopes[offset + index] = scope;
      }
    }

    /** Closes context scopes on the invocation thread in reverse nesting order. */
    private void closeScopes() {
      if (attachedScopes != null) {
        for (var index = attachedScopes.size() - 1; index >= 0; index--) {
          closeScope(attachedScopes.get(index));
        }
        attachedScopes = null;
      }

      if (!scopesClosed) {
        scopesClosed = true;
        for (var index = scopes.length - 1; index >= 0; index--) {
          final var scope = scopes[index];
          if (scope != null) {
            closeScope(scope);
          }
        }
      }
    }

    /** Attaches explicitly retained context only after admission scope restoration. */
    private void attachScopes() {
      for (final var scope : scopes) {
        if (scope == null) {
          continue;
        }

        if (attachedScopes == null) {
          attachedScopes = new ArrayList<>(scopes.length);
        }

        try {
          attachedScopes.add(Objects.requireNonNull(scope.attach()));
        } catch (RuntimeException failure) {
          System.getLogger(Shoostr.class.getName())
              .log(System.Logger.Level.ERROR, "Request instrumentation attachment failed", failure);
        }
      }
    }

    /**
     * Restores context in reverse nesting order without suppressing later normal cleanup.
     *
     * @param scope context belonging to the calling thread
     */
    private static void closeScope(AutoCloseable scope) {
      try {
        scope.close();
      } catch (Exception failure) {
        if (failure instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }

        System.getLogger(Shoostr.class.getName())
            .log(
                System.Logger.Level.ERROR, "Request instrumentation scope cleanup failed", failure);
      }
    }

    /**
     * Records application cleanup before allowing a terminal notification.
     *
     * <p>ReferenceEquality is suppressed because an exception cannot suppress itself.
     *
     * @param routePattern selected named template, or null for unmatched requests
     * @param failure initiating processing failure, or null
     */
    @SuppressWarnings("ReferenceEquality")
    private void finish(@Nullable String routePattern, @Nullable Throwable failure) {
      this.routePattern = routePattern;
      if (applicationFailure == null) {
        applicationFailure = failure;
      } else if (failure != null && failure != applicationFailure) {
        applicationFailure.addSuppressed(failure);
      }

      arrive(APPLICATION);
    }

    /**
     * Records a listener-factory failure handled inside Jetty's synchronous creator callback.
     *
     * @param failure initiating factory exception
     */
    private void recordApplicationFailure(Throwable failure) {
      applicationFailure = failure;
    }

    /**
     * Captures transport values while the server's response remains valid.
     *
     * @param status committed final status, or zero
     * @param failure terminal transport outcome, including application-triggered aborts
     */
    private void complete(int status, @Nullable Throwable failure) {
      this.status = status;
      if (failure != null) {
        transportFailure = failure;
      }

      arrive(TRANSPORT);
    }

    /**
     * Retains an asynchronous response failure until the transport reports terminal completion.
     *
     * @param failure response callback failure, or null on success
     */
    @Override
    public void accept(@Nullable Throwable failure) {
      if (failure != null) {
        TRANSPORT_FAILURE.compareAndSet(this, null, failure);
      }
    }

    /**
     * Publishes each owner's fields. Only the arrival that sees the opposite bit alone can read
     * both results and notify observers.
     *
     * @param side application finalization or transport termination
     */
    private void arrive(int side) {
      final var previous = (int) ARRIVALS_HANDLE.getAndBitwiseOr(this, side);
      if (previous == ((APPLICATION | TRANSPORT) ^ side)) {
        notifyObservers(
            new RequestOutcome(
                method,
                routePattern,
                status,
                System.nanoTime() - started,
                applicationFailure,
                transportFailure));
      }
    }

    /**
     * Dispatches the detached snapshot in registration order.
     *
     * @param outcome terminal snapshot
     */
    private void notifyObservers(RequestOutcome outcome) {
      for (final var scope : scopes) {
        if (scope == null) {
          continue;
        }

        try {
          scope.complete(outcome);
        } catch (RuntimeException failure) {
          System.getLogger(Shoostr.class.getName())
              .log(System.Logger.Level.ERROR, "Request instrumentation completion failed", failure);
        }
      }

      notifyTerminal(localObservers, outcome);
      notifyTerminal(observers, outcome);
    }

    /**
     * Isolates terminal observer failures and preserves local-before-app order.
     *
     * @param callbacks terminal callbacks
     * @param outcome immutable final outcome
     */
    private void notifyTerminal(List<Consumer<RequestOutcome>> callbacks, RequestOutcome outcome) {
      for (var index = 0; index < callbacks.size(); index++) {
        try {
          callbacks.get(index).accept(outcome);
        } catch (RuntimeException failure) {
          System.getLogger(Shoostr.class.getName())
              .log(System.Logger.Level.ERROR, "Request completion observer failed", failure);
        }
      }
    }
  }

  /** Request dispatcher with one immutable startup snapshot and no registration locks. */
  private final class ApplicationHandler extends Wrapper {
    // A sibling's observation still participates in native drain and callback failure handling.
    @SuppressWarnings("UnnecessaryLambda") // One consumer for both Jetty registrations.
    private static final Consumer<@Nullable Throwable> IGNORE_COMPLETION = ignored -> {};

    private static final String SELECTION = ApplicationHandler.class.getName() + ".selection";

    private final DispatchConfiguration dispatch;
    private final @Nullable TrustedProxy proxy;
    private final @Nullable RadixRoutes websocketRoutes;
    private final @Nullable CompressionHandler compressionHandler;
    private final @Nullable WebSocketRuntime websocketRuntime;
    private final boolean interceptPreflights;
    private final long earlyReplyNanos;
    private final boolean allowSchemeMismatch;
    private final org.eclipse.jetty.server.Handler sessionContinuation;
    private final @Nullable SessionHandler applicationSessions;

    /**
     * Retains the immutable registration snapshot and startup policies for all requests.
     *
     * @param dispatch immutable application registrations
     * @param proxy trusted proxy policy, or null
     * @param websocketRoutes compiled WebSocket routes, or null
     * @param compressionHandler native compression wrapper, or null
     * @param websocketRuntime app-owned message dispatch, or null without WebSocket routes
     */
    private ApplicationHandler(
        DispatchConfiguration dispatch,
        @Nullable TrustedProxy proxy,
        @Nullable RadixRoutes websocketRoutes,
        @Nullable CompressionHandler compressionHandler,
        @Nullable WebSocketRuntime websocketRuntime) {
      this.dispatch = Objects.requireNonNull(dispatch);
      this.proxy = proxy;
      this.websocketRoutes = websocketRoutes;
      this.compressionHandler = compressionHandler;
      this.websocketRuntime = websocketRuntime;
      this.interceptPreflights = extensions.stream().anyMatch(Cors.class::isInstance);
      // Saturates, because the longest accepted timeout exceeds the nanosecond range.
      this.earlyReplyNanos = TimeUnit.NANOSECONDS.convert(options.getEarlyReplyTimeout());
      this.allowSchemeMismatch = options.getAllowSchemeMismatch();

      this.sessionContinuation =
          new Abstract() {
            /** {@inheritDoc} */
            @Override
            public boolean handle(
                org.eclipse.jetty.server.Request input,
                org.eclipse.jetty.server.Response output,
                Callback completion) {
              return dispatch(input, output, completion, (Selection) input.getAttribute(SELECTION));
            }
          };
      if (sessionConfiguration == null) {
        this.applicationSessions = null;
        setHandler(sessionContinuation);
      } else {
        final var handler = new SessionHandler();
        handler.setMaxInactiveInterval(1800);
        handler.setHttpOnly(true);
        handler.setSameSite(HttpCookie.SameSite.LAX);
        handler.setSecureRequestOnly(true);
        handler.setUsingUriParameters(false);
        handler.setHandler(sessionContinuation);
        this.applicationSessions = handler;
        setHandler(handler);
      }
    }

    /**
     * Dispatches one request and completes it exactly once through the transport callback.
     * Uncommitted failures become safe error responses; committed or fatal failures abort.
     * Construction failures finalize observation bookkeeping before native Jetty renders the error.
     *
     * @param rawRequest transport-owned input
     * @param rawResponse transport-owned output
     * @param callback completion notification, also used by asynchronous finite writes
     * @return false for pathless requests previously declined by the WebSocket context, true for a
     *     redirect or a request dispatched to the application
     */
    @Override
    @SuppressWarnings("java:S1181") // Every accepted exchange must finalize every throwable.
    public boolean handle(
        org.eclipse.jetty.server.Request rawRequest,
        org.eclipse.jetty.server.Response rawResponse,
        Callback callback) {
      // Must precede session handling, whose release would otherwise wait for a lingering client.
      LingeringClose.register(rawRequest, earlyReplyNanos);
      closeAfterHttp10TransferEncoding(rawRequest);

      if (websocketRoutes != null) {
        final var path = rawRequest.getHttpURI().getCanonicalPath();
        if (path == null) {
          return false;
        }

        if (path.isEmpty() && rawRequest.getContext().getContextPath() == null) {
          redirectEmptyPath(rawRequest.getHttpURI(), rawResponse, callback);
          return true;
        }
      }

      final var preflight = isCorsPreflight(rawRequest);
      final var targetMethod =
          preflight
              ? rawRequest.getHeaders().get(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD.value())
              : rawRequest.getMethod();
      final var endpoint = matchEndpoint(rawRequest, targetMethod, !preflight);
      final var behavior = endpoint == null ? null : endpoint.behavior();
      final var cors =
          endpoint != null && endpoint.websocketFactory() == null && behavior != null
              ? behavior.cors()
              : null;
      final var selection = new Selection(endpoint, preflight, cors);

      if (!preflight && applicationSessions != null) {
        // Only Jetty's session continuation needs to recover the selection from the request.
        rawRequest.setAttribute(SELECTION, selection);

        try {
          return applicationSessions.handle(rawRequest, rawResponse, callback);
        } catch (Exception failure) {
          callback.failed(failure);

          return true;
        }
      }

      return dispatch(rawRequest, rawResponse, callback, selection);
    }

    /**
     * Ends an HTTP/1.0 connection whose request framing RFC 9112 section 6.1 calls faulty.
     *
     * @param rawRequest transport-owned input
     */
    private static void closeAfterHttp10TransferEncoding(
        org.eclipse.jetty.server.Request rawRequest) {
      if (rawRequest.getConnectionMetaData().getHttpVersion() == HttpVersion.HTTP_1_0
          && rawRequest.getHeaders().contains(HttpHeader.TRANSFER_ENCODING)) {
        Request.closeAfterResponse(rawRequest);
      }
    }

    /**
     * Preserves Jetty's root context redirect before dispatch. The general redirect helper would
     * rewrite the location.
     *
     * @param uri request target with an empty canonical path
     * @param response transport-owned output
     * @param callback completion notification
     */
    private static void redirectEmptyPath(
        HttpURI uri, org.eclipse.jetty.server.Response response, Callback callback) {
      var location = "//";
      if (uri.getParam() != null) {
        location += ";" + uri.getParam();
      }

      if (uri.getQuery() != null) {
        location += "?" + uri.getQuery();
      }

      response.setStatus(HttpStatusCodes.MOVED_PERMANENTLY.value());
      response.getHeaders().add(HttpHeader.LOCATION, location);
      callback.succeeded();
    }

    /**
     * Recognizes an OPTIONS request carrying CORS preflight metadata.
     *
     * @param rawRequest native HTTP request
     * @return whether CORS preflight dispatch applies
     */
    private boolean isCorsPreflight(org.eclipse.jetty.server.Request rawRequest) {
      return interceptPreflights
          && HttpMethods.OPTIONS.value().equals(rawRequest.getMethod())
          && rawRequest.getHeaders().contains(HttpHeaders.ORIGIN.value())
          && rawRequest.getHeaders().contains(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD.value());
    }

    /**
     * Dispatches the selected native request without reconstructing its session wrapper.
     *
     * @param rawRequest selected wrapped input
     * @param rawResponse same native output
     * @param callback same completion owner
     * @param selection endpoint and CORS policy selected before session handling
     * @return whether this dispatcher owns the exchange
     */
    @SuppressWarnings({"java:S1181", "java:S3516"})
    private boolean dispatch(
        org.eclipse.jetty.server.Request rawRequest,
        org.eclipse.jetty.server.Response rawResponse,
        Callback callback,
        Selection selection) {
      final var observation = createCompletion(rawRequest, selection.endpoint());
      final var responseCallback = responseCallback(callback, observation);
      final var request = createRequest(rawRequest, rawResponse, responseCallback, observation);

      final var response = request.response();
      if (compressionHandler != null) {
        response.compression(compressionHandler);
        configureEncoding(response, rawRequest);
      }

      configureFlushHooks(request, response, null);
      Throwable terminalFailure = null;
      Throwable applicationFailure = null;
      var delegated = false;

      try {
        delegated =
            processRequest(
                rawRequest,
                rawResponse,
                responseCallback,
                request,
                response,
                observation,
                selection);
      } catch (Throwable failure) {
        applicationFailure = flushFailure(failure);
        terminalFailure = recoverFailure(applicationFailure, request, response, observation);
      } finally {
        if (!delegated) {
          finishRequest(
              request, response, observation, callback, applicationFailure, terminalFailure);
        }
      }

      return true;
    }

    /**
     * Coordinates application or route observation. With observation configured anywhere, a
     * WebSocket selection also needs this coordinator to combine factory and flush failures.
     *
     * @param rawRequest transport request whose method is captured when observation is enabled
     * @param endpoint selected route, or null on a miss
     * @return coordinator, or null when neither purpose requires coordination
     */
    private @Nullable Completion createCompletion(
        org.eclipse.jetty.server.Request rawRequest, RadixRoutes.@Nullable Endpoint endpoint) {
      final var local = endpoint == null ? null : endpoint.behavior();
      if (dispatch.observers().isEmpty() && dispatch.instrumentation().isEmpty()) {
        if (!dispatch.localObservers() || endpoint == null) {
          return null;
        }

        // WebSocket factory and flush failures are combined by the coordinator.
        if (endpoint.websocketFactory() == null
            && (local == null
                || (local.observers().isEmpty() && local.instrumentation().isEmpty()))) {
          return null;
        }
      }

      final var scopeCapacity =
          dispatch.instrumentation().size() + (local == null ? 0 : local.instrumentation().size());
      return new Completion(rawRequest.getMethod(), dispatch.observers(), scopeCapacity);
    }

    /**
     * Preserves Jetty callback forwarding even when no selected observer needs the failure.
     *
     * @param callback original transport callback
     * @param observation coordinator for the selected request, if any
     * @return callback for response writes
     */
    private Callback responseCallback(Callback callback, @Nullable Completion observation) {
      if (observation != null) {
        return Callback.from(callback, observation);
      }

      return dispatch.localObservers() ? Callback.from(callback, IGNORE_COMPLETION) : callback;
    }

    /**
     * Rejects native callbacks that detach or replace the owned application dispatcher.
     *
     * @throws IllegalStateException if native configuration changes the owned handler chain
     */
    private void validateApplicationWiring() {
      final var owner = Objects.requireNonNull(server);
      if (owner.getDescendant(ApplicationHandler.class) != this
          || !owner.equals(getServer())
          || !(applicationSessions == null ? sessionContinuation : applicationSessions)
              .equals(getHandler())) {
        throw new IllegalStateException(
            "Native configuration must preserve the application handler chain");
      }
    }

    /**
     * Checks the owned native handler lifecycle and shared server session identifier manager.
     *
     * <p>ReferenceEquality is suppressed because the shared session manager must be the same
     * instance.
     *
     * @param started whether native managers have completed startup
     * @throws IllegalStateException if native configuration changes owned wiring or lifecycle
     */
    @SuppressWarnings("ReferenceEquality")
    private void validateSessions(boolean started) {
      validateApplicationWiring();
      if (applicationSessions != null) {
        if (!Objects.requireNonNull(server).equals(applicationSessions.getServer())
            || !sessionContinuation.equals(applicationSessions.getHandler())
            || (started ? !applicationSessions.isStarted() : !applicationSessions.isStopped())) {
          throw new IllegalStateException(
              "Session configuration must preserve owned native wiring");
        }

        final var ids = server.getBean(SessionIdManager.class);
        if (started && (ids == null || applicationSessions.getSessionIdManager() != ids)) {
          throw new IllegalStateException("Sessions must use the server's native SessionIdManager");
        }
      }
    }

    /**
     * Captures only configured flush work, including app hooks before route selection.
     *
     * @param request live request
     * @param response paired response
     * @param local matched endpoint behavior, or null before matching
     */
    private void configureFlushHooks(
        Request request, Response response, @Nullable EndpointBehavior local) {
      response.flushHooks(
          flushHook(
              local == null ? List.of() : local.beforeFlush(),
              dispatch.beforeFlushHooks(),
              request,
              response),
          flushHook(
              local == null ? List.of() : local.afterFlush(),
              dispatch.afterFlushHooks(),
              request,
              response));
    }

    /**
     * Combines local and application flush work without allocating for an empty phase.
     *
     * @param local endpoint callbacks
     * @param application application callbacks
     * @param request live request
     * @param response paired response
     * @return ordered callback, or null when neither scope has work
     */
    private @Nullable Runnable flushHook(
        List<Handler> local, List<Handler> application, Request request, Response response) {
      if (local.isEmpty() && application.isEmpty()) {
        return null;
      }

      return () -> {
        flush(local, request, response);
        flush(application, request, response);
      };
    }

    /**
     * Constructs the request, finalizing observation when construction itself fails.
     *
     * @param rawRequest transport-owned input
     * @param rawResponse transport-owned output
     * @param callback response completion notification
     * @param observation optional terminal observation
     * @return initialized framework request
     */
    @SuppressWarnings(
        "java:S1181") // Construction failures must finalize observation even on Error.
    private Request createRequest(
        org.eclipse.jetty.server.Request rawRequest,
        org.eclipse.jetty.server.Response rawResponse,
        Callback callback,
        @Nullable Completion observation) {
      if (observation == null) {
        return Request.create(
            rawRequest,
            rawResponse,
            options,
            callback,
            codec,
            dispatch.localObservers() ? IGNORE_COMPLETION : null);
      }

      try {
        return Request.create(
            rawRequest,
            rawResponse,
            options,
            callback,
            codec,
            failure ->
                observation.complete(
                    rawResponse.isCommitted() ? rawResponse.getStatus() : 0, failure));
      } catch (RuntimeException | Error failure) {
        observation.finish(null, failure);

        throw failure;
      }
    }

    /**
     * Attempts a safe error response or returns the cause that must abort committed output.
     *
     * <p>ReferenceEquality is suppressed because an exception cannot suppress itself.
     *
     * @param failure unwrapped application or transport failure
     * @param request live request
     * @param response live response
     * @param observation optional terminal observation
     * @return terminal abort cause, or null when error rendering completed
     */
    @SuppressWarnings("ReferenceEquality")
    private @Nullable Throwable recoverFailure(
        Throwable failure, Request request, Response response, @Nullable Completion observation) {
      response.disableFlushHooksAfterBeforeFailure();
      if (failure instanceof Error || response.committed()) {
        if (!(failure instanceof HttpException) && !response.causedByLostClient(failure)) {
          logFailure(UNHANDLED_FAILURE, failure, request);
        }

        response.fail();

        return failure;
      }

      final var retainFailures = observation != null || dispatch.localObservers();

      try {
        renderFailure(dispatch.errors(), failure, request, response, retainFailures);

        return null;
      } catch (Throwable writeFailure) {
        if (retainFailures && writeFailure != failure) {
          failure.addSuppressed(writeFailure);
        }

        response.fail();

        return writeFailure;
      }
    }

    /**
     * Releases request-scoped resources and reports final application and transport outcomes.
     *
     * <p>ReferenceEquality is suppressed because an exception cannot suppress itself.
     *
     * @param request live request
     * @param response live response
     * @param observation optional terminal observation
     * @param callback original Jetty callback
     * @param applicationFailure initiating application failure, or null
     * @param terminalFailure transport abort cause, or null
     */
    // Return request storage even on Error and avoid suppressing a failure onto itself.
    @SuppressWarnings({"ReferenceEquality", "java:S1181"})
    private void finishRequest(
        Request request,
        Response response,
        @Nullable Completion observation,
        Callback callback,
        @Nullable Throwable applicationFailure,
        @Nullable Throwable terminalFailure) {
      final @Nullable String routePattern;

      try {
        response.discardBody();
        final var postFlushFailure = response.afterFlushFailure();
        if (postFlushFailure != null) {
          final var originalPostFlushFailure = flushFailure(postFlushFailure);
          if (applicationFailure != originalPostFlushFailure) {
            logFailure("After-flush callback failed", originalPostFlushFailure, request);
          }

          if (applicationFailure == null) {
            applicationFailure = originalPostFlushFailure;
          } else if (applicationFailure != originalPostFlushFailure) {
            applicationFailure.addSuppressed(originalPostFlushFailure);
          }
        }

        routePattern = observation == null ? null : request.routePattern().orElse(null);
        if (observation != null) {
          observation.closeScopes();
        }
      } catch (RuntimeException | Error failure) {
        request.finish(failure);
        throw failure;
      }

      try {
        request.finish();
      } finally {
        try {
          if (terminalFailure != null) {
            callback.failed(new AbortException(terminalFailure));
          }
        } finally {
          if (observation != null) {
            observation.finish(routePattern, applicationFailure);
          }
        }
      }
    }

    /**
     * Applies admission, routing and the selected endpoint before response completion.
     *
     * @param rawRequest transport-owned input
     * @param rawResponse transport-owned output
     * @param responseCallback terminal response callback
     * @param request live framework request
     * @param response live framework response
     * @param observation optional request observation
     * @param selection endpoint and CORS policy selected before session handling
     * @return whether a worker owns subsequent processing and finalization
     * @throws Exception if application callbacks or output fail
     */
    @SuppressWarnings("java:S112") // Handler callbacks may throw their own checked failures.
    private boolean processRequest(
        org.eclipse.jetty.server.Request rawRequest,
        org.eclipse.jetty.server.Response rawResponse,
        Callback responseCallback,
        Request request,
        Response response,
        @Nullable Completion observation,
        Selection selection)
        throws Exception {
      if (prepareRequest(rawRequest, request, response, observation, selection)) {
        response.preflight();
        response.complete();

        return false;
      }

      final var endpoint = selection.endpoint();
      if (endpoint != null && observation != null && endpoint.behavior() != null) {
        request.route(endpoint);
        observation.begin(
            request, endpoint.behavior().instrumentation(), dispatch.instrumentation().size());
      }

      if (endpoint == null) {
        handleUnmatched(request, response);
      } else if (endpoint.executor() != null) {
        submitMatched(endpoint, responseCallback, request, response, observation);

        return true;
      } else if (handleMatched(
          endpoint, rawRequest, rawResponse, responseCallback, request, response, observation)) {
        return false;
      }

      response.complete();

      return false;
    }

    /**
     * Applies observation, proxy, target and CORS admission before header hooks.
     *
     * @param rawRequest transport-owned input
     * @param request live request
     * @param response live response
     * @param observation optional terminal observation
     * @param selection endpoint and CORS policy selected before session handling
     * @return whether an admitted preflight should finish without route handling
     * @throws Exception if a header hook fails
     */
    @SuppressWarnings("java:S112") // Header hooks retain their checked exception contracts.
    private boolean prepareRequest(
        org.eclipse.jetty.server.Request rawRequest,
        Request request,
        Response response,
        @Nullable Completion observation,
        Selection selection)
        throws Exception {
      if (observation != null) {
        observation.begin(request, dispatch.instrumentation(), 0);
      }

      final var trusted = proxy != null && proxy.apply(request);
      if (!trusted && !allowSchemeMismatch) {
        refuseUnsecuredTarget(rawRequest, request);
      }

      final var endpoint = selection.endpoint();
      final var cors = selection.cors();
      var preflight = false;
      HttpException corsFailure = null;

      try {
        if (selection.preflight() && cors == null) {
          response.corsHeaders(Cors.OPTIONS_VARIATION);
          Cors.validatePreflight(request);
          if (endpoint != null) {
            throw new ForbiddenException();
          }
        }

        if (cors != null) {
          preflight = Cors.prepare(cors, request, response);
        }
      } catch (HttpException failure) {
        corsFailure = failure;
      }

      response.gating(selection.preflight() || corsFailure != null);

      try {
        for (final var hook : dispatch.headerHooks()) {
          hook.handle(request, response);
        }
      } finally {
        response.gating(false);
      }

      if (corsFailure != null) {
        throw corsFailure;
      }

      return preflight;
    }

    /**
     * Refuses a target that needs a secured connection but arrived over a plain one from an
     * untrusted peer (RFC 9110, section 7.4). Reads the scheme as received, because native
     * customizers can rewrite it from forwarding headers of any peer. Jetty's {@code
     * Request.isSecure()} is not used, because it derives from that scheme.
     *
     * @param rawRequest transport-owned input
     * @param request live request
     * @throws MisdirectedRequestException if the connection does not meet the target's requirements
     */
    private static void refuseUnsecuredTarget(
        org.eclipse.jetty.server.Request rawRequest, Request request) {
      final var target = org.eclipse.jetty.server.Request.unWrap(rawRequest).getHttpURI();
      if (HttpScheme.isSecure(target.getScheme()) && !request.isSecure()) {
        throw new MisdirectedRequestException();
      }
    }

    /**
     * Resolves upgrades, ordinary routes and static resources in precedence order.
     *
     * @param rawRequest transport request with upgrade headers or an extended CONNECT tunnel
     * @param methodName wire method or preflight target method
     * @param upgrades whether native upgrades may participate
     * @return matched endpoint, or null
     */
    private RadixRoutes.@Nullable Endpoint matchEndpoint(
        org.eclipse.jetty.server.Request rawRequest, String methodName, boolean upgrades) {
      final var method = HttpMethods.httpMethod(methodName).orElse(null);
      final var path = org.eclipse.jetty.server.Request.getPathInContext(rawRequest);
      RadixRoutes.Endpoint endpoint = null;
      if (upgrades && websocketRoutes != null) {
        final var version = rawRequest.getConnectionMetaData().getHttpVersion();
        final var tunnel = rawRequest.getTunnelSupport();
        final var extendedWebSocket =
            method == HttpMethods.CONNECT
                && version == HttpVersion.HTTP_2
                && tunnel != null
                && WEBSOCKET_PROTOCOL.equals(tunnel.getProtocol());
        // HTTP/1.0 requests must have their Upgrade field ignored.
        if (extendedWebSocket
            || (version == HttpVersion.HTTP_1_1
                && rawRequest.getHeaders().contains(HttpHeader.UPGRADE, WEBSOCKET_PROTOCOL))) {
          endpoint = websocketRoutes.match(path, extendedWebSocket ? HttpMethods.GET : method);
        }
      }

      if (endpoint == null) {
        endpoint = dispatch.router().match(path, method);
      }

      return endpoint == null ? dispatch.router().staticEndpoint(path, method) : endpoint;
    }

    /**
     * Produces the configured not-implemented, not-found or method-not-allowed response. A method
     * this server does not recognize is unavailable for every resource, so the path is irrelevant.
     *
     * @param request unmatched request
     * @param response live response
     * @throws Exception if a generated-status handler fails
     */
    @SuppressWarnings("java:S112") // Status handlers may throw their own checked failures.
    private void handleUnmatched(Request request, Response response) throws Exception {
      if (HttpMethods.httpMethod(request.method()).isEmpty()) {
        generated(
            dispatch.statuses(),
            HttpStatusCodes.NOT_IMPLEMENTED.value(),
            NOT_IMPLEMENTED,
            request,
            response);
        return;
      }

      final var methods = dispatch.router().allowedMethods(request.path());
      if (methods.isEmpty()) {
        generated(
            dispatch.statuses(), HttpStatusCodes.NOT_FOUND.value(), NOT_FOUND, request, response);
        return;
      }

      response.requiredAllow(allowHeader(methods));
      generated(
          dispatch.statuses(),
          HttpStatusCodes.METHOD_NOT_ALLOWED.value(),
          METHOD_NOT_ALLOWED,
          request,
          response);
    }

    /**
     * Formats the complete method union in declaration order.
     *
     * @param methods nonempty methods supplied by the router
     * @return the Allow field value
     */
    private static String allowHeader(Set<HttpMethods> methods) {
      final var iterator = methods.iterator();
      final var first = iterator.next().value();
      if (!iterator.hasNext()) {
        return first;
      }

      final var value = new StringBuilder(first);
      while (iterator.hasNext()) {
        value.append(", ").append(iterator.next().value());
      }

      return value.toString();
    }

    /**
     * Runs route hooks and the endpoint, then performs a requested WebSocket upgrade.
     *
     * @param endpoint selected endpoint
     * @param rawRequest transport request
     * @param rawResponse transport response
     * @param responseCallback terminal response callback
     * @param request live framework request
     * @param response live framework response
     * @param observation optional terminal observation
     * @return whether Jetty accepted the WebSocket upgrade
     * @throws ContentTooLargeException if the declared request body exceeds the configured limit
     * @throws Exception if a hook, handler or generated-status handler fails
     */
    @SuppressWarnings("java:S112") // Route callbacks may throw their own checked failures.
    private boolean handleMatched(
        RadixRoutes.Endpoint endpoint,
        org.eclipse.jetty.server.Request rawRequest,
        org.eclipse.jetty.server.Response rawResponse,
        Callback responseCallback,
        Request request,
        Response response,
        @Nullable Completion observation)
        throws Exception {
      request.route(endpoint);

      final var local = endpoint.behavior();
      runMatchedHooks(local, request, response, observation);

      if (rawRequest.getLength() > request.maxBodyBytes()) {
        throw new ContentTooLargeException();
      }

      runGates(local, request, response);
      if (!available(local, request, response)) {
        return false;
      }

      endpoint.handler().handle(request, response);
      if (local != null) {
        runRouteHooks(local.after(), request, response);
      }

      for (final var hook : dispatch.postRouteHooks()) {
        hook.handle(request, response);
      }

      if (endpoint.websocketFactory() == null) {
        return false;
      }

      final var container =
          Objects.requireNonNull(ServerWebSocketContainer.get(rawRequest.getContext()));
      if (upgradeWebSocket(
          container,
          endpoint,
          request,
          response,
          dispatch.errors(),
          observation,
          rawRequest,
          rawResponse,
          responseCallback,
          Objects.requireNonNull(websocketRuntime))) {
        return true;
      }

      // HTTP/2 forbids connection-specific fields.
      if (rawRequest.getConnectionMetaData().getHttpVersion() == HttpVersion.HTTP_1_1) {
        response.requiredUpgrade(WEBSOCKET_PROTOCOL);
      }

      response.setHeader(
          HttpHeader.SEC_WEBSOCKET_VERSION.asString(), WebSocketConstants.SPEC_VERSION_STRING);
      generated(
          dispatch.statuses(),
          HttpStatusCodes.UPGRADE_REQUIRED.value(),
          UPGRADE_REQUIRED,
          request,
          response);

      return false;
    }

    /**
     * Configures matched lifecycle state and runs local callbacks before application callbacks.
     *
     * @param local selected endpoint phases, or null
     * @param request matched request
     * @param response live response
     * @param observation optional terminal observation
     * @throws Exception if a matched callback fails
     */
    @SuppressWarnings("java:S112") // Matched callbacks may throw checked application failures.
    private void runMatchedHooks(
        @Nullable EndpointBehavior local,
        Request request,
        Response response,
        @Nullable Completion observation)
        throws Exception {
      if (local != null) {
        if (!local.beforeFlush().isEmpty() || !local.afterFlush().isEmpty()) {
          configureFlushHooks(request, response, local);
        }

        if (observation != null) {
          observation.localObservers = local.observers();
        }

        runRouteHooks(local.matched(), request, response);
      }

      for (final var hook : dispatch.matchedHooks()) {
        hook.handle(request, response);
      }
    }

    /**
     * Traverses a frozen hook list without allocating an iterator when route snapshots vary.
     *
     * @param hooks callbacks in registration order
     * @param request matched request
     * @param response live response
     * @throws Exception if a callback fails
     */
    @SuppressWarnings("java:S112") // Route callbacks may throw their own checked failures.
    private static void runRouteHooks(List<Handler> hooks, Request request, Response response)
        throws Exception {
      for (var index = 0; index < hooks.size(); index++) {
        hooks.get(index).handle(request, response);
      }
    }

    /**
     * Evaluates availability after admission and renders a non-cacheable 404 on the first
     * rejection.
     *
     * @param local selected endpoint phases, or null
     * @param request matched request
     * @param response live response
     * @return whether the endpoint is available
     * @throws Exception if a condition or generated-status handler fails
     */
    @SuppressWarnings(
        "java:S112") // Availability and generated-status callbacks may throw checked failures.
    private boolean available(@Nullable EndpointBehavior local, Request request, Response response)
        throws Exception {
      if (local != null) {
        for (final var condition : local.conditions()) {
          if (!condition.test(request)) {
            response.setHeader(HttpHeader.CACHE_CONTROL.asString(), "no-store");
            generated(
                dispatch.statuses(),
                HttpStatusCodes.NOT_FOUND.value(),
                NOT_FOUND,
                request,
                response);

            return false;
          }
        }
      }

      return true;
    }

    /**
     * Runs application admission gates while response output is disabled.
     *
     * @param local selected endpoint phases, or null
     * @param request matched request
     * @param response live response
     * @throws Exception if an admission gate fails
     */
    @SuppressWarnings("java:S112") // Admission gates may throw checked application failures.
    private void runGates(@Nullable EndpointBehavior local, Request request, Response response)
        throws Exception {
      if (dispatch.gates().isEmpty() && local == null) {
        return;
      }

      response.gating(true);

      try {
        if (local != null) {
          if (local.authentication() != null) {
            local.authentication().handle(request, response);
          }

          for (final var gate : local.before()) {
            gate.handle(request, response);
          }
        }

        for (final var gate : dispatch.gates()) {
          gate.handle(request, response);
        }
      } finally {
        response.gating(false);
      }
    }

    /**
     * Transfers matched ownership to a worker, reclaiming it for rejected-submission recovery.
     *
     * @param endpoint selected endpoint
     * @param responseCallback native completion
     * @param request live input
     * @param response live output
     * @param observation optional terminal observation
     * @throws RuntimeException if submission is rejected before another owner claims the request
     */
    @SuppressWarnings("java:S1181") // Submission errors must reclaim and finalize the exchange too.
    private void submitMatched(
        RadixRoutes.Endpoint endpoint,
        Callback responseCallback,
        Request request,
        Response response,
        @Nullable Completion observation) {
      request.route(endpoint);
      if (observation != null && endpoint.behavior() != null) {
        observation.localObservers = endpoint.behavior().observers();
      }

      if (observation != null) {
        observation.closeScopes();
      }

      request.releaseOwnership();
      final var task =
          new MatchedTask(this, endpoint, request, response, responseCallback, observation);
      final var accepted = admitTask(task);

      try {
        if (!accepted) {
          throw new RejectedExecutionException("Application stopped");
        }

        Objects.requireNonNull(endpoint.executor()).execute(task);
      } catch (RuntimeException | Error failure) {
        if (!task.claim(false)) {
          return;
        }

        task.discard(this);
        request.acquireOwnership();
        configureFlushHooks(request, response, endpoint.behavior());
        if (observation != null) {
          observation.attachScopes();
        }

        throw failure;
      }
    }

    /**
     * Registers selected work only while shutdown has not stopped matched admission.
     *
     * @param task ownership-released exchange awaiting executor submission
     * @return whether submission is still allowed
     */
    private boolean admitTask(MatchedTask task) {
      var stripe = stripeFor(task);
      stripe.lock.lock();

      try {
        return !stoppingMatches && stripe.tasks.add(task);
      } finally {
        stripe.lock.unlock();
      }
    }

    /**
     * Removes a finalized task without acquiring the application lock held during graceful
     * shutdown.
     *
     * @param task finalized matched exchange
     */
    private void forgetTask(MatchedTask task) {
      var stripe = stripeFor(task);

      // A callback capturing the stripe and task can survive escape analysis here.
      stripe.lock.lock();

      try {
        stripe.tasks.remove(task);
      } finally {
        stripe.lock.unlock();
      }
    }

    /**
     * Uses higher hash bits so tasks in one stripe can still spread across identity set buckets.
     *
     * @param task registered or retiring exchange
     * @return the same stripe throughout the lifetime of the task
     */
    private PendingTasks stripeFor(MatchedTask task) {
      return pendingMatches[(System.identityHashCode(task) >>> 16) & (pendingMatches.length - 1)];
    }

    /**
     * A cached pure lookup, kept separate from publicly matched route metadata.
     *
     * @param endpoint selected target, or null
     * @param preflight whether lookup used the CORS target method
     * @param cors selected endpoint permissions, or null
     */
    private record Selection(
        RadixRoutes.@Nullable Endpoint endpoint, boolean preflight, @Nullable CorsPolicy cors) {}

    /** One selected exchange; canceled queue tombstones retain no app or request references. */
    private static final class MatchedTask implements Runnable {
      private static final VarHandle ADMISSION_HANDLE;

      static {
        try {
          ADMISSION_HANDLE =
              MethodHandles.lookup().findVarHandle(MatchedTask.class, "admission", Thread.class);
        } catch (ReflectiveOperationException failure) {
          throw new ExceptionInInitializerError(failure);
        }
      }

      private @Nullable ApplicationHandler owner;
      private RadixRoutes.@Nullable Endpoint endpoint;
      private @Nullable Request request;
      private @Nullable Response response;
      private @Nullable Callback callback;
      private @Nullable Completion observation;

      // Null once execution, submission recovery or shutdown has claimed the exchange.
      @SuppressWarnings("java:S3077") // Only thread identity participates in the atomic claim.
      private volatile @Nullable Thread admission;

      /**
       * Retains the exchange only until worker processing or queued cancellation finishes.
       *
       * @param owner dispatch implementation for this exchange
       * @param endpoint selected endpoint
       * @param request ownership-released input
       * @param response paired output
       * @param callback native completion
       * @param observation optional terminal observation
       */
      private MatchedTask(
          ApplicationHandler owner,
          RadixRoutes.Endpoint endpoint,
          Request request,
          Response response,
          Callback callback,
          @Nullable Completion observation) {
        this.owner = owner;
        this.endpoint = endpoint;
        this.request = request;
        this.response = response;
        this.callback = callback;
        this.observation = observation;
        this.admission = Thread.currentThread();
      }

      /**
       * Runs the entire matched lifecycle, including mapped failures and finalization.
       *
       * @throws RejectedExecutionException if the executor runs work on the submitting thread
       */
      @Override
      @SuppressWarnings("java:S1181") // Every exchange must finalize fatal application failures.
      public void run() {
        if (!claim(true)) {
          return;
        }

        final var activeOwner = Objects.requireNonNull(owner);
        final var selectedEndpoint = Objects.requireNonNull(endpoint);
        final var activeRequest = Objects.requireNonNull(request);
        final var activeResponse = Objects.requireNonNull(response);
        final var completionCallback = Objects.requireNonNull(callback);
        final var activeObservation = observation;
        activeRequest.acquireOwnership();
        Throwable applicationFailure = null;
        Throwable terminalFailure = null;

        try {
          if (activeObservation != null) {
            activeObservation.attachScopes();
          }

          if (!activeOwner.handleMatched(
              selectedEndpoint,
              activeRequest.nativeRequest(),
              activeResponse.nativeResponse(),
              completionCallback,
              activeRequest,
              activeResponse,
              activeObservation)) {
            activeResponse.complete();
          }
        } catch (Throwable failure) {
          applicationFailure = flushFailure(failure);
          terminalFailure =
              activeOwner.recoverFailure(
                  applicationFailure, activeRequest, activeResponse, activeObservation);
        } finally {
          try {
            activeOwner.finishRequest(
                activeRequest,
                activeResponse,
                activeObservation,
                completionCallback,
                applicationFailure,
                terminalFailure);
          } finally {
            discard(activeOwner);
          }
        }
      }

      /**
       * Cancels only unstarted work, leaving a borrowed executor's running worker alone.
       *
       * @param previous earlier ordinary shutdown failure, if any
       * @return accumulated ordinary shutdown failure, if any
       */
      private @Nullable IOException cancel(@Nullable IOException previous) {
        try {
          cancelUnstarted();
          return previous;
        } catch (RuntimeException failure) {
          return appendCloseFailure(previous, "Could not cancel queued request", failure);
        }
      }

      /** Claims the queued exchange and completes both owners before releasing the task. */
      @SuppressWarnings(
          "java:S1181") // Finish both owners before propagating fatal cancellation failures.
      private void cancelUnstarted() {
        if (!claim(false)) {
          return;
        }

        final var activeOwner = Objects.requireNonNull(owner);
        final var activeRequest = Objects.requireNonNull(request);
        final var activeResponse = Objects.requireNonNull(response);
        final var completionCallback = Objects.requireNonNull(callback);
        final var activeObservation = observation;
        activeRequest.acquireOwnership();
        final var failure = new RejectedExecutionException("Application stopped");

        Throwable cleanup = null;

        try {
          try {
            activeResponse.fail();
          } catch (RuntimeException | Error responseFailure) {
            cleanup = responseFailure;
          }

          try {
            activeOwner.finishRequest(
                activeRequest,
                activeResponse,
                activeObservation,
                completionCallback,
                failure,
                failure);
          } catch (RuntimeException | Error requestFailure) {
            cleanup = mergeCloseFailure(cleanup, requestFailure);
          }
        } finally {
          discard(activeOwner);
        }

        if (cleanup instanceof Error fatal) {
          throw fatal;
        }

        if (cleanup instanceof RuntimeException ordinary) {
          throw ordinary;
        }
      }

      /**
       * Selects one worker or cancellation owner without a second per-request atomic object.
       *
       * @param running whether this is an executor invocation rather than cancellation or recovery
       * @return whether this invocation owns processing
       * @throws RejectedExecutionException if work runs inline on the submitting thread
       */
      private boolean claim(boolean running) {
        final var submitter = admission;
        if (submitter == null) {
          return false;
        }

        if (running && Thread.currentThread() == submitter) {
          throw new RejectedExecutionException(
              "Endpoint executor must not run on the submitting thread");
        }

        return ADMISSION_HANDLE.compareAndSet(this, submitter, null);
      }

      /**
       * Releases all framework references even if an executor retains a canceled queue wrapper.
       *
       * @param owner dispatch implementation whose task registry must release this exchange
       */
      private void discard(ApplicationHandler owner) {
        owner.forgetTask(this);
        this.owner = null;
        endpoint = null;
        request = null;
        response = null;
        callback = null;
        observation = null;
      }
    }
  }

  /**
   * Registration view over one existing app; startup, configuration and ownership stay on Shoostr.
   */
  public static final class Typed {
    private final Shoostr app;
    private final Routes.Typed routes;

    /**
     * Creates the codec-backed view without acquiring any application resources.
     *
     * @param app original application
     * @param codec configured application conversion
     */
    Typed(Shoostr app, Codec codec) {
      this.app = Objects.requireNonNull(app);
      this.routes = new Routes.Typed(app.routes(), codec);
    }

    /**
     * Returns this view's root registration scope.
     *
     * @return typed registration using the app's existing root routes
     */
    public Routes.Typed routes() {
      return routes;
    }

    /**
     * Registers typed endpoints immediately and returns the original app for fluent configuration
     * and startup. Exceptions and active-registration startup guards match ordinary routes.
     *
     * @param registration typed route definitions
     * @return the original application
     */
    public Shoostr routes(Consumer<Routes.Typed> registration) {
      Objects.requireNonNull(registration);
      app.routes(ignored -> registration.accept(routes));

      return app;
    }
  }
}
