package io.github.suppierk.shoostr;

import io.github.suppierk.shoostr.http.HttpCharacters;
import io.github.suppierk.shoostr.http.HttpHeaders;
import io.github.suppierk.shoostr.http.HttpMethods;
import io.github.suppierk.shoostr.http.exceptions.BadRequestException;
import io.github.suppierk.shoostr.http.exceptions.ForbiddenException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.PreEncodedHttpField;
import org.jspecify.annotations.Nullable;

/**
 * Scoped browser response sharing, resolved before authentication and request admission.
 *
 * <p>Equality compares the private policy snapshot. Installation and route selection identify the
 * exact extension instance independently of this value comparison.
 *
 * @param policy mutable cross-origin configuration copied on construction
 */
public record Cors(CorsPolicy policy)
    implements ApplicationExtension<Cors.Configuration>, RouteExtension<Cors.Configuration> {
  private static final HttpField VARY_ORIGIN =
      new PreEncodedHttpField(HttpHeader.VARY, HttpHeaders.ORIGIN.value());
  private static final HttpFields VARIATION = HttpFields.from(VARY_ORIGIN);
  private static final HttpField VARY_METHOD =
      new PreEncodedHttpField(HttpHeader.VARY, HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD.value());
  private static final HttpField VARY_HEADERS =
      new PreEncodedHttpField(HttpHeader.VARY, HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS.value());
  static final HttpFields OPTIONS_VARIATION =
      HttpFields.from(VARY_ORIGIN, VARY_METHOD, VARY_HEADERS);
  private static final HttpField WILDCARD_ORIGIN =
      new PreEncodedHttpField(
          HttpHeader.ACCESS_CONTROL_ALLOW_ORIGIN, HttpCharacters.ASTERISK_STRING);
  private static final HttpField CREDENTIALS =
      new PreEncodedHttpField(HttpHeader.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");

  /**
   * Creates immutable sharing behavior from validated permissions.
   *
   * @param policy permissions to snapshot
   */
  public Cors {
    policy = new CorsPolicy(Objects.requireNonNull(policy));
  }

  /**
   * Validates preflight structure before target existence or policy grants.
   *
   * @param request incoming preflight
   * @throws BadRequestException if preflight fields are malformed
   */
  static void validatePreflight(Request request) {
    validatedOrigin(request.headers(HttpHeaders.ORIGIN.value()));
    final var methods = request.headers(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD.value());
    if (methods.size() != 1) {
      throw new BadRequestException();
    }

    validateToken(methods.getFirst());
    validateRequestedHeaders(request);
  }

  /**
   * Selects immutable response fields before application processing.
   *
   * @param policy private effective permissions for this binding
   * @param request invocation input
   * @param response output receiving required sharing fields
   * @return whether this is an admitted preflight
   * @throws BadRequestException if CORS fields are malformed
   * @throws ForbiddenException if cross-origin permissions are denied
   */
  static boolean prepare(CorsPolicy policy, Request request, Response response) {
    final var options = HttpMethods.OPTIONS.value().equals(request.method());
    final var variation = options ? OPTIONS_VARIATION : VARIATION;
    response.corsHeaders(variation);

    final var incomingOrigins = request.headers(HttpHeaders.ORIGIN.value());
    if (incomingOrigins.isEmpty()) {
      return false;
    }

    final var source = validatedOrigin(incomingOrigins);
    final var origin = incomingOrigins.getFirst();

    final var requestedMethods =
        options
            ? request.headers(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD.value())
            : List.<String>of();
    final var preflight = !requestedMethods.isEmpty();
    if (preflight && requestedMethods.size() != 1) {
      throw new BadRequestException();
    }

    if (!preflight && Origins.sameOrigin(source, request.effectiveUrl())) {
      return false;
    }

    final var method = preflight ? requestedMethods.getFirst() : request.method();
    validateToken(method);
    final var requested = preflight ? validateRequestedHeaders(request) : Set.<String>of();

    if (!policy.origins().contains(origin)
        && !policy.origins().contains(HttpCharacters.ASTERISK_STRING)) {
      throw new ForbiddenException();
    }

    if (!policy.allMethods()
        && !HttpMethods.httpMethod(method).map(policy.methods()::contains).orElse(false)) {
      throw new ForbiddenException();
    }

    final var fields = HttpFields.build(options ? 8 : 4);
    fields.add(variation);
    fields.add(
        policy.origins().contains(HttpCharacters.ASTERISK_STRING)
            ? WILDCARD_ORIGIN
            : new HttpField(HttpHeader.ACCESS_CONTROL_ALLOW_ORIGIN, origin));
    if (policy.credentials()) {
      fields.add(CREDENTIALS);
    }

    populateResponseHeaders(policy, fields, requested, method, preflight);
    response.corsHeaders(fields.asImmutable());

    return preflight;
  }

  /**
   * Requires exactly one concrete, syntactically valid Origin field.
   *
   * @param incomingOrigins raw Origin fields
   * @return parsed source, or null for the opaque origin
   * @throws BadRequestException if Origin is missing, repeated or malformed
   */
  private static @Nullable URI validatedOrigin(List<String> incomingOrigins) {
    if (incomingOrigins.size() != 1
        || HttpCharacters.ASTERISK_STRING.equals(incomingOrigins.getFirst())) {
      throw new BadRequestException();
    }

    final var origin = incomingOrigins.getFirst();

    try {
      return Origins.validateOrigin(origin);
    } catch (IllegalArgumentException failure) {
      throw new BadRequestException(failure);
    }
  }

  /**
   * Adds response headers that differ between preflight and ordinary CORS requests.
   *
   * @param policy private effective permissions
   * @param fields mutable response fields
   * @param requested validated requested header names
   * @param method validated requested method
   * @param preflight whether the request is a preflight
   */
  private static void populateResponseHeaders(
      CorsPolicy policy,
      HttpFields.Mutable fields,
      Set<String> requested,
      String method,
      boolean preflight) {
    if (preflight) {
      checkRequestedHeaders(policy, requested);
      fields.add(HttpHeader.ACCESS_CONTROL_ALLOW_METHODS, method);
      if (!requested.isEmpty()) {
        fields.add(HttpHeader.ACCESS_CONTROL_ALLOW_HEADERS, String.join(", ", requested));
      }

      fields.add(HttpHeader.ACCESS_CONTROL_MAX_AGE, Long.toString(policy.maxAgeSeconds()));
    } else if (!policy.exposedHeaderValue().isEmpty()) {
      fields.add(HttpHeader.ACCESS_CONTROL_EXPOSE_HEADERS, policy.exposedHeaderValue());
    }
  }

  /**
   * Checks the validated header names against the selected permissions.
   *
   * @param policy private effective permissions
   * @param names unique lowercase header names in stable order
   * @throws ForbiddenException if a requested header is not allowed
   */
  private static void checkRequestedHeaders(CorsPolicy policy, Set<String> names) {
    for (final var name : names) {
      if (!policy.allowedHeaders().contains(HttpHeaders.of(HttpCharacters.ASTERISK_STRING))
          && !policy.allowedHeaders().contains(HttpHeaders.of(name))) {
        throw new ForbiddenException();
      }
    }
  }

  /**
   * Parses header tokens without granting permissions.
   *
   * @param request incoming preflight
   * @return canonical names
   * @throws BadRequestException if preflight fields are malformed
   */
  private static Set<String> validateRequestedHeaders(Request request) {
    final var values = request.headers(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS.value());
    final var names = new TreeSet<String>();
    for (final var value : values) {
      for (final var token : value.split(HttpCharacters.COMMA_SIGN_STRING, -1)) {
        final var name = token.trim();
        if (name.isEmpty()) {
          continue;
        }

        validateToken(name);
        names.add(name.toLowerCase(Locale.ROOT));
      }
    }

    if (!values.isEmpty() && names.isEmpty()) {
      throw new BadRequestException();
    }

    return names;
  }

  /**
   * Checks the shared HTTP token grammar without constructing a field-name object.
   *
   * @param token untrusted method or header name
   * @throws BadRequestException if the value is not one token
   */
  private static void validateToken(String token) {
    if (!HttpCharacters.isValidHttpToken(token)) {
      throw new BadRequestException(
          new IllegalArgumentException("HTTP field name must be an RFC 9110 token"));
    }
  }

  /**
   * Returns a defensive configuration copy, including typed allowed/exposed headers.
   *
   * @return independent policy copy
   */
  @Override
  public CorsPolicy policy() {
    return new CorsPolicy(policy);
  }

  /** {@inheritDoc} */
  @Override
  public Configuration configure(Lifecycle endpoint, @Nullable Configuration inherited) {
    return new Configuration(endpoint, this, inherited);
  }

  /** Scope-local complete policy replacement for one installed owner. */
  public static final class Configuration {
    private final Lifecycle endpoint;
    private final Cors cors;
    private CorsPolicy policy;

    /**
     * Creates an independent selection.
     *
     * @param endpoint contribution scope
     * @param cors installed owner
     * @param inherited enclosing configuration, or null
     */
    private Configuration(Lifecycle endpoint, Cors cors, @Nullable Configuration inherited) {
      this.endpoint = Objects.requireNonNull(endpoint);
      this.cors = Objects.requireNonNull(cors);
      this.policy = inherited == null ? cors.policy : inherited.policy;
      endpoint.cors(cors, policy);
    }

    /**
     * Replaces the complete policy without changing the selected owner.
     *
     * @param contribution complete replacement copied before publication
     * @return this configuration
     * @throws IllegalStateException if registration has finished
     * @throws IllegalArgumentException if the resolved permissions are invalid
     */
    public Configuration policy(CorsPolicy contribution) {
      endpoint.requireMutable();
      final var combined = new CorsPolicy(Objects.requireNonNull(contribution));
      endpoint.cors(cors, combined);

      policy = combined;
      return this;
    }
  }
}
