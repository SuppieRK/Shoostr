# Shoostr

[![SonarQube Cloud quality gate](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=alert_status)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![SonarQube Cloud coverage](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=coverage)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![shoostr-core on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-core?label=shoostr-core)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core)
[![shoostr-test on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-test?label=shoostr-test)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-test)
[![shoostr-core Javadoc](https://www.javadocs.dev/io.github.suppierk/shoostr-core/badge.svg)](https://www.javadocs.dev/io.github.suppierk/shoostr-core/latest)
[![Web Frameworks Benchmark](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/badge-language.svg)](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/)

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md)

Shoostr is a Java web framework for HTTP APIs, built on [Jetty](https://jetty.org/).
Register routes and handlers through a fluent Java API, without framework annotations.

[Install](https://suppierk.github.io/Shoostr/start/libraries/) · [First HTTP request](https://suppierk.github.io/Shoostr/start/first-request/) · [Guides](https://suppierk.github.io/Shoostr/) · [Java API](https://suppierk.github.io/Shoostr/start/api/)

## Quick start

You need Java 21 or later. Add `io.github.suppierk:shoostr-core` to serve HTTP and
`io.github.suppierk:shoostr-test` to test it. The [installation guide](https://suppierk.github.io/Shoostr/start/libraries/)
has current versions for Maven and Gradle.

This application answers `GET /hello` with plain text. It logs its address through SLF4J;
add a provider such as Logback to see the message.

```java
import io.github.suppierk.shoostr.Shoostr;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class HelloExample {
    private static final Logger LOGGER =
            LoggerFactory.getLogger(HelloExample.class);

    public static void main(String[] args) throws Exception {
        var app = application();
        app.start();

        LOGGER.info("Hello: http://127.0.0.1:{}/hello", app.port());
    }

    public static Shoostr application() {
        return new Shoostr()
            .routes(routes ->
                routes.get(
                    "/hello",
                    (request, response) -> response.text("Hello, Shoostr!")
                )
            );
    }
}
```

Start it and open <http://127.0.0.1:8080/hello>. The server listens on every IPv4 interface by default;
[server options](https://suppierk.github.io/Shoostr/application/server-options/) change the address and port.

The [first-request guide](https://suppierk.github.io/Shoostr/start/first-request/) explains this class and tests it over HTTP.

## What you can build

- **HTTP APIs:** [route groups](https://suppierk.github.io/Shoostr/routing/groups/), [request parameters](https://suppierk.github.io/Shoostr/request/parameters/),
  [JSON](https://suppierk.github.io/Shoostr/json/codec/) with the library you choose, and [error responses](https://suppierk.github.io/Shoostr/errors/exceptions/) for each group.
- **Uploads and files:** [multipart forms](https://suppierk.github.io/Shoostr/bodies/multipart/), [downloads](https://suppierk.github.io/Shoostr/resources/downloads/)
  and [static files](https://suppierk.github.io/Shoostr/resources/static/).
- **Live data:** [streaming responses](https://suppierk.github.io/Shoostr/streaming/output/), [server-sent events](https://suppierk.github.io/Shoostr/streaming/sse/)
  and [WebSockets](https://suppierk.github.io/Shoostr/websockets/managed/).

Handlers run on platform threads by default. You can [select virtual threads](https://suppierk.github.io/Shoostr/lifecycle/executors/).

Optional libraries connect [pac4j authentication](https://suppierk.github.io/Shoostr/security/pac4j/), [Micrometer metrics](https://suppierk.github.io/Shoostr/observability/metrics/),
[OpenTelemetry tracing](https://suppierk.github.io/Shoostr/observability/tracing/), [OpenAPI documents](https://suppierk.github.io/Shoostr/openapi/documents/) and
[MCP servers](https://suppierk.github.io/Shoostr/mcp/server/). You own the configuration, security updates and compatibility checks
for the third-party libraries you select.

## Releases

The public API is stable, and new releases continue to support it. Only the latest release of each library [receives fixes](SECURITY.md).

## Scope

Shoostr's feature scope is HTTP serving: routing, protocol handling, request and response
ownership, and transport lifecycle. Behavior that an existing external library can provide
through composition is outside that scope.

Shoostr adds serving contracts where composition requires them. Integrations connect those
contracts to existing libraries without recreating their features or introducing parallel
configuration models. The [guide to limiting concurrent streams](https://suppierk.github.io/Shoostr/lifecycle/stream-admission/) shows this composition with Resilience4j.

## Contribute

Read the [contribution guide](CONTRIBUTING.md) before you open a pull request.
Shoostr uses the [Apache License 2.0](LICENSE).
