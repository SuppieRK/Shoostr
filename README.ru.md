# Shoostr

[![SonarQube Cloud quality gate](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=alert_status)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![SonarQube Cloud coverage](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=coverage)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![shoostr-core on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-core?label=shoostr-core)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core)
[![shoostr-test on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-test?label=shoostr-test)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-test)
[![shoostr-core Javadoc](https://www.javadocs.dev/io.github.suppierk/shoostr-core/badge.svg)](https://www.javadocs.dev/io.github.suppierk/shoostr-core/latest)
[![Web Frameworks Benchmark](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/badge-language.svg)](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/)

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md)

Shoostr — веб-фреймворк на Java для создания HTTP API на базе [Jetty](https://jetty.org/).
Маршруты и обработчики регистрируются цепочкой вызовов методов Java API без аннотаций фреймворка.

[Установка](https://suppierk.github.io/Shoostr/ru/start/libraries/) · [Первый HTTP-запрос](https://suppierk.github.io/Shoostr/ru/start/first-request/) · [Руководства](https://suppierk.github.io/Shoostr/ru/) · [Java API](https://suppierk.github.io/Shoostr/ru/start/api/)

## Быстрый старт

Понадобится Java 21 или новее. Добавьте в зависимости `io.github.suppierk:shoostr-core` для обработки HTTP-запросов
и `io.github.suppierk:shoostr-test` для тестирования. Актуальные версии для Maven и Gradle приведены
в [руководстве по установке](https://suppierk.github.io/Shoostr/ru/start/libraries/).

Это приложение отвечает на запрос `GET /hello` обычным текстом и записывает свой адрес в журнал через SLF4J.
Чтобы увидеть сообщение, добавьте реализацию SLF4J, например Logback.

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

Запустите приложение и откройте <http://127.0.0.1:8080/hello>. По умолчанию сервер принимает подключения
на всех сетевых интерфейсах IPv4. Адрес и порт можно изменить в [настройках сервера](https://suppierk.github.io/Shoostr/ru/application/server-options/).

В руководстве «[Первый HTTP-запрос](https://suppierk.github.io/Shoostr/ru/start/first-request/)» разбирается этот класс и показано, как протестировать его по HTTP.

## Возможности Shoostr

- **HTTP API**. Объединяйте [маршруты в группы](https://suppierk.github.io/Shoostr/ru/routing/groups/), читайте [параметры запроса](https://suppierk.github.io/Shoostr/ru/request/parameters/),
  работайте с [JSON](https://suppierk.github.io/Shoostr/ru/json/codec/) через выбранную библиотеку и настраивайте [ответы при ошибках](https://suppierk.github.io/Shoostr/ru/errors/exceptions/) для каждой группы.
- **Работа с файлами**. Принимайте файлы через [составные формы](https://suppierk.github.io/Shoostr/ru/bodies/multipart/), отдавайте их
  [для скачивания](https://suppierk.github.io/Shoostr/ru/resources/downloads/) и обслуживайте [статические файлы](https://suppierk.github.io/Shoostr/ru/resources/static/).
- **Обмен данными в реальном времени**. Используйте [потоковые ответы](https://suppierk.github.io/Shoostr/ru/streaming/output/),
  [события, отправляемые сервером (SSE)](https://suppierk.github.io/Shoostr/ru/streaming/sse/), и [WebSocket](https://suppierk.github.io/Shoostr/ru/websockets/managed/).

По умолчанию обработчики выполняются в платформенных потоках. Можно [перейти на виртуальные потоки](https://suppierk.github.io/Shoostr/ru/lifecycle/executors/).

Дополнительные библиотеки позволяют подключить [аутентификацию через pac4j](https://suppierk.github.io/Shoostr/ru/security/pac4j/), [метрики Micrometer](https://suppierk.github.io/Shoostr/ru/observability/metrics/),
[трассировку OpenTelemetry](https://suppierk.github.io/Shoostr/ru/observability/tracing/), [документацию OpenAPI](https://suppierk.github.io/Shoostr/ru/openapi/documents/) и [серверы MCP](https://suppierk.github.io/Shoostr/ru/mcp/server/).
Вы отвечаете за настройку выбранных сторонних библиотек, установку обновлений безопасности и проверку совместимости.

## Выпуски

Публичный API стабилен и будет поддерживаться в следующих версиях. [Исправления выходят](SECURITY.md) только для последней версии каждой библиотеки.

## Границы ответственности

Shoostr отвечает за обработку HTTP-запросов на сервере. Сюда входят маршрутизация, работа с протоколами,
распределение ответственности за запрос и ответ, а также управление жизненным циклом транспорта.
Функции, которые можно реализовать, сочетая существующие сторонние библиотеки, выходят за эти рамки.

Когда для совместной работы библиотек нужны дополнительные контракты со стороны HTTP-сервера, Shoostr их определяет.
Модули интеграции связывают эти контракты с существующими библиотеками, не дублируя их функции и не вводя отдельную систему настроек.
В [руководстве по ограничению числа одновременно открытых потоков данных](https://suppierk.github.io/Shoostr/ru/lifecycle/stream-admission/) этот подход показан на примере Resilience4j.

## Участие в разработке

Прежде чем открыть пул-реквест, прочитайте [руководство для участников](CONTRIBUTING.md).
Shoostr распространяется под лицензией [Apache License 2.0](LICENSE).
