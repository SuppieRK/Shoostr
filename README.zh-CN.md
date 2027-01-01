# Shoostr

[![SonarQube Cloud quality gate](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=alert_status)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![SonarQube Cloud coverage](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=coverage)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![shoostr-core on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-core?label=shoostr-core)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core)
[![shoostr-test on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-test?label=shoostr-test)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-test)
[![shoostr-core Javadoc](https://www.javadocs.dev/io.github.suppierk/shoostr-core/badge.svg)](https://www.javadocs.dev/io.github.suppierk/shoostr-core/latest)
[![Web Frameworks Benchmark](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/badge-language.svg)](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/)

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md)

Shoostr 是一个基于 [Jetty](https://jetty.org/) 的 Java Web 框架，用于构建 HTTP API。
通过链式调用 Java API 即可注册路由和处理器，无需使用框架注解。

[安装](https://suppierk.github.io/Shoostr/zh-cn/start/libraries/) · [第一个 HTTP 请求](https://suppierk.github.io/Shoostr/zh-cn/start/first-request/) · [指南](https://suppierk.github.io/Shoostr/zh-cn/) · [Java API](https://suppierk.github.io/Shoostr/zh-cn/start/api/)

## 快速开始

需要 Java 21 或更高版本。添加依赖 `io.github.suppierk:shoostr-core` 来提供 HTTP 服务，
再添加 `io.github.suppierk:shoostr-test` 来测试服务。
[安装指南](https://suppierk.github.io/Shoostr/zh-cn/start/libraries/)列出了 Maven 和 Gradle 所用的最新依赖版本。

下面的应用以纯文本响应 `GET /hello` 请求，并通过 SLF4J 记录服务地址。
要查看这条日志，请添加 Logback 等 SLF4J 提供程序。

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

启动应用后，打开 <http://127.0.0.1:8080/hello>。默认情况下，服务器监听所有 IPv4 网络接口。
可以通过[服务器选项](https://suppierk.github.io/Shoostr/zh-cn/application/server-options/)更改监听地址和端口。

[第一个 HTTP 请求](https://suppierk.github.io/Shoostr/zh-cn/start/first-request/)介绍了这个类的工作原理，并演示了如何通过 HTTP 进行测试。

## 可以用 Shoostr 构建什么

- **HTTP API** 支持[路由分组](https://suppierk.github.io/Shoostr/zh-cn/routing/groups/)和[请求参数](https://suppierk.github.io/Shoostr/zh-cn/request/parameters/)，
  可用自己选择的库处理 [JSON](https://suppierk.github.io/Shoostr/zh-cn/json/codec/)，还可为每个路由组单独设置[错误响应](https://suppierk.github.io/Shoostr/zh-cn/errors/exceptions/)。
- **文件上传与分发** 支持 [multipart 表单](https://suppierk.github.io/Shoostr/zh-cn/bodies/multipart/)、[文件下载](https://suppierk.github.io/Shoostr/zh-cn/resources/downloads/)和[静态文件](https://suppierk.github.io/Shoostr/zh-cn/resources/static/)。
- **实时数据传输** 支持[流式响应](https://suppierk.github.io/Shoostr/zh-cn/streaming/output/)、[服务器发送事件（SSE）](https://suppierk.github.io/Shoostr/zh-cn/streaming/sse/)和 [WebSocket](https://suppierk.github.io/Shoostr/zh-cn/websockets/managed/)。

处理器默认在平台线程上运行，也可以[改用虚拟线程](https://suppierk.github.io/Shoostr/zh-cn/lifecycle/executors/)。

通过可选库，可以接入 [pac4j 身份验证](https://suppierk.github.io/Shoostr/zh-cn/security/pac4j/)、[Micrometer 指标](https://suppierk.github.io/Shoostr/zh-cn/observability/metrics/)、
[OpenTelemetry 链路追踪](https://suppierk.github.io/Shoostr/zh-cn/observability/tracing/)、[OpenAPI 文档](https://suppierk.github.io/Shoostr/zh-cn/openapi/documents/)和 [MCP 服务器](https://suppierk.github.io/Shoostr/zh-cn/mcp/server/)。
所选第三方库的配置、安全更新和兼容性检查由你负责。

## 版本发布

公共 API 保持稳定，后续版本会继续支持现有 API。每个库只有最新版本会[获得修复](SECURITY.md)。

## 功能范围

Shoostr 专注于提供 HTTP 服务，涵盖路由、协议处理、请求与响应的管理职责以及传输层的生命周期。
凡是能通过组合现有外部库实现的功能，都不在这个范围内。

如果组合使用这些库需要 HTTP 服务层提供相应的接口约定，Shoostr 就会补充这些约定。
集成模块负责将这些约定与现有库对接，既不重复实现库的功能，也不另设一套配置模型。
[限制并发流数量的指南](https://suppierk.github.io/Shoostr/zh-cn/lifecycle/stream-admission/)以 Resilience4j 为例，演示了这种组合方式。

## 参与贡献

提交拉取请求前，请先阅读[贡献指南](CONTRIBUTING.md)。
Shoostr 采用 [Apache 许可证 2.0](LICENSE)。
