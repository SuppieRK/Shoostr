# Shoostr

[![SonarQube Cloud quality gate](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=alert_status)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![SonarQube Cloud coverage](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=coverage)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![shoostr-core on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-core?label=shoostr-core)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core)
[![shoostr-test on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-test?label=shoostr-test)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-test)
[![shoostr-core Javadoc](https://www.javadocs.dev/io.github.suppierk/shoostr-core/badge.svg)](https://www.javadocs.dev/io.github.suppierk/shoostr-core/latest)
[![Web Frameworks Benchmark](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/badge-language.svg)](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/)

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md)

Shoostr는 HTTP API 개발을 위한 [Jetty](https://jetty.org/) 기반의 Java 웹 프레임워크입니다.
프레임워크 전용 애너테이션 없이 Java API의 메서드를 연이어 호출해 라우트와 핸들러를 등록할 수 있습니다.

[설치](https://suppierk.github.io/Shoostr/ko/start/libraries/) · [첫 HTTP 요청](https://suppierk.github.io/Shoostr/ko/start/first-request/) · [가이드](https://suppierk.github.io/Shoostr/ko/) · [Java API](https://suppierk.github.io/Shoostr/ko/start/api/)

## 빠른 시작

Java 21 이상이 필요합니다. HTTP 요청을 처리하려면 `io.github.suppierk:shoostr-core`를,
테스트하려면 `io.github.suppierk:shoostr-test`를 의존성에 추가하세요.
Maven과 Gradle에 지정할 최신 버전은 [설치 가이드](https://suppierk.github.io/Shoostr/ko/start/libraries/)에서 확인할 수 있습니다.

아래 애플리케이션은 `GET /hello` 요청에 일반 텍스트로 응답하고 SLF4J를 통해 서버 주소를 로그에 기록합니다.
로그를 보려면 Logback과 같은 SLF4J 제공자를 추가하세요.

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

애플리케이션을 시작하고 <http://127.0.0.1:8080/hello>를 여세요. 기본적으로 서버는 모든 IPv4 네트워크 인터페이스에서 연결을 수신합니다.
[서버 옵션](https://suppierk.github.io/Shoostr/ko/application/server-options/)에서 수신 주소와 포트를 변경할 수 있습니다.

[첫 HTTP 요청 가이드](https://suppierk.github.io/Shoostr/ko/start/first-request/)에서는 이 클래스의 동작 방식과 HTTP를 통해 테스트하는 방법을 설명합니다.

## Shoostr로 구현할 수 있는 기능

- **HTTP API**에서 [라우트를 그룹으로 묶고](https://suppierk.github.io/Shoostr/ko/routing/groups/) [요청 매개변수](https://suppierk.github.io/Shoostr/ko/request/parameters/)를 읽을 수 있습니다.
  원하는 라이브러리로 [JSON](https://suppierk.github.io/Shoostr/ko/json/codec/)을 처리하고 그룹별로 [오류 응답](https://suppierk.github.io/Shoostr/ko/errors/exceptions/)을 설정할 수 있습니다.
- **파일 전송** 시 [멀티파트 폼](https://suppierk.github.io/Shoostr/ko/bodies/multipart/)으로 파일을 업로드받고 [다운로드](https://suppierk.github.io/Shoostr/ko/resources/downloads/) 기능과
  [정적 파일](https://suppierk.github.io/Shoostr/ko/resources/static/)을 제공할 수 있습니다.
- **실시간 데이터 통신**에는 [응답 스트리밍](https://suppierk.github.io/Shoostr/ko/streaming/output/), [서버 전송 이벤트(SSE)](https://suppierk.github.io/Shoostr/ko/streaming/sse/),
  [WebSocket](https://suppierk.github.io/Shoostr/ko/websockets/managed/)을 사용할 수 있습니다.

핸들러는 기본적으로 플랫폼 스레드에서 실행됩니다. [가상 스레드로 전환](https://suppierk.github.io/Shoostr/ko/lifecycle/executors/)할 수도 있습니다.

선택적 라이브러리를 추가하면 [pac4j 인증](https://suppierk.github.io/Shoostr/ko/security/pac4j/), [Micrometer 메트릭](https://suppierk.github.io/Shoostr/ko/observability/metrics/),
[OpenTelemetry 추적](https://suppierk.github.io/Shoostr/ko/observability/tracing/), [OpenAPI 문서](https://suppierk.github.io/Shoostr/ko/openapi/documents/),
[MCP 서버](https://suppierk.github.io/Shoostr/ko/mcp/server/)를 연동할 수 있습니다. 선택한 서드 파티 라이브러리의 설정, 보안 업데이트, 호환성 확인은 사용자가 담당합니다.

## 릴리스

공개 API는 안정적이며 앞으로 출시될 버전에서도 계속 지원됩니다. 각 라이브러리의 최신 버전에만 [수정 사항이 적용됩니다](SECURITY.md).

## 지원 범위

Shoostr는 라우팅, 프로토콜 처리, 요청과 응답의 관리 주체 지정, 전송 계층의 수명 주기 관리 등 HTTP 서버의 역할에 집중합니다.
기존 외부 라이브러리를 조합해 구현할 수 있는 기능은 이 범위에서 제외됩니다.

라이브러리 조합에 필요한 경우 Shoostr는 HTTP 서버가 지켜야 할 규약을 추가합니다.
연동 모듈은 이 규약에 따라 기존 라이브러리를 연결합니다. 라이브러리의 기능을 다시 구현하거나 별도의 설정 체계를 도입하지 않습니다.
[동시 스트림 수 제한 가이드](https://suppierk.github.io/Shoostr/ko/lifecycle/stream-admission/)에서 Resilience4j를 조합하는 예를 살펴볼 수 있습니다.

## 기여하기

풀 리퀘스트를 열기 전에 [기여 가이드](CONTRIBUTING.md)를 읽어 주세요.
Shoostr는 [Apache License 2.0](LICENSE)을 따릅니다.
