# Shoostr

[![SonarQube Cloud quality gate](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=alert_status)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![SonarQube Cloud coverage](https://sonarcloud.io/api/project_badges/measure?project=SuppieRK_Shoostr&metric=coverage)](https://sonarcloud.io/dashboard?id=SuppieRK_Shoostr)
[![shoostr-core on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-core?label=shoostr-core)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core)
[![shoostr-test on Maven Central](https://img.shields.io/maven-central/v/io.github.suppierk/shoostr-test?label=shoostr-test)](https://central.sonatype.com/artifact/io.github.suppierk/shoostr-test)
[![shoostr-core Javadoc](https://www.javadocs.dev/io.github.suppierk/shoostr-core/badge.svg)](https://www.javadocs.dev/io.github.suppierk/shoostr-core/latest)
[![Web Frameworks Benchmark](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/badge-language.svg)](https://web-frameworks-benchmark.vercel.app/frameworks/java/shoostr/)

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md)

Shoostr est un framework web Java basé sur [Jetty](https://jetty.org/) qui permet de créer des API HTTP.
Pour enregistrer les routes et leurs gestionnaires, il suffit d’enchaîner les appels aux méthodes de l’API Java, sans recourir à des annotations propres au framework.

[Installation](https://suppierk.github.io/Shoostr/fr/start/libraries/) · [Première requête HTTP](https://suppierk.github.io/Shoostr/fr/start/first-request/) · [Guides](https://suppierk.github.io/Shoostr/fr/) · [API Java](https://suppierk.github.io/Shoostr/fr/start/api/)

## Démarrage rapide

Vous avez besoin de Java 21 ou d’une version ultérieure. Ajoutez `io.github.suppierk:shoostr-core` pour traiter les requêtes HTTP
et `io.github.suppierk:shoostr-test` pour effectuer les tests. Le [guide d’installation](https://suppierk.github.io/Shoostr/fr/start/libraries/)
indique les dernières versions à utiliser avec Maven et Gradle.

Cette application répond à `GET /hello` en texte brut et consigne son adresse dans les journaux via SLF4J.
Pour voir ce message, ajoutez un fournisseur SLF4J tel que Logback.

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

Démarrez l’application et ouvrez <http://127.0.0.1:8080/hello>. Par défaut, le serveur écoute sur toutes les interfaces IPv4.
Les [options du serveur](https://suppierk.github.io/Shoostr/fr/application/server-options/) permettent de modifier l’adresse et le port d’écoute.

Le [guide de la première requête](https://suppierk.github.io/Shoostr/fr/start/first-request/) explique le fonctionnement de cette classe et montre comment la tester via HTTP.

## Ce que vous pouvez créer avec Shoostr

- **API HTTP**. Organisez les [routes en groupes](https://suppierk.github.io/Shoostr/fr/routing/groups/), lisez les [paramètres des requêtes](https://suppierk.github.io/Shoostr/fr/request/parameters/),
  traitez le [JSON](https://suppierk.github.io/Shoostr/fr/json/codec/) avec la bibliothèque de votre choix et définissez les [réponses d’erreur](https://suppierk.github.io/Shoostr/fr/errors/exceptions/) pour chaque groupe.
- **Services de fichiers**. Recevez des fichiers via des [formulaires multipart](https://suppierk.github.io/Shoostr/fr/bodies/multipart/), proposez des [téléchargements](https://suppierk.github.io/Shoostr/fr/resources/downloads/)
  et servez des [fichiers statiques](https://suppierk.github.io/Shoostr/fr/resources/static/).
- **Applications en temps réel**. Utilisez les [réponses en flux continu](https://suppierk.github.io/Shoostr/fr/streaming/output/), les [événements envoyés par le serveur (SSE)](https://suppierk.github.io/Shoostr/fr/streaming/sse/)
  et les [WebSockets](https://suppierk.github.io/Shoostr/fr/websockets/managed/).

Par défaut, les gestionnaires s’exécutent sur des threads de plateforme. Vous pouvez aussi [utiliser des threads virtuels](https://suppierk.github.io/Shoostr/fr/lifecycle/executors/).

Des bibliothèques facultatives permettent d’intégrer l’[authentification avec pac4j](https://suppierk.github.io/Shoostr/fr/security/pac4j/), les [métriques de Micrometer](https://suppierk.github.io/Shoostr/fr/observability/metrics/),
le [traçage avec OpenTelemetry](https://suppierk.github.io/Shoostr/fr/observability/tracing/), les [documents OpenAPI](https://suppierk.github.io/Shoostr/fr/openapi/documents/) et les [serveurs MCP](https://suppierk.github.io/Shoostr/fr/mcp/server/).
Vous êtes responsable de la configuration des bibliothèques tierces que vous choisissez, de leurs mises à jour de sécurité et des vérifications de compatibilité.

## Versions

L’API publique est stable et restera prise en charge dans les prochaines versions.
Seule la dernière version de chaque bibliothèque [reçoit des correctifs](SECURITY.md).

## Périmètre fonctionnel

Shoostr assure les fonctions d’un serveur HTTP. Il gère le routage, les protocoles et le cycle de vie du transport,
et définit qui prend en charge les requêtes et les réponses. Les fonctionnalités que l’on peut obtenir en combinant
des bibliothèques externes existantes sortent de ce périmètre.

Lorsque cette combinaison nécessite des contrats supplémentaires côté serveur, Shoostr les définit.
Les modules d’intégration relient ces contrats aux bibliothèques existantes sans reproduire leurs fonctionnalités ni introduire
de modèles de configuration parallèles. Le [guide sur la limitation du nombre de flux simultanés](https://suppierk.github.io/Shoostr/fr/lifecycle/stream-admission/) illustre cette approche avec Resilience4j.

## Contribuer

Consultez le [guide de contribution](CONTRIBUTING.md) avant d’ouvrir une pull request.
Shoostr est distribué sous [licence Apache 2.0](LICENSE).
