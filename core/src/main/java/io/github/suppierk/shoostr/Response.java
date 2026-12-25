package io.github.suppierk.shoostr;

import io.github.suppierk.shoostr.http.Cookie;
import io.github.suppierk.shoostr.http.HttpCharacters;
import io.github.suppierk.shoostr.http.HttpHeaders;
import io.github.suppierk.shoostr.http.HttpMethods;
import io.github.suppierk.shoostr.http.HttpStatusCodes;
import io.github.suppierk.shoostr.http.MediaType;
import io.github.suppierk.shoostr.http.exceptions.AuthenticationRequiredException;
import io.github.suppierk.shoostr.http.exceptions.AuthorizationDeniedException;
import io.github.suppierk.shoostr.http.exceptions.NotAcceptableException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.compression.Compression;
import org.eclipse.jetty.compression.server.CompressionConfig;
import org.eclipse.jetty.compression.server.CompressionHandler;
import org.eclipse.jetty.compression.server.internal.CompressionResponse;
import org.eclipse.jetty.http.DateGenerator;
import org.eclipse.jetty.http.HttpDateTime;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MimeTypes;
import org.eclipse.jetty.http.PreEncodedHttpField;
import org.eclipse.jetty.http.QuotedQualityCSV;
import org.eclipse.jetty.http.SetCookieParser;
import org.eclipse.jetty.http.content.HttpContent;
import org.eclipse.jetty.http.content.ResourceHttpContent;
import org.eclipse.jetty.http.pathmap.PathMappings;
import org.eclipse.jetty.http.pathmap.PathSpecSet;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.io.IOResources;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.server.HttpStream;
import org.eclipse.jetty.server.Session;
import org.eclipse.jetty.session.AbstractSessionManager;
import org.eclipse.jetty.session.ManagedSession;
import org.eclipse.jetty.util.Blocker;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.IncludeExclude;
import org.eclipse.jetty.util.resource.Resource;
import org.eclipse.jetty.util.resource.ResourceFactory;
import org.jspecify.annotations.Nullable;

/** Finite output is staged until handler return. The framework owns close(). */
public sealed class Response implements AutoCloseable {
  static final String EVENT_STREAM_CONTENT_TYPE = "text/event-stream; charset=utf-8";

  // Avoid pool and callback costs for small bodies and fresh direct allocations above Jetty's
  // default pool limit.
  private static final int MIN_POOLED_BYTES = 16 * 1024;
  private static final int MAX_POOLED_BYTES = 64 * 1024;
  private static final byte[] EMPTY = new byte[0];
  private static final List<HttpHeaders> CORS_RESPONSE_HEADERS =
      List.of(
          HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS,
          HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS,
          HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, HttpHeaders.ACCESS_CONTROL_MAX_AGE);
  private static final ByteRange UNSATISFIABLE_RANGE = new ByteRange(-1, -1);
  private static final SetCookieParser COOKIE_PARSER = SetCookieParser.newInstance();

  private static final String WEAK_ENTITY_TAG_PREFIX = "W/";
  private static final String TEXT_CONTENT_TYPE = "text/plain; charset=utf-8";
  private static final String IDENTITY_ENCODING = "identity";
  private static final HttpField CONNECTION_UPGRADE =
      new HttpField(HttpHeader.CONNECTION, HttpHeader.UPGRADE.asString());
  private static final String CHUNKED_ENCODING = "chunked";
  private static final String CLOSE_CONNECTION = "close";
  private static final String BYTES_RANGES = "bytes";

  private static final HttpField TEXT =
      new PreEncodedHttpField(HttpHeaders.CONTENT_TYPE.value(), TEXT_CONTENT_TYPE);
  private static final HttpField COMPACT_TEXT =
      new PreEncodedHttpField(HttpHeaders.CONTENT_TYPE.value(), "text/plain;charset=utf-8");
  private static final HttpField JSON =
      new PreEncodedHttpField(HttpHeaders.CONTENT_TYPE.value(), "application/json");

  // Ordinary fields preserve Jetty's charset inference and protocol-specific encoding.
  private static final HttpField PLAIN = new HttpField(HttpHeader.CONTENT_TYPE, "text/plain");
  private static final HttpField HTML = new HttpField(HttpHeader.CONTENT_TYPE, "text/html");
  private static final HttpField BINARY =
      new HttpField(HttpHeader.CONTENT_TYPE, "application/octet-stream");
  private static final HttpField EVENT_STREAM =
      new HttpField(HttpHeader.CONTENT_TYPE, EVENT_STREAM_CONTENT_TYPE);

  private static final Map<HttpStatusCodes, byte[]> REASONS = reasons();

  private static final int HTTP_DATE_LENGTH = 29;
  private static final AtomicReference<Map.@Nullable Entry<String, Instant>> LAST_RESPONSE_DATE =
      new AtomicReference<>();

  private final org.eclipse.jetty.server.Response delegate;
  private final Options options;
  private final Callback completion;
  private final boolean head;
  private final Request request;

  private @Nullable Runnable beforeFlush;
  private @Nullable Runnable afterFlush;
  private State state;
  private byte[] body;
  private boolean bodySelected;
  private boolean sharedBody;
  // Finite bodies and pending stream batches are mutually exclusive.
  private RetainableByteBuffer.@Nullable Mutable snapshot;
  private @Nullable Stream stream;
  private boolean frameworkClosing;
  private boolean flushCallback;
  private boolean beforeFlushFailed;
  private boolean discardInputBeforeFlush;
  private boolean gating;
  private boolean eventStreamOnly;
  private boolean negotiatedByAccept;
  private @Nullable CompressionHandler compressionHandler;
  private boolean gzipExcludedByAccept;
  private boolean identityCodingHidden;
  private boolean identityUnacceptable;
  private boolean encodingUnacceptable;
  private boolean encodingRejected;
  private boolean fileSelected;
  private @Nullable HttpContent resourceContent;
  private @Nullable SeekableByteChannel resourceChannel;
  private long resourceOffset;
  private long resourceLength;
  private @Nullable String requiredAllow;
  private @Nullable String requiredUpgrade;
  private @Nullable String requiredChallenge;
  private int requiredChallengeStatus;
  private @Nullable HttpFields requiredCorsHeaders;
  private @Nullable Throwable afterFlushFailure;
  private @Nullable Throwable clientFailure;

  /**
   * Creates a response while its request is privately under construction. Retains the peer without
   * reading it; framework dispatch sees only the completed pair.
   *
   * @param delegate native output receiving headers and bytes
   * @param options validated response limits
   * @param completion callback completing the exchange exactly once
   * @param head whether the method suppresses response content
   * @param request the one request being paired with this response
   * @throws NullPointerException if a reference input is null
   */
  Response(
      org.eclipse.jetty.server.Response delegate,
      Options options,
      Callback completion,
      boolean head,
      Request request) {
    this.delegate = Objects.requireNonNull(delegate);
    this.options = Objects.requireNonNull(options);
    this.completion = Objects.requireNonNull(completion);
    this.head = head;
    this.request = Objects.requireNonNull(request);
    this.flushCallback = false;
    this.beforeFlushFailed = false;
    this.discardInputBeforeFlush = false;
    this.state = State.OPEN;
    this.body = EMPTY;
  }

  /**
   * Encodes the fixed reason phrases once for built-in error handling.
   *
   * @return UTF-8 bytes by status, shared only through read-only buffers
   */
  private static Map<HttpStatusCodes, byte[]> reasons() {
    final var reasons = new EnumMap<HttpStatusCodes, byte[]>(HttpStatusCodes.class);
    for (final var status : HttpStatusCodes.values()) {
      reasons.put(status, status.reasonPhrase().getBytes(StandardCharsets.UTF_8));
    }

    return reasons;
  }

  /**
   * Resolves the native compressor selected by Jetty's encoding and preference rules.
   *
   * @param handler active native compression handler
   * @param config native configuration matched for the outer request path
   * @param acceptEncoding raw field values at the compression handler's context boundary
   * @return selected native compressor, or null if no registered compressor matches
   */
  private static @Nullable Compression selectedCompressor(
      CompressionHandler handler, CompressionConfig config, List<String> acceptEncoding) {
    final var encoders = new TreeMap<String, Compression>(String.CASE_INSENSITIVE_ORDER);
    for (final var encoder : handler.getBeans(Compression.class)) {
      encoders.put(encoder.getEncodingName(), encoder);
    }

    final var parser = new QuotedQualityCSV();
    for (final var value : acceptEncoding) {
      parser.addValue(value);
    }

    final var matches = new ArrayList<String>();
    var wildcardAccepted = false;
    for (final var value : parser.getQualityValues()) {
      final var encoding = value.getValue();
      if (HttpCharacters.ASTERISK_STRING.equals(encoding)) {
        wildcardAccepted = value.isAcceptable();
      } else if (value.isAcceptable()
          && encoders.containsKey(encoding)
          && compressionEncodingAllowed(config, encoding)) {
        matches.add(encoding);
      }
    }

    if (matches.isEmpty()) {
      return wildcardCompressor(config, encoders, wildcardAccepted);
    }

    final var preferred = config.getCompressPreferredEncodings();
    final var selected =
        preferred.stream().filter(matches::contains).findFirst().orElse(matches.getFirst());

    return encoders.get(selected);
  }

  /**
   * Selects a compressor when the client accepts only a wildcard encoding.
   *
   * @param config selected native compression configuration
   * @param encoders available compressors by encoding name
   * @param wildcardAccepted whether the wildcard has positive quality
   * @return selected compressor, or null when none is permitted
   */
  private static @Nullable Compression wildcardCompressor(
      CompressionConfig config, Map<String, Compression> encoders, boolean wildcardAccepted) {
    if (!wildcardAccepted) {
      return null;
    }

    final var preferred = config.getCompressPreferredEncodings();
    String candidate;
    if (preferred.isEmpty()) {
      candidate = encoders.isEmpty() ? null : encoders.keySet().iterator().next();
    } else {
      candidate = preferred.stream().filter(encoders::containsKey).findFirst().orElse(null);
    }

    return candidate != null && compressionEncodingAllowed(config, candidate)
        ? encoders.get(candidate)
        : null;
  }

  /**
   * Applies a native configuration's encoding exclusions before includes.
   *
   * @param config selected native configuration
   * @param encoding candidate content coding
   * @return whether that coding remains enabled
   */
  private static boolean compressionEncodingAllowed(CompressionConfig config, String encoding) {
    return !config.getCompressExcludeEncodings().contains(encoding)
        && (config.getCompressIncludeEncodings().isEmpty()
            || config.getCompressIncludeEncodings().contains(encoding));
  }

  /**
   * Applies a native configuration's path exclusions and includes with Jetty's own matching.
   *
   * @param config selected native configuration
   * @param path outer request path
   * @return whether that path remains enabled
   */
  private static boolean compressionPathAllowed(CompressionConfig config, String path) {
    final var paths = new IncludeExclude<String>(PathSpecSet.class);
    config.getCompressIncludePaths().forEach(paths::include);
    config.getCompressExcludePaths().forEach(paths::exclude);

    return paths.test(path);
  }

  /**
   * Produces a safe dual-form attachment field under RFC 6266 and RFC 8187 conventions.
   *
   * @param filename caller-supplied attachment filename
   * @return complete Content-Disposition value
   * @throws IllegalArgumentException if the filename is empty or unsafe
   */
  private static String attachmentDisposition(String filename) {
    final var value = Objects.requireNonNull(filename);
    if (value.isEmpty()) {
      throw new IllegalArgumentException("Attachment filename cannot be empty");
    }

    final var fallback = new StringBuilder(value.length());
    for (var index = 0; index < value.length(); index++) {
      final var character = value.charAt(index);
      if (character < HttpCharacters.SPACE
          || character == HttpCharacters.DELETE_CONTROL
          || character == HttpCharacters.PATH_SEPARATOR
          || character == HttpCharacters.BACKSLASH) {
        throw new IllegalArgumentException("Attachment filename contains an unsafe character");
      }

      fallback.append(
          character <= HttpCharacters.TILDE && character != HttpCharacters.DOUBLE_QUOTE
              ? character
              : HttpCharacters.UNDERSCORE);
    }

    return "attachment; filename=\"" + fallback + "\"; filename*=UTF-8''" + encodedFilename(value);
  }

  /**
   * Percent-encodes non-attribute UTF-8 octets for the extended attachment filename.
   *
   * @param filename validated attachment filename
   * @return RFC 8187 encoded filename value
   */
  private static String encodedFilename(String filename) {
    final var encoded = new StringBuilder();
    for (final var value : filename.getBytes(StandardCharsets.UTF_8)) {
      final var octet = (char) Byte.toUnsignedInt(value);
      if (HttpCharacters.isValidHttpToken(octet)
          && octet != HttpCharacters.PERCENT_SIGN
          && octet != '\''
          && octet != HttpCharacters.ASTERISK) {
        encoded.append(octet);
      } else {
        encoded
            .append(HttpCharacters.PERCENT_SIGN)
            .append(Character.toUpperCase(Character.forDigit(octet >>> 4, 16)));
        encoded.append(
            Character.toUpperCase(Character.forDigit(octet & HttpCharacters.SHIFT_IN_CONTROL, 16)));
      }
    }

    return encoded.toString();
  }

  /**
   * Clamps resource metadata to the selected response date because a future Last-Modified value is
   * invalid for conditional comparison and caching.
   *
   * @param lastModified resource modification time
   * @param date response date
   * @return a usable modification time, or null when unavailable
   */
  private static @Nullable Instant effectiveLastModified(
      @Nullable Instant lastModified, Instant date) {
    if (lastModified == null) {
      return null;
    }

    return lastModified.isAfter(date) ? date : lastModified;
  }

  /**
   * Formats file metadata without applying GregorianCalendar's historical calendar cutover.
   *
   * @param instant last modification or response time
   * @return the HTTP date in GMT
   */
  private static String fileDate(Instant instant) {
    return instant.isBefore(Instant.EPOCH)
        ? HttpDateTime.format(instant)
        : DateGenerator.formatDate(instant);
  }

  /**
   * Creates a weak descriptor-relative entity tag without reading a mutable filesystem pathname.
   *
   * @param length selected representation length
   * @param lastModified selected resource modification time, independent of the response date
   * @return valid weak entity tag
   */
  private static String resourceTag(long length, Instant lastModified) {
    return WEAK_ENTITY_TAG_PREFIX
        + HttpCharacters.DOUBLE_QUOTE_STRING
        + length
        + HttpCharacters.DASH_STRING
        + lastModified.toEpochMilli()
        + HttpCharacters.DOUBLE_QUOTE_STRING;
  }

  /**
   * Removes a weak marker so cache validation compares the opaque tag value.
   *
   * @param value entity tag value
   * @return opaque-tag representation
   */
  private static String weakTag(String value) {
    return value.startsWith(WEAK_ENTITY_TAG_PREFIX) ? value.substring(2) : value;
  }

  /**
   * Validates the limited entity-tag syntax accepted for application-supplied validators.
   *
   * @param value candidate entity tag
   * @return whether the value is a strong or weak quoted entity tag
   */
  private static boolean entityTag(String value) {
    final var start = value.startsWith(WEAK_ENTITY_TAG_PREFIX) ? 2 : 0;
    if (value.length() <= start + 1
        || value.charAt(start) != HttpCharacters.DOUBLE_QUOTE
        || value.charAt(value.length() - 1) != HttpCharacters.DOUBLE_QUOTE) {
      return false;
    }

    for (var index = start + 1; index < value.length() - 1; index++) {
      final var character = value.charAt(index);
      if (character == HttpCharacters.DOUBLE_QUOTE
          || character < HttpCharacters.EXCLAMATION_MARK
          || character == HttpCharacters.DELETE_CONTROL
          || character > HttpCharacters.MAX_UNSIGNED_BYTE_VALUE) {
        return false;
      }
    }

    return true;
  }

  /**
   * Splits entity-tag list members without treating quoted opaque commas as list delimiters.
   *
   * @param values field values containing entity-tag lists
   * @return parsed list members
   */
  private static List<String> entityTags(List<String> values) {
    final var tags = new ArrayList<String>();
    final var current = new StringBuilder();
    var quoted = false;
    for (final var value : values) {
      for (var index = 0; index < value.length(); index++) {
        final var character = value.charAt(index);
        if (character == HttpCharacters.DOUBLE_QUOTE) {
          quoted = !quoted;
        }

        if (character == HttpCharacters.COMMA_SIGN && !quoted) {
          tags.add(current.toString().trim());
          current.setLength(0);
        } else {
          current.append(character);
        }
      }

      if (!current.isEmpty()) {
        tags.add(current.toString().trim());
        current.setLength(0);
      }
    }

    return tags;
  }

  /**
   * Parses a suffix interval after its leading hyphen.
   *
   * @param length full representation length
   * @param suffixText digits after the hyphen
   * @return selected range, unsatisfiable marker, or null for invalid syntax
   */
  private static @Nullable ByteRange suffixRange(long length, String suffixText) {
    if (!decimal(suffixText)) {
      return null;
    }

    final var suffix = Long.parseLong(suffixText);
    if (suffix <= 0 || length == 0) {
      return UNSATISFIABLE_RANGE;
    }

    return new ByteRange(Math.max(0, length - suffix), length - 1);
  }

  /**
   * Parses a first-last interval, including an omitted final position.
   *
   * @param length full representation length
   * @param firstText first byte position
   * @param lastText final byte position, or empty for the end of the representation
   * @return selected range, unsatisfiable marker, or null for invalid syntax
   */
  private static @Nullable ByteRange explicitRange(long length, String firstText, String lastText) {
    if (!decimal(firstText) || (!lastText.isEmpty() && !decimal(lastText))) {
      return null;
    }

    final var first = Long.parseLong(firstText);
    final var requestedLast = lastText.isEmpty() ? Long.MAX_VALUE : Long.parseLong(lastText);
    if (requestedLast < first) {
      return null;
    }

    if (first >= length) {
      return UNSATISFIABLE_RANGE;
    }

    return new ByteRange(first, Math.min(requestedLast, length - 1));
  }

  /**
   * Verifies that an HTTP numeric field uses only ASCII decimal digits.
   *
   * @param value candidate decimal text
   * @return whether the text is a nonempty unsigned decimal integer
   */
  private static boolean decimal(String value) {
    if (value.isEmpty()) {
      return false;
    }

    for (var index = 0; index < value.length(); index++) {
      if (value.charAt(index) < '0' || value.charAt(index) > '9') {
        return false;
      }
    }

    return true;
  }

  /**
   * Validates a mutable application field name while reserving framing for the framework.
   *
   * @param name proposed field name
   * @throws IllegalArgumentException if the name is invalid or controls HTTP framing
   */
  private static void validateHeaderName(String name) {
    Objects.requireNonNull(name);
    if (!HttpCharacters.isValidHttpToken(name)) {
      throw new IllegalArgumentException("Invalid header");
    }

    if (HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(name)
        || HttpHeaders.TRANSFER_ENCODING.equalsIgnoreCase(name)) {
      throw new IllegalArgumentException("HTTP framing is managed by the framework");
    }
  }

  /**
   * Rejects null values and invalid HTTP controls before values reach the transport.
   *
   * @param value proposed HTTP field value
   * @throws IllegalArgumentException if the value contains a control other than horizontal tab
   */
  private static void validateHeaderValue(String value) {
    Objects.requireNonNull(value);
    for (var index = 0; index < value.length(); index++) {
      final var character = value.charAt(index);
      if ((character < HttpCharacters.SPACE && character != HttpCharacters.TAB)
          || character == HttpCharacters.DELETE_CONTROL) {
        throw new IllegalArgumentException("Invalid header");
      }
    }
  }

  /**
   * Uses the transport parser to compare explicit cookie scopes without parsing attributes locally.
   *
   * @param field existing Set-Cookie field
   * @param cookie replacement cookie
   * @return whether the existing field has the same case-sensitive name/path and canonical domain
   */
  private static boolean matchesCookie(HttpField field, Cookie cookie) {
    final var previous = COOKIE_PARSER.parse(field.getValue());
    if (previous == null) {
      return false;
    }

    var domain = previous.getDomain();
    if (domain != null && domain.startsWith(HttpCharacters.DOT_STRING)) {
      domain = domain.substring(1);
    }

    return cookie.name().equals(previous.getName())
        && cookie.path().equals(previous.getPath())
        && (cookie.domain() == null ? domain == null : cookie.domain().equalsIgnoreCase(domain));
  }

  /**
   * Installs framework-owned callbacks around response submission and streaming writes.
   *
   * @param before callback before bytes are committed, or null when absent
   * @param after callback after submission, or null when absent
   */
  void flushHooks(@Nullable Runnable before, @Nullable Runnable after) {
    beforeFlush = before;
    afterFlush = after;
  }

  /**
   * Disables lifecycle callbacks after a pre-submission callback failure so error rendering can
   * complete through the normal exception mapper.
   */
  void disableFlushHooksAfterBeforeFailure() {
    if (!beforeFlushFailed) {
      return;
    }

    beforeFlushFailed = false;
    beforeFlush = null;
    afterFlush = null;
  }

  /**
   * Returns the application callback failure observed after a finite or file submission.
   *
   * @return callback failure, or null when post-flush observation succeeded
   */
  @Nullable Throwable afterFlushFailure() {
    return afterFlushFailure;
  }

  /**
   * Runs the pre-flush callback while prohibiting reentrant response mutation.
   *
   * @param last whether this flush ends the response
   * @param length bytes supplied by this flush when no Content-Length is staged
   * @throws NotAcceptableException if no acceptable content coding is available before commitment
   */
  private void notifyBeforeFlush(boolean last, long length) {
    if (beforeFlush != null) {
      flushCallback = true;

      try {
        beforeFlush.run();
      } catch (RuntimeException failure) {
        beforeFlushFailed = true;
        throw failure;
      } finally {
        flushCallback = false;
      }
    }

    if (compressionHandler != null
        && delegate.getStatus() == HttpStatusCodes.PARTIAL_CONTENT.value()
        && delegate.getHeaders().contains(HttpHeaders.CONTENT_RANGE.value())
        && !delegate.getHeaders().contains(HttpHeaders.CONTENT_ENCODING.value())) {
      delegate.getHeaders().put(HttpHeaders.CONTENT_ENCODING.value(), IDENTITY_ENCODING);
    }

    var contentEncoding = delegate.getHeaders().get(HttpHeaders.CONTENT_ENCODING.value());
    rejectNativeIdentity(last, length, contentEncoding);
    if (((encodingUnacceptable && contentEncoding == null)
            || (identityUnacceptable && IDENTITY_ENCODING.equalsIgnoreCase(contentEncoding)))
        && permitsBody()
        && successful()
        && !delegate.isCommitted()) {
      encodingRejected = true;
      throw new NotAcceptableException();
    }

    if (gzipExcludedByAccept && !head && permitsBody() && contentEncoding == null) {
      contentEncoding = IDENTITY_ENCODING;
      delegate.getHeaders().put(HttpHeaders.CONTENT_ENCODING.value(), IDENTITY_ENCODING);
    }

    configureHeadCompression();
    if (fileSelected && delegate.getStatus() == HttpStatusCodes.NOT_MODIFIED.value()) {
      // RFC 9110 section 15.4.5 leaves out metadata that does not guide a cache update. The staged
      // length can also differ from the compressed 200 response, which section 8.6 forbids.
      delegate.getHeaders().remove(HttpHeader.CONTENT_TYPE);
      delegate.getHeaders().remove(HttpHeader.CONTENT_LENGTH);
    }

    if (IDENTITY_ENCODING.equalsIgnoreCase(contentEncoding)) {
      hideIdentityCoding();
    }

    prepareInputBeforeFlush();
  }

  /** Runs the post-flush callback while prohibiting all response mutation. */
  private void notifyAfterFlush() {
    if (afterFlush == null) {
      return;
    }

    flushCallback = true;

    try {
      afterFlush.run();
    } finally {
      flushCallback = false;
    }
  }

  /**
   * Returns the native output for framework-owned matched-lifecycle dispatch.
   *
   * @return transport-owned output
   */
  org.eclipse.jetty.server.Response nativeResponse() {
    return delegate;
  }

  /**
   * Records the native response compressor for this exchange.
   *
   * @param handler Jetty compressor installed around application dispatch
   */
  void compression(CompressionHandler handler) {
    compressionHandler = Objects.requireNonNull(handler);
  }

  /**
   * Records a gzip rejection that must override Jetty's wildcard encoding selection.
   *
   * @param excluded whether the request explicitly rejects gzip despite accepting a wildcard
   */
  void gzipExcludedByAccept(boolean excluded) {
    gzipExcludedByAccept = excluded;
  }

  /**
   * Records that neither framework-supported content coding is acceptable to the client.
   *
   * @param unacceptable whether both gzip and identity have zero effective quality
   */
  void encodingUnacceptable(boolean unacceptable) {
    encodingUnacceptable = unacceptable;
  }

  /**
   * Records whether an explicit identity content coding would violate the request preference.
   *
   * @param unacceptable whether identity has zero effective quality
   */
  void identityUnacceptable(boolean unacceptable) {
    identityUnacceptable = unacceptable;
  }

  /**
   * Reports a pre-commit content-coding rejection to the framework error path.
   *
   * @return whether this response rejected the client's encodings
   */
  boolean encodingRejected() {
    return encodingRejected;
  }

  /**
   * Sends an empty 406 after a pre-commit encoding rejection, preserving cache variation.
   *
   * @throws IOException if transport completion fails
   */
  void emptyEncodingError() throws IOException {
    encodingUnacceptable = false;
    reset(HttpStatusCodes.NOT_ACCEPTABLE);
    vary(HttpHeaders.ACCEPT_ENCODING);
    complete();
  }

  /**
   * Keeps this response uncompressed when application-wide compression is enabled. The identity
   * content coding staged here tells Jetty to leave the body unchanged and is never sent. Call
   * before streaming starts.
   *
   * @return this response
   * @throws IllegalStateException if the response is no longer open for mutation
   */
  public Response disableCompression() {
    return setHeader(HttpHeaders.CONTENT_ENCODING.value(), IDENTITY_ENCODING);
  }

  /**
   * Gives a HEAD response the content coding and framing of the corresponding GET response. Jetty
   * compresses only bodies it transfers, so a file repeats its choice here. The length of any other
   * representation stays unknown.
   */
  private void configureHeadCompression() {
    final var handler = compressionHandler;
    if (handler == null || !head) {
      return;
    }

    vary(HttpHeaders.ACCEPT_ENCODING);
    if (fileSelected
        && !stageFileCoding(handler)
        && delegate.getHeaders().contains(HttpHeader.CONTENT_LENGTH)) {
      return;
    }

    delegate.getHeaders().remove(HttpHeader.CONTENT_LENGTH);
    if (permitsBody()
        && nativeRequest().getConnectionMetaData().getHttpVersion() == HttpVersion.HTTP_1_1) {
      delegate.getHeaders().put(HttpHeader.TRANSFER_ENCODING, CHUNKED_ENCODING);
    }
  }

  /**
   * Stages the fields Jetty would add while compressing the selected file for GET.
   *
   * @param handler active native compression handler
   * @return whether GET would send a compressed body
   * @throws NotAcceptableException if GET would send identity bytes that the client rejects
   */
  private boolean stageFileCoding(CompressionHandler handler) {
    final var headers = delegate.getHeaders();
    final var notModified = delegate.getStatus() == HttpStatusCodes.NOT_MODIFIED.value();
    if ((!successful() && !notModified) || headers.contains(HttpHeader.CONTENT_ENCODING)) {
      return false;
    }

    final var compressor = fileCompressor(handler);
    if (compressor == null) {
      if (identityUnacceptable && !notModified) {
        encodingRejected = true;
        throw new NotAcceptableException();
      }

      return false;
    }

    final var tag = headers.get(HttpHeader.ETAG);
    if (tag != null) {
      headers.put(HttpHeader.ETAG, compressor.etag(tag));
    }

    if (!notModified) {
      headers.put(compressor.getContentEncodingField());
    }

    return !notModified;
  }

  /**
   * Repeats Jetty's request matching for GET, which its handler skips for HEAD.
   *
   * @param handler active native compression handler
   * @return compressor for the selected file, or null if GET leaves it unchanged
   */
  private @Nullable Compression fileCompressor(CompressionHandler handler) {
    final var transportRequest = org.eclipse.jetty.server.Request.unWrap(nativeRequest());
    final var path = org.eclipse.jetty.server.Request.getPathInContext(transportRequest);
    final var match = Objects.requireNonNull(handler.getBean(PathMappings.class)).getMatched(path);
    if (gzipExcludedByAccept || match == null) {
      return null;
    }

    final var config = (CompressionConfig) match.getResource();
    if (!config.isCompressMethodSupported(HttpMethods.GET.value())
        || !compressionPathAllowed(config, path)) {
      return null;
    }

    return representationCompressor(handler, config, transportRequest, resourceLength);
  }

  /**
   * Keeps the identity coding off the wire, where RFC 9110 section 8.4.1 rules it out. Jetty reads
   * the field to leave a body unchanged, so it goes away only once that choice is final. An
   * accepted WebSocket handshake commits without the ordinary flush steps and calls this itself.
   */
  void hideIdentityCoding() {
    if (identityCodingHidden
        || delegate.isCommitted()
        || !namesOnlyIdentityCoding(delegate.getHeaders())) {
      return;
    }

    identityCodingHidden = true;
    nativeRequest()
        .addHttpStreamWrapper(httpStream ->
            new HttpStream.Wrapper(httpStream) {
              /** {@inheritDoc} */
              @Override
              public void prepareResponse(HttpFields.Mutable headers) {
                if (namesOnlyIdentityCoding(headers)) {
                  headers.remove(HttpHeader.CONTENT_ENCODING);
                }

                super.prepareResponse(headers);
              }
            });
  }

  /**
   * Recognizes a response whose only declared content coding changes nothing.
   *
   * @param headers response fields
   * @return whether identity is the sole content coding
   */
  private static boolean namesOnlyIdentityCoding(HttpFields headers) {
    final var codings = headers.getValuesList(HttpHeader.CONTENT_ENCODING);

    return codings.size() == 1 && IDENTITY_ENCODING.equalsIgnoreCase(codings.getFirst());
  }

  /**
   * Rejects an implicit identity body when Jetty's selected compressor will leave it unchanged.
   *
   * @param last whether this flush ends the response
   * @param length bytes supplied by this flush when no Content-Length is staged
   * @param contentEncoding current explicit coding, or null
   * @throws NotAcceptableException if Jetty would emit explicitly rejected identity bytes
   */
  private void rejectNativeIdentity(boolean last, long length, @Nullable String contentEncoding) {
    final var handler = compressionHandler;
    if (handler == null
        || !identityUnacceptable
        || head
        || contentEncoding != null
        || !permitsBody()
        || !successful()
        || delegate.isCommitted()) {
      return;
    }

    // Jetty returns null for an absent wrapper; declare that contract for the generic result.
    final var selected =
        org.eclipse.jetty.server.Response.<@Nullable CompressionResponse>as(
            delegate, CompressionResponse.class);
    if (selected == null) {
      encodingRejected = true;
      throw new NotAcceptableException();
    }

    final var mappings = handler.getBean(PathMappings.class);
    final var match =
        Objects.requireNonNull(mappings)
            .getMatched(org.eclipse.jetty.server.Request.getPathInContext(selected.getRequest()));
    final var config = (CompressionConfig) Objects.requireNonNull(match).getResource();
    var contentLength = delegate.getHeaders().getLongField(HttpHeader.CONTENT_LENGTH);
    if (contentLength < 0 && last) {
      contentLength = length;
    }

    if (representationCompressor(handler, config, selected.getRequest(), contentLength) == null) {
      encodingRejected = true;
      throw new NotAcceptableException();
    }
  }

  /**
   * Resolves the compressor Jetty applies to the staged media type and length.
   *
   * @param handler active native compression handler
   * @param config native configuration matched for the outer request path
   * @param request request at the compression handler's context boundary
   * @param length representation length, or a negative value when unknown
   * @return selected compressor, or null if the representation stays unchanged
   */
  private @Nullable Compression representationCompressor(
      CompressionHandler handler,
      CompressionConfig config,
      org.eclipse.jetty.server.Request request,
      long length) {
    final var contentType = delegate.getHeaders().get(HttpHeaders.CONTENT_TYPE.value());
    if (contentType != null
        && !config.isCompressMimeTypeSupported(
            MimeTypes.getContentTypeWithoutCharset(contentType))) {
      return null;
    }

    final var compressor =
        selectedCompressor(
            handler, config, request.getHeaders().getValuesList(HttpHeader.ACCEPT_ENCODING));

    return compressor == null || (length >= 0 && length < compressor.getMinCompressSize())
        ? null
        : compressor;
  }

  /**
   * Recognizes the statuses whose bodies Jetty may compress.
   *
   * @return whether the status is unset or successful
   */
  private boolean successful() {
    final var status = delegate.getStatus();

    return status == 0 || (status >= 200 && status < 300);
  }

  /**
   * Retains the router-derived Allow field through a generated 405 renderer and its flushes.
   *
   * @param value allowed methods rendered as an HTTP field value
   */
  void requiredAllow(String value) {
    requiredAllow = Objects.requireNonNull(value);
    delegate.getHeaders().put(HttpHeaders.ALLOW.value(), value);
  }

  /**
   * Retains the protocol offered by a generated 426 through its renderer and flushes.
   *
   * @param protocol upgrade protocol, which also requires the matching connection option
   */
  void requiredUpgrade(String protocol) {
    requiredUpgrade = Objects.requireNonNull(protocol);
    stageUpgrade(protocol);
  }

  /**
   * Stages an HTTP/1.1 upgrade offer while keeping other connection options.
   *
   * @param protocol upgrade protocol
   */
  private void stageUpgrade(String protocol) {
    delegate.getHeaders().put(HttpHeader.UPGRADE, protocol);
    delegate.getHeaders().ensureField(CONNECTION_UPGRADE);
  }

  /**
   * Preserves a required authentication challenge through global error rendering.
   *
   * @param failure application failure, which may require an authentication challenge
   */
  void requiredChallenge(Throwable failure) {
    if (failure instanceof AuthenticationRequiredException authentication) {
      requiredChallenge = authentication.challenge();
      requiredChallengeStatus = HttpStatusCodes.UNAUTHORIZED.value();
    } else if (failure instanceof AuthorizationDeniedException authorization) {
      requiredChallenge = authorization.challenge();
      requiredChallengeStatus = HttpStatusCodes.FORBIDDEN.value();
    }
  }

  /**
   * Retains selected CORS fields through error resets and application response mutation.
   *
   * @param headers immutable policy-selected fields, including cache variation
   */
  void corsHeaders(HttpFields headers) {
    requiredCorsHeaders = headers;
  }

  /** Restores required security, routing and cache fields before transport submission. */
  void protectRequiredHeaders() {
    // A wrapper may defer commitment beyond the first flush.
    if (requiredCorsHeaders != null && (state != State.STREAMING || !delegate.isCommitted())) {
      protectCorsHeaders(requiredCorsHeaders);
    }

    if (requiredChallenge != null && delegate.getStatus() == requiredChallengeStatus) {
      delegate.getHeaders().put(HttpHeaders.WWW_AUTHENTICATE.value(), requiredChallenge);
    }

    if (requiredAllow != null) {
      delegate.getHeaders().put(HttpHeaders.ALLOW.value(), requiredAllow);
    }

    if (requiredUpgrade != null
        && delegate.getStatus() == HttpStatusCodes.UPGRADE_REQUIRED.value()) {
      stageUpgrade(requiredUpgrade);
    }
  }

  /**
   * Restores only policy-approved sharing grants and merges cache variation without widening it.
   *
   * @param fields immutable CORS decision for this invocation
   */
  private void protectCorsHeaders(HttpFields fields) {
    for (final var header : CORS_RESPONSE_HEADERS) {
      delegate.getHeaders().remove(header.value());
    }

    final var existing = delegate.getHeaders().getValuesList(HttpHeaders.VARY.value());
    for (var index = 0; index < fields.size(); index++) {
      final var field = fields.getField(index);
      if (field.getHeader() == HttpHeader.VARY) {
        mergeVary(existing, field);
      } else {
        delegate.getHeaders().put(field);
      }
    }
  }

  /**
   * Appends a required field only if neither its name nor a wildcard is already present.
   *
   * @param existing original Vary lines
   * @param required one required field
   */
  private void mergeVary(List<String> existing, HttpField required) {
    for (final var value : existing) {
      for (final var token : value.split(HttpCharacters.COMMA_SIGN_STRING, -1)) {
        final var name = token.trim();
        if (HttpCharacters.ASTERISK_STRING.equals(name)
            || required.getValue().equalsIgnoreCase(name)) {
          return;
        }
      }
    }

    delegate.getHeaders().add(required);
  }

  /**
   * Stages built-in text with the same checks as application text.
   *
   * @param value shared UTF-8 bytes owned by the framework
   */
  final void generated(byte[] value) {
    stageBody(TEXT_CONTENT_TYPE, value, true);
    sharedBody = true;
  }

  /**
   * Stages a UTF-8 plain-text response until the handler returns.
   *
   * @param value response text
   * @return this response
   * @throws NullPointerException if value is null
   */
  public Response text(String value) {
    Objects.requireNonNull(value);

    return stageBody(TEXT_CONTENT_TYPE, value.getBytes(StandardCharsets.UTF_8), true);
  }

  /**
   * Stages plain text encoded with the selected charset and matching Content-Type metadata until
   * the handler returns. Malformed and unmappable input uses the charset's replacement bytes, as
   * defined by {@link String#getBytes(Charset)}.
   *
   * @param value response text
   * @param charset encoding used for the response bytes
   * @return this response
   * @throws NullPointerException if value or charset is null
   * @throws IllegalArgumentException if the charset name requires HTTP quoting or the encoded body
   *     exceeds the configured limit
   * @throws IllegalStateException if the response is unavailable for finite output
   */
  public Response text(String value, Charset charset) {
    Objects.requireNonNull(value);
    Objects.requireNonNull(charset);
    final var contentType =
        StandardCharsets.UTF_8.equals(charset)
            ? TEXT_CONTENT_TYPE
            : MediaType.TEXT_PLAIN.withCharset(charset).value();
    requireEncodedBody(contentType);

    return stageBody(contentType, value.getBytes(charset), Request.isStandardCharset(charset));
  }

  /**
   * Selects one candidate compatible with the request's Accept field and marks this response as
   * varying by Accept. The returned candidate only labels bytes; callers remain responsible for
   * generating and sending the representation. A missing Accept field selects the first candidate.
   *
   * @param first most preferred representation this handler can generate
   * @param additional other representations, in server preference order, or null for none
   * @return selected original candidate
   * @throws NotAcceptableException if an explicit Accept field excludes every candidate
   * @throws io.github.suppierk.shoostr.http.exceptions.BadRequestException if an Accept field is
   *     malformed
   * @throws NullPointerException if first or an additional candidate is null
   * @throws IllegalStateException if the response is unavailable for mutation
   */
  public MediaType negotiate(MediaType first, MediaType @Nullable ... additional) {
    require(State.OPEN);
    Objects.requireNonNull(first);
    if (additional != null) {
      for (final var candidate : additional) {
        Objects.requireNonNull(candidate);
      }
    }

    final var fields = request.headers(HttpHeaders.ACCEPT.value());
    if (fields.isEmpty()) {
      variedByAccept();

      return first;
    }

    final var selected = AcceptNegotiation.select(fields, first, additional);
    variedByAccept();
    if (selected != null) {
      return selected;
    }

    throw new NotAcceptableException();
  }

  /** Marks a successful Accept decision so generated error responses retain their Vary fields. */
  private void variedByAccept() {
    varyAccept();
    negotiatedByAccept = true;
  }

  /** Adds Accept to Vary once while preserving an existing wildcard or field spelling. */
  private void varyAccept() {
    vary(HttpHeaders.ACCEPT);
  }

  /**
   * Adds one request field to Vary without replacing existing fields or a wildcard.
   *
   * @param header request field controlling the selected response representation
   */
  private void vary(HttpHeaders header) {
    for (final var value : delegate.getHeaders().getValuesList(HttpHeaders.VARY.value())) {
      for (final var token : value.split(HttpCharacters.COMMA_SIGN_STRING, -1)) {
        final var field = token.trim();
        if (HttpCharacters.ASTERISK_STRING.equals(field) || header.equalsIgnoreCase(field)) {
          return;
        }
      }
    }

    delegate.getHeaders().add(HttpHeaders.VARY.value(), header.value());
  }

  /**
   * Stages encoded bytes, copied so later caller mutation cannot change them.
   *
   * @param contentType response media type
   * @param value encoded body
   * @return this response
   * @throws IllegalArgumentException if the body exceeds the configured limit
   * @throws IllegalStateException if file output is already selected
   */
  public Response body(String contentType, byte[] value) {
    return stageBody(contentType, value, false);
  }

  /**
   * Stages caller-encoded bytes with typed media metadata, without transcoding or serialization.
   *
   * @param contentType response media type, including any caller-selected charset
   * @param value encoded body, copied before returning
   * @return this response
   * @throws NullPointerException if contentType or value is null
   * @throws IllegalArgumentException if the body exceeds the configured limit
   */
  public Response body(MediaType contentType, byte[] value) {
    return body(Objects.requireNonNull(contentType).value(), value);
  }

  /**
   * Stages an encoded body after validating the selection and byte limit.
   *
   * @param contentType media type for the response
   * @param value encoded bytes
   * @param owned whether only Shoostr can access the encoded bytes
   * @return this response
   * @throws IllegalArgumentException if the body exceeds the configured limit
   * @throws IllegalStateException if finite output is unavailable
   */
  private Response stageBody(String contentType, byte[] value, boolean owned) {
    requireBodySelection();

    Objects.requireNonNull(value);
    if (value.length > options.getMaxResponseBytes()) {
      throw new IllegalArgumentException("Finite response exceeds limit");
    }

    contentType(contentType);

    if (!owned && !head && value.length >= MIN_POOLED_BYTES && value.length <= MAX_POOLED_BYTES) {
      final var copied = copySnapshot(value, value.length, value.length);

      discardBody();
      snapshot = copied;
    } else {
      final var copied = owned ? value : value.clone();

      discardBody();
      body = copied;
    }

    bodySelected = true;
    return this;
  }

  /**
   * Copies borrowed bytes into the request's Jetty pool before publishing a new selection.
   *
   * @param value source bytes
   * @param length prefix to preserve
   * @param capacity space for the entire pending write
   * @return the staged buffer owned by this response
   */
  private RetainableByteBuffer.Mutable copySnapshot(byte[] value, int length, int capacity) {
    final var buffer = nativeRequest().getComponents().getByteBufferPool().acquire(capacity, true);

    var copied = false;

    try {
      buffer.put(value, 0, length);
      copied = true;
      return buffer;
    } finally {
      if (!copied) {
        buffer.release();
      }
    }
  }

  /**
   * Returns the size of the selected representation.
   *
   * @return staged byte count
   */
  private int bodyLength() {
    return snapshot == null ? body.length : snapshot.remaining();
  }

  /** Releases unsubmitted storage, including output abandoned by a native upgrade. */
  final void discardBody() {
    bodySelected = false;
    sharedBody = false;
    body = EMPTY;
    if (snapshot != null) {
      final var discarded = snapshot;
      snapshot = null;
      discarded.release();
    }
  }

  /**
   * Validates finite output admission before caller-supplied encoding or codec conversion, without
   * changing headers.
   *
   * @param contentType caller-selected response media type
   * @throws IllegalStateException if the phase, thread or selected file prohibits finite output
   */
  final void requireEncodedBody(String contentType) {
    requireBodySelection();

    validateHeaderValue(contentType);
  }

  /**
   * Streams an application-owned input source through the bounded response buffer and closes it
   * before this method returns, including when transport output fails.
   *
   * @param source application input source
   * @param contentType response media type
   * @return this response
   * @throws IOException if reading or output fails
   * @throws IllegalStateException if file output is already selected
   */
  public Response input(InputStream source, String contentType) throws IOException {
    Objects.requireNonNull(source);

    try (source) {
      requireBodySelection();

      if (!permitsBody()) {
        return this;
      }

      if (head) {
        contentType(contentType);
        // GET can replace an empty selection with a stream whose length is unknown.
        bodySelected = bodyLength() != 0;
        return this;
      }

      final var output = startStream(contentType);
      final var buffer = new byte[options.getStreamBufferBytes()];
      for (var read = 0; (read = source.read(buffer)) >= 0; ) {
        if (read > 0) {
          output.checkWritable();
          // A flush hook can mutate the source's read buffer before we copy the suffix.
          final var crossesFlush = read < buffer.length && read > buffer.length - output.used;
          output.copyRange(crossesFlush ? Arrays.copyOf(buffer, read) : buffer, 0, read);
        }
      }

      return this;
    }
  }

  /**
   * Requires an open response with no selected file before accepting body output.
   *
   * @throws IllegalStateException if the phase, thread or selected file prohibits output
   */
  private void requireBodySelection() {
    require(State.OPEN);
    if (fileSelected) {
      throw new IllegalStateException("Response already has file output");
    }
  }

  /**
   * Stages a default-filesystem file for framework-owned Jetty transfer after handler return. The
   * selected file must remain readable until the terminal transport callback. Transfer failures are
   * reported by that callback rather than this method once staging succeeds.
   *
   * @param source application-selected file
   * @param contentType response media type
   * @return this response
   * @throws IOException if opening, reading, or output fails
   * @throws IllegalArgumentException if an application-supplied ETag is invalid
   * @throws IllegalStateException if finite, resource, or gate output is already pending
   */
  public Response file(Path source, String contentType) throws IOException {
    final var resource = Objects.requireNonNull(source);
    requireFileSelection();

    final var attributes = fileAttributes(resource);
    if (!FileSystems.getDefault().equals(resource.getFileSystem())) {
      throw new IOException("Only default-filesystem paths are supported");
    }

    // Jetty probes nonzero offsets before its path copier owns cleanup. Keep that probe
    // independent of the connector pool, which may reject an acquisition.
    final var buffers =
        nativeRequest().getHeaders().contains(HttpHeader.RANGE) ? null : pathBuffers();
    final var absolute = resource.toAbsolutePath();
    if (attributes != null && absolute.equals(absolute.normalize())) {
      return resource(new FileSnapshot(absolute, attributes, buffers), contentType);
    }

    return resource(ResourceFactory.root().newResource(resource), contentType, buffers);
  }

  /**
   * Validates the selected file and shares its metadata within this selection.
   *
   * @param path application-selected path
   * @return ordinary file attributes, or null when Jetty needs separate link and target metadata
   * @throws IOException if the path does not identify a readable regular file
   */
  private static @Nullable BasicFileAttributes fileAttributes(Path path) throws IOException {
    try {
      final var attributes =
          Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (attributes.isRegularFile() && Files.isReadable(path)) {
        return attributes;
      }

      // Jetty uses the link's own modification time but the target's length and ETag.
      if (attributes.isSymbolicLink() && Files.isRegularFile(path) && Files.isReadable(path)) {
        return null;
      }
    } catch (IOException ignored) {
      // Preserve the path-independent failure previously produced by Files.isRegularFile.
    }

    throw new IOException("Expected a readable regular file");
  }

  /** A point-in-time file view for Jetty's validator and transfer helpers. */
  private static final class FileSnapshot extends Resource {
    private final Path file;
    private final BasicFileAttributes attributes;
    private final ByteBufferPool.@Nullable Sized buffers;
    private final boolean transfer;

    /**
     * Captures a validated absolute path and its selection metadata.
     *
     * @param file selected file
     * @param attributes metadata read during selection
     * @param buffers pool policy for the selected interval
     */
    private FileSnapshot(
        Path file, BasicFileAttributes attributes, ByteBufferPool.@Nullable Sized buffers) {
      this.file = file;
      this.attributes = attributes;
      this.buffers = buffers;
      this.transfer = false;
    }

    /**
     * Rechecks the target after handler return so Jetty can clamp a shorter replacement.
     *
     * @param selection metadata used to stage the response
     * @throws IOException if the file is no longer available
     */
    private FileSnapshot(FileSnapshot selection) throws IOException {
      this.file = selection.file;
      this.attributes = Files.readAttributes(file, BasicFileAttributes.class);
      this.buffers = selection.buffers;
      this.transfer = true;
    }

    /** {@inheritDoc} */
    @Override
    public @Nullable Path getPath() {
      // Jetty uses the snapshot for the weak tag and the path for its native copier.
      return transfer ? file : null;
    }

    /** {@inheritDoc} */
    @Override
    public String getName() {
      return file.toString();
    }

    /** {@inheritDoc} */
    @Override
    public String getFileName() {
      return file.getFileName().toString();
    }

    /** {@inheritDoc} */
    @Override
    public URI getURI() {
      return file.toUri();
    }

    /** {@inheritDoc} */
    @Override
    public boolean exists() {
      return true;
    }

    /** {@inheritDoc} */
    @Override
    public boolean isDirectory() {
      return attributes.isDirectory();
    }

    /** {@inheritDoc} */
    @Override
    public boolean isReadable() {
      return Files.isReadable(file);
    }

    /** {@inheritDoc} */
    @Override
    public long length() {
      return attributes.size();
    }

    /** {@inheritDoc} */
    @Override
    public Instant lastModified() {
      return attributes.lastModifiedTime().toInstant();
    }

    /** {@inheritDoc} */
    @Override
    public Resource resolve(String subUriPath) {
      return ResourceFactory.root().newResource(file).resolve(subUriPath);
    }
  }

  /**
   * Preserves the first write boundary if a file is truncated after selection. Jetty fills the path
   * copier's entire backing buffer before writing, even if a pool rounds the size up.
   *
   * @return transfer buffers with the original path copier capacity
   */
  private ByteBufferPool.Sized pathBuffers() {
    final var pool = nativeRequest().getComponents().getByteBufferPool();
    return new ByteBufferPool.Sized(pool, true, ByteBufferPool.SIZED_NON_POOLING.getSize()) {
      /**
       * Borrows a buffer if its capacity matches the path copier's original write size.
       *
       * @return an exact-size pooled buffer or Jetty's unpooled fallback
       */
      @Override
      public RetainableByteBuffer.Mutable acquire() {
        final var buffer = super.acquire();
        if (buffer.getByteBuffer().capacity() == getSize()) {
          return buffer;
        }

        buffer.release();
        return ByteBufferPool.SIZED_NON_POOLING.acquire();
      }
    };
  }

  /**
   * Stages a file download and supplies both legacy ASCII and UTF-8 attachment filenames.
   *
   * @param source application-selected file
   * @param contentType response media type
   * @param filename attachment filename presented to clients
   * @return this response
   * @throws IOException if opening, reading, or output fails
   * @throws IllegalArgumentException if the filename has a control or path-separator character
   * @throws IllegalStateException if finite, resource, or gate output is already pending
   */
  public Response attachment(Path source, String contentType, String filename) throws IOException {
    final var disposition = attachmentDisposition(filename);
    file(source, contentType);

    return setHeader(HttpHeaders.CONTENT_DISPOSITION.value(), disposition);
  }

  /**
   * Stages one framework-selected Jetty resource for transfer after handler return.
   *
   * @param resource readable resource selected by framework infrastructure
   * @param contentType response media type
   * @return this response
   * @throws IOException if metadata is unavailable
   * @throws IllegalStateException if finite, resource, or gate output is already pending
   * @throws IllegalArgumentException if a selected entity tag is invalid
   */
  Response resource(Resource resource, String contentType) throws IOException {
    return resource(resource, contentType, null);
  }

  /**
   * Stages metadata and selects the interval before Jetty opens the resource.
   *
   * @param resource selected file or classpath resource
   * @param contentType response media type
   * @param buffers transfer buffers, or null for Jetty's default resource policy
   * @return this response
   * @throws IOException if metadata is unavailable
   * @throws IllegalArgumentException if the entity tag is invalid
   */
  private Response resource(
      Resource resource, String contentType, ByteBufferPool.@Nullable Sized buffers)
      throws IOException {
    Objects.requireNonNull(resource);
    requireFileSelection();

    fileSelected = true;
    final var content = new ResourceHttpContent(resource, contentType, buffers);
    final var length = content.getContentLengthValue();
    if (length < 0) {
      throw new IOException("File length is unavailable");
    }

    contentType(contentType);
    final var lastModified =
        effectiveLastModified(content.getLastModifiedInstant(), responseDate());
    resourceHeaders(content, lastModified);
    delegate.getHeaders().put(HttpHeaders.ACCEPT_RANGES.value(), BYTES_RANGES);
    delegate.getHeaders().put(HttpHeader.CONTENT_LENGTH, length);
    final var tag = delegate.getHeaders().get(HttpHeaders.ETAG.value());
    if (tag != null && !entityTag(tag)) {
      throw new IllegalArgumentException("Invalid entity tag");
    }

    if (selectResourceInterval(length, tag, lastModified)) {
      resourceContent = content;
    }

    return this;
  }

  /**
   * Stages an already-open filesystem channel with its captured length and modification time.
   *
   * @param channel selected descriptor retained until terminal transfer
   * @param length selected representation length
   * @param lastModified modification time sampled when selecting the resource
   * @param contentType response media type
   * @return this response
   * @throws IOException if output cannot be staged
   * @throws IllegalStateException if finite, resource, or gate output is already pending
   */
  Response resource(
      SeekableByteChannel channel, long length, Instant lastModified, String contentType)
      throws IOException {
    Objects.requireNonNull(channel);
    Objects.requireNonNull(lastModified);
    requireFileSelection();

    if (length < 0) {
      throw new IOException("File length is unavailable");
    }

    fileSelected = true;
    resourceChannel = channel;
    fileHeaders(length, lastModified, contentType);
    return this;
  }

  /**
   * Avoids reading a cold file in full for partial or potentially bodyless responses.
   *
   * @return whether this request can populate the filesystem cache
   */
  boolean canLoadFile() {
    final var headers = nativeRequest().getHeaders();
    return !head
        && !headers.contains(HttpHeader.RANGE)
        && !headers.contains(HttpHeader.IF_MATCH)
        && !headers.contains(HttpHeader.IF_NONE_MATCH)
        && !headers.contains(HttpHeader.IF_MODIFIED_SINCE)
        && !headers.contains(HttpHeader.IF_UNMODIFIED_SINCE);
  }

  /**
   * Stages immutable bytes with the original file's validators, even after cache eviction.
   *
   * @param content selected memory-backed content
   * @param lastModified source modification time
   * @param contentType selected media type
   */
  void cachedFile(HttpContent content, Instant lastModified, String contentType) {
    requireFileSelection();
    fileSelected = true;
    if (fileHeaders(content.getContentLengthValue(), lastModified, contentType)) {
      resourceContent = content;
    }
  }

  /**
   * Applies the same metadata and preconditions to open channels and cached bytes.
   *
   * @param length full representation length
   * @param lastModified source modification time
   * @param contentType selected media type
   * @return whether to retain the representation for transfer
   */
  private boolean fileHeaders(long length, Instant lastModified, String contentType) {
    contentType(contentType);
    final var effectiveLastModified =
        Objects.requireNonNull(effectiveLastModified(lastModified, responseDate()));
    final var tag = resourceTag(length, lastModified);
    delegate.getHeaders().put(HttpHeaders.ETAG.value(), tag);
    delegate.getHeaders().put(HttpHeaders.LAST_MODIFIED.value(), fileDate(effectiveLastModified));
    delegate.getHeaders().put(HttpHeaders.ACCEPT_RANGES.value(), BYTES_RANGES);
    delegate.getHeaders().put(HttpHeader.CONTENT_LENGTH, length);

    return selectResourceInterval(length, tag, effectiveLastModified);
  }

  /**
   * Requires an open response with no gate, finite body or file output pending.
   *
   * @throws IllegalStateException if the phase, thread or pending output prohibits file selection
   */
  private void requireFileSelection() {
    require(State.OPEN);
    if (gating || bodyLength() != 0 || fileSelected) {
      throw new IllegalStateException("Response cannot become a file");
    }
  }

  /**
   * Resolves conditional and range requests for either resource representation.
   *
   * @param length full representation length
   * @param tag selected entity tag, or null
   * @param lastModified selected modification time, or null
   * @return whether the selected resource body should be transferred
   */
  private boolean selectResourceInterval(
      long length, @Nullable String tag, @Nullable Instant lastModified) {
    resourceLength = length;
    final var conditional = conditionalResourceStatus(tag, lastModified);
    if (conditional != 0) {
      status(conditional);
      delegate.getHeaders().remove(HttpHeader.CONTENT_LENGTH);
      closeResourceChannel();

      return false;
    }

    final var range = range(length, tag);
    if (UNSATISFIABLE_RANGE.equals(range)) {
      status(HttpStatusCodes.RANGE_NOT_SATISFIABLE.value());
      delegate.getHeaders().put(HttpHeaders.CONTENT_RANGE.value(), "bytes */" + length);
      closeResourceChannel();

      return false;
    }

    if (range != null) {
      status(HttpStatusCodes.PARTIAL_CONTENT.value());
      delegate
          .getHeaders()
          .put(
              HttpHeaders.CONTENT_RANGE.value(),
              "bytes "
                  + range.first
                  + HttpCharacters.DASH_STRING
                  + range.last
                  + HttpCharacters.PATH_SEPARATOR_STRING
                  + length);
      delegate.getHeaders().put(HttpHeader.CONTENT_LENGTH, range.length());
    }

    resourceOffset = range == null ? 0 : range.first;
    resourceLength = range == null ? length : range.length();

    return true;
  }

  /**
   * Determines whether request preconditions suppress a resource body.
   *
   * @param tag selected entity tag, or null
   * @param lastModified selected modification time, or null
   * @return HTTP status for a satisfied conditional request, or zero to send the body
   */
  private int conditionalResourceStatus(@Nullable String tag, @Nullable Instant lastModified) {
    if (!conditionalStatus()) {
      return 0;
    }

    if (!matchesIfMatch(tag) || !unmodifiedSince(lastModified)) {
      return HttpStatusCodes.PRECONDITION_FAILED.value();
    }

    if (noneMatch(tag)) {
      return HttpMethods.GET.value().equals(nativeRequest().getMethod())
              || HttpMethods.HEAD.value().equals(nativeRequest().getMethod())
          ? HttpStatusCodes.NOT_MODIFIED.value()
          : HttpStatusCodes.PRECONDITION_FAILED.value();
    }

    return notModifiedSince(lastModified) ? HttpStatusCodes.NOT_MODIFIED.value() : 0;
  }

  /**
   * Identifies response statuses for which conditional request fields can change the outcome.
   *
   * @return whether the response is an eligible successful representation response
   */
  private boolean conditionalStatus() {
    return (status() >= 200 && status() < 300)
        || status() == HttpStatusCodes.PRECONDITION_FAILED.value();
  }

  /**
   * Copies transport-generated file validators into the selected representation response.
   *
   * @param content Jetty resource metadata
   * @param lastModified selected resource modification time
   */
  private void resourceHeaders(HttpContent content, @Nullable Instant lastModified) {
    if (delegate.getHeaders().get(HttpHeaders.ETAG.value()) == null && content.getETag() != null) {
      delegate.getHeaders().put(content.getETag());
    }

    if (lastModified != null) {
      delegate.getHeaders().put(HttpHeaders.LAST_MODIFIED.value(), fileDate(lastModified));
    }
  }

  /**
   * Gets or establishes the file response Date field used as the validator-generation boundary.
   *
   * @return response origination date
   */
  private Instant responseDate() {
    final var value = delegate.getHeaders().get(HttpHeaders.DATE.value());
    final var cached = LAST_RESPONSE_DATE.get();
    if (cached != null && cached.getKey().equals(value)) {
      return cached.getValue();
    }

    if (value != null) {
      final var epoch = HttpDateTime.parseToEpoch(value);
      if (epoch >= 0) {
        final var parsed = Instant.ofEpochMilli(epoch);

        // Jetty normally shares one date per second. Bound retention for custom headers.
        if (value.length() == HTTP_DATE_LENGTH) {
          LAST_RESPONSE_DATE.set(Map.entry(value, parsed));
        }

        return parsed;
      }
    }

    final var date = Instant.now();
    delegate.getHeaders().put(HttpHeaders.DATE.value(), fileDate(date));

    return date;
  }

  /**
   * Applies strong If-Match comparison before every lower-precedence precondition.
   *
   * @param tag selected entity tag
   * @return whether the request passes the precondition
   */
  private boolean matchesIfMatch(@Nullable String tag) {
    final var values = nativeRequest().getHeaders().getValuesList(HttpHeaders.IF_MATCH.value());
    if (values.isEmpty()) {
      return true;
    }

    final var candidates = entityTags(values);
    if (candidates.contains(HttpCharacters.ASTERISK_STRING)) {
      return true;
    }

    if (tag == null || tag.startsWith(WEAK_ENTITY_TAG_PREFIX)) {
      return false;
    }

    return candidates.contains(tag);
  }

  /**
   * Applies If-Unmodified-Since only when the higher-precedence If-Match field is absent.
   *
   * @param lastModified selected resource modification time
   * @return whether the request passes the precondition
   */
  private boolean unmodifiedSince(@Nullable Instant lastModified) {
    if (lastModified == null
        || !nativeRequest().getHeaders().getValuesList(HttpHeaders.IF_MATCH.value()).isEmpty()) {
      return true;
    }

    final var values =
        nativeRequest().getHeaders().getValuesList(HttpHeaders.IF_UNMODIFIED_SINCE.value());
    if (values.size() != 1) {
      return true;
    }

    final var date = HttpDateTime.parseToEpoch(values.getFirst());

    return date < 0 || lastModified.getEpochSecond() <= date / 1000;
  }

  /**
   * Applies weak If-None-Match comparison for the selected file representation.
   *
   * @param tag selected entity tag
   * @return whether any request tag matches
   */
  private boolean noneMatch(@Nullable String tag) {
    if (tag == null) {
      return false;
    }

    for (final var candidate :
        entityTags(nativeRequest().getHeaders().getValuesList(HttpHeaders.IF_NONE_MATCH.value()))) {
      if (HttpCharacters.ASTERISK_STRING.equals(candidate)
          || weakTag(candidate).equals(weakTag(tag))) {
        return true;
      }
    }

    return false;
  }

  /**
   * Applies If-Modified-Since only when ETag-based validation was not requested.
   *
   * @param lastModified selected resource modification time
   * @return whether the representation is unchanged
   */
  private boolean notModifiedSince(@Nullable Instant lastModified) {
    if (lastModified == null
        || !nativeRequest().getHeaders().getValuesList(HttpHeaders.IF_NONE_MATCH.value()).isEmpty()
        || (!HttpMethods.GET.value().equals(nativeRequest().getMethod())
            && !HttpMethods.HEAD.value().equals(nativeRequest().getMethod()))) {
      return false;
    }

    final var values =
        nativeRequest().getHeaders().getValuesList(HttpHeaders.IF_MODIFIED_SINCE.value());
    if (values.size() != 1) {
      return false;
    }

    final var date = HttpDateTime.parseToEpoch(values.getFirst());

    return date >= 0 && lastModified.getEpochSecond() <= date / 1000;
  }

  /**
   * Parses the one supported satisfiable byte interval, ignoring unsupported Range syntax.
   *
   * @param length full representation length
   * @param tag selected entity tag
   * @return selected range, unsatisfiable marker, or null when Range is ignored
   */
  private @Nullable ByteRange range(long length, @Nullable String tag) {
    if (head
        || status() != HttpStatusCodes.OK.value()
        || !HttpMethods.GET.value().equals(nativeRequest().getMethod())) {
      return null;
    }

    if (!ifRangeMatches(tag)) {
      return null;
    }

    final var values = nativeRequest().getHeaders().getValuesList(HttpHeaders.RANGE.value());
    if (values.size() != 1
        || !values.getFirst().startsWith("bytes=")
        || values.getFirst().contains(HttpCharacters.COMMA_SIGN_STRING)) {
      return null;
    }

    final var value = values.getFirst().substring("bytes=".length());
    final var separator = value.indexOf(HttpCharacters.DASH);
    if (separator < 0 || separator != value.lastIndexOf(HttpCharacters.DASH)) {
      return null;
    }

    try {
      if (separator == 0) {
        return suffixRange(length, value.substring(1));
      }

      return explicitRange(length, value.substring(0, separator), value.substring(separator + 1));
    } catch (NumberFormatException ignoredFailure) {
      return null;
    }
  }

  /**
   * Applies a strong entity-tag If-Range validator to the one supported transfer.
   *
   * @param tag selected entity tag
   * @return whether Range can select a partial representation
   */
  private boolean ifRangeMatches(@Nullable String tag) {
    final var values = nativeRequest().getHeaders().getValuesList(HttpHeaders.IF_RANGE.value());
    if (values.isEmpty()) {
      return true;
    }

    if (values.size() != 1) {
      return false;
    }

    final var validator = values.getFirst();

    return tag != null && !tag.startsWith(WEAK_ENTITY_TAG_PREFIX) && validator.equals(tag);
  }

  /**
   * Restricts inspection to the live handler thread, including active streams.
   *
   * @throws IllegalStateException if the response is terminal or the thread does not own it
   */
  private void checkReadable() {
    if (!request.ownedByCurrentThread()
        || (!flushCallback && (state == State.CLOSED || state == State.FAILED))) {
      throw new IllegalStateException("Response is not readable in this phase/thread");
    }
  }

  /**
   * Commits status and headers immediately and starts bounded streaming output.
   *
   * @param contentType response media type
   * @return the handler-scoped stream
   * @throws IOException if the initial write fails
   * @throws IllegalStateException if invoked from a gate, finite output is pending, or the status
   *     forbids a body
   */
  public Stream startStream(String contentType) throws IOException {
    require(State.OPEN);
    if (eventStreamOnly && !EVENT_STREAM_CONTENT_TYPE.equals(Objects.requireNonNull(contentType))) {
      throw new IllegalStateException("SSE route requires an event stream");
    }

    if (gating || bodyLength() != 0 || fileSelected || !permitsBody()) {
      throw new IllegalStateException("Response cannot become a stream");
    }

    contentType(contentType);
    state = State.STREAMING;
    stream = new Stream();

    write(false, 0);

    return stream;
  }

  /**
   * Starts framework-owned streaming with typed media metadata. Byte writes are unchanged;
   * Stream.write(String) always encodes UTF-8 regardless of the declared charset.
   *
   * @param contentType response media type
   * @return the handler-scoped stream
   * @throws NullPointerException if contentType is null
   * @throws IOException if the initial write fails
   * @throws IllegalStateException if invoked from a gate, finite output is pending, or the status
   *     forbids a body
   */
  public Stream startStream(MediaType contentType) throws IOException {
    return startStream(Objects.requireNonNull(contentType).value());
  }

  /**
   * Starts a handler-scoped UTF-8 server-sent event stream. The framework completes it when the
   * handler returns.
   *
   * @return the event writer owned by this handler thread
   * @throws IOException if initial output fails
   * @throws IllegalStateException if the response cannot become a stream
   */
  public EventStream startEventStream() throws IOException {
    return new EventStream(startStream(EVENT_STREAM_CONTENT_TYPE));
  }

  /** Requires SSE-compatible streaming while the registered SSE handler owns this response. */
  void requireEventStream() {
    require(State.OPEN);
    eventStreamOnly = true;
  }

  /**
   * Reports whether the transport has committed the status and response fields.
   *
   * @return false for staged finite output, true after a stream starts successfully
   * @throws IllegalStateException if accessed outside the response thread or lifetime
   */
  public boolean isCommitted() {
    checkReadable();

    return delegate.isCommitted();
  }

  /**
   * Reads the current status while the handler owns the response.
   *
   * @return staged or committed status code
   * @throws IllegalStateException if accessed outside the response thread or lifetime
   */
  public int status() {
    checkReadable();
    final var code = delegate.getStatus();

    return code == 0 ? HttpStatusCodes.OK.value() : code;
  }

  /**
   * Sets the final response status before commitment.
   *
   * @param code status between 200 and 599
   * @return this response
   * @throws IllegalArgumentException if the status is outside the supported range
   */
  public Response status(int code) {
    require(State.OPEN);
    if (code < 200 || code > 599) {
      throw new IllegalArgumentException("Expected final HTTP status");
    }

    delegate.setStatus(code);
    return this;
  }

  /**
   * Reads the first response header value without interpreting its contents.
   *
   * @param name case-insensitive field name
   * @return first value, or null when absent
   * @throws IllegalStateException if accessed outside the response thread or lifetime
   */
  public @Nullable String header(String name) {
    checkReadable();

    return delegate.getHeaders().get(Objects.requireNonNull(name));
  }

  /**
   * Copies all values for a field, retaining separate lines and their original order.
   *
   * @param name case-insensitive field name
   * @return immutable values, empty when absent
   * @throws IllegalStateException if accessed outside the response thread or lifetime
   */
  public List<String> headers(String name) {
    checkReadable();

    return List.copyOf(delegate.getHeaders().getValuesList(Objects.requireNonNull(name)));
  }

  /**
   * Takes an immutable, case-insensitive snapshot of the current response fields. Values are not
   * split or combined at commas, including Set-Cookie fields.
   *
   * @return snapshot with immutable lists in field occurrence order
   * @throws IllegalStateException if accessed outside the response thread or lifetime
   */
  public Map<String, List<String>> headerMap() {
    checkReadable();
    final var fields = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
    for (final var field : delegate.getHeaders()) {
      fields.computeIfAbsent(field.getName(), ignored -> new ArrayList<>()).add(field.getValue());
    }
    fields.replaceAll((ignoredString, values) -> List.copyOf(values));

    return Collections.unmodifiableMap(fields);
  }

  /**
   * Sets a response header before commitment; framing headers belong to the framework.
   *
   * @param name HTTP field name
   * @param value field value without controls other than horizontal tab
   * @return this response
   * @throws IllegalArgumentException if the name or value is invalid or the field controls framing
   */
  public Response setHeader(String name, String value) {
    require(State.OPEN);
    validateHeaderName(name);
    validateHeaderValue(value);

    delegate.getHeaders().put(name, value);
    return this;
  }

  /**
   * Appends a separate response field without replacing existing values.
   *
   * @param name HTTP field name
   * @param value field value without controls other than horizontal tab
   * @return this response
   * @throws IllegalArgumentException if the name or value is invalid or the field controls framing
   */
  public Response addHeader(String name, String value) {
    require(State.OPEN);
    validateHeaderName(name);
    validateHeaderValue(value);

    delegate.getHeaders().add(name, value);
    return this;
  }

  /**
   * Removes every occurrence of a response field before commitment.
   *
   * @param name case-insensitive field name
   * @return this response, also when the field was absent
   * @throws IllegalArgumentException if the name is invalid or controls HTTP framing
   */
  public Response removeHeader(String name) {
    require(State.OPEN);
    validateHeaderName(name);

    delegate.getHeaders().remove(name);
    return this;
  }

  /**
   * Stages a root-path, host-only session cookie with an already encoded value.
   *
   * @param name case-sensitive cookie name
   * @param value cookie value
   * @return this response
   */
  public Response cookie(String name, String value) {
    return cookie(new Cookie(name, value));
  }

  /**
   * Stages a validated cookie, replacing fields with the same name, domain and path. Other scopes
   * and malformed raw Set-Cookie fields remain unchanged. Replacement is appended last.
   *
   * @param cookie cookie to send
   * @return this response
   * @throws IllegalStateException if response metadata is no longer writable
   */
  public Response cookie(Cookie cookie) {
    require(State.OPEN);
    putCookie(cookie);
    return this;
  }

  /**
   * Stages a cookie without reopening metadata during required-header restoration.
   *
   * @param cookie validated cookie
   */
  private void putCookie(Cookie cookie) {
    final var value = Objects.requireNonNull(cookie).headerValue();
    final var fields = delegate.getHeaders().listIterator();
    while (fields.hasNext()) {
      final var field = fields.next();
      if (HttpHeaders.SET_COOKIE.equalsIgnoreCase(field.getName())
          && matchesCookie(field, cookie)) {
        fields.remove();
      }
    }
    delegate.getHeaders().add(HttpHeaders.SET_COOKIE.value(), value);
  }

  /**
   * Deletes a root-path, host-only cookie. Prefix-protected cookies require the Cookie overload.
   *
   * @param name cookie name
   * @return this response
   */
  public Response removeCookie(String name) {
    return removeCookie(name, HttpCharacters.PATH_SEPARATOR_STRING, null);
  }

  /**
   * Deletes the explicitly selected scope; request cookies do not reveal their original scope.
   *
   * @param name cookie name
   * @param path original root-relative path
   * @param domain original domain, or null for host-only
   * @return this response
   */
  public Response removeCookie(String name, String path, @Nullable String domain) {
    return removeCookie(new Cookie(name, "").withPath(path).withDomain(domain));
  }

  /**
   * Deletes this cookie's scope while retaining its Secure, HttpOnly and SameSite attributes.
   *
   * @param cookie cookie whose scope and security attributes must be preserved
   * @return this response
   */
  public Response removeCookie(Cookie cookie) {
    return cookie(Objects.requireNonNull(cookie).expired());
  }

  /**
   * Renews a live Jetty session using this response before it is committed.
   *
   * @param session existing session
   */
  void renewSessionId(Session session) {
    checkCookieMutation();
    session.renewId(nativeRequest(), delegate);
  }

  /**
   * Rejects lazy session creation once its cookie can no longer be sent.
   *
   * @throws IllegalStateException if response commitment has begun
   */
  void checkCookieMutation() {
    require(State.OPEN);
    if (delegate.isCommitted()) {
      throw new IllegalStateException("Cookies cannot be changed after response commitment");
    }
  }

  /**
   * Retains only Jetty's current session cookie when an error discards application output.
   *
   * @return session cookie values already set by Jetty
   */
  private List<String> sessionCookies() {
    final var session = nativeRequest().getSession(false);
    if (!(session instanceof ManagedSession managed)
        || !(managed.getSessionManager() instanceof AbstractSessionManager manager)) {
      return List.of();
    }

    final var name = manager.getSessionCookie() + HttpCharacters.EQUALS_SIGN_STRING;

    return delegate.getHeaders().getValuesList(HttpHeaders.SET_COOKIE.value()).stream()
        .filter(value -> value.startsWith(name))
        .toList();
  }

  /**
   * Stages a 302 redirect, replacing the selected representation while preserving other fields.
   * Does not commit output or terminate the current handler; a gate must reject explicitly.
   *
   * @param location nonempty URI reference; Unicode components are escaped to ASCII
   * @return this response
   * @throws IllegalArgumentException if the destination is malformed or lacks an HTTP host
   */
  public Response redirect(String location) {
    return redirect(location, HttpStatusCodes.FOUND);
  }

  /**
   * Stages a navigation redirect with an explicit status, replacing the selected representation.
   * The handler continues and may override the staged response before it returns. Network
   * destinations require a host, no user information and a port at most 65535. Relative references
   * and non-HTTP schemes are accepted; destination authorization belongs to application code.
   *
   * @param location nonempty URI reference; Unicode components are escaped to ASCII
   * @param code navigation status: 300, 301, 302, 303, 307 or 308
   * @return this response
   * @throws IllegalArgumentException if the status or destination is invalid
   */
  public Response redirect(String location, HttpStatusCodes code) {
    require(State.OPEN);
    Objects.requireNonNull(code);
    switch (code) {
      case MULTIPLE_CHOICES,
          MOVED_PERMANENTLY,
          FOUND,
          SEE_OTHER,
          TEMPORARY_REDIRECT,
          PERMANENT_REDIRECT -> {
        // These statuses permit Location-based navigation.
      }
      default -> throw new IllegalArgumentException("Expected navigation redirect status");
    }

    final var destination = URI.create(Objects.requireNonNull(location));
    final var http = Origins.isHttpScheme(destination.getScheme());
    if (location.isEmpty()
        || ((http || destination.getRawAuthority() != null)
            && (destination.getHost() == null
                || destination.getRawUserInfo() != null
                || destination.getPort() > 65535))) {
      throw new IllegalArgumentException("Invalid redirect destination");
    }

    setHeader(HttpHeaders.LOCATION.value(), destination.toASCIIString());
    status(code.value());

    if (fileSelected) {
      discardResource();
      delegate.getHeaders().remove(HttpHeaders.ETAG.value());
      delegate.getHeaders().remove(HttpHeaders.LAST_MODIFIED.value());
      delegate.getHeaders().remove(HttpHeaders.ACCEPT_RANGES.value());
      delegate.getHeaders().remove(HttpHeaders.CONTENT_DISPOSITION.value());
    }

    delegate.getHeaders().remove(HttpHeaders.CONTENT_TYPE.value());
    delegate.getHeaders().remove(HttpHeaders.CONTENT_LENGTH.value());
    delegate.getHeaders().remove(HttpHeaders.CONTENT_RANGE.value());
    discardBody();
    return this;
  }

  /**
   * Prevents pre-route callbacks from committing a stream while still allowing finite staging.
   *
   * @param active whether the framework is invoking route gates
   */
  void gating(boolean active) {
    gating = active;
  }

  /**
   * Schedules non-blocking input disposal after application pre-flush callbacks and before the
   * first error write. Jetty can then advertise connection closure when rejected input is not fully
   * available, while custom renderers and pre-flush callbacks retain access to the body.
   */
  void discardInputBeforeFlush() {
    discardInputBeforeFlush = true;
  }

  /**
   * Replaces uncommitted application output with a safe status reason phrase and completes it. The
   * caller must check commitment first. A reason phrase exceeding the body limit is omitted.
   *
   * @param status HTTP error status to send
   * @throws IOException if response completion fails
   */
  void error(HttpStatusCodes status) throws IOException {
    reset(status);
    delegate.getHeaders().put(TEXT);
    final var message = Objects.requireNonNull(REASONS.get(status));
    if (message.length <= options.getMaxResponseBytes()) {
      body = message;
      bodySelected = true;
      sharedBody = true;
    }

    complete();
  }

  /**
   * Clears staged output before error handling while retaining required cache variation. The caller
   * must reject committed/terminal output.
   *
   * @param status initial error status, overridable by the application callback
   */
  void reset(HttpStatusCodes status) {
    final var vary =
        (negotiatedByAccept || requiredCorsHeaders != null || compressionHandler != null)
            ? List.copyOf(delegate.getHeaders().getValuesList(HttpHeaders.VARY.value()))
            : List.<String>of();
    final var sessionCookies = sessionCookies();
    delegate.getHeaders().clear();
    for (final var value : vary) {
      delegate.getHeaders().add(HttpHeaders.VARY.value(), value);
    }
    for (final var value : sessionCookies) {
      delegate.getHeaders().add(HttpHeaders.SET_COOKIE.value(), value);
    }

    state = State.OPEN;
    discardBody();
    stream = null;
    eventStreamOnly = false;
    discardResource();
    requiredAllow = null;
    requiredUpgrade = null;
    afterFlushFailure = null;
    status(status.value());
  }

  /**
   * Replaces admission-stage output with an empty preflight while retaining ordinary headers.
   * Releases any staged file transfer before selecting the bodyless response.
   */
  void preflight() {
    require(State.OPEN);
    discardBody();
    discardResource();
    delegate.getHeaders().remove(HttpHeaders.CONTENT_TYPE.value());
    delegate.getHeaders().remove(HttpHeaders.CONTENT_LENGTH.value());
    delegate.getHeaders().remove(HttpHeaders.CONTENT_RANGE.value());
    status(HttpStatusCodes.NO_CONTENT.value());
  }

  /** Drops resource metadata, closes its unsubmitted channel and clears selection. */
  private void discardResource() {
    resourceContent = null;
    closeResourceChannel();
    fileSelected = false;
  }

  /**
   * Temporarily authorizes framework-owned closure after handler return or error handling. The
   * authorization is revoked even when completion fails.
   *
   * @throws IOException if response completion fails
   */
  void complete() throws IOException {
    frameworkClosing = true;

    try {
      close();
    } finally {
      frameworkClosing = false;
    }
  }

  /**
   * Completes finite output asynchronously or finishes streaming with a blocking final write.
   * Application access ends before asynchronous submission; only the framework may invoke closure.
   *
   * @throws IllegalStateException if called by application code, from another thread, or with a
   *     body forbidden by the selected status
   * @throws IOException if output already terminated or the final streaming write fails
   */
  @Override
  public void close() throws IOException {
    if (!frameworkClosing || flushCallback || !request.ownedByCurrentThread()) {
      throw new IllegalStateException("The framework owns the response lifecycle");
    }

    switch (state) {
      case OPEN -> completeOpen();
      case STREAMING -> completeStreaming();
      default -> throw new IOException("Response already terminated", clientFailure);
    }
  }

  /**
   * Submits a staged finite body or resource after the handler returns.
   *
   * @throws IOException if resource transfer or output submission fails
   * @throws IllegalStateException if the selected status forbids a staged body
   */
  private void completeOpen() throws IOException {
    if (afterFlush == null) {
      discardInputBeforeFlush = true;
    }

    if (resourceContent != null || resourceChannel != null) {
      completeResource();
      return;
    }

    if (!permitsBody() && !head && bodyLength() != 0) {
      throw new IllegalStateException("Status does not allow a body");
    }

    if (!head && permitsBody()) {
      delegate.getHeaders().put(HttpHeader.CONTENT_LENGTH, bodyLength());
    }

    final var lengthStaged = !head || stageHeadLength();
    notifyBeforeFlush(true, bodyLength());
    final var last = lengthStaged && !omitsUnknownLength();
    // End application access before handing the buffer to a potentially asynchronous write.
    state = State.CLOSED;
    protectRequiredHeaders();
    if (head && compressionHandler != null && permitsBody()) {
      Content.Sink.write(delegate, false, ByteBuffer.wrap(EMPTY));
    }

    if (afterFlush == null) {
      submitBody(last, completion);
    } else {
      final var flushing = new FlushCompletion();

      submitBody(last, flushing);
      flushing.afterFlush();
    }
  }

  /**
   * Transfers snapshot ownership to the transport until its write completes.
   *
   * @param last whether this write completes the response
   * @param callback completion for this submission
   */
  private void submitBody(boolean last, Callback callback) {
    if (snapshot == null) {
      // Each write owns its cursor. Native wrappers must not receive writable shared bytes.
      final var bytes =
          sharedBody ? ByteBuffer.wrap(body).asReadOnlyBuffer() : ByteBuffer.wrap(body);

      sharedBody = false;
      body = EMPTY;

      delegate.write(last, bytes, callback);
      return;
    }

    submitSnapshot(last, callback);
  }

  /**
   * Transfers the pending buffer to the callback, even if the submitting thread stops waiting.
   *
   * @param last whether the write completes the response
   * @param callback downstream completion
   */
  private void submitSnapshot(boolean last, Callback callback) {
    final var pending = Objects.requireNonNull(snapshot);
    final var bytes = pending.getByteBuffer();
    final var write = new SnapshotCompletion(pending, callback);
    snapshot = null;

    var submitted = false;

    try {
      delegate.write(last, bytes, write);
      submitted = true;
    } finally {
      if (!submitted) {
        write.release();
      }
    }
  }

  /**
   * Finishes the bounded streaming buffer and releases the transport callback.
   *
   * @throws IOException if the final transport write fails
   */
  private void completeStreaming() throws IOException {
    final var activeStream = Objects.requireNonNull(stream);

    write(true, activeStream.used);
    activeStream.used = 0;
    discardBody();
    state = State.CLOSED;

    completion.succeeded();
  }

  /**
   * Completes a selected file representation without staging its bytes in a Java array.
   *
   * @throws IOException if the transport cannot complete the response
   */
  private void completeResource() throws IOException {
    final var lengthStaged = !head || stageHeadLength();
    notifyBeforeFlush(true, resourceLength);
    final var last = lengthStaged && !omitsUnknownLength();
    state = State.CLOSED;
    protectRequiredHeaders();
    final var flushing = new FlushCompletion();

    if (head || !permitsBody()) {
      closeResourceChannel();
      if (head
          && compressionHandler != null
          && permitsBody()
          && !delegate.getHeaders().contains(HttpHeader.CONTENT_LENGTH)) {
        Content.Sink.write(delegate, false, ByteBuffer.wrap(EMPTY));
      }

      delegate.write(last, ByteBuffer.wrap(EMPTY), flushing);
      flushing.afterFlush();
      return;
    }

    final var channel = resourceChannel;
    if (channel != null) {
      Content.Source source;

      try {
        channel.position(resourceOffset);
        source = Content.Source.from(channelBuffers(), channel, 0, resourceLength);
      } catch (IOException | RuntimeException failure) {
        closeResourceChannel();
        throw failure;
      }

      resourceChannel = null;
      Content.copy(source, delegate, flushing);
    } else if (!submitResource(flushing)) {
      completion.failed(new IOException("Selected file is no longer readable"));
      return;
    }

    flushing.afterFlush();
  }

  /**
   * Rechecks the selected resource before submitting its interval to Jetty.
   *
   * @param callback completion for the submitted transfer
   * @return false if the resource became unreadable before submission
   */
  private boolean submitResource(Callback callback) {
    final var content = Objects.requireNonNull(resourceContent);
    final var selected = content.getResource();
    final Resource current;

    try {
      current = selected instanceof FileSnapshot selection ? new FileSnapshot(selection) : selected;
    } catch (IOException ignored) {
      return false;
    }

    if (!current.exists() || !current.isReadable()) {
      return false;
    }

    if (current instanceof FileSnapshot transfer) {
      IOResources.copy(
          transfer, delegate, transfer.buffers, resourceOffset, resourceLength, callback);
    } else {
      content.writeTo(delegate, resourceOffset, resourceLength, callback);
    }

    return true;
  }

  /**
   * Uses the request's pool with the direct buffer size used by Jetty's ResourceHandler.
   *
   * @return buffer policy for a file transfer
   */
  private ByteBufferPool.Sized channelBuffers() {
    return new ByteBufferPool.Sized(
        nativeRequest().getComponents().getByteBufferPool(), true, 32_768);
  }

  /** Closes an unsubmitted filesystem descriptor without masking response cleanup. */
  private void closeResourceChannel() {
    final var channel = resourceChannel;
    resourceChannel = null;
    if (channel != null) {
      try {
        channel.close();
      } catch (IOException ignoredFailure) {
        // Response cleanup cannot safely report an unsubmitted descriptor close failure.
      }
    }
  }

  /**
   * Stages known HEAD lengths before flush hooks. Jetty infers a length from a final first write,
   * so let the channel finish after a nonfinal write when the GET length is unknown.
   *
   * @return whether the body submission can be final
   */
  private boolean stageHeadLength() {
    if (requiredAllow != null && permitsBody()) {
      // A custom file renderer can already have staged the length of the rejection.
      delegate.getHeaders().remove(HttpHeader.CONTENT_LENGTH);
    } else if (!fileSelected && bodySelected) {
      if (bodyLength() > 0) {
        delegate.getHeaders().put(HttpHeader.CONTENT_LENGTH, bodyLength());
      }

      return true;
    }

    // Compression already commits the headers with a separate nonfinal write.
    return !permitsBody()
        || compressionHandler != null
        || delegate.getHeaders().contains(HttpHeader.CONTENT_LENGTH);
  }

  /**
   * Identifies a 304 without a staged length. Jetty adds {@code Content-Length: 0} to a final first
   * write, but RFC 9110 section 8.6 permits only the length of the corresponding 200 response. A
   * nonfinal first write leaves the field out.
   *
   * @return whether the first write must not be final
   */
  private boolean omitsUnknownLength() {
    return delegate.getStatus() == HttpStatusCodes.NOT_MODIFIED.value()
        && !delegate.getHeaders().contains(HttpHeader.CONTENT_LENGTH);
  }

  /**
   * Reports whether replacing output with an error would violate the response lifecycle. Terminal
   * submissions count as committed even before the transport exposes commitment.
   *
   * @return true if headers are committed or output has reached a terminal state
   */
  boolean committed() {
    return delegate.isCommitted() || state == State.CLOSED || state == State.FAILED;
  }

  /**
   * Rejects staged HTTP output before a managed WebSocket upgrade.
   *
   * @throws IllegalStateException if response output or a non-default status was selected
   */
  void requireWebSocketUpgrade() {
    require(State.OPEN);
    if (delegate.isCommitted()
        || bodyLength() != 0
        || fileSelected
        || status() != HttpStatusCodes.OK.value()
        || delegate.getHeaders().contains(HttpHeaders.CONTENT_TYPE.value())) {
      throw new IllegalStateException(
          "Reject WebSocket admission by throwing, not by staging HTTP output");
    }
  }

  /**
   * Revokes application access and drops staged finite output without flushing pending stream
   * bytes.
   */
  void fail() {
    state = State.FAILED;
    closeResourceChannel();
    discardBody();
  }

  /**
   * Validates the media type and reuses fields for common responses.
   *
   * @param value media type to send
   */
  private void contentType(String value) {
    validateHeaderValue(value);
    final var field = contentTypeField(value);
    delegate.getHeaders().put(field);
  }

  /**
   * Builds content-type metadata using a predefined field when its value matches.
   *
   * @param value header value
   * @return native content-type header
   */
  private HttpField contentTypeField(String value) {
    return switch (value) {
      case TEXT_CONTENT_TYPE -> TEXT;
      case "text/plain;charset=utf-8" -> COMPACT_TEXT;
      case "application/json" -> JSON;
      case "text/plain" -> PLAIN;
      case "text/html" -> HTML;
      case "application/octet-stream" -> BINARY;
      case EVENT_STREAM_CONTENT_TYPE -> EVENT_STREAM;
      default -> new HttpField(HttpHeader.CONTENT_TYPE, value);
    };
  }

  /**
   * Checks status-specific body restrictions; the transport separately suppresses HEAD response
   * bytes.
   *
   * @return false for 204, 205, or 304 responses
   */
  private boolean permitsBody() {
    return delegate.getStatus() != HttpStatusCodes.NO_CONTENT.value()
        && delegate.getStatus() != HttpStatusCodes.RESET_CONTENT.value()
        && delegate.getStatus() != HttpStatusCodes.NOT_MODIFIED.value();
  }

  /**
   * Returns the transport request for response metadata and buffer allocation.
   *
   * @return the request paired with this response
   */
  private org.eclipse.jetty.server.Request nativeRequest() {
    return request.nativeRequest();
  }

  /**
   * Guards response mutation by both lifecycle phase and handler-thread ownership.
   *
   * @param expected required writable phase
   * @throws IllegalStateException if the current phase or thread does not permit access
   */
  private void require(State expected) {
    if (!request.ownedByCurrentThread() || flushCallback || state != expected) {
      throw new IllegalStateException("Response is not writable in this phase/thread");
    }
  }

  /**
   * Waits for transport consumption before the caller can reuse the streaming buffer. Any failed
   * write makes the response terminal so error handling cannot replace partial output.
   *
   * @param last whether this write ends the response
   * @param length number of bytes to send from the start of the buffer
   * @throws IOException if the transport cannot complete the write
   */
  private void write(boolean last, int length) throws IOException {
    final var activeStream = Objects.requireNonNull(stream);
    notifyBeforeFlush(last, length);

    var flushed = false;

    try {
      protectRequiredHeaders();

      send(last, length);

      notifyAfterFlush();
      flushed = true;
    } finally {
      if (!flushed) {
        state = State.FAILED;
        activeStream.view = null;
      }
    }
  }

  /**
   * Transfers one streaming batch and remembers a transport failure, which means that the client
   * left or stopped reading.
   *
   * @param last whether this write ends the response
   * @param length number of bytes to send from the start of the buffer
   * @throws IOException if the transport cannot complete the write
   */
  private void send(boolean last, int length) throws IOException {
    try {
      if (snapshot == null) {
        Content.Sink.write(delegate, last, Objects.requireNonNull(stream).view(length));
      } else {
        try (var callback = Blocker.callback()) {
          submitSnapshot(last, callback);
          callback.block();
        }
      }
    } catch (IOException failure) {
      recordClientFailure(failure);
      throw failure;
    }
  }

  /**
   * Remembers the transport failure that shows the client is no longer taking part in the exchange.
   *
   * @param failure failed streaming write or prematurely ended streaming read
   */
  void recordClientFailure(Throwable failure) {
    clientFailure = failure;
  }

  /**
   * Distinguishes a lost client from an application failure of the same exception type.
   *
   * <p>ReferenceEquality is suppressed because only the recorded failure identifies the lost
   * client.
   *
   * @param failure failure that ended the request, possibly wrapping the recorded one
   * @return whether the lost client caused it
   */
  @SuppressWarnings("ReferenceEquality")
  boolean causedByLostClient(Throwable failure) {
    return clientFailure != null
        && (failure == clientFailure || failure.getCause() == clientFailure);
  }

  /** Disposes available input or advertises finite closure before response commitment. */
  private void prepareInputBeforeFlush() {
    if (discardInputBeforeFlush) {
      nativeRequest().consumeAvailable();
      discardInputBeforeFlush = false;
    } else if (frameworkClosing && state == State.OPEN) {
      advertiseUnreadInputClosure();
    }
  }

  /** Advertises finite HTTP/1 closure while leaving input available to post-flush callbacks. */
  private void advertiseUnreadInputClosure() {
    final var transportRequest = org.eclipse.jetty.server.Request.unWrap(nativeRequest());
    final var length = transportRequest.getLength();
    final var unread =
        length > 0
            && org.eclipse.jetty.server.Request.getContentBytesRead(transportRequest) < length;
    final var chunked =
        length < 0 && transportRequest.getHeaders().contains(HttpHeader.TRANSFER_ENCODING);
    if (unread || chunked) {
      final var version = transportRequest.getConnectionMetaData().getHttpVersion();
      if (version == HttpVersion.HTTP_1_0 || version == HttpVersion.HTTP_1_1) {
        delegate.getHeaders().put(HttpHeader.CONNECTION, CLOSE_CONNECTION);
      }
    }
  }

  /** Tracks writable phases and terminal outcomes independently of transport commitment. */
  private enum State {
    OPEN,
    STREAMING,
    CLOSED,
    FAILED
  }

  /** Represents the inclusive interval selected from one byte range request. */
  private record ByteRange(long first, long last) {
    /**
     * Creates one inclusive byte interval.
     *
     * @param first first selected byte offset
     * @param last last selected byte offset
     * @throws IllegalArgumentException if the first offset exceeds the last
     */
    private ByteRange {
      if (first > last) {
        throw new IllegalArgumentException("Byte range start exceeds end");
      }
    }

    /**
     * Calculates the selected number of bytes.
     *
     * @return the interval length
     */
    private long length() {
      return last - first + 1;
    }
  }

  /** Writes complete server-sent event frames through the response's bounded stream. */
  public static sealed class EventStream {
    private static final byte[] DATA_PREFIX = "data: ".getBytes(StandardCharsets.UTF_8);
    private static final byte[] COMMENT_PREFIX = ": ".getBytes(StandardCharsets.UTF_8);
    private static final byte[] LINE_END = "\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] EVENT_TERMINATOR = "\n\n".getBytes(StandardCharsets.UTF_8);
    private static final VarHandle UTF8_WORD =
        MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long LOW_SEVEN_BITS = 0x7f7f7f7f7f7f7f7fL;
    private static final long LINE_FEEDS = 0x0a0a0a0a0a0a0a0aL;
    private static final long CARRIAGE_RETURNS = 0x0d0d0d0d0d0d0d0dL;
    private final Stream output;

    /**
     * Wraps the response-owned byte stream.
     *
     * @param output bounded response stream
     */
    EventStream(Stream output) {
      this.output = Objects.requireNonNull(output);
    }

    /** Checks the existing response-owned stream without writing any event bytes. */
    final void requireWritable() {
      output.checkWritable();
    }

    /**
     * Sends one UTF-8 data event, including its dispatching blank line.
     *
     * @param data event payload; each line becomes a data field
     * @return this event stream
     * @throws IOException if the transport write fails
     */
    public EventStream send(String data) throws IOException {
      writeText(Objects.requireNonNull(data), null, DATA_PREFIX);
      return this;
    }

    /**
     * Sends an event with optional name, ID and retry metadata.
     *
     * @param event immutable event to send
     * @return this event stream
     * @throws IOException if the transport write fails
     */
    public EventStream send(SseEvent event) throws IOException {
      Objects.requireNonNull(event);
      if (event.event() != null) {
        output.write("event: " + event.event() + "\n");
      }

      if (event.id() != null) {
        output.write("id: " + event.id() + "\n");
      }

      if (event.retry() != null) {
        output.write("retry: " + event.retry().toMillis() + "\n");
      }

      writeText(event.data(), null, DATA_PREFIX);
      return this;
    }

    /**
     * Sends one comment block without dispatching an event.
     *
     * @param value comment text, split safely at every event-stream line ending
     * @return this event stream
     * @throws IOException if the transport write fails
     */
    public EventStream comment(String value) throws IOException {
      writeText(Objects.requireNonNull(value), null, COMMENT_PREFIX);
      return this;
    }

    /**
     * Sends a minimal comment heartbeat without dispatching an event.
     *
     * @return this event stream
     * @throws IOException if the transport write fails
     */
    public EventStream heartbeat() throws IOException {
      output.write(":\n\n");
      output.flush();
      return this;
    }

    /**
     * Prefixes every line, including a trailing empty line, and flushes the complete frame.
     *
     * @param text data or comment text
     * @param encoded validated UTF-8 snapshot of the same payload, if available
     * @param prefix wire field prefix
     * @throws IOException if the transport write fails
     */
    private void writeText(String text, byte @Nullable [] encoded, byte[] prefix)
        throws IOException {
      final var lf = text.indexOf('\n');
      final var cr = text.indexOf('\r', 0, lf < 0 ? text.length() : lf);
      final var firstBreak = cr < 0 ? lf : cr;
      if (firstBreak < 0) {
        output.write(prefix);
        output.write(encoded == null ? text.getBytes(StandardCharsets.UTF_8) : encoded);
      } else if (encoded != null) {
        writeLines(encoded, prefix);
      } else {
        final var secondLine = firstBreak + (cr >= 0 && lf == cr + 1 ? 2 : 1);
        if (text.indexOf('\n', secondLine) < 0 && text.indexOf('\r', secondLine) < 0) {
          output.write(prefix);
          output.write(text.substring(0, firstBreak));
          output.write(LINE_END);
          output.write(prefix);
          output.write(text.substring(secondLine));
        } else {
          writeLines(text.getBytes(StandardCharsets.UTF_8), prefix);
        }
      }

      output.write(EVENT_TERMINATOR);
      output.flush();
    }

    /**
     * Writes UTF-8 fields directly from one array. CR and LF cannot occur inside a multibyte
     * character. Little-endian loads put the earliest byte in the least significant bits.
     *
     * @param value UTF-8 data or comment bytes
     * @param prefix wire field prefix
     * @throws IOException if the transport write fails
     */
    private void writeLines(byte[] value, byte[] prefix) throws IOException {
      var start = 0;
      var base = 0;
      for (; base <= value.length - Long.BYTES; base += Long.BYTES) {
        var breaks = lineBreakMask((long) UTF8_WORD.get(value, base));
        while (breaks != 0) {
          final var end = base + Long.numberOfTrailingZeros(breaks) / Byte.SIZE;
          breaks &= breaks - 1;
          start = writeLine(value, prefix, start, end);
        }
      }

      for (var index = base; index < value.length; index++) {
        if (value[index] == '\r' || value[index] == '\n') {
          start = writeLine(value, prefix, start, index);
        }
      }

      output.write(prefix);
      output.writeRange(value, start, value.length);
    }

    /**
     * Finds exact ASCII line breaks in eight consecutive bytes.
     *
     * @param word little-endian UTF-8 bytes
     * @return the high bit of each byte equal to CR or LF
     */
    private static long lineBreakMask(long word) {
      // Adding 127 sets the high bit of each nonzero seven-bit value without carrying to its
      // neighbor. Exclude bytes whose original high bit was set, including UTF-8 continuations.
      final var ascii = word & LOW_SEVEN_BITS;
      final var notLf = (ascii ^ LINE_FEEDS) + LOW_SEVEN_BITS;
      final var notCr = (ascii ^ CARRIAGE_RETURNS) + LOW_SEVEN_BITS;
      return ~(word | (notLf & notCr)) & ~LOW_SEVEN_BITS;
    }

    /**
     * Emits one field followed by a normalized line ending.
     *
     * @param value UTF-8 data or comment bytes
     * @param prefix wire field prefix
     * @param start first byte of this field
     * @param end offset of the line break
     * @return first byte of the next field
     * @throws IOException if a transport write fails
     */
    private int writeLine(byte[] value, byte[] prefix, int start, int end) throws IOException {
      // The preceding CR already consumed this LF, even across a word boundary.
      if (end < start) {
        return start;
      }

      output.write(prefix);
      output.writeRange(value, start, end);
      output.write(LINE_END);

      final var next = end + 1;
      return value[end] == '\r' && next < value.length && value[next] == '\n' ? next + 1 : next;
    }

    /** Codec-backed SSE output over the response's single handler-owned stream. */
    public static final class Typed extends EventStream {
      private final Codec codec;

      /**
       * Shares ordinary event framing and stream ownership.
       *
       * @param output existing response stream
       * @param codec shared application conversion
       */
      Typed(Stream output, Codec codec) {
        super(output);
        this.codec = Objects.requireNonNull(codec);
      }

      /**
       * Encodes one object as UTF-8 text event data and flushes the event. The codec must produce a
       * UTF-8 textual representation. Malformed UTF-8 and conversion failures write no part of this
       * event, but headers and earlier events are already committed. Validates stream ownership and
       * lifetime before invoking the codec; does not bound codec allocations.
       *
       * @param value nonnull application representation
       * @return this event stream
       * @throws Exception if conversion, strict UTF-8 decoding or transport output fails
       */
      @SuppressWarnings("java:S112")
      public Response.EventStream.Typed sendObject(Object value) throws Exception {
        requireWritable();
        Objects.requireNonNull(value);

        final var bytes = Objects.requireNonNull(codec.write(value), "Codec returned null bytes");

        // A flush hook can mutate the codec's array while later bytes are still pending.
        final var snapshot = bytes.clone();
        super.writeText(decodeEvent(snapshot), snapshot, DATA_PREFIX);
        return this;
      }

      /**
       * Distinguishes a literal replacement character from a decoding error before any write.
       *
       * @param snapshot private copy of the encoded event
       * @return the complete, valid event text
       * @throws CharacterCodingException if the codec returned malformed UTF-8
       */
      private static String decodeEvent(byte[] snapshot) throws CharacterCodingException {
        final var text = new String(snapshot, StandardCharsets.UTF_8);
        if (text.indexOf('�') >= 0) {
          StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(snapshot));
        }

        return text;
      }

      /** {@inheritDoc} */
      @Override
      public Response.EventStream.Typed send(String data) throws IOException {
        super.send(data);
        return this;
      }

      /** {@inheritDoc} */
      @Override
      public Response.EventStream.Typed send(SseEvent event) throws IOException {
        super.send(event);
        return this;
      }

      /** {@inheritDoc} */
      @Override
      public Response.EventStream.Typed comment(String value) throws IOException {
        super.comment(value);
        return this;
      }

      /** {@inheritDoc} */
      @Override
      public Response.EventStream.Typed heartbeat() throws IOException {
        super.heartbeat();
        return this;
      }
    }
  }

  /** Releases the snapshot once even if a callback runs inline and submission throws. */
  private static final class SnapshotCompletion implements Callback {
    private final AtomicReference<@Nullable RetainableByteBuffer> buffer;
    private final Callback downstream;

    /**
     * Takes ownership of a write's bytes.
     *
     * @param buffer submitted snapshot
     * @param downstream original transport callback
     */
    private SnapshotCompletion(RetainableByteBuffer buffer, Callback downstream) {
      this.buffer = new AtomicReference<>(buffer);
      this.downstream = downstream;
    }

    /**
     * Preserves the invocation policy of the original callback.
     *
     * @return the downstream invocation type
     */
    @Override
    public InvocationType getInvocationType() {
      return downstream.getInvocationType();
    }

    /** Returns the snapshot before reporting a successful write. */
    @Override
    public void succeeded() {
      release();
      downstream.succeeded();
    }

    /**
     * Returns the snapshot before reporting a failed write.
     *
     * @param failure transport failure
     */
    @Override
    public void failed(Throwable failure) {
      release();
      downstream.failed(failure);
    }

    /** Returns the buffer to Jetty on the first terminal signal. */
    private void release() {
      final var acquired = buffer.getAndSet(null);
      if (acquired != null) {
        acquired.release();
      }
    }
  }

  /** Coordinates transport completion with the post-flush callback exactly once. */
  private final class FlushCompletion implements Callback {
    private static final VarHandle PROGRESS_HANDLE;

    static {
      try {
        PROGRESS_HANDLE =
            MethodHandles.lookup().findVarHandle(FlushCompletion.class, "progress", Object.class);
      } catch (ReflectiveOperationException failure) {
        throw new ExceptionInInitializerError(failure);
      }
    }

    // While the hook runs, a Throwable represents the latest failed transport arrival.
    @SuppressWarnings("java:S1068") // PROGRESS_HANDLE reads and updates this field atomically.
    private Object progress;

    private @Nullable Throwable afterFailure;

    /** Starts with both the write and the hook pending. */
    private FlushCompletion() {
      this.progress = CompletionProgress.PENDING;
    }

    /** Records a successful write without erasing a pending transport failure. */
    @Override
    public void succeeded() {
      transport(CompletionProgress.SUCCEEDED);
    }

    /**
     * Records the response submission failure from the transport.
     *
     * @param failure transport failure
     */
    @Override
    public void failed(Throwable failure) {
      transport(failure);
    }

    /**
     * Returns immediately when the hook is still running. Once it finishes, exactly one transport
     * callback can claim the terminal signal.
     *
     * @param result successful write marker or transport failure
     */
    private void transport(Object result) {
      while (true) {
        final var current = PROGRESS_HANDLE.getVolatile(this);
        if (current == CompletionProgress.COMPLETED
            || (result == CompletionProgress.SUCCEEDED && current instanceof Throwable)) {
          return;
        }

        final var ready = current == CompletionProgress.AFTER_FLUSH;
        if (PROGRESS_HANDLE.compareAndSet(
            this, current, ready ? CompletionProgress.COMPLETED : result)) {
          if (ready) {
            complete(result);
          }

          return;
        }
      }
    }

    /** Publishes the hook result or claims the pending write after the hook returns. */
    private void afterFlush() {
      try {
        notifyAfterFlush();
      } catch (RuntimeException failure) {
        afterFailure = failure;
        afterFlushFailure = failure;
      }

      if (!PROGRESS_HANDLE.compareAndSet(
          this, CompletionProgress.PENDING, CompletionProgress.AFTER_FLUSH)) {
        // Only this invocation can publish AFTER_FLUSH, so the pending write is ours to claim.
        complete(PROGRESS_HANDLE.getAndSet(this, CompletionProgress.COMPLETED));
      }
    }

    /**
     * Forwards a claimed result, giving the transport failure precedence over the hook failure.
     *
     * @param result successful write marker or transport failure
     */
    private void complete(Object result) {
      if (result instanceof Throwable failure) {
        completion.failed(failure);
      } else if (afterFailure != null) {
        completion.failed(afterFailure);
      } else {
        completion.succeeded();
      }
    }

    /** A pending failure occupies the same slot as SUCCEEDED until the hook finishes. */
    private enum CompletionProgress {
      PENDING,
      AFTER_FLUSH,
      SUCCEEDED,
      COMPLETED
    }
  }

  /** Bounded writes emit when the configured capacity fills or the handler flushes explicitly. */
  public final class Stream {
    private static final int INITIAL_BUFFER_BYTES = 256;
    private static final int POOLED_BATCH_BYTES = 8192;
    private byte[] buffer;
    private @Nullable ByteBuffer view;
    private int used;

    /** Starts with shared empty storage so empty streams allocate no body buffer. */
    private Stream() {
      this.buffer = EMPTY;
    }

    /** Checks the response thread, lifetime and streaming state before caller conversion. */
    private void checkWritable() {
      require(State.STREAMING);
    }

    /**
     * Writes text as UTF-8, flushing at the configured capacity as needed.
     *
     * @param value text to write
     * @return this stream
     * @throws IOException if a transport write fails
     */
    public Stream write(String value) throws IOException {
      return write(value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Copies bytes into the bounded buffer, blocking on full-buffer writes.
     *
     * @param bytes bytes to write
     * @return this stream
     * @throws IOException if a transport write fails
     */
    public Stream write(byte[] bytes) throws IOException {
      require(State.STREAMING);
      Objects.requireNonNull(bytes);

      return copyRange(bytes, 0, bytes.length);
    }

    /**
     * Writes one field from the event stream's private UTF-8 bytes.
     *
     * @param bytes input storage
     * @param start first byte to copy
     * @param end exclusive end of the field
     * @throws IOException if a transport write fails
     */
    private void writeRange(byte[] bytes, int start, int end) throws IOException {
      checkWritable();
      copyRange(bytes, start, end);
    }

    /**
     * Copies a validated byte range into successive stream batches after the caller checks
     * ownership.
     *
     * @param bytes input storage
     * @param offset first byte to copy
     * @param end exclusive end of the range
     * @return this stream
     * @throws IOException if a transport write fails
     */
    private Stream copyRange(byte[] bytes, int offset, int end) throws IOException {
      while (offset < end) {
        final var count = Math.min(options.getStreamBufferBytes() - used, end - offset);
        append(bytes, offset, count);
        used += count;
        offset += count;
        if (used == options.getStreamBufferBytes()) {
          flush();
        }
      }

      return this;
    }

    /**
     * Sends pending bytes and waits for the transport to finish using the buffer.
     *
     * @return this stream
     * @throws IOException if the transport write fails
     */
    public Stream flush() throws IOException {
      require(State.STREAMING);

      Response.this.write(false, used);
      used = 0;
      return this;
    }

    /**
     * Uses Jetty's empty buffer for header-only and empty writes. Resets this stream's heap view
     * only after the preceding transport write succeeded.
     *
     * @param length pending bytes to expose from the start of the backing array
     * @return the view positioned at zero and limited to the pending bytes
     */
    private ByteBuffer view(int length) {
      if (length == 0) {
        return BufferUtil.EMPTY_BUFFER;
      }

      var current = view;
      if (current == null) {
        current = ByteBuffer.wrap(buffer);
        view = current;
      }

      current.clear();
      current.limit(length);

      return current;
    }

    /**
     * Keeps small batches on heap and promotes the pending prefix only once per pooled write.
     *
     * @param bytes caller input
     * @param offset first byte to copy
     * @param count bytes fitting before the next flush
     */
    private void append(byte[] bytes, int offset, int count) {
      final var required = used + count;
      // Lease a full batch only when more than half of it will be used.
      if (required > POOLED_BATCH_BYTES / 2
          && options.getStreamBufferBytes() == POOLED_BATCH_BYTES) {
        if (snapshot == null) {
          snapshot = copySnapshot(buffer, used, POOLED_BATCH_BYTES);
        }

        snapshot.put(bytes, offset, count);
      } else {
        ensureStorage(required);
        System.arraycopy(bytes, offset, buffer, used, count);
      }
    }

    /**
     * Grows physical storage without changing the configured automatic-flush boundary.
     *
     * @param required bytes that must fit before the next copy
     */
    private void ensureStorage(int required) {
      if (required <= buffer.length) {
        return;
      }

      final var configured = (int) options.getStreamBufferBytes();
      final var limit = configured == POOLED_BATCH_BYTES ? POOLED_BATCH_BYTES / 2 : configured;
      final var doubled = buffer.length > limit / 2 ? limit : buffer.length * 2;
      final var capacity = Math.clamp(Math.max(INITIAL_BUFFER_BYTES, doubled), required, limit);
      var grown = new byte[capacity];
      System.arraycopy(buffer, 0, grown, 0, used);
      buffer = grown;
      view = null;
    }
  }

  /** Codec-enabled response; inherited byte arrays and text never invoke the codec. */
  public static final class Typed extends Response {
    private final Codec codec;

    /**
     * Initializes the response paired with its one request, using the ordinary response state.
     *
     * @param delegate native output
     * @param options exchange limits
     * @param completion transport completion
     * @param head whether only representation metadata is sent
     * @param request paired request
     * @param codec shared application conversion
     */
    Typed(
        org.eclipse.jetty.server.Response delegate,
        Options options,
        Callback completion,
        boolean head,
        Request request,
        Codec codec) {
      super(delegate, options, completion, head, request);
      this.codec = Objects.requireNonNull(codec);
    }

    /**
     * Stages finite codec output with explicit media metadata. Validates writable state before
     * invoking the codec; conversion failure leaves the previous staged representation untouched.
     *
     * @param contentType response media type, including any explicit charset
     * @param value nonnull application representation
     * @return this response
     * @throws Exception if conversion fails; response limits and state rules remain unchanged
     */
    @SuppressWarnings("java:S112") // User codecs share Handler's checked exception contract.
    public Response.Typed body(String contentType, Object value) throws Exception {
      requireEncodedBody(contentType);
      Objects.requireNonNull(value);

      super.body(
          contentType, Objects.requireNonNull(codec.write(value), "Codec returned null bytes"));
      return this;
    }

    /**
     * Stages finite codec output without interpreting the selected media type or transcoding bytes.
     *
     * @param contentType response media metadata
     * @param value nonnull application representation
     * @return this response
     * @throws Exception if conversion fails
     */
    @SuppressWarnings("java:S112") // User codecs share Handler's checked exception contract.
    public Response.Typed body(MediaType contentType, Object value) throws Exception {
      return body(Objects.requireNonNull(contentType).value(), value);
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed body(String contentType, byte[] value) {
      super.body(contentType, value);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed body(MediaType contentType, byte[] value) {
      super.body(contentType, value);
      return this;
    }

    /**
     * Starts handler-owned SSE output with codec-backed object sends. Starting commits HTTP headers
     * immediately; object conversion cannot replace that committed response.
     *
     * @return event writer using this response's existing stream lifecycle
     * @throws IOException if initial output fails
     * @throws IllegalStateException if the response cannot become a stream
     */
    @Override
    public EventStream.Typed startEventStream() throws IOException {
      return new EventStream.Typed(startStream(EVENT_STREAM_CONTENT_TYPE), codec);
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed status(int code) {
      super.status(code);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed setHeader(String name, String value) {
      super.setHeader(name, value);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed addHeader(String name, String value) {
      super.addHeader(name, value);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed removeHeader(String name) {
      super.removeHeader(name);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed text(String value) {
      super.text(value);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed text(String value, Charset charset) {
      super.text(value, charset);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed input(InputStream source, String contentType) throws IOException {
      super.input(source, contentType);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed file(Path source, String contentType) throws IOException {
      super.file(source, contentType);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed attachment(Path source, String contentType, String filename)
        throws IOException {
      super.attachment(source, contentType, filename);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed disableCompression() {
      super.disableCompression();
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed cookie(String name, String value) {
      super.cookie(name, value);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed cookie(Cookie cookie) {
      super.cookie(cookie);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed removeCookie(String name) {
      super.removeCookie(name);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed removeCookie(String name, String path, @Nullable String domain) {
      super.removeCookie(name, path, domain);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed removeCookie(Cookie cookie) {
      super.removeCookie(cookie);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed redirect(String location) {
      super.redirect(location);
      return this;
    }

    /** {@inheritDoc} */
    @Override
    public Response.Typed redirect(String location, HttpStatusCodes code) {
      super.redirect(location, code);
      return this;
    }
  }
}
