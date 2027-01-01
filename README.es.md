# Shoostr

[![SonarQube Cloud quality gate](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=alert_status)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![SonarQube Cloud coverage](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=coverage)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![shoostr-core on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-core?label=shoostr-core)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core)
[![shoostr-test on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-test?label=shoostr-test)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-test)
[![shoostr-core Javadoc](https://www.javadocs.dev/io.github.suppierk/shoostr-core/badge.svg)](https://www.javadocs.dev/io.github.suppierk/shoostr-core/latest)
[![Web Frameworks Benchmark](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/badge-language.svg)](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/)

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md)

Shoostr es un framework web de Java basado en [Jetty](https://jetty.org/) para crear API HTTP.
Puedes registrar rutas y manejadores encadenando llamadas a la API de Java, sin usar anotaciones del framework.

[Instalación](https://suppierk.github.io/Shoostr/es/start/libraries/) · [Primera solicitud HTTP](https://suppierk.github.io/Shoostr/es/start/first-request/) · [Guías](https://suppierk.github.io/Shoostr/es/) · [API de Java](https://suppierk.github.io/Shoostr/es/start/api/)

## Inicio rápido

Necesitas Java 21 o una versión posterior. Añade `io.github.suppierk:shoostr-core` para atender solicitudes HTTP
y `io.github.suppierk:shoostr-test` para hacer pruebas. La [guía de instalación](https://suppierk.github.io/Shoostr/es/start/libraries/)
indica las versiones más recientes para Maven y Gradle.

Esta aplicación responde a `GET /hello` con texto sin formato y registra su dirección mediante SLF4J.
Para ver el mensaje, añade un proveedor de SLF4J como Logback.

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

Inicia la aplicación y abre <http://127.0.0.1:8080/hello>. De forma predeterminada, el servidor escucha en todas las interfaces IPv4.
Puedes cambiar la dirección y el puerto en las [opciones del servidor](https://suppierk.github.io/Shoostr/es/application/server-options/).

La [guía de la primera solicitud](https://suppierk.github.io/Shoostr/es/start/first-request/) explica cómo funciona esta clase y cómo probarla a través de HTTP.

## Qué puedes crear con Shoostr

- **API HTTP**. Agrupa [rutas](https://suppierk.github.io/Shoostr/es/routing/groups/), lee [parámetros de las solicitudes](https://suppierk.github.io/Shoostr/es/request/parameters/),
  procesa [JSON](https://suppierk.github.io/Shoostr/es/json/codec/) con la biblioteca que prefieras y configura [respuestas de error](https://suppierk.github.io/Shoostr/es/errors/exceptions/) para cada grupo.
- **Servicios de archivos**. Recibe archivos mediante [formularios multiparte](https://suppierk.github.io/Shoostr/es/bodies/multipart/), ofrece [descargas](https://suppierk.github.io/Shoostr/es/resources/downloads/)
  y sirve [archivos estáticos](https://suppierk.github.io/Shoostr/es/resources/static/).
- **Aplicaciones en tiempo real**. Usa [respuestas en streaming](https://suppierk.github.io/Shoostr/es/streaming/output/), [eventos enviados por el servidor (SSE)](https://suppierk.github.io/Shoostr/es/streaming/sse/)
  y [WebSockets](https://suppierk.github.io/Shoostr/es/websockets/managed/).

Los manejadores se ejecutan de forma predeterminada en hilos de plataforma. También puedes [usar hilos virtuales](https://suppierk.github.io/Shoostr/es/lifecycle/executors/).

Las bibliotecas opcionales permiten integrar la [autenticación con pac4j](https://suppierk.github.io/Shoostr/es/security/pac4j/), las [métricas de Micrometer](https://suppierk.github.io/Shoostr/es/observability/metrics/),
las [trazas de OpenTelemetry](https://suppierk.github.io/Shoostr/es/observability/tracing/), los [documentos OpenAPI](https://suppierk.github.io/Shoostr/es/openapi/documents/) y los [servidores MCP](https://suppierk.github.io/Shoostr/es/mcp/server/).
Tú te encargas de configurar las bibliotecas de terceros que elijas, aplicar las actualizaciones de seguridad y comprobar la compatibilidad.

## Versiones

La API pública es estable y las versiones futuras seguirán siendo compatibles con ella.
Solo la última versión de cada biblioteca [recibe correcciones](SECURITY.md).

## Alcance

Shoostr se centra en las tareas de un servidor HTTP. Gestiona las rutas y los protocolos, define quién se hace cargo
de cada solicitud y respuesta y controla el ciclo de vida del transporte. Las funciones que se pueden obtener
combinando bibliotecas externas existentes quedan fuera de este ámbito.

Cuando la combinación de bibliotecas requiere contratos adicionales por parte del servidor HTTP, Shoostr los define.
Las integraciones conectan esos contratos con las bibliotecas existentes sin duplicar sus funciones ni introducir
modelos de configuración paralelos. La [guía para limitar los flujos simultáneos](https://suppierk.github.io/Shoostr/es/lifecycle/stream-admission/) muestra cómo combinar Shoostr con Resilience4j.

## Cómo contribuir

Lee la [guía de contribución](CONTRIBUTING.md) antes de abrir una solicitud de cambios.
Shoostr se distribuye bajo la [licencia Apache 2.0](LICENSE).
