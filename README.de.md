# Shoostr

[![SonarQube Cloud quality gate](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=alert_status)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![SonarQube Cloud coverage](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=coverage)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![shoostr-core on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-core?label=shoostr-core)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core)
[![shoostr-test on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-test?label=shoostr-test)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-test)
[![shoostr-core Javadoc](https://www.javadocs.dev/io.github.suppierk/shoostr-core/badge.svg)](https://www.javadocs.dev/io.github.suppierk/shoostr-core/latest)
[![Web Frameworks Benchmark](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/badge-language.svg)](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/)

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md)

Shoostr ist ein Java-Webframework für HTTP-APIs und basiert auf [Jetty](https://jetty.org/).
Routen und Handler registrierst du durch verkettete Methodenaufrufe der Java-API, ganz ohne Annotationen des Frameworks.

[Installation](https://suppierk.github.io/Shoostr/de/start/libraries/) · [Erste HTTP-Anfrage](https://suppierk.github.io/Shoostr/de/start/first-request/) · [Anleitungen](https://suppierk.github.io/Shoostr/de/) · [Java-API](https://suppierk.github.io/Shoostr/de/start/api/)

## Schnellstart

Du brauchst Java 21 oder neuer. Binde `io.github.suppierk:shoostr-core` für die Verarbeitung von HTTP-Anfragen
und `io.github.suppierk:shoostr-test` für die Tests ein. Die aktuellen Versionen für Maven und Gradle findest du
in der [Installationsanleitung](https://suppierk.github.io/Shoostr/de/start/libraries/).

Diese Anwendung antwortet auf `GET /hello` mit einfachem Text und protokolliert ihre Adresse über SLF4J.
Damit du die Meldung siehst, binde einen SLF4J-Provider wie Logback ein.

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

Starte die Anwendung und öffne <http://127.0.0.1:8080/hello>. Standardmäßig nimmt der Server auf allen IPv4-Netzwerkschnittstellen
Verbindungen entgegen. Adresse und Port kannst du in den [Serveroptionen](https://suppierk.github.io/Shoostr/de/application/server-options/) ändern.

Die [Anleitung zur ersten HTTP-Anfrage](https://suppierk.github.io/Shoostr/de/start/first-request/) erklärt, wie diese Klasse funktioniert und wie du sie über HTTP testest.

## Was du mit Shoostr entwickeln kannst

- **HTTP-APIs**. Fasse [Routen zu Gruppen zusammen](https://suppierk.github.io/Shoostr/de/routing/groups/), lies [Anfrageparameter](https://suppierk.github.io/Shoostr/de/request/parameters/) aus,
  verarbeite [JSON](https://suppierk.github.io/Shoostr/de/json/codec/) mit der Bibliothek deiner Wahl und lege [Fehlerantworten](https://suppierk.github.io/Shoostr/de/errors/exceptions/) für jede Gruppe fest.
- **Dateidienste**. Nimm Dateien über [Multipart-Formulare](https://suppierk.github.io/Shoostr/de/bodies/multipart/) entgegen, biete [Downloads](https://suppierk.github.io/Shoostr/de/resources/downloads/) an
  und liefere [statische Dateien](https://suppierk.github.io/Shoostr/de/resources/static/) aus.
- **Echtzeitanwendungen**. Nutze [Streaming-Antworten](https://suppierk.github.io/Shoostr/de/streaming/output/), [Server-Sent Events](https://suppierk.github.io/Shoostr/de/streaming/sse/)
  und [WebSockets](https://suppierk.github.io/Shoostr/de/websockets/managed/).

Handler laufen standardmäßig auf Plattform-Threads. Du kannst auch [virtuelle Threads verwenden](https://suppierk.github.io/Shoostr/de/lifecycle/executors/).

Über optionale Bibliotheken kannst du [Authentifizierung mit pac4j](https://suppierk.github.io/Shoostr/de/security/pac4j/), [Micrometer-Metriken](https://suppierk.github.io/Shoostr/de/observability/metrics/),
[Tracing mit OpenTelemetry](https://suppierk.github.io/Shoostr/de/observability/tracing/), [OpenAPI-Dokumente](https://suppierk.github.io/Shoostr/de/openapi/documents/) und [MCP-Server](https://suppierk.github.io/Shoostr/de/mcp/server/) einbinden.
Für die Konfiguration, Sicherheitsupdates und Kompatibilitätsprüfungen der gewählten Drittanbieterbibliotheken bist du verantwortlich.

## Versionen

Die öffentliche API ist stabil und wird auch in künftigen Versionen unterstützt. Nur die jeweils neueste Version einer Bibliothek
[erhält Fehlerkorrekturen](SECURITY.md).

## Funktionsumfang

Shoostr übernimmt die Aufgaben eines HTTP-Servers. Es verarbeitet Routen und Protokolle, verwaltet den Lebenszyklus der Transportschicht
und legt fest, wer für Anfragen und Antworten verantwortlich ist. Funktionen, die sich durch die Kombination
vorhandener externer Bibliotheken umsetzen lassen, liegen außerhalb dieses Bereichs.

Wenn das Zusammenspiel der Bibliotheken zusätzliche Schnittstellenverträge auf Serverseite erfordert, definiert Shoostr diese Verträge.
Die Integrationen binden bestehende Bibliotheken daran an, ohne deren Funktionen nachzubauen oder eigene, parallele Konfigurationsmodelle
einzuführen. Die [Anleitung zur Begrenzung gleichzeitiger Streams](https://suppierk.github.io/Shoostr/de/lifecycle/stream-admission/) zeigt das Zusammenspiel mit Resilience4j.

## Mitwirken

Lies den [Leitfaden für Mitwirkende](CONTRIBUTING.md), bevor du einen Pull Request öffnest.
Shoostr steht unter der [Apache-Lizenz 2.0](LICENSE).
