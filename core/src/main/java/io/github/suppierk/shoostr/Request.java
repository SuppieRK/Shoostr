package io.github.suppierk.shoostr;

import io.github.suppierk.shoostr.http.HttpCharacters;
import io.github.suppierk.shoostr.http.HttpHeaders;
import io.github.suppierk.shoostr.http.HttpMethods;
import io.github.suppierk.shoostr.http.HttpStatusCodes;
import io.github.suppierk.shoostr.http.MediaType;
import io.github.suppierk.shoostr.http.exceptions.BadRequestException;
import io.github.suppierk.shoostr.http.exceptions.ContentTooLargeException;
import io.github.suppierk.shoostr.http.exceptions.HttpException;
import io.github.suppierk.shoostr.http.exceptions.UnsupportedMediaTypeException;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpHeaderValue;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MultiPart;
import org.eclipse.jetty.http.MultiPartConfig;
import org.eclipse.jetty.http.MultiPartFormData;
import org.eclipse.jetty.http.UriCompliance;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.server.HttpStream;
import org.eclipse.jetty.server.Session;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ExceptionUtil;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.UrlEncoded;
import org.jspecify.annotations.Nullable;

/**
 * Inbound data scoped to the route handler and its application-wide error handler on the same
 * thread. Headers retain immutable construction-time fields; their map is materialized on demand.
 * Cookies are eagerly validated snapshots. Body reads are lazy, bounded, and cached; access ends
 * after framework finalization. Potentially absent values are returned as non-null JDK Optionals; a
 * present empty string is distinct from absence.
 */
public sealed class Request {
  // Read small known bodies into their final storage instead of a temporary readNBytes buffer.
  private static final int DIRECT_BODY_READ_LIMIT = 16_384;
  // Keep short snapshots on heap where borrowing a page costs more than it saves.
  private static final int MIN_POOLED_BODY_BYTES = 8192;
  private static final Pattern MULTIPART_BOUNDARY =
      Pattern.compile("[-0-9A-Za-z'()+_,./:=? ]{1,70}");
  // RFC 9113 section 8.2.2 makes an HTTP/2 request with any of these fields malformed.
  private static final Set<HttpHeader> CONNECTION_SPECIFIC_FIELDS = connectionSpecificFields();
  static final String CHARSET_PARAMETER = "charset";

  private final org.eclipse.jetty.server.Request delegate;
  private final Response response;
  private final int limit;
  private final int maxParameters;
  private final MultipartOptions multipartOptions;
  private final HttpFields nativeHeaders;
  private final Map<String, List<String>> cookies;
  // Only multipart parsing can publish parts concurrently with Jetty completion.
  private final @Nullable ReentrantLock multipartLock;
  private final List<Upload> uploads;

  @SuppressWarnings("java:S3077") // Identity token only; the referenced Thread state is never used.
  private volatile @Nullable Thread owner;

  @SuppressWarnings("java:S3077") // Publishes a deeply immutable map; its values are immutable too.
  private volatile @Nullable Map<String, List<String>> headers;

  private boolean finished;
  private byte @Nullable [] body;
  private @Nullable List<RetainableByteBuffer> bodyPages;
  private int pagedBytes;
  private @Nullable InputStream input;
  private RadixRoutes.@Nullable Endpoint endpoint;
  private @Nullable Map<String, List<String>> query;
  private @Nullable Map<String, List<String>> form;
  private @Nullable Map<String, List<Upload>> files;
  private MultiPartFormData.@Nullable Parts multipart;
  private @Nullable CompletableFuture<MultiPartFormData.Parts> multipartPublished;
  private @Nullable Map<String, Object> attributes;
  private @Nullable Principal principal;
  private @Nullable String effectiveUrl;
  private @Nullable String forwardedProtocol;
  private @Nullable InetSocketAddress clientAddress;
  private List<String> webSocketProtocols;
  private BodyRepresentation representation;
  private boolean multipartClosed;

  /**
   * Captures validated inbound data and creates its response before publishing either peer.
   *
   * @param delegate native request whose lifecycle remains owned by Jetty
   * @param nativeResponse native output for the same exchange
   * @param options validated configuration for both peers
   * @param completion transport completion callback
   * @param codec optional conversion for a typed exchange
   * @throws NullPointerException if a construction input is null
   * @throws org.eclipse.jetty.http.HttpException.RuntimeException if field or cookie validation
   *     fails
   */
  Request(
      org.eclipse.jetty.server.Request delegate,
      org.eclipse.jetty.server.Response nativeResponse,
      Options options,
      Callback completion,
      @Nullable Codec codec) {
    Objects.requireNonNull(options);
    Objects.requireNonNull(nativeResponse);
    Objects.requireNonNull(completion);
    this.delegate = Objects.requireNonNull(delegate);
    this.limit = options.getMaxRequestBytes();
    this.maxParameters = options.getMaxParameters();
    this.multipartOptions = options.getMultipart();
    this.webSocketProtocols = List.of();
    this.owner = Thread.currentThread();
    this.representation = BodyRepresentation.UNREAD;
    this.nativeHeaders = inboundHeaders(delegate);
    this.cookies =
        nativeHeaders.contains(HttpHeaders.COOKIE.value()) ? parseCookies(delegate) : Map.of();
    this.multipartLock = isMultipart() ? new ReentrantLock() : null;
    this.uploads = multipartLock != null ? new ArrayList<>() : List.of();
    this.response =
        codec == null
            ? new Response(
                nativeResponse,
                options,
                completion,
                HttpMethods.HEAD.value().equals(delegate.getMethod()),
                this)
            : new Response.Typed(
                nativeResponse,
                options,
                completion,
                HttpMethods.HEAD.value().equals(delegate.getMethod()),
                this,
                codec);
  }

  /**
   * Creates a complete pair before returning either peer to framework dispatch.
   *
   * @param delegate native inbound exchange
   * @param nativeResponse native output for the same exchange
   * @param options validated configuration for both peers
   * @param completion callback ending the native exchange
   * @return request whose response is fully initialized
   * @throws NullPointerException if a construction input is null
   * @throws org.eclipse.jetty.http.HttpException.RuntimeException if field or cookie validation
   *     fails
   */
  static Request create(
      org.eclipse.jetty.server.Request delegate,
      org.eclipse.jetty.server.Response nativeResponse,
      Options options,
      Callback completion) {
    return create(delegate, nativeResponse, options, completion, null, null);
  }

  /**
   * Creates the app's byte-level or codec-enabled pair before framework dispatch.
   *
   * @param delegate native inbound exchange
   * @param nativeResponse native output for the same exchange
   * @param options validated configuration for both peers
   * @param completion callback ending the native exchange
   * @param codec optional application conversion
   * @param observer optional terminal observer, including when construction fails
   * @return request whose response is fully initialized
   * @throws NullPointerException if a required construction input is null
   * @throws org.eclipse.jetty.http.HttpException.RuntimeException if field or cookie validation
   *     fails
   */
  static Request create(
      org.eclipse.jetty.server.Request delegate,
      org.eclipse.jetty.server.Response nativeResponse,
      Options options,
      Callback completion,
      @Nullable Codec codec,
      @Nullable Consumer<@Nullable Throwable> observer) {
    Request request = null;

    try {
      request =
          codec == null
              ? new Request(delegate, nativeResponse, options, completion, null)
              : new Typed(delegate, nativeResponse, options, completion, codec);

      return request;
    } finally {
      registerCompletion(delegate, request, observer);
    }
  }

  /**
   * Registers terminal observation even when request construction failed.
   *
   * @param delegate native exchange
   * @param request constructed request, or null on construction failure
   * @param observer optional terminal observer
   */
  private static void registerCompletion(
      org.eclipse.jetty.server.Request delegate,
      @Nullable Request request,
      @Nullable Consumer<@Nullable Throwable> observer) {
    // GracefulHandler tracks each registration separately. Keep cleanup ahead of observation.
    if (request != null && request.multipartLock != null) {
      org.eclipse.jetty.server.Request.addCompletionListener(
          delegate, failure -> request.completeMultipart(failure, observer));
    } else if (observer != null) {
      org.eclipse.jetty.server.Request.addCompletionListener(delegate, observer);
    }
  }

  /**
   * Ends an HTTP/1 connection whose framing cannot be trusted, so leftover bytes never become
   * another request. Applies at commitment because error recovery clears earlier response fields.
   *
   * @param delegate transport-owned input
   */
  static void closeAfterResponse(org.eclipse.jetty.server.Request delegate) {
    delegate.addHttpStreamWrapper(stream ->
        new HttpStream.Wrapper(stream) {
          /** {@inheritDoc} */
          @Override
          public void prepareResponse(HttpFields.Mutable headers) {
            headers.ensureField(HttpFields.CONNECTION_CLOSE);
            super.prepareResponse(headers);
          }
        });
  }

  /**
   * Captures the fields after rejecting messages that Jetty admits but the HTTP specifications do
   * not let the application process as received.
   *
   * @param delegate native request after transport parsing
   * @return immutable native fields
   * @throws org.eclipse.jetty.http.HttpException.RuntimeException if the request is malformed or
   *     uses an unsupported transfer coding
   */
  private static HttpFields inboundHeaders(org.eclipse.jetty.server.Request delegate) {
    final var fields = delegate.getHeaders().asImmutable();
    if (delegate.getConnectionMetaData().getHttpVersion() == HttpVersion.HTTP_2) {
      return http2Headers(delegate, fields);
    }

    if (fields.contains(HttpHeader.TRANSFER_ENCODING)) {
      requireChunkedOnly(delegate, fields);
    }

    return fields;
  }

  /**
   * Rejects codings that Jetty leaves in the body after it removes the final chunked framing.
   *
   * @param delegate native HTTP/1 request
   * @param fields its fields, including Transfer-Encoding
   * @throws org.eclipse.jetty.http.HttpException.RuntimeException if a coding is not chunked
   */
  private static void requireChunkedOnly(
      org.eclipse.jetty.server.Request delegate, HttpFields fields) {
    for (final var coding : fields.getCSV(HttpHeader.TRANSFER_ENCODING, false)) {
      if (!HttpHeaderValue.CHUNKED.is(coding)) {
        closeAfterResponse(delegate);
        throw new org.eclipse.jetty.http.HttpException.RuntimeException(
            HttpStatusCodes.NOT_IMPLEMENTED.value(), "Unsupported transfer coding");
      }
    }
  }

  /**
   * Lists the fields that only have meaning for one HTTP/1.1 connection.
   *
   * @return immutable native header names
   */
  private static Set<HttpHeader> connectionSpecificFields() {
    return Collections.unmodifiableSet(
        EnumSet.of(
            HttpHeader.CONNECTION,
            HttpHeader.KEEP_ALIVE,
            HttpHeader.PROXY_CONNECTION,
            HttpHeader.TRANSFER_ENCODING,
            HttpHeader.UPGRADE));
  }

  /**
   * Validates the parts of RFC 9113 section 8 that Jetty leaves to its handlers. Joins split cookie
   * fields, which section 8.2.3 requires before they reach the application.
   *
   * @param delegate native HTTP/2 request
   * @param fields its immutable fields
   * @return fields with at most one Cookie field
   * @throws org.eclipse.jetty.http.HttpException.RuntimeException if the request is malformed
   */
  private static HttpFields http2Headers(
      org.eclipse.jetty.server.Request delegate, HttpFields fields) {
    var cookieFields = 0;
    for (var index = 0; index < fields.size(); index++) {
      final var header = fields.getField(index).getHeader();
      if (header == HttpHeader.COOKIE) {
        cookieFields++;
      } else if (header != null
          && CONNECTION_SPECIFIC_FIELDS.contains(header)
          && !upgradedFromHttp11(delegate, fields)) {
        throw malformed("Connection-specific field in an HTTP/2 request");
      }
    }

    final var uri = delegate.getHttpURI();
    if (!hasUriCharacters(uri.getPath())
        || !hasUriCharacters(uri.getQuery())
        || uri.hasViolation(UriCompliance.Violation.FRAGMENT)) {
      throw malformed("Invalid character in an HTTP/2 path");
    }

    if (cookieFields < 2) {
      return fields;
    }

    final var cookies = String.join("; ", fields.getValuesList(HttpHeader.COOKIE));
    return HttpFields.build(fields).put(HttpHeader.COOKIE, cookies).asImmutable();
  }

  /**
   * Finds spaces and controls, which RFC 9113 section 8.3.1 excludes from the path pseudo-field.
   *
   * @param component raw URI component, or null when absent
   * @return whether the component has neither spaces nor ASCII controls
   */
  private static boolean hasUriCharacters(@Nullable String component) {
    if (component == null) {
      return true;
    }

    for (var index = 0; index < component.length(); index++) {
      final var character = component.charAt(index);
      if (character <= HttpCharacters.SPACE || character == HttpCharacters.DELETE_CONTROL) {
        return false;
      }
    }

    return true;
  }

  /**
   * Identifies the HTTP/1.1 request that upgraded its connection to cleartext HTTP/2. Jetty
   * dispatches it as stream 1 with its original fields, which were valid in HTTP/1.1.
   *
   * @param delegate native request on an HTTP/2 connection
   * @param fields its fields
   * @return whether the connection-specific fields came from the upgrade request
   */
  private static boolean upgradedFromHttp11(
      org.eclipse.jetty.server.Request delegate, HttpFields fields) {
    return "1".equals(delegate.getId())
        && fields.contains(HttpHeader.UPGRADE, "h2c")
        && fields.contains(HttpHeader.CONNECTION, HttpHeader.UPGRADE.asString())
        && fields.contains(HttpHeader.HTTP2_SETTINGS);
  }

  /**
   * Creates the failure that Jetty renders for a malformed message, as for invalid cookies.
   *
   * @param reason diagnostic reason
   * @return failure carrying status 400
   */
  private static org.eclipse.jetty.http.HttpException.RuntimeException malformed(String reason) {
    return new org.eclipse.jetty.http.HttpException.RuntimeException(
        HttpStatusCodes.BAD_REQUEST.value(), reason);
  }

  /**
   * Groups header fields into an immutable snapshot with case-insensitive lookup and per-field
   * arrival order.
   *
   * @param nativeHeaders native fields to snapshot
   * @return deeply immutable header snapshot
   */
  static Map<String, List<String>> parseHeaders(HttpFields nativeHeaders) {
    if (nativeHeaders.size() == 0) {
      return Map.of();
    }

    final var fields = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
    for (final var field : nativeHeaders) {
      fields.computeIfAbsent(field.getName(), ignored -> new ArrayList<>()).add(field.getValue());
    }
    fields.replaceAll((ignoredString, values) -> List.copyOf(values));

    return Collections.unmodifiableMap(fields);
  }

  /**
   * Captures native cookie parsing results without exposing transport-owned cached objects.
   *
   * @param delegate transport request after native customization
   * @return repeated values separated by case-sensitive name
   * @throws org.eclipse.jetty.http.HttpException.RuntimeException if native cookie policy rejects
   *     malformed input
   */
  private static Map<String, List<String>> parseCookies(org.eclipse.jetty.server.Request delegate) {
    final var nativeCookies = org.eclipse.jetty.server.Request.getCookies(delegate);
    if (nativeCookies.isEmpty()) {
      return Map.of();
    }

    final var parsed = new LinkedHashMap<String, List<String>>();
    for (final var cookie : nativeCookies) {
      parsed.computeIfAbsent(cookie.getName(), ignored -> new ArrayList<>()).add(cookie.getValue());
    }
    parsed.replaceAll((ignoredString, values) -> List.copyOf(values));

    return Collections.unmodifiableMap(parsed);
  }

  /**
   * Identifies trusted JDK charsets for private request and response bytes.
   *
   * @param charset selected charset
   * @return whether the charset is an exact trusted JDK instance
   */
  @SuppressWarnings("ReferenceEquality") // Charset names do not identify trusted JDK instances.
  static boolean isStandardCharset(Charset charset) {
    return charset == StandardCharsets.UTF_8
        || charset == StandardCharsets.ISO_8859_1
        || charset == StandardCharsets.US_ASCII
        || charset == StandardCharsets.UTF_16
        || charset == StandardCharsets.UTF_16BE
        || charset == StandardCharsets.UTF_16LE;
  }

  /**
   * Preserves transport and parser failure types when an asynchronous multipart parse completes.
   *
   * @param failure parser completion failure
   * @return checked I/O failure to propagate
   * @throws HttpException if parsing failed due to invalid or excessive input
   * @throws ContentTooLargeException if the configured multipart limit was exceeded
   * @throws BadRequestException if multipart syntax or metadata is invalid
   */
  private static IOException multipartFailure(ExecutionException failure) {
    if (failure.getCause() instanceof CompletionException completion
        && completion.getCause() instanceof HttpException httpFailure) {
      throw httpFailure;
    }

    if (failure.getCause() instanceof HttpException httpFailure) {
      throw httpFailure;
    }

    if (exceededMultipartLimit(failure)) {
      throw new ContentTooLargeException();
    }

    if (failure.getCause() instanceof EOFException) {
      throw new BadRequestException("Malformed multipart body", failure);
    }

    if (failure.getCause() instanceof IOException ioFailure) {
      return ioFailure;
    }

    throw new BadRequestException("Malformed multipart body", failure);
  }

  /**
   * Identifies Jetty's documented multipart size-limit failures through asynchronous wrappers.
   *
   * @param failure parser completion failure
   * @return whether a configured size limit was exceeded
   */
  private static boolean exceededMultipartLimit(Throwable failure) {
    for (var current = failure; current != null; current = current.getCause()) {
      if (current instanceof IllegalStateException && current.getMessage() != null) {
        var message = current.getMessage();
        if (message.startsWith("max length exceeded:")
            || message.startsWith("max file size exceeded:")
            || message.startsWith("max memory file size exceeded:")
            || message.startsWith("headers max length exceeded:")
            || message.startsWith("Form with too many keys")
            || message.toLowerCase(Locale.ROOT).contains("too many parts")
            || message.toLowerCase(Locale.ROOT).contains("headers size")) {
          return true;
        }
      }
    }

    return false;
  }

  /**
   * Returns the single response paired with this request for framework dispatch.
   *
   * @return associated response
   */
  Response response() {
    return response;
  }

  /** Releases access before publishing the exchange to a worker. */
  void releaseOwnership() {
    checkThreadOwner();
    owner = null;
  }

  /**
   * Acquires a released exchange after exclusive worker/cancellation selection.
   *
   * @throws IllegalStateException if ownership was not released or the request has finished
   */
  void acquireOwnership() {
    if (owner != null || finished) {
      throw new IllegalStateException("Request ownership was not released");
    }

    owner = Thread.currentThread();
  }

  /**
   * Shares the request's single ownership reference with its paired response.
   *
   * @return whether the calling thread currently owns this exchange
   */
  boolean ownedByCurrentThread() {
    return Thread.currentThread() == owner;
  }

  /**
   * Returns native metadata for framework use through terminal response completion.
   *
   * @return native request, whose lifetime is managed by Jetty
   */
  org.eclipse.jetty.server.Request nativeRequest() {
    return delegate;
  }

  /**
   * Reads the request method.
   *
   * @return the HTTP method while this handler is active
   */
  public String method() {
    checkThreadOwner();

    return delegate.getMethod();
  }

  /**
   * Returns the Jetty session attached to this request without creating one.
   *
   * @return the session, or empty when absent or session support is disabled
   */
  public Optional<Session> getSession() {
    checkThreadOwner();

    return Optional.ofNullable(delegate.getSession(false));
  }

  /**
   * Returns the current Jetty session. If the session is absent or was invalidated, creates a new
   * session with a fresh identifier and no attributes before the response commits. An existing
   * session remains accessible after commitment.
   *
   * @return the current or newly created session
   * @throws IllegalStateException if session creation is unavailable or required after response
   *     commitment
   */
  public Session getOrCreateSession() {
    checkThreadOwner();
    final var existing = delegate.getSession(false);
    if (existing != null) {
      return existing;
    }

    response.checkCookieMutation();
    final var created = delegate.getSession(true);
    if (created == null) {
      throw new IllegalStateException("Session creation is unavailable for this request");
    }

    return created;
  }

  /**
   * Renews an existing session identifier after an authentication or privilege change. Session
   * attributes remain attached to the renewed session, and Jetty updates the response cookie.
   *
   * @return the new session identifier
   * @throws IllegalStateException if no session exists
   */
  public String renewSessionId() {
    checkThreadOwner();
    final var session = delegate.getSession(false);
    if (session == null) {
      throw new IllegalStateException("No session exists to renew");
    }

    response.renewSessionId(session);

    return session.getId();
  }

  /**
   * Reads the path used for route matching.
   *
   * @return Jetty's canonical routing path without query or fragment; its spelling can differ from
   *     the raw URL path
   */
  public String path() {
    checkThreadOwner();

    return org.eclipse.jetty.server.Request.getPathInContext(delegate);
  }

  /**
   * Reads the request URL without query or fragment, preserving encoded path spelling. Authority is
   * request metadata, not a trusted application origin.
   *
   * @return URL assembled by the HTTP transport
   */
  public String url() {
    checkThreadOwner();

    return HttpURI.build(delegate.getHttpURI()).query(null).fragment(null).asString();
  }

  /**
   * Reads the transport's complete URL without decoding or rebuilding its raw query.
   *
   * @return request URL including the raw query when present
   */
  public String fullUrl() {
    checkThreadOwner();

    return delegate.getHttpURI().asString();
  }

  /**
   * Reads the request URI scheme. Absolute request targets can supply this value; it does not prove
   * transport security. Proxy headers do not alter it by default. Shoostr refuses an {@code https}
   * or {@code wss} target over a plain connection with {@code 421}, unless {@link
   * Shoostr#trustedProxies(java.util.function.Predicate)} accepts the direct peer or {@link
   * Options#setAllowSchemeMismatch(Boolean)} is enabled.
   *
   * @return scheme supplied by the transport, or empty when unavailable
   */
  public Optional<String> scheme() {
    checkThreadOwner();

    return Optional.ofNullable(delegate.getHttpURI().getScheme());
  }

  /**
   * Reads the transport-normalized request authority, retaining IPv6 brackets. A scheme's default
   * port can be omitted even when present in Host. This is distinct from the local socket address.
   *
   * @return authority represented by the transport URI, or empty when unavailable
   */
  public Optional<String> authority() {
    checkThreadOwner();

    return Optional.ofNullable(delegate.getHttpURI().getAuthority());
  }

  /**
   * Reads the logical server host from the request authority, with the transport's fallback.
   *
   * @return logical host, or empty when unavailable; IPv6 literals retain brackets
   */
  public Optional<String> serverName() {
    checkThreadOwner();

    return Optional.ofNullable(org.eclipse.jetty.server.Request.getServerName(delegate));
  }

  /**
   * Reads the logical server port from the authority or the transport's scheme/configuration. This
   * is not necessarily the port on which the TCP listener accepted the request.
   *
   * @return logical port, or -1 when unavailable
   */
  public int serverPort() {
    checkThreadOwner();

    return org.eclipse.jetty.server.Request.getServerPort(delegate);
  }

  /**
   * Reads the HTTP version rather than an application-provided forwarding header.
   *
   * @return protocol spelling, for example HTTP/1.1
   */
  public String protocol() {
    checkThreadOwner();

    return delegate.getConnectionMetaData().getHttpVersion().asString();
  }

  /**
   * Reports actual transport security, independently of an absolute target's scheme or forwarding
   * headers. A plain connection behind a TLS-terminating proxy is still plain at this endpoint.
   *
   * @return whether the direct transport endpoint is secure
   */
  public boolean isSecure() {
    checkThreadOwner();

    return delegate.getConnectionMetaData().getConnection().getEndPoint().isSecure();
  }

  /**
   * Reports security from the explicitly selected trusted forwarding protocol, falling back to
   * actual transport TLS when that protocol is absent. A trusted HTTP assertion overrides backend
   * TLS. Request-target and effective-URL schemes are never used as security evidence.
   *
   * @return true for a selected HTTPS assertion, or for direct TLS when no protocol was asserted
   * @throws IllegalStateException if accessed outside the request thread or lifetime
   */
  public boolean isEffectivelySecure() {
    checkThreadOwner();

    return forwardedProtocol == null ? isSecure() : "https".equals(forwardedProtocol);
  }

  /**
   * Reads the actual transport peer, bypassing logical/proxy address wrappers. The returned JDK
   * address can be retained after this request ends and does not trigger reverse DNS lookup.
   *
   * @return direct remote socket address, or empty if the transport does not expose one
   */
  public Optional<SocketAddress> remoteAddress() {
    checkThreadOwner();

    return Optional.ofNullable(
        delegate.getConnectionMetaData().getConnection().getEndPoint().getRemoteSocketAddress());
  }

  /**
   * Reads the actual local transport endpoint, independently of the requested authority.
   *
   * @return direct local socket address, or empty if the transport does not expose one
   */
  public Optional<SocketAddress> localAddress() {
    checkThreadOwner();

    return Optional.ofNullable(
        delegate.getConnectionMetaData().getConnection().getEndPoint().getLocalSocketAddress());
  }

  /**
   * Reports whether explicitly trusted forwarding metadata was applied.
   *
   * @return false when forwarding is disabled or unavailable
   */
  public boolean isForwarded() {
    checkThreadOwner();

    return effectiveUrl != null;
  }

  /**
   * Reads the effective full URL, preserving raw path/query spelling. Without trusted forwarding
   * this is the direct request URL; neither form establishes a trusted application origin.
   *
   * @return full URL suitable for raw metadata inspection
   */
  public String effectiveUrl() {
    checkThreadOwner();

    return effectiveUrl == null ? fullUrl() : effectiveUrl;
  }

  /**
   * Publishes validated effective metadata without changing the transport request.
   *
   * @param address selected client, or null when undisclosed
   * @param url full URL preserving the raw path and query
   * @param protocol selected validated forwarding protocol, or null when absent
   */
  void forwarded(@Nullable InetSocketAddress address, String url, @Nullable String protocol) {
    clientAddress = address;
    effectiveUrl = url;
    forwardedProtocol = protocol;
  }

  /**
   * Reads the effective client address, defaulting to the direct physical IP peer.
   *
   * @return IP socket address, or empty when unavailable
   */
  public Optional<InetSocketAddress> clientAddress() {
    checkThreadOwner();
    if (effectiveUrl != null) {
      return Optional.ofNullable(clientAddress);
    }

    return remoteAddress()
        .filter(InetSocketAddress.class::isInstance)
        .map(InetSocketAddress.class::cast);
  }

  /**
   * Reads the original composed route template, without substituting captured values.
   *
   * @return named route template, or empty if no endpoint was selected
   * @throws IllegalStateException if accessed outside the handler thread or lifetime
   */
  public Optional<String> routePattern() {
    checkThreadOwner();

    return endpoint == null ? Optional.empty() : Optional.of(endpoint.routePattern());
  }

  /**
   * Reads a named single-segment path parameter from the selected route.
   *
   * @param name parameter name, including names inherited from parent groups
   * @return UTF-8 percent-decoded value, or empty when no selected route declares the name; literal
   *     plus signs remain plus signs
   * @throws IllegalArgumentException if the parameter's encoding is invalid
   * @throws IllegalStateException if accessed outside the handler's thread or lifetime
   */
  public Optional<String> pathParam(String name) {
    checkThreadOwner();
    Objects.requireNonNull(name);
    if (endpoint == null || !endpoint.parameters().containsKey(name)) {
      return Optional.empty();
    }

    return Optional.of(endpoint.parameter(path(), name));
  }

  /**
   * Takes an immutable snapshot of named parameters from the selected composed route. Values use
   * the same single percent-decoding step as pathParam; literal plus signs remain unchanged.
   *
   * @return decoded names and values, empty for a literal route or before route selection
   */
  public Map<String, String> pathParamMap() {
    checkThreadOwner();
    if (endpoint == null || endpoint.parameters().isEmpty()) {
      return Map.of();
    }

    final var parameters = new LinkedHashMap<String, String>();
    final var rawPath = path();
    for (final var name : endpoint.parameters().keySet()) {
      parameters.put(name, endpoint.parameter(rawPath, name));
    }
    return Collections.unmodifiableMap(parameters);
  }

  /**
   * Attaches the matched endpoint so parameters can be decoded only when requested.
   *
   * @param endpoint selected immutable route metadata
   */
  void route(RadixRoutes.Endpoint endpoint) {
    this.endpoint = endpoint;
  }

  /**
   * Reads behavior from the selected immutable endpoint without an extension registry lookup.
   *
   * @return local behavior, or null before matching or for routes without local runtime behavior
   */
  @Nullable EndpointBehavior behavior() {
    return endpoint == null ? null : endpoint.behavior();
  }

  /**
   * Reads the query component without decoding, including its original percent escapes.
   *
   * @return raw query without the question mark, or empty when absent
   */
  public Optional<String> queryString() {
    checkThreadOwner();

    return Optional.ofNullable(delegate.getHttpURI().getQuery());
  }

  /**
   * Reads the first UTF-8 query value for a case-sensitive decoded name.
   *
   * @param name decoded parameter name
   * @return first value, or empty when absent; an empty submitted value remains present
   */
  public Optional<String> queryParam(String name) {
    var values = queryParams(name);

    return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
  }

  /**
   * Reads repeated query values in arrival order, with plus decoded as space.
   *
   * @param name decoded parameter name
   * @return immutable values for the name, or an empty list
   */
  public List<String> queryParams(String name) {
    return queryParamMap().getOrDefault(Objects.requireNonNull(name), List.of());
  }

  /**
   * Lazily decodes the query, keeping it separate from body parameters. Empty values and names are
   * preserved; empty pairs between ampersands are ignored.
   *
   * @return deeply immutable map of decoded names to values in arrival order
   * @throws BadRequestException if encoding is malformed or the pair limit is exceeded
   */
  public Map<String, List<String>> queryParamMap() {
    checkThreadOwner();
    if (query == null) {
      final var raw = delegate.getHttpURI().getQuery();
      query = parameters(raw);
    }

    return query;
  }

  /**
   * Reads the first UTF-8 form value for a case-sensitive decoded name.
   *
   * @param name decoded parameter name
   * @return first value, or empty when absent
   * @throws IOException if input fails
   */
  public Optional<String> formParam(String name) throws IOException {
    final var values = formParams(name);

    return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
  }

  /**
   * Reads repeated form values in arrival order. URL-encoded forms decode plus as space; multipart
   * fields preserve their submitted text.
   *
   * @param name decoded parameter name
   * @return immutable values for the name, or an empty list
   * @throws IOException if input fails
   */
  public List<String> formParams(String name) throws IOException {
    return formParamMap().getOrDefault(Objects.requireNonNull(name), List.of());
  }

  /**
   * Lazily decodes UTF-8 URL-encoded fields or multipart text fields without merging query
   * parameters. Multipart and raw-body access are mutually exclusive. Missing or unsupported
   * representation metadata is rejected.
   *
   * @return deeply immutable map of decoded names to values in arrival order
   * @throws IOException if input fails
   * @throws BadRequestException if encoding is malformed or the pair limit is exceeded
   * @throws ContentTooLargeException if the body exceeds the byte limit
   * @throws UnsupportedMediaTypeException if the media type or charset is unsupported
   */
  public Map<String, List<String>> formParamMap() throws IOException {
    checkThreadOwner();
    if (form == null) {
      if (multipartLock != null) {
        form = multipartFields();
      } else {
        checkFormType();

        try {
          form =
              parameters(
                  StandardCharsets.UTF_8
                      .newDecoder()
                      .decode(ByteBuffer.wrap(bufferedBody(false)))
                      .toString());
        } catch (CharacterCodingException failure) {
          throw new BadRequestException("Malformed UTF-8 form body", failure);
        }
      }
    }

    return form;
  }

  /**
   * Reads the first value for a header. HTTP/2 cookies split across several {@code Cookie} fields
   * read as one field joined with {@code "; "}.
   *
   * @param name case-insensitive field name
   * @return the field value, or empty when absent
   */
  public Optional<String> header(String name) {
    checkThreadOwner();

    return Optional.ofNullable(nativeHeaders.get(Objects.requireNonNull(name)));
  }

  /**
   * Reads repeated header field values without splitting comma-separated content. HTTP/2 cookies
   * split across several {@code Cookie} fields read as one value joined with {@code "; "}.
   *
   * @param name case-insensitive field name
   * @return immutable raw field values in arrival order, or an empty list
   */
  public List<String> headers(String name) {
    checkThreadOwner();
    Objects.requireNonNull(name);
    final var snapshot = headers;

    return snapshot == null
        ? List.copyOf(nativeHeaders.getValuesList(name))
        : snapshot.getOrDefault(name, List.of());
  }

  /**
   * Returns the client-offered WebSocket subprotocols during a WebSocket listener factory call.
   * Jetty parses repeated and comma-separated offers; ordinary HTTP handlers receive an empty list.
   *
   * @return immutable offered protocol names in client order
   */
  public List<String> webSocketProtocols() {
    checkThreadOwner();

    return webSocketProtocols;
  }

  /**
   * Supplies Jetty's parsed offers immediately before invoking the WebSocket listener factory.
   *
   * @param protocols client-offered subprotocols
   */
  void webSocketProtocols(List<String> protocols) {
    checkThreadOwner();
    webSocketProtocols = List.copyOf(protocols);
  }

  /**
   * Returns a deeply immutable, case-insensitive map of construction-time header values, after
   * native customization. The map is materialized once on first access. Repeated field lines retain
   * their order and are not split at commas. HTTP/2 cookies split across several {@code Cookie}
   * fields form one value joined with {@code "; "}.
   *
   * @return immutable names and raw value lists
   */
  public Map<String, List<String>> headerMap() {
    checkThreadOwner();
    var snapshot = headers;
    if (snapshot == null) {
      snapshot = parseHeaders(nativeHeaders);
      headers = snapshot;
    }

    return snapshot;
  }

  /**
   * Reads the first cookie with the exact case-sensitive name, without URL decoding.
   *
   * @param name cookie name
   * @return first value, or empty when absent
   */
  public Optional<String> cookie(String name) {
    final var values = cookies(name);

    return values.isEmpty() ? Optional.empty() : Optional.of(values.getFirst());
  }

  /**
   * Reads all cookies with the exact name in arrival order. Duplicate names can indicate ambiguity;
   * authentication code can reject them explicitly instead of relying on their order.
   *
   * @param name case-sensitive cookie name
   * @return immutable values, empty when absent
   */
  public List<String> cookies(String name) {
    checkThreadOwner();

    return cookies.getOrDefault(Objects.requireNonNull(name), List.of());
  }

  /**
   * Returns every cookie captured at request construction. Parsing follows Jetty's configured
   * cookie policy; its default may discard malformed fragments and unquote values.
   *
   * @return deeply immutable, case-sensitive map with values in arrival order
   */
  public Map<String, List<String>> cookieMap() {
    checkThreadOwner();

    return cookies;
  }

  /**
   * Reads the identity explicitly assigned by application authentication logic. The framework does
   * not infer an identity from request headers or verify credentials in this accessor.
   *
   * @return application principal, or empty when none was assigned
   */
  public Optional<Principal> principal() {
    checkThreadOwner();

    return Optional.ofNullable(principal);
  }

  /**
   * Assigns an application-owned identity for subsequent handler and error-handler access. Passing
   * null clears the identity; the principal object is not copied or made thread-safe.
   *
   * @param value authenticated application identity, or null to clear
   * @return this request
   */
  public Request principal(@Nullable Principal value) {
    checkThreadOwner();
    principal = value;
    return this;
  }

  /**
   * Reads an application-owned value stored for this request. Keys are case-sensitive.
   *
   * @param name attribute key
   * @return stored value, or empty when absent
   */
  public Optional<Object> attribute(String name) {
    checkThreadOwner();
    Objects.requireNonNull(name);

    return attributes == null ? Optional.empty() : Optional.ofNullable(attributes.get(name));
  }

  /**
   * Stores a request-local value, or removes the key when value is null. Storage is allocated only
   * for the first nonnull value. Values remain application-owned and are not cloned.
   *
   * @param name case-sensitive attribute key
   * @param value application value, or null to remove
   * @return this request
   */
  public Request attribute(String name, @Nullable Object value) {
    checkThreadOwner();
    Objects.requireNonNull(name);
    if (value == null) {
      if (attributes != null) {
        attributes.remove(name);
      }
    } else {
      if (attributes == null) {
        attributes = new HashMap<>();
      }

      attributes.put(name, value);
    }

    return this;
  }

  /**
   * Takes an immutable snapshot of attribute bindings. Values are the original application objects,
   * not deep copies, and may themselves be mutable.
   *
   * @return immutable key/value bindings
   */
  public Map<String, Object> attributeMap() {
    checkThreadOwner();

    return attributes == null ? Map.of() : Map.copyOf(attributes);
  }

  /**
   * Reads the bounded body as UTF-8 text.
   *
   * @return decoded request body
   * @throws IOException if input fails
   * @throws ContentTooLargeException if the body exceeds the configured limit
   * @throws BadRequestException if the body ends early or exceeds its declared length
   */
  public String bodyText() throws IOException {
    return bodyText(StandardCharsets.UTF_8);
  }

  /**
   * Reads the bounded body using an explicit charset, independently of Content-Type metadata.
   * Malformed input uses the charset's replacement text. Repeated reads decode the same cached
   * bytes, and the configured limit remains a byte limit rather than a character limit.
   *
   * @param charset charset used to decode the request body
   * @return decoded request body
   * @throws NullPointerException if the charset is null, before reading or selecting a body mode
   * @throws IOException if input fails
   * @throws ContentTooLargeException if the body exceeds the configured limit
   * @throws BadRequestException if the body ends early or exceeds its declared length
   */
  public String bodyText(Charset charset) throws IOException {
    Objects.requireNonNull(charset);

    return new String(bufferedBody(!isStandardCharset(charset)), charset);
  }

  /**
   * Reads and caches the bounded body, returning a defensive copy.
   *
   * @return request body bytes
   * @throws IOException if input fails
   * @throws ContentTooLargeException if the body exceeds the configured limit
   * @throws BadRequestException if the body ends early or exceeds its declared length
   */
  public byte[] bodyBytes() throws IOException {
    return bufferedBody(true);
  }

  /**
   * Selects buffered access. Only trusted decoders may share the private contiguous cache.
   *
   * @param copy whether the consumer requires independent bytes
   * @return bounded body bytes
   * @throws IOException if reading the body fails
   * @throws ContentTooLargeException if the body exceeds its byte limit
   * @throws BadRequestException if the body does not match its framing
   */
  private byte[] bufferedBody(boolean copy) throws IOException {
    checkThreadOwner();
    claim(BodyRepresentation.BUFFERED);
    if (pagedBytes > limit) {
      throw new ContentTooLargeException();
    }

    if (body == null && bodyPages == null) {
      try {
        readBody(copy);
      } catch (EOFException failure) {
        throw new BadRequestException("Request body ended early", failure);
      }
    }

    final var cached = body;
    if (cached != null) {
      if (copy) {
        return Arrays.copyOf(cached, cached.length);
      }

      return cached;
    }

    final var bytes = new byte[pagedBytes];
    var offset = 0;
    for (final var page : Objects.requireNonNull(bodyPages)) {
      final var buffer = page.getByteBuffer();
      buffer.get(0, bytes, offset, buffer.remaining());
      offset += buffer.remaining();
    }

    if (!copy) {
      body = bytes;
      releaseBodyPages(null);
    }

    return bytes;
  }

  /**
   * Pools short declared bodies only when the caller already needs a separate array. Larger and
   * undeclared bodies grow only as input arrives. Publishes the cache after the input adapter
   * closes successfully.
   *
   * @param copy whether the first consumer requires independent bytes
   * @throws IOException if reading or closing fails
   * @throws ContentTooLargeException if the body exceeds the configured limit
   * @throws EOFException if the body ends before its declared length
   * @throws BadRequestException if the body exceeds its declared length
   */
  @SuppressWarnings("java:S1181") // Return unpublished pages even on a fatal read failure.
  private void readBody(boolean copy) throws IOException {
    final var declaredLength = delegate.getLength();
    if (declaredLength > limit) {
      throw new ContentTooLargeException();
    }

    final var exact = declaredLength >= 0 && declaredLength <= DIRECT_BODY_READ_LIMIT;
    if (exact && (!copy || declaredLength < MIN_POOLED_BODY_BYTES)) {
      final var bytes = new byte[(int) declaredLength];

      try (final var source = bufferedInput()) {
        readExactBody(source, bytes, 0, bytes.length);
      }

      body = bytes;
      return;
    }

    final var pages = new ArrayList<RetainableByteBuffer>();
    final int size;

    try (final var source = bufferedInput()) {
      if (exact) {
        size = (int) declaredLength;
        final var page = acquirePage(delegate.getComponents().getByteBufferPool(), pages, size);
        readExactBody(source, page.array(), page.arrayOffset(), size);
        page.limit(size);
      } else {
        size = readPages(source, pages);
        if (declaredLength >= 0 && size < declaredLength) {
          throw new EOFException("Request body ended before its declared length");
        }

        if (declaredLength >= 0 && size > declaredLength) {
          throw new BadRequestException("Request body exceeds its declared length");
        }
      }
    } catch (IOException | RuntimeException | Error failure) {
      releasePages(pages, failure);
      throw failure;
    }

    pagedBytes = size;
    bodyPages = pages;
  }

  /**
   * Reads a small declared body and checks for trailing content or failure.
   *
   * @param source request input
   * @param target writable storage
   * @param start first writable byte
   * @param length admitted byte count
   * @throws EOFException if input ends before its declared length
   * @throws IOException if the input read fails
   * @throws BadRequestException if input exceeds its declared length
   */
  private static void readExactBody(InputStream source, byte[] target, int start, int length)
      throws IOException {
    if (source.readNBytes(target, start, length) != length) {
      throw new EOFException("Request body ended before its declared length");
    }

    if (source.read() != -1) {
      throw new BadRequestException("Request body exceeds its declared length");
    }
  }

  /**
   * Fills bounded pages and checks the configured limit before a large declaration mismatch.
   *
   * @param source buffered input
   * @param pages owner of all acquired storage
   * @return total bytes read
   * @throws IOException if transport input fails
   * @throws ContentTooLargeException if the input exceeds the limit
   */
  private int readPages(InputStream source, List<RetainableByteBuffer> pages) throws IOException {
    final var pool = delegate.getComponents().getByteBufferPool();
    var size = 0;
    while (true) {
      final var first = source.read();
      if (first < 0) {
        return size;
      }

      if (size == limit) {
        // Remember rejection even if closing unread content fails.
        pagedBytes = limit + 1;
        throw new ContentTooLargeException();
      }

      final var capacity = Math.min(DIRECT_BODY_READ_LIMIT, limit - size);
      final var buffer = acquirePage(pool, pages, capacity);
      final var start = buffer.arrayOffset();
      buffer.array()[start] = (byte) first;
      final var count = 1 + source.readNBytes(buffer.array(), start + 1, capacity - 1);
      buffer.limit(count);
      size += count;
      if (count < capacity) {
        return size;
      }
    }
  }

  /**
   * Obtains writable heap storage even when a custom pool supplies a non-array buffer.
   *
   * @param pool request buffer pool
   * @param pages cleanup owner
   * @param capacity requested bytes
   * @return array-backed page
   */
  @SuppressWarnings("java:S1181") // Release the page if ownership transfer fails with an Error.
  private static ByteBuffer acquirePage(
      ByteBufferPool pool, List<RetainableByteBuffer> pages, int capacity) {
    final var page = pool.acquire(capacity, false);

    try {
      final var buffer = page.getByteBuffer();
      if (buffer.hasArray()) {
        pages.add(page);
        return buffer;
      }
    } catch (RuntimeException | Error failure) {
      releasePages(List.of(page), failure);
      throw failure;
    }

    page.release();
    final var fallback = ByteBuffer.allocate(capacity);
    pages.add(RetainableByteBuffer.wrap(fallback));
    return fallback;
  }

  /**
   * Detaches published pages before returning them to Jetty.
   *
   * @param failure earlier failure that must remain primary
   */
  private void releaseBodyPages(@Nullable Throwable failure) {
    final var pages = bodyPages;
    if (pages != null) {
      bodyPages = null;
      releasePages(pages, failure);
    }
  }

  /**
   * Returns every page while preserving the original failure.
   *
   * @param pages acquired storage
   * @param failure earlier failure, if any
   */
  @SuppressWarnings("java:S1181") // Release every page before propagating a fatal failure.
  private static void releasePages(List<RetainableByteBuffer> pages, @Nullable Throwable failure) {
    var primary = failure;
    for (final var page : pages) {
      try {
        page.release();
      } catch (RuntimeException | Error cleanup) {
        // A fatal release must escape even if an earlier page failed with an ordinary exception.
        if (failure == null && cleanup instanceof Error && primary instanceof RuntimeException) {
          primary = ExceptionUtil.combine(cleanup, primary);
        } else {
          primary = ExceptionUtil.combine(primary, cleanup);
        }
      }
    }
    if (failure == null && primary != null) {
      ExceptionUtil.ifExceptionThrowUnchecked(primary);
    }
  }

  /**
   * Opens the buffered reader without allowing zero-length reads to fetch native content.
   *
   * @return adapter owned and closed by the buffered read operation
   */
  private InputStream bufferedInput() {
    return new FilterInputStream(Content.Source.asInputStream(delegate)) {
      /** Handles zero-length reads without accessing transport content. */
      @Override
      public int read(byte[] value, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, value.length);

        return length == 0 ? 0 : super.read(value, offset, length);
      }
    };
  }

  /**
   * Opens one bounded request-body stream for the active handler. The framework closes it when
   * handler processing ends; it cannot be combined with buffered or multipart body access.
   *
   * @return handler-scoped bounded input stream
   * @throws ContentTooLargeException if consumed input exceeds the configured limit
   */
  public InputStream input() {
    checkThreadOwner();
    claim(BodyRepresentation.STREAMING);
    if (input == null) {
      input = boundedInput();
    }

    return input;
  }

  /**
   * Creates a one-shot stream that counts consumed bytes rather than declared length.
   *
   * @return a bounded stream backed by the transport request body
   */
  private InputStream boundedInput() {
    return new FilterInputStream(clientInput()) {
      private long consumed;

      /** Reads one byte while enforcing the configured consumed-byte limit. */
      @Override
      public int read() throws IOException {
        checkThreadOwner();
        final var value = super.read();
        if (value >= 0) {
          count(1);
        }

        return value;
      }

      /**
       * Reads bytes into the supplied buffer while enforcing the configured consumed-byte limit.
       */
      @Override
      public int read(byte[] value, int offset, int length) throws IOException {
        checkThreadOwner();
        Objects.checkFromIndexSize(offset, length, value.length);
        if (length == 0) {
          return 0;
        }

        final var read = super.read(value, offset, length);
        if (read > 0) {
          count(read);
        }

        return read;
      }

      /** Skips bytes by reading them through the same lifecycle and size guards. */
      @Override
      public long skip(long amount) throws IOException {
        if (amount <= 0) {
          return 0;
        }

        var skipped = 0L;
        final var buffer = new byte[(int) Math.min(amount, 8192)];
        while (skipped < amount) {
          final var read = read(buffer, 0, (int) Math.min(buffer.length, amount - skipped));
          if (read < 0) {
            break;
          }

          skipped += read;
        }

        return skipped;
      }

      /** Adds successfully read bytes to the consumed-byte total. */
      private void count(int amount) {
        consumed += amount;
        if (consumed > limit) {
          throw new ContentTooLargeException();
        }
      }
    };
  }

  /**
   * Creates a transport stream that records a prematurely ended body as a lost client.
   *
   * @return the unbounded transport request body
   */
  private InputStream clientInput() {
    return new FilterInputStream(Content.Source.asInputStream(delegate)) {
      /** Reads one byte and records a premature end of the body. */
      @Override
      public int read() throws IOException {
        try {
          return super.read();
        } catch (EOFException failure) {
          response.recordClientFailure(failure);
          throw failure;
        }
      }

      /** Reads bytes into the supplied buffer and records a premature end of the body. */
      @Override
      public int read(byte[] value, int offset, int length) throws IOException {
        try {
          return super.read(value, offset, length);
        } catch (EOFException failure) {
          response.recordClientFailure(failure);
          throw failure;
        }
      }
    };
  }

  /** Closes one streamed request input after framework handler finalization. */
  private void closeInput() {
    if (input != null) {
      try {
        input.close();
      } catch (IOException ignoredFailure) {
        // Transport cleanup continues after input-close failure.
      }
    }
  }

  /**
   * Reads the first multipart upload with the exact field name, or empty when absent. Nonmultipart
   * requests return empty without reading or claiming their body.
   *
   * @param name exact multipart field name
   * @return first upload, or empty
   * @throws IOException if multipart input cannot be parsed
   */
  public Optional<Upload> file(String name) throws IOException {
    final var selected = files(name);

    return selected.isEmpty() ? Optional.empty() : Optional.of(selected.getFirst());
  }

  /**
   * Reads multipart uploads for the exact field name in arrival order. Nonmultipart requests return
   * an empty list without reading or claiming their body.
   *
   * @param name exact multipart field name
   * @return immutable uploads, or an empty list
   * @throws IOException if multipart input cannot be parsed
   */
  public List<Upload> files(String name) throws IOException {
    return files().getOrDefault(Objects.requireNonNull(name), List.of());
  }

  /**
   * Reads every multipart upload by field name in arrival order. Nonmultipart requests return an
   * empty map without reading or claiming their body.
   *
   * @return immutable uploads grouped by field name
   * @throws IOException if multipart input cannot be parsed
   */
  public Map<String, List<Upload>> files() throws IOException {
    checkThreadOwner();
    if (files == null) {
      if (multipartLock == null) {
        files = Map.of();

        return files;
      }

      final var grouped = new LinkedHashMap<String, List<Upload>>();
      for (final var part : parts()) {
        if (part.getFileName() != null) {
          final var upload = new Upload(part, this::checkThreadOwner);
          uploads.add(upload);
          grouped.computeIfAbsent(part.getName(), ignored -> new ArrayList<>()).add(upload);
        }
      }
      grouped.replaceAll((ignoredString, values) -> List.copyOf(values));
      files = Collections.unmodifiableMap(grouped);
    }

    return files;
  }

  /**
   * Reports whether the request declares multipart form data.
   *
   * @return whether the Content-Type is multipart/form-data
   */
  private boolean isMultipart() {
    final var contentType = header(HttpHeaders.CONTENT_TYPE.value()).orElse("");
    final var multipartType = MediaType.MULTIPART_FORM_DATA.value();
    if (contentType.length() < multipartType.length()) {
      return false;
    }

    // Match String.trim() on the first token without copying it. The parser needs the full value.
    final var separator = contentType.indexOf(HttpCharacters.SEMICOLON_SIGN);
    var end = separator < 0 ? contentType.length() : separator;
    var start = 0;
    while (start < end && contentType.charAt(start) <= ' ') {
      start++;
    }
    while (end > start && contentType.charAt(end - 1) <= ' ') {
      end--;
    }

    return end - start == multipartType.length()
        && contentType.regionMatches(true, start, multipartType, 0, multipartType.length());
  }

  /**
   * Reads text multipart fields in arrival order.
   *
   * @return immutable text fields grouped by name
   * @throws IOException if multipart input cannot be parsed
   */
  private Map<String, List<String>> multipartFields() throws IOException {
    final var fields = new LinkedHashMap<String, List<String>>();
    for (final var part : parts()) {
      if (part.getFileName() == null) {
        checkMultipartFieldType(part);
        fields
            .computeIfAbsent(part.getName(), ignored -> new ArrayList<>())
            .add(part.getContentAsString(StandardCharsets.UTF_8));
      }
    }
    fields.replaceAll((ignoredString, values) -> List.copyOf(values));

    return Collections.unmodifiableMap(fields);
  }

  /**
   * Parses the multipart body once through Jetty's bounded parser.
   *
   * @return parsed parts
   * @throws IOException if parsing is interrupted or fails
   * @throws BadRequestException if multipart syntax is invalid
   * @throws ContentTooLargeException if a configured multipart limit is exceeded
   */
  private Iterable<MultiPart.Part> parts() throws IOException {
    claim(BodyRepresentation.MULTIPART);
    if (multipartPublished == null) {
      final var contentType = multipartContentType();
      final var parsed = new CompletableFuture<MultiPartFormData.Parts>();
      multipartPublished = parsed.thenApply(this::publishMultipart);

      try {
        MultiPartFormData.onParts(
            delegate,
            delegate,
            contentType,
            multipartConfig(),
            Promise.Invocable.toPromise(parsed));
      } catch (RuntimeException failure) {
        multipartPublished = null;
        if (failure instanceof IllegalArgumentException) {
          throw new BadRequestException("Malformed multipart input", failure);
        }

        throw failure;
      }
    }

    try {
      final var parts = multipartPublished.get();
      final var lock = Objects.requireNonNull(multipartLock);

      lock.lock();

      try {
        if (multipartClosed) {
          parts.close();
          throw new IOException("Multipart request completed before parsing finished");
        }
      } finally {
        lock.unlock();
      }

      return parts;
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while parsing multipart body", failure);
    } catch (ExecutionException failure) {
      // Jetty would rethrow the stored parsing failure after the reply and close the connection.
      delegate.removeAttribute(MultiPartFormData.class.getName());
      throw multipartFailure(failure);
    }
  }

  /**
   * Supplies Jetty with exactly the boundary checked here. Its parameter lookup is case-sensitive
   * and loses the distinction between quoted strings and HTTP tokens.
   *
   * @return parser-only content type, leaving the original request header untouched
   * @throws BadRequestException if the boundary is missing, ambiguous or malformed
   */
  private String multipartContentType() {
    final var contentType = header(HttpHeaders.CONTENT_TYPE.value()).orElseThrow();
    String boundary = null;

    try {
      final var parameters = HttpField.PARAMETER_TOKENIZER.tokenize(contentType);
      parameters.next(); // isMultipart() already matched the media type.
      while (parameters.hasNext()) {
        final var parameter = parameters.next();
        final var equals = parameter.indexOf('=');
        final var name = equals < 0 ? parameter : parameter.substring(0, equals);
        if (!"boundary".equalsIgnoreCase(name.trim())) {
          continue;
        }

        if (boundary != null || equals != "boundary".length()) {
          throw new BadRequestException();
        }

        boundary = multipartBoundary(parameter.substring(equals + 1));
      }
    } catch (IllegalArgumentException failure) {
      throw new BadRequestException(failure);
    }

    if (boundary == null) {
      throw new BadRequestException();
    }

    return "multipart/form-data; boundary=\"" + boundary + "\"";
  }

  /**
   * Checks HTTP parameter syntax before applying RFC 2046 section 5.1.1 to the decoded value.
   *
   * @param value boundary parameter including any quotes
   * @return case-preserving boundary without quotes
   * @throws BadRequestException if the boundary is invalid
   */
  private static String multipartBoundary(String value) {
    if (!value.startsWith("\"") && !HttpCharacters.isValidHttpToken(value)) {
      throw new BadRequestException();
    }

    final var boundary = HttpField.PARAMETER_TOKENIZER.unquote(value);
    if (boundary.endsWith(" ") || !MULTIPART_BOUNDARY.matcher(boundary).matches()) {
      throw new BadRequestException();
    }

    return boundary;
  }

  /**
   * Validates and publishes completed parser output as one atomic operation.
   *
   * @param parts completed parser output
   * @return the validated parser output
   * @throws CompletionException if multipart metadata is invalid
   */
  private MultiPartFormData.Parts publishMultipart(MultiPartFormData.Parts parts) {
    final var lock = Objects.requireNonNull(multipartLock);

    lock.lock();

    try {
      if (multipartClosed) {
        parts.close();

        return parts;
      }

      try {
        checkMultipartParts(parts);
      } catch (RuntimeException failure) {
        parts.close();
        throw new CompletionException(failure);
      }

      multipart = parts;
    } finally {
      lock.unlock();
    }

    return parts;
  }

  /**
   * Validates the required metadata for every multipart part before exposing it to handlers.
   *
   * @param parts parsed multipart parts
   * @throws BadRequestException if a part is missing required form-data metadata
   */
  private void checkMultipartParts(Iterable<MultiPart.Part> parts) {
    for (var part : parts) {
      final var parameters = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
      final var disposition =
          HttpField.getValueParameters(
              part.getHeaders().get(HttpHeaders.CONTENT_DISPOSITION.value()), parameters);
      if (!"form-data".equalsIgnoreCase(disposition)
          || part.getName() == null
          || part.getName().isEmpty()) {
        throw new BadRequestException("Malformed multipart part metadata");
      }
    }
  }

  /**
   * Requires text multipart fields to declare only UTF-8 when they declare a charset.
   *
   * @param part text field candidate
   * @throws UnsupportedMediaTypeException if the media type or charset is unsupported
   */
  private void checkMultipartFieldType(MultiPart.Part part) {
    final var parameters = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
    final var type =
        HttpField.getValueParameters(
            part.getHeaders().get(HttpHeaders.CONTENT_TYPE.value()), parameters);
    if (type != null && !MediaType.TEXT_PLAIN.value().equalsIgnoreCase(type)) {
      throw new UnsupportedMediaTypeException();
    }

    try {
      if (parameters.containsKey(CHARSET_PARAMETER)
          && !StandardCharsets.UTF_8.equals(Charset.forName(parameters.get(CHARSET_PARAMETER)))) {
        throw new UnsupportedMediaTypeException();
      }
    } catch (IllegalArgumentException failure) {
      throw new UnsupportedMediaTypeException(
          "Unsupported multipart field representation", failure);
    }
  }

  /**
   * Creates the configured Jetty parser settings for one request.
   *
   * @return bounded Jetty parser configuration
   */
  private MultiPartConfig multipartConfig() {
    final var builder = multipartConfigBuilder();
    builder.location(
        multipartOptions.getTemporaryDirectory() == null
            ? Path.of(System.getProperty("java.io.tmpdir"))
            : multipartOptions.getTemporaryDirectory());

    return builder.build();
  }

  /**
   * Creates a parser builder with this request's captured multipart limits.
   *
   * @return builder before the temporary-directory setting is applied
   */
  private MultiPartConfig.Builder multipartConfigBuilder() {
    return new MultiPartConfig.Builder()
        .maxSize(multipartOptions.getMaxBytes())
        .maxPartSize(multipartOptions.getMaxFileBytes())
        .maxParts(multipartOptions.getMaxParts())
        .maxHeadersSize(multipartOptions.getMaxPartHeadersBytes())
        .maxMemoryPartSize(multipartOptions.getMaxMemoryPartBytes());
  }

  /**
   * Isolates cleanup failures as Jetty does for separate completion listeners.
   *
   * @param failure original stream failure, if any
   * @param observer optional terminal observer
   */
  @SuppressWarnings(
      "java:S1181") // Match Jetty's isolation of completion listeners on fatal cleanup failures.
  private void completeMultipart(
      @Nullable Throwable failure, @Nullable Consumer<@Nullable Throwable> observer) {
    try {
      closeMultipart();
    } catch (RuntimeException | Error cleanup) {
      ExceptionUtil.addSuppressedIfNotAssociated(failure, cleanup);
      System.getLogger(Request.class.getName())
          .log(System.Logger.Level.WARNING, "Multipart cleanup failed", cleanup);
    } finally {
      if (observer != null) {
        observer.accept(failure);
      }
    }
  }

  /** Closes multipart temporary resources after Jetty completes the request exchange. */
  private void closeMultipart() {
    final var lock = Objects.requireNonNull(multipartLock);

    lock.lock();

    try {
      multipartClosed = true;
      for (final var upload : uploads) {
        upload.close();
      }

      if (multipart != null) {
        multipart.close();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Identifies the matched upgrade binding without trusting client-supplied Upgrade headers.
   *
   * @return whether routing selected a managed or native WebSocket handshake
   */
  boolean webSocket() {
    checkThreadOwner();

    return endpoint != null && endpoint.websocketFactory() != null;
  }

  /**
   * Returns the applicable known-length admission limit for this request representation.
   *
   * @return buffered-body or multipart aggregate limit
   */
  long maxBodyBytes() {
    checkThreadOwner();

    return multipartLock != null ? multipartOptions.getMaxBytes() : limit;
  }

  /** Revokes access and releases local application state without closing transport-owned input. */
  void finish() {
    finish(null);
  }

  /**
   * Retires the cache even when a previous cleanup step failed.
   *
   * @param failure pending cleanup failure, if any
   */
  void finish(@Nullable Throwable failure) {
    finished = true;
    closeInput();
    attributes = null;
    principal = null;

    try {
      releaseBodyPages(failure);
    } catch (RuntimeException cleanup) {
      System.getLogger(Request.class.getName())
          .log(System.Logger.Level.ERROR, "Request buffer release failed", cleanup);
    }
  }

  /**
   * Claims the request input for one mutually exclusive representation.
   *
   * @param requested requested body representation
   * @throws IllegalStateException if another representation already consumed the input
   */
  private void claim(BodyRepresentation requested) {
    if (representation != BodyRepresentation.UNREAD && representation != requested) {
      throw new IllegalStateException("Request body has already been consumed");
    }

    representation = requested;
  }

  /**
   * Requires a URL-encoded form with an absent or supported UTF-8 charset declaration.
   *
   * @throws UnsupportedMediaTypeException if the representation cannot be decoded as a form
   */
  private void checkFormType() {
    final var parameters = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);

    try {
      final var type =
          HttpField.getValueParameters(
              header(HttpHeaders.CONTENT_TYPE.value()).orElse(null), parameters);
      if (!MediaType.APPLICATION_FORM_URLENCODED.value().equalsIgnoreCase(type)) {
        throw new UnsupportedMediaTypeException();
      }

      if (parameters.containsKey(CHARSET_PARAMETER)) {
        final var charset = parameters.get(CHARSET_PARAMETER);
        if (charset == null || !StandardCharsets.UTF_8.equals(Charset.forName(charset))) {
          throw new UnsupportedMediaTypeException();
        }
      }
    } catch (IllegalArgumentException failure) {
      throw new UnsupportedMediaTypeException("Unsupported form representation", failure);
    }
  }

  /**
   * Uses Jetty's UTF-8 decoder with a pair limit, publishing no partial result on failure.
   *
   * @param encoded encoded query or form, or null for an absent query
   * @return deeply immutable parameters
   * @throws BadRequestException if decoding fails or the pair limit is exceeded
   */
  private Map<String, List<String>> parameters(@Nullable String encoded) {
    final var parsed = new LinkedHashMap<String, List<String>>();
    if (encoded != null) {
      try {
        UrlEncoded.decodeTo(
            encoded,
            (name, value) -> parsed.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value),
            StandardCharsets.UTF_8,
            maxParameters);
      } catch (IllegalArgumentException | IllegalStateException failure) {
        throw new BadRequestException("Malformed parameters or parameter limit exceeded", failure);
      }
    }

    parsed.replaceAll((ignoredString, values) -> List.copyOf(values));

    return Collections.unmodifiableMap(parsed);
  }

  /**
   * Enforces handler-thread ownership and rejects access after completion or failure.
   *
   * @throws IllegalStateException if accessed from another thread or after handler completion
   */
  final void checkThreadOwner() {
    if (!ownedByCurrentThread() || finished) {
      throw new IllegalStateException("Request is only available inside its handler");
    }
  }

  /** Tracks which public request representation consumed transport input. */
  private enum BodyRepresentation {
    UNREAD,
    BUFFERED,
    STREAMING,
    MULTIPART
  }

  /**
   * Codec-enabled request inheriting ordinary bytes, text, parameters and handler-scoped ownership.
   */
  public static final class Typed extends Request {
    private final Codec codec;

    /**
     * Creates the actual exchange and its typed response; no independent request state is copied.
     *
     * @param delegate native input
     * @param response native output
     * @param options exchange limits
     * @param completion transport completion
     * @param codec shared application conversion
     */
    Typed(
        org.eclipse.jetty.server.Request delegate,
        org.eclipse.jetty.server.Response response,
        Options options,
        Callback completion,
        Codec codec) {
      super(delegate, response, options, completion, Objects.requireNonNull(codec));
      this.codec = codec;
    }

    /**
     * Decodes the bounded body using the configured codec. Buffered, streaming and multipart access
     * retain their existing mutual exclusion. Each call decodes a fresh defensive copy.
     *
     * @param type concrete target class
     * @param <T> decoded type
     * @return nonnull decoded value
     * @throws Exception if bounded reading or conversion fails, without changing the failure type
     */
    @SuppressWarnings("java:S112") // User codecs share Handler's checked exception contract.
    public <T> T body(Class<T> type) throws Exception {
      checkThreadOwner();
      Objects.requireNonNull(type);

      return Objects.requireNonNull(codec.read(bodyBytes(), type), "Codec returned a null value");
    }

    /** {@inheritDoc} */
    @Override
    public Typed principal(@Nullable Principal value) {
      super.principal(value);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Typed attribute(String name, @Nullable Object value) {
      super.attribute(name, value);
      return this;
    }
  }
}
