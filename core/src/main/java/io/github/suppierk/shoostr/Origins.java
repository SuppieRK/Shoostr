package io.github.suppierk.shoostr;

import io.github.suppierk.shoostr.http.HttpCharacters;
import java.net.URI;
import org.jspecify.annotations.Nullable;

/** Shared exact origin parsing for independent browser policies. */
final class Origins {
  private static final String HTTP = "http";
  private static final String HTTPS = "https";

  /**
   * Prevents utility-class construction.
   *
   * @throws UnsupportedOperationException always
   */
  private Origins() {
    throw new UnsupportedOperationException("No instance creation is available");
  }

  /**
   * Recognizes HTTP and HTTPS scheme names without requiring canonical lowercase spelling.
   *
   * @param scheme URI scheme, or null for a relative reference
   * @return whether the scheme is HTTP or HTTPS, ignoring case
   */
  static boolean isHttpScheme(@Nullable String scheme) {
    return HTTP.equalsIgnoreCase(scheme) || HTTPS.equalsIgnoreCase(scheme);
  }

  /**
   * Compares scheme, host and effective port using only already-established proxy trust.
   *
   * @param origin validated incoming origin
   * @param url effective request URL, possibly with an unparseable raw path or query
   * @return whether this is ordinary same-origin traffic
   */
  static boolean sameOrigin(String origin, String url) {
    return sameOrigin("null".equals(origin) ? null : URI.create(origin), url);
  }

  /**
   * Compares an already parsed source with the effective request origin.
   *
   * @param source validated HTTP(S) origin, or null for an opaque origin
   * @param url effective request URL
   * @return whether the scheme, host and effective port match
   */
  static boolean sameOrigin(@Nullable URI source, String url) {
    if (source == null) {
      return false;
    }

    final var target = effectiveOrigin(url);
    if (target == null) {
      return false;
    }

    return source.getScheme().equalsIgnoreCase(target.getScheme())
        && source.getHost().equalsIgnoreCase(target.getHost())
        && effectivePort(source) == effectivePort(target);
  }

  /**
   * Parses only the effective scheme and authority, leaving preserved raw path/query untouched.
   *
   * @param url effective URL from the request or trusted proxy
   * @return origin tuple, or null if the URL has no absolute authority
   */
  static @Nullable URI effectiveOrigin(String url) {
    final var schemeEnd = url.indexOf(HttpCharacters.COLON_SIGN);
    if (schemeEnd < 0
        || url.length() < schemeEnd + 3
        || url.charAt(schemeEnd + 1) != HttpCharacters.PATH_SEPARATOR
        || url.charAt(schemeEnd + 2) != HttpCharacters.PATH_SEPARATOR) {
      return null;
    }

    var end = url.length();
    for (var index = schemeEnd + 3; index < url.length(); index++) {
      final var value = url.charAt(index);
      if (value == HttpCharacters.PATH_SEPARATOR
          || value == HttpCharacters.QUERY_SEPARATOR
          || value == HttpCharacters.FRAGMENT_SEPARATOR) {
        end = index;
        break;
      }
    }

    return URI.create(url.substring(0, end));
  }

  /**
   * Expands an omitted HTTP(S) default port for origin comparison.
   *
   * @param uri origin or request URL
   * @return explicit port or scheme default
   */
  private static int effectivePort(URI uri) {
    if (uri.getPort() >= 0) {
      return uri.getPort();
    }

    return HTTPS.equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
  }

  /**
   * Checks origin tuple syntax without DNS lookups or URL repair; matching remains exact.
   *
   * @param origin configured origin or supported special value
   * @return parsed tuple, or null for the opaque origin or wildcard
   * @throws IllegalArgumentException if origin is not an HTTP(S) tuple, null or wildcard
   */
  static @Nullable URI validateOrigin(String origin) {
    if ("null".equals(origin) || HttpCharacters.ASTERISK_STRING.equals(origin)) {
      return null;
    }

    var uri = URI.create(origin);
    if ((!HTTP.equals(uri.getScheme()) && !HTTPS.equals(uri.getScheme()))
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || !uri.getRawPath().isEmpty()
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || uri.getPort() > 65535
        || origin.indexOf(HttpCharacters.PERCENT_SIGN) >= 0
        || !origin.equals(
            uri.getScheme()
                + "://"
                + uri.getHost()
                + (uri.getPort() < 0 ? "" : HttpCharacters.COLON_SIGN_STRING + uri.getPort()))) {
      throw new IllegalArgumentException("Expected an exact HTTP(S) origin without a path");
    }

    return uri;
  }
}
