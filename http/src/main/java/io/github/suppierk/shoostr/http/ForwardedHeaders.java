package io.github.suppierk.shoostr.http;

/** Selects the single forwarding header family accepted from trusted reverse proxies. */
public enum ForwardedHeaders {
  /** Uses the standardized RFC 7239 {@code Forwarded} field. */
  RFC7239,

  /**
   * Uses the legacy {@code X-Forwarded-*} fields. A single host, protocol or port value applies to
   * the selected hop. Several values must align with the {@code X-Forwarded-For} entries.
   */
  X_FORWARDED
}
