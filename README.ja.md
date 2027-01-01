# Shoostr

[![SonarQube Cloud quality gate](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=alert_status)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![SonarQube Cloud coverage](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=coverage)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![shoostr-core on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-core?label=shoostr-core)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core)
[![shoostr-test on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-test?label=shoostr-test)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-test)
[![shoostr-core Javadoc](https://www.javadocs.dev/io.github.suppierk/shoostr-core/badge.svg)](https://www.javadocs.dev/io.github.suppierk/shoostr-core/latest)
[![Web Frameworks Benchmark](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/badge-language.svg)](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/)

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md)

Shoostr は、HTTP API の構築に使える [Jetty](https://jetty.org/) ベースの Java Web フレームワークです。
フレームワーク独自のアノテーションを使わずに、Java API のメソッドをつなげてルートとハンドラーを登録できます。

[インストール](https://suppierk.github.io/Shoostr/ja/start/libraries/) · [初めての HTTP リクエスト](https://suppierk.github.io/Shoostr/ja/start/first-request/) · [ガイド](https://suppierk.github.io/Shoostr/ja/) · [Java API](https://suppierk.github.io/Shoostr/ja/start/api/)

## クイックスタート

Java 21 以降が必要です。HTTP リクエストを処理するには `io.github.suppierk:shoostr-core` を、
テストには `io.github.suppierk:shoostr-test` を依存関係に追加します。
Maven と Gradle で指定する最新バージョンは[インストールガイド](https://suppierk.github.io/Shoostr/ja/start/libraries/)で確認できます。

次のアプリケーションは `GET /hello` にプレーンテキストを返し、SLF4J を通じて自身のアドレスをログに記録します。
ログを表示するには、Logback などの SLF4J プロバイダーを追加してください。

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

アプリケーションを起動し、<http://127.0.0.1:8080/hello> を開きます。デフォルトでは、サーバーはすべての IPv4 インターフェースで接続を待ち受けます。
待ち受けるアドレスとポートは[サーバーの設定](https://suppierk.github.io/Shoostr/ja/application/server-options/)で変更できます。

「[初めての HTTP リクエスト](https://suppierk.github.io/Shoostr/ja/start/first-request/)」では、このクラスの仕組みと、HTTP 経由でテストする方法を説明します。

## Shoostr でできること

- **HTTP API** では、[ルートをグループ化](https://suppierk.github.io/Shoostr/ja/routing/groups/)し、[リクエストパラメーター](https://suppierk.github.io/Shoostr/ja/request/parameters/)を読み取り、
  好きなライブラリで [JSON](https://suppierk.github.io/Shoostr/ja/json/codec/) を処理できます。グループごとに[エラーレスポンス](https://suppierk.github.io/Shoostr/ja/errors/exceptions/)も設定できます。
- **ファイルの送受信** では、[マルチパートフォーム](https://suppierk.github.io/Shoostr/ja/bodies/multipart/)でアップロードを受け付け、
  [ダウンロード](https://suppierk.github.io/Shoostr/ja/resources/downloads/)や[静的ファイルの配信](https://suppierk.github.io/Shoostr/ja/resources/static/)に対応できます。
- **リアルタイムのデータ通信** には、[レスポンスのストリーミング](https://suppierk.github.io/Shoostr/ja/streaming/output/)、
  [サーバー送信イベント（SSE）](https://suppierk.github.io/Shoostr/ja/streaming/sse/)、[WebSocket](https://suppierk.github.io/Shoostr/ja/websockets/managed/) を利用できます。

ハンドラーはデフォルトでプラットフォームスレッド上で動作します。[仮想スレッドに切り替える](https://suppierk.github.io/Shoostr/ja/lifecycle/executors/)こともできます。

オプションのライブラリを使うと、[pac4j による認証](https://suppierk.github.io/Shoostr/ja/security/pac4j/)、[Micrometer によるメトリクス収集](https://suppierk.github.io/Shoostr/ja/observability/metrics/)、
[OpenTelemetry によるトレース](https://suppierk.github.io/Shoostr/ja/observability/tracing/)、[OpenAPI ドキュメント](https://suppierk.github.io/Shoostr/ja/openapi/documents/)、
[MCP サーバー](https://suppierk.github.io/Shoostr/ja/mcp/server/)を組み込めます。採用したサードパーティ製ライブラリの設定、セキュリティ更新、互換性の確認は利用者が行います。

## リリース

公開 API は安定しており、今後のリリースでも引き続きサポートされます。[修正の対象](SECURITY.md)は各ライブラリの最新版に限られます。

## 対象範囲

Shoostr は HTTP サーバーとして、ルーティング、プロトコル処理、トランスポートのライフサイクル管理を担います。
また、リクエストとレスポンスを誰が管理するかを定めます。
既存の外部ライブラリを組み合わせて実現できる機能は対象外です。

ライブラリを組み合わせるために HTTP サーバー側で新たな取り決めが必要な場合は、Shoostr がその取り決めを定義します。
連携モジュールはそれに沿って既存のライブラリを接続します。ライブラリの機能を再実装したり、独自の設定体系を別に設けたりすることはありません。
[同時に開くストリーム数を制限するガイド](https://suppierk.github.io/Shoostr/ja/lifecycle/stream-admission/)では、Resilience4j を使ってこの組み合わせ方を紹介します。

## 開発に参加する

プルリクエストを送る前に、[コントリビューションガイド](CONTRIBUTING.md)をお読みください。
Shoostr は [Apache License 2.0](LICENSE) のもとで提供されています。
