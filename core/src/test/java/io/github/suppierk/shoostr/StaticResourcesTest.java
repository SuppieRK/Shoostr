package io.github.suppierk.shoostr;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.nio.file.ExtendedOpenOption;
import io.github.suppierk.shoostr.extensions.AdmissionExtension;
import io.github.suppierk.shoostr.http.HttpHeaders;
import io.github.suppierk.shoostr.http.HttpMethods;
import io.github.suppierk.shoostr.http.exceptions.UnauthorizedException;
import io.github.suppierk.shoostr.testing.TestServer;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.eclipse.jetty.http.UriCompliance;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class StaticResourcesTest {
  @TempDir Path temporaryDirectory;

  private static void registerComposedStaticSources(
      Routes routes, Path filesystem, boolean filesystemFirst) {
    if (filesystemFirst) {
      routes.staticFiles("/assets", filesystem).classpathResources("/assets", "/issue76-composed");
    } else {
      routes.classpathResources("/assets", "/issue76-composed").staticFiles("/assets", filesystem);
    }
  }

  static void fileLink(Path link, Path target) throws IOException {
    try {
      Files.createSymbolicLink(link, target);
    } catch (FileSystemException failure) {
      var reason = Objects.requireNonNullElse(failure.getReason(), "");
      if (!reason.contains("privilege")
          && !reason.contains("not permitted")
          && !reason.contains("not supported")) {
        throw failure;
      }

      assumeTrue(false, "File symbolic links unavailable: " + reason);
    }
  }

  private static void directoryLink(Path link, Path target) throws Exception {
    if (System.getProperty("os.name").startsWith("Windows")) {
      var process =
          new ProcessBuilder(
                  "cmd.exe", "/d", "/c", "mklink", "/J", link.toString(), target.toString())
              .redirectErrorStream(true)
              .start();
      var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

      assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Junction creation timed out");
      assertEquals(0, process.exitValue(), output);
    } else {
      Files.createSymbolicLink(link, target);
    }
  }

  private static HttpClient staticTransportClient(Shoostr app, boolean tls, boolean http2)
      throws Exception {
    return staticTransportProperties(app, tls, http2).build();
  }

  private static HttpClient.Builder staticTransportProperties(
      Shoostr app, boolean tls, boolean http2) throws Exception {
    var client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .version(http2 ? HttpClient.Version.HTTP_2 : HttpClient.Version.HTTP_1_1);
    if (tls) {
      var store = staticTransportIdentity();

      configureStaticTransportTls(app, store);

      var context = staticTransportTrust(store);
      client.sslContext(context);
    }

    return client;
  }

  private static KeyStore staticTransportIdentity() throws Exception {
    var store = KeyStore.getInstance("PKCS12");

    try (var input =
        Objects.requireNonNull(
            StaticResourcesTest.class.getResourceAsStream("/localhost-test.p12"))) {
      store.load(input, "changeit".toCharArray());
    }

    return store;
  }

  private static void configureStaticTransportTls(Shoostr app, KeyStore store) {
    app.tls(context -> {
      context.setKeyStore(store);
      context.setKeyStorePassword("changeit");
    });
  }

  private static SSLContext staticTransportTrust(KeyStore store) throws Exception {
    var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(store);

    var context = SSLContext.getInstance("TLS");
    context.init(null, trust.getTrustManagers(), null);

    return context;
  }

  private static FileSystem registeredArchiveFilesystem(Routes routes)
      throws ReflectiveOperationException {
    Field field = Routes.class.getDeclaredField("staticFiles");
    field.setAccessible(true);
    var staticFiles = (List<?>) field.get(routes);
    var files = (StaticFiles) staticFiles.getFirst();

    return Objects.requireNonNull(files.archiveFileSystem());
  }

  private static void writeArchive(Path archive) throws Exception {
    try (var output = new JarOutputStream(Files.newOutputStream(archive))) {
      output.putNextEntry(new JarEntry("archive/"));
      output.closeEntry();
      output.putNextEntry(new JarEntry("archive/resource.txt"));
      output.write("archived resource".getBytes(StandardCharsets.UTF_8));
      output.closeEntry();
    }
  }

  @ParameterizedTest
  @CsvSource({
    "data.json,application/json,false",
    "style.css,text/css,false",
    "image.png,image/png,false",
    "module.mjs,text/javascript,false",
    "font.woff2,font/woff2,false",
    "data.shoostr-unknown,application/octet-stream,false",
    "data.json,application/json,true",
    "style.css,text/css,true",
    "image.png,image/png,true",
    "module.mjs,text/javascript,true",
    "data.shoostr-unknown,application/octet-stream,true"
  })
  @Timeout(10)
  void usesFilenameMimeGuessesAndBinaryFallbackForBothStaticSources(
      String fileName, String expectedType, boolean classpath) throws Exception {
    var directory = Files.createDirectory(temporaryDirectory.resolve("issue76-mime"));
    var content = new byte[] {0, 1, 2, 3, (byte) 0xFF};
    Files.write(directory.resolve(fileName), content);
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        if (classpath) {
          app.routes().classpathResources("/assets", "/issue76-mime");
        } else {
          app.routes().staticFiles("/assets", directory);
        }

        try (var test = TestServer.start(app)) {
          var result =
              test.send(
                  request -> request.path("/assets/" + fileName).timeout(Duration.ofSeconds(3)));

          assertEquals(200, result.statusCode());
          assertEquals(expectedType, result.headers().firstValue("Content-Type").orElseThrow());
          assertArrayEquals(content, result.body());
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "/assets/{tenant}, Static-resource mounts cannot contain path parameters",
    "/files/{*tail}, Static-resource mounts cannot contain path parameters",
    "/files/{*tail}/, Catch-all must be the final segment: {*tail}"
  })
  void rejectsParameterizedFilesystemMounts(String mount, String message) throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup1 = app::close) {
        var routes = app.routes();

        assertEquals(
            message,
            assertThrows(
                    IllegalArgumentException.class,
                    () -> routes.staticFiles(mount, temporaryDirectory))
                .getMessage());
      }
    }
  }

  @Test
  void rejectsFilesystemsWithoutNativeJettyResource() throws Exception {
    var archive = temporaryDirectory.resolve("resources.zip");

    try (var filesystem =
        FileSystems.newFileSystem(URI.create("jar:" + archive.toUri()), Map.of("create", "true"))) {
      var directory = Files.createDirectory(filesystem.getPath("/assets"));

      assertThrows(IllegalArgumentException.class, () -> new StaticFiles("/assets", directory));
    }
  }

  @Test
  void rejectsClasspathMountsWhoseDirectoriesAreUnavailable() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup2 = app::close) {
        var routes = app.routes();

        assertThrows(
            IllegalArgumentException.class,
            () -> routes.classpathResources("/assets", "/missing-static-directory"));
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "space name.txt,space%20name.txt",
    "café.txt,caf%C3%A9.txt",
    "plus+name.txt,plus+name.txt"
  })
  void servesDecodedFilenamesWithoutDecodingThemTwice(String filename, String encoded)
      throws Exception {
    Files.writeString(temporaryDirectory.resolve(filename), filename);

    {
      var app = new Shoostr();

      try (Closeable appCleanup3 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var server = TestServer.start(app)) {
          var response =
              server.send(
                  request -> request.path("/assets/" + encoded),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, response.statusCode());
          assertEquals(filename, response.body());
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"percent%.txt,percent%25.txt", "literal%20.txt,literal%2520.txt"})
  void resolvesLiteralPercentFilenamesWithoutSecondDecode(String filename, String encoded)
      throws Exception {
    Files.writeString(temporaryDirectory.resolve(filename), filename);

    try (var mount = new StaticFiles("/assets", temporaryDirectory)) {
      assertTrue(mount.exists("/assets/" + encoded));
    }
  }

  @Test
  void includesNewlyAvailableStaticMethodsAlongsideRegisteredMethodsAfterHeaderHooks()
      throws Exception {
    var app = new Shoostr();

    try (Closeable cleanup = app::close) {
      app.routes().put("/assets/new.txt", (request, response) -> {});
      app.routes().post("/assets/new.txt", (request, response) -> {});
      app.routes().staticFiles("/assets", temporaryDirectory);
      app.onRequestHeaders(
          (request, response) -> Files.writeString(temporaryDirectory.resolve("new.txt"), "hello"));

      try (var test = TestServer.start(app)) {
        var result = test.send(request -> request.path("/assets/new.txt"));

        assertEquals(405, result.statusCode());
        assertEquals("GET, HEAD, POST, PUT", result.headers().firstValue("Allow").orElseThrow());
      }
    }
  }

  @Test
  void negotiatesMethodsForExistingMountedFilesOnly() throws Exception {
    Files.writeString(temporaryDirectory.resolve("existing.txt"), "hello");
    var app = new Shoostr();

    try (Closeable appCleanup = app::close) {
      app.routes().staticFiles("/static", temporaryDirectory);

      try (var test = TestServer.start(app)) {
        var existing = test.send(request -> request.path("/static/existing.txt").method("POST"));
        assertEquals(405, existing.statusCode());
        assertEquals(
            Set.of("GET", "HEAD"),
            Set.of(existing.headers().firstValue("Allow").orElseThrow().split(", ")));

        var missing = test.send(request -> request.path("/static/missing.txt").method("POST"));
        assertEquals(404, missing.statusCode());
        assertTrue(missing.headers().firstValue("Allow").isEmpty());
      }
    }
  }

  @Test
  void servesFilesystemFilesBelowTheMountedPath() throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "filesystem resource");

    {
      var app = new Shoostr();

      try (Closeable appCleanup4 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("filesystem resource", result.body());
          assertEquals("text/plain", result.headers().firstValue("Content-Type").orElseThrow());
          assertEquals("no-cache", result.headers().firstValue("Cache-Control").orElseThrow());
        }
      }
    }
  }

  @Test
  void retainsTheOpenedFileThroughBeforeFlushAndReleasesItAfterCompletion() throws Exception {
    var selected = temporaryDirectory.resolve("site.txt");
    var relocated = temporaryDirectory.resolve("relocated.txt");
    Files.writeString(selected, "selected bytes");
    var completed = new CountDownLatch(1);

    {
      var app = new Shoostr();

      try (Closeable appCleanup5 = app::close) {
        app.beforeResponseFlush((request, response) -> {
          try {
            Files.move(selected, relocated);
            Files.writeString(selected, "replacement bytes");
          } catch (AccessDeniedException denied) {
            // Windows may prevent renaming an open file; the selected handle must still serve
            // it.
            assertTrue(Files.exists(selected));
            assertFalse(Files.exists(relocated));
          }
        });
        app.afterRequest(outcome -> completed.countDown());
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var server = TestServer.start(app)) {
          var response =
              server.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, response.statusCode());
          assertEquals("selected bytes", response.body());
          assertTrue(completed.await(5, TimeUnit.SECONDS));
          // Deletion also proves that the Windows handle was released at terminal completion.
          Files.deleteIfExists(selected);
          Files.deleteIfExists(relocated);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rejectsDirectoryAliasesToInternalAndExternalTargets(boolean internal) throws Exception {
    var publication = Files.createDirectory(temporaryDirectory.resolve("public"));
    var target =
        Files.createDirectory((internal ? publication : temporaryDirectory).resolve("target"));
    Files.writeString(target.resolve("secret.txt"), "alias target");
    directoryLink(publication.resolve("linked"), target);

    {
      var app = new Shoostr();

      try (Closeable appCleanup6 = app::close) {
        app.routes().staticFiles("/assets", publication);

        try (var server = TestServer.start(app)) {
          var response =
              server.send(
                  request -> request.path("/assets/linked/secret.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(404, response.statusCode());
          assertFalse(response.body().contains("alias target"));
        }
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "/assets, /assets/site.txt, /assets",
    "/assets/, /assets/site.txt, /assets",
    "/, /site.txt, /",
    "'', /site.txt, /",
    "/assets//, /assets//site.txt, /assets/"
  })
  void runsMatchedHooksInOrderWithTheStaticMountPattern(String mount, String path, String pattern)
      throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "filesystem resource");

    {
      var app = new Shoostr().modifyServer(StaticResourcesTest::allowEmptyPathSegments);

      try (Closeable appCleanup7 = app::close) {
        app.onRouteMatched((request, response) ->
            response.addHeader("X-Stage", "matched:" + request.routePattern().orElseThrow()));
        app.afterRouteHandler((request, response) ->
            response.addHeader("X-Stage", "after:" + request.routePattern().orElseThrow()));
        app.routes().staticFiles(mount, temporaryDirectory);

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path(path).timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("filesystem resource", result.body());
          assertEquals(
              List.of("matched:" + pattern, "after:" + pattern),
              result.headers().allValues("X-Stage"));
        }
      }
    }
  }

  private static void allowEmptyPathSegments(Server server) {
    var connector = (ServerConnector) server.getConnectors()[0];
    var http = connector.getConnectionFactory(HttpConnectionFactory.class).getHttpConfiguration();
    http.setUriCompliance(UriCompliance.from("DEFAULT,AMBIGUOUS_EMPTY_SEGMENT"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"/assets/missing.txt", "/outside"})
  void skipsMatchedHooksWhenNoMountedResourceMatches(String path) throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "filesystem resource");
    var stages = new CopyOnWriteArrayList<String>();

    {
      var app = new Shoostr();

      try (Closeable appCleanup8 = app::close) {
        app.onRouteMatched((ignored, ignoredResponse) -> stages.add("matched"));
        app.afterRouteHandler((ignoredRequest, ignoredResponse) -> stages.add("after"));
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {

          var hit =
              test.send(
                  request -> request.path("/assets/site.txt").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, hit.statusCode());
          assertEquals("filesystem resource", hit.body());
          assertEquals(List.of("matched", "after"), stages);

          stages.clear();

          var miss =
              test.send(
                  request -> request.path(path).timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(404, miss.statusCode());
          assertTrue(stages.isEmpty());
        }
      }
    }
  }

  @Test
  void servesConfiguredWelcomeFilesAtTheMountAndNestedDirectories() throws Exception {
    Files.writeString(temporaryDirectory.resolve("index.html"), "<h1>root</h1>");
    var nested = Files.createDirectory(temporaryDirectory.resolve("nested"));
    Files.writeString(nested.resolve("index.html"), "<h1>nested</h1>");

    {
      var app = new Shoostr();

      try (Closeable appCleanup9 = app::close) {
        app.routes()
            .staticFiles(
                "/assets",
                temporaryDirectory,
                StaticOptions.defaults().withWelcomeFile("index.html"));

        try (var test = TestServer.start(app)) {

          for (String path : List.of("/assets", "/assets/")) {
            var result =
                test.send(request -> request.path(path), HttpResponse.BodyHandlers.ofString());

            assertEquals(200, result.statusCode());
            assertEquals("<h1>root</h1>", result.body());
            assertEquals("text/html", result.headers().firstValue("Content-Type").orElseThrow());
          }

          for (String path : List.of("/assets/nested", "/assets/nested/")) {
            assertEquals(
                "<h1>nested</h1>",
                test.send(request -> request.path(path), HttpResponse.BodyHandlers.ofString())
                    .body());
          }

          assertEquals(
              404,
              test.send(
                      request -> request.path("/assets/missing"),
                      HttpResponse.BodyHandlers.ofString())
                  .statusCode());
        }
      }
    }
  }

  @Test
  void usesConfiguredSpaFallbackOnlyForMissingResourcesInsideTheMount() throws Exception {
    Files.writeString(temporaryDirectory.resolve("index.html"), "<h1>app</h1>");
    Files.writeString(temporaryDirectory.resolve("app.js"), "console.log('app');");

    {
      var app = new Shoostr();

      try (Closeable appCleanup10 = app::close) {
        app.routes()
            .staticFiles(
                "/assets",
                temporaryDirectory,
                StaticOptions.defaults().withSpaFallback("index.html"));
        app.routes().get("/assets/health", (ignoredRequest, response) -> response.text("endpoint"));

        try (var test = TestServer.start(app)) {

          assertEquals(
              "<h1>app</h1>",
              test.send(
                      request -> request.path("/assets/orders/42"),
                      HttpResponse.BodyHandlers.ofString())
                  .body());
          assertEquals(
              "<h1>app</h1>",
              test.send(
                      request -> request.path("/assets/missing.js"),
                      HttpResponse.BodyHandlers.ofString())
                  .body());
          assertEquals(
              "text/html",
              test.send(
                      request -> request.path("/assets/missing.js"),
                      HttpResponse.BodyHandlers.ofString())
                  .headers()
                  .firstValue("Content-Type")
                  .orElseThrow());
          assertEquals(
              "console.log('app');",
              test.send(
                      request -> request.path("/assets/app.js"),
                      HttpResponse.BodyHandlers.ofString())
                  .body());
          assertEquals(
              "endpoint",
              test.send(
                      request -> request.path("/assets/health"),
                      HttpResponse.BodyHandlers.ofString())
                  .body());
          assertEquals(
              404,
              test.send(request -> request.path("/outside"), HttpResponse.BodyHandlers.ofString())
                  .statusCode());
        }
      }
    }
  }

  @Test
  void runsMatchedHooksInOrderWithTheSpaFallbackMountPattern() throws Exception {
    Files.writeString(temporaryDirectory.resolve("index.html"), "<h1>app</h1>");

    {
      var app = new Shoostr();

      try (Closeable appCleanup11 = app::close) {
        app.onRouteMatched((request, response) ->
            response.addHeader("X-Stage", "matched:" + request.routePattern().orElseThrow()));
        app.afterRouteHandler((request, response) ->
            response.addHeader("X-Stage", "after:" + request.routePattern().orElseThrow()));
        app.routes()
            .staticFiles(
                "/assets",
                temporaryDirectory,
                StaticOptions.defaults().withSpaFallback("index.html"));

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/orders/42").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("<h1>app</h1>", result.body());
          assertEquals(
              List.of("matched:/assets", "after:/assets"), result.headers().allValues("X-Stage"));
        }
      }
    }
  }

  @Test
  void servesConfiguredClasspathWelcomeFileWithoutEnablingFallback() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup12 = app::close) {
        app.routes()
            .classpathResources(
                "/assets", "/", StaticOptions.defaults().withWelcomeFile("static-resource.txt"));

        try (var test = TestServer.start(app)) {

          assertEquals(
              "classpath resource",
              test.send(request -> request.path("/assets"), HttpResponse.BodyHandlers.ofString())
                  .body()
                  .trim());
          assertEquals(
              404,
              test.send(
                      request -> request.path("/assets/missing"),
                      HttpResponse.BodyHandlers.ofString())
                  .statusCode());
        }
      }
    }
  }

  @Test
  void servesConfiguredClasspathSpaFallbackWithoutEnablingWelcomeFile() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup13 = app::close) {
        app.routes()
            .classpathResources(
                "/assets", "/", StaticOptions.defaults().withSpaFallback("static-resource.txt"));

        try (var test = TestServer.start(app)) {

          assertEquals(
              "classpath resource",
              test.send(request -> request.path("/assets"), HttpResponse.BodyHandlers.ofString())
                  .body()
                  .trim());
          assertEquals(
              "classpath resource",
              test.send(
                      request -> request.path("/assets/missing"),
                      HttpResponse.BodyHandlers.ofString())
                  .body()
                  .trim());
        }
      }
    }
  }

  @Test
  void rejectsUnsafeConfiguredStaticFileNames() {
    var defaults = StaticOptions.defaults();

    assertThrows(IllegalArgumentException.class, () -> defaults.withWelcomeFile("../index.html"));
    assertThrows(IllegalArgumentException.class, () -> defaults.withSpaFallback("/index.html"));
    assertThrows(IllegalArgumentException.class, () -> defaults.withSpaFallback("index\\.html"));
  }

  @Test
  void appliesRouteAdmissionAndHeadSemanticsToSpaFallback() throws Exception {
    Files.writeString(temporaryDirectory.resolve("index.html"), "<h1>app</h1>");

    {
      var app = new Shoostr();

      try (Closeable appCleanup14 = app::close) {
        app.beforeRouteHandler((request, ignoredResponse) -> {
          if ("/assets/blocked".equals(request.path())) {
            throw new UnauthorizedException();
          }
        });
        app.routes()
            .staticFiles(
                "/assets",
                temporaryDirectory,
                StaticOptions.defaults().withSpaFallback("index.html"));

        try (var test = TestServer.start(app)) {

          assertEquals(
              401,
              test.send(
                      request -> request.path("/assets/blocked"),
                      HttpResponse.BodyHandlers.ofString())
                  .statusCode());

          var head =
              test.send(
                  request -> request.path("/assets/missing").method("HEAD"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, head.statusCode());
          assertEquals("", head.body());
          assertEquals("12", head.headers().firstValue("Content-Length").orElseThrow());
        }
      }
    }
  }

  @Test
  void corsPreflightSkipsScopedAdmissionButActualSpaFallbackRequiresIt() throws Exception {
    Files.writeString(temporaryDirectory.resolve("index.html"), "<h1>app</h1>");
    var admissions = new AtomicInteger();

    {
      var app = new Shoostr();

      try (Closeable appCleanup15 = app::close) {
        var cors = createCorsForSpaPreflight();

        var admission = createAdmissionForSpaPreflight(admissions);
        app.routes()
            .path(
                "/",
                routes ->
                    routes.staticFiles(
                        "/assets",
                        temporaryDirectory,
                        StaticOptions.defaults().withSpaFallback("index.html")),
                lifecycle -> {
                  lifecycle.withExtension(admission);
                  lifecycle.withExtension(cors);
                });

        try (var test = TestServer.start(app)) {

          var preflight = sendPreflightRequestForSpaPreflight(test);

          assertEquals(204, preflight.statusCode());
          assertEquals(0, admissions.get());
          assertEquals(
              "authorization",
              preflight.headers().firstValue("Access-Control-Allow-Headers").orElseThrow());

          var denied =
              test.send(
                  request ->
                      request.path("/assets/missing").header("Origin", "https://client.example"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(401, denied.statusCode());
          assertEquals(1, admissions.get());
          assertEquals(
              "https://client.example",
              denied.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());

          var allowed = sendAllowedRequestForSpaPreflight(test);

          assertEquals(200, allowed.statusCode());
          assertEquals("<h1>app</h1>", allowed.body());
          assertEquals(2, admissions.get());
          assertEquals(
              "https://client.example",
              allowed.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
        }
      }
    }
  }

  private Cors createCorsForSpaPreflight() {
    return new Cors(
        CorsPolicy.builder()
            .origins(Set.of("https://client.example"))
            .methods(Set.of(HttpMethods.GET))
            .allowedHeaders(Set.of(HttpHeaders.AUTHORIZATION))
            .credentials(true)
            .exposedHeaders(Set.of())
            .maxAgeSeconds(5)
            .build());
  }

  private AdmissionExtension createAdmissionForSpaPreflight(AtomicInteger admissions) {
    return new AdmissionExtension((request, ignoredResponse) -> {
      admissions.incrementAndGet();
      if (request.header("Authorization").filter("Bearer allowed"::equals).isEmpty()) {
        throw new UnauthorizedException();
      }
    });
  }

  private HttpResponse<String> sendPreflightRequestForSpaPreflight(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/assets/missing")
                .header("Origin", "https://client.example")
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "Authorization")
                .method("OPTIONS"),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> sendAllowedRequestForSpaPreflight(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/assets/missing")
                .header("Origin", "https://client.example")
                .header("Authorization", "Bearer allowed"),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void doesNotSwitchToSpaFallbackWhenSelectedFileDisappearsAfterAdmission() throws Exception {
    var selected = temporaryDirectory.resolve("app.js");
    Files.writeString(selected, "selected");
    Files.writeString(temporaryDirectory.resolve("index.html"), "fallback");

    {
      var app = new Shoostr();

      try (Closeable appCleanup16 = app::close) {
        app.beforeRouteHandler((ignoredRequest, ignoredResponse) -> Files.delete(selected));
        app.routes()
            .staticFiles(
                "/assets",
                temporaryDirectory,
                StaticOptions.defaults().withSpaFallback("index.html"));

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/app.js"), HttpResponse.BodyHandlers.ofString());

          assertEquals(404, result.statusCode());
          assertFalse(result.body().contains("fallback"));
        }
      }
    }
  }

  @Test
  @Timeout(15)
  void rejectsClasspathDirectoryAliasesIntroducedAfterRouteAdmission() throws Exception {
    var publication = Files.createDirectory(temporaryDirectory.resolve("classpath-admission"));
    var nested = Files.createDirectory(publication.resolve("nested"));
    Files.writeString(nested.resolve("site.txt"), "selected content");
    var external = Files.createDirectory(temporaryDirectory.resolve("external"));
    Files.writeString(external.resolve("site.txt"), "outside-mount-secret");
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        app.beforeRouteHandler((request, response) -> {
          Files.move(nested, temporaryDirectory.resolve("relocated"));
          directoryLink(nested, external);
        });
        app.routes().classpathResources("/assets", "/classpath-admission");

        try (var test = TestServer.start(app)) {
          var result =
              test.send(
                  request -> request.path("/assets/nested/site.txt"),
                  HttpResponse.BodyHandlers.ofString());
          assertEquals(404, result.statusCode());
          assertFalse(result.body().contains("outside-mount-secret"));
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @Test
  void rejectsProtectedStaticMountWithoutExplicitSessionConfiguration() throws Exception {
    var app = new Shoostr();

    try (Closeable appCleanup = app::close) {
      app.modifyServer(server -> ((ServerConnector) server.getConnectors()[0]).setPort(0));
      app.withExtension(new Csrf()).routes().staticFiles("/assets", temporaryDirectory);

      var failure = assertThrows(IllegalStateException.class, app::start);

      assertEquals("CSRF protection requires application sessions", failure.getMessage());
    }
  }

  @Test
  void servesEmptyMountedFilesWithGetAndHead() throws Exception {
    Files.createFile(temporaryDirectory.resolve("empty.txt"));
    var app = new Shoostr();

    try (Closeable appCleanup = app::close) {
      app.routes().staticFiles("/assets", temporaryDirectory);

      try (var test = TestServer.start(app)) {
        for (var method : List.of("GET", "HEAD")) {
          var result =
              test.send(
                  request -> request.path("/assets/empty.txt").method(method),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("", result.body());
          assertEquals("0", result.headers().firstValue("Content-Length").orElseThrow());
          assertEquals("text/plain", result.headers().firstValue("Content-Type").orElseThrow());
        }
      }
    }
  }

  @Test
  @Timeout(15)
  void closesSelectedDescriptorWhenFiniteOutputPreventsFileStaging() throws Exception {
    var selected = temporaryDirectory.resolve("site.txt");
    Files.writeString(selected, "selected content");
    assertNoOpenReadHandle(selected);

    try (var witness =
        Files.newByteChannel(selected, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      assertTrue(witness.isOpen());
      assertOpenReadHandle(selected);
    }

    assertNoOpenReadHandle(selected);

    var app = new Shoostr();

    try (Closeable appCleanup = app::close) {
      var completed = new CompletableFuture<Void>();
      var reported = new CompletableFuture<IllegalStateException>();
      app.onRouteMatched((request, response) -> response.text("already pending"));
      app.afterRequest(outcome -> completed.complete(null));
      app.exception(
          IllegalStateException.class,
          (failure, request, response) -> {
            reported.complete(failure);
            response.status(409).text("staging rejected");
          });
      app.routes().staticFiles("/assets", temporaryDirectory);

      try (var test = TestServer.start(app)) {
        var result =
            test.send(
                request -> request.path("/assets/site.txt"), HttpResponse.BodyHandlers.ofString());
        assertEquals(409, result.statusCode());
        assertEquals("staging rejected", result.body());
        assertEquals(
            "Response cannot become a file", reported.get(3, TimeUnit.SECONDS).getMessage());
        completed.get(3, TimeUnit.SECONDS);

        assertNoOpenReadHandle(selected);
      }
    }
  }

  private void assertNoOpenReadHandle(Path file) throws IOException {
    if (System.getProperty("os.name").startsWith("Windows")) {
      probeExclusiveRead(file);
    } else {
      assertEquals(0, openDescriptorCount(file));
    }
  }

  private void assertOpenReadHandle(Path file) throws IOException {
    if (System.getProperty("os.name").startsWith("Windows")) {
      assertThrows(FileSystemException.class, () -> probeExclusiveRead(file));
    } else {
      assertTrue(openDescriptorCount(file) > 0);
    }
  }

  private void probeExclusiveRead(Path file) throws IOException {
    try (var probe =
        Files.newByteChannel(file, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ)) {
      assertTrue(probe.isOpen());
    }
  }

  private long openDescriptorCount(Path file) throws IOException {
    var descriptors = Path.of("/proc/self/fd");
    assumeTrue(Files.isDirectory(descriptors), "Open-descriptor observation unavailable");

    try (var entries = Files.list(descriptors)) {
      return entries.filter(entry -> refersToFile(entry, file)).count();
    }
  }

  private boolean refersToFile(Path descriptor, Path file) {
    try {
      return Files.isSameFile(descriptor, file);
    } catch (IOException closedDuringListing) {
      return false;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rejectsSiblingMountPrefixesBeforeMatchingHooksOrFallback(boolean fallback) throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "mounted-private-content");
    Files.writeString(temporaryDirectory.resolve("index.html"), "fallback-private-content");
    var app = new Shoostr();

    try (Closeable appCleanup = app::close) {
      var matched = new AtomicInteger();
      app.onRouteMatched((request, response) -> matched.incrementAndGet());
      var options = StaticOptions.defaults();
      if (fallback) {
        options = options.withSpaFallback("index.html");
      }

      app.routes().staticFiles("/assets", temporaryDirectory, options);

      try (var test = TestServer.start(app)) {
        assertEquals(
            "mounted-private-content",
            test.send(
                    request -> request.path("/assets/site.txt"),
                    HttpResponse.BodyHandlers.ofString())
                .body());
        assertEquals(1, matched.get());

        for (var path : List.of("/assetsXsite.txt", "/assets-other")) {
          var result =
              test.send(request -> request.path(path), HttpResponse.BodyHandlers.ofString());
          assertEquals(404, result.statusCode());
          assertFalse(result.body().contains("private-content"));
          assertEquals(1, matched.get());
        }
      }
    }
  }

  @Test
  void rejectsUnreadableStaticDirectoriesDuringRegistration() throws Exception {
    var directory = Files.createDirectory(temporaryDirectory.resolve("unreadable"));
    if (System.getProperty("os.name").startsWith("Windows")) {
      rejectReadDeniedDirectory(directory);
    } else {
      rejectDirectoryWithoutReadPermissions(directory);
    }
  }

  private void rejectReadDeniedDirectory(Path directory) throws Exception {
    var view =
        Objects.requireNonNull(Files.getFileAttributeView(directory, AclFileAttributeView.class));
    var original = view.getAcl();

    try (AutoCloseable permissionCleanup = () -> view.setAcl(original)) {
      var denied = new ArrayList<>(original);
      denied.addFirst(denyDirectoryRead(Files.getOwner(directory)));
      view.setAcl(denied);

      assertUnreadableMountRejected(directory);
    }
  }

  private AclEntry denyDirectoryRead(UserPrincipal owner) {
    return AclEntry.newBuilder()
        .setType(AclEntryType.DENY)
        .setPrincipal(owner)
        .setPermissions(AclEntryPermission.READ_DATA)
        .build();
  }

  private void rejectDirectoryWithoutReadPermissions(Path directory) throws Exception {
    assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
    var original = Files.getPosixFilePermissions(directory);

    try (AutoCloseable permissionCleanup =
        () -> Files.setPosixFilePermissions(directory, original)) {
      var denied = EnumSet.copyOf(original);
      denied.removeAll(
          EnumSet.of(
              PosixFilePermission.OWNER_READ,
              PosixFilePermission.GROUP_READ,
              PosixFilePermission.OTHERS_READ));
      Files.setPosixFilePermissions(directory, denied);
      assumeTrue(!Files.isReadable(directory), "Privileged host bypasses read permissions");

      assertUnreadableMountRejected(directory);
    }
  }

  private void assertUnreadableMountRejected(Path directory) throws Exception {
    assertTrue(Files.isDirectory(directory.toRealPath()));
    assertFalse(Files.isReadable(directory));
    var app = new Shoostr();

    try (Closeable appCleanup = app::close) {
      var routes = app.routes();

      var failure =
          assertThrows(
              IllegalArgumentException.class, () -> routes.staticFiles("/assets", directory));
      assertEquals("Static source must be a readable directory", failure.getMessage());
    }
  }

  @Test
  void spaFallbackDoesNotExposeTraversalOrSymlinksOutsideMount() throws Exception {
    var publicDirectory = Files.createDirectory(temporaryDirectory.resolve("public"));
    Files.writeString(publicDirectory.resolve("index.html"), "fallback");
    Files.writeString(temporaryDirectory.resolve("secret.txt"), "top-secret-content");
    fileLink(publicDirectory.resolve("link.txt"), temporaryDirectory.resolve("secret.txt"));

    {
      var app = new Shoostr();

      try (Closeable appCleanup17 = app::close) {
        app.routes()
            .staticFiles(
                "/assets", publicDirectory, StaticOptions.defaults().withSpaFallback("index.html"));

        try (var test = TestServer.start(app)) {

          var traversal =
              test.send(
                  request -> request.path("/assets/%2e%2e/secret.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(400, traversal.statusCode());
          assertFalse(traversal.body().contains("top-secret-content"));
          assertEquals(
              "fallback",
              test.send(
                      request -> request.path("/assets/link.txt"),
                      HttpResponse.BodyHandlers.ofString())
                  .body());
        }
      }
    }
  }

  @Test
  void redirectAfterMountedFileDiscardsTheSelectedResource() throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "filesystem resource");

    {
      var app = new Shoostr();

      try (Closeable appCleanup18 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);
        app.afterRouteHandler((ignoredRequest, response) -> response.redirect("/next"));

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/site.txt").header("Range", "bytes=0-3"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(302, result.statusCode());
          assertEquals("/next", result.headers().firstValue("Location").orElseThrow());
          assertEquals("", result.body());
          assertEquals(List.of(), result.headers().allValues("Content-Range"));
          assertEquals(List.of(), result.headers().allValues("ETag"));
          assertEquals(List.of(), result.headers().allValues("Accept-Ranges"));
          assertEquals(List.of(), result.headers().allValues("Content-Type"));
        }
      }
    }
  }

  @Test
  @Timeout(10)
  void servesUtf8NamedClasspathFilesThroughEncodedPathsWithoutEscapingTheMount() throws Exception {
    var publicDirectory = Files.createDirectory(temporaryDirectory.resolve("issue76-utf8-public"));
    var content = "UTF-8 classpath resource: café €\n".getBytes(StandardCharsets.UTF_8);
    Files.write(publicDirectory.resolve("tést.txt"), content);
    Files.writeString(
        temporaryDirectory.resolve("privé.txt"), "outside-mount-secret", StandardCharsets.UTF_8);
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup19 = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        app.routes().classpathResources("/assets", "/issue76-utf8-public");

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/t%C3%A9st.txt").timeout(Duration.ofSeconds(3)));

          assertEquals(200, result.statusCode());
          assertArrayEquals(content, result.body());

          var outside =
              test.send(
                  request -> request.path("/assets/priv%C3%A9.txt").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(404, outside.statusCode());
          assertFalse(outside.body().contains("outside-mount-secret"));
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(15)
  void validatesTheFallbackResourceSelectedFromComposedStaticSources(boolean filesystemFirst)
      throws Exception {
    var filesystem = Files.createDirectory(temporaryDirectory.resolve("filesystem"));
    var classpath = Files.createDirectory(temporaryDirectory.resolve("issue76-composed"));
    var fallback = filesystemFirst ? classpath : filesystem;
    Files.writeString(fallback.resolve("fallback.txt"), "selected fallback resource");
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup20 = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        registerComposedStaticSources(app.routes(), filesystem, filesystemFirst);

        try (var test = TestServer.start(app)) {

          var selected =
              test.send(
                  request -> request.path("/assets/fallback.txt").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, selected.statusCode());
          assertEquals("selected fallback resource", selected.body());

          var etag = selected.headers().firstValue("ETag").orElseThrow();

          assertFalse(etag.isBlank());

          var result =
              sendResultForValidatesTheFallbackResourceSelectedFromComposedStaticSources(
                  test, etag);

          assertEquals(304, result.statusCode());
          assertEquals("", result.body());
          assertEquals(etag, result.headers().firstValue("ETag").orElseThrow());
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  private HttpResponse<String>
      sendResultForValidatesTheFallbackResourceSelectedFromComposedStaticSources(
          TestServer test, String etag) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/assets/fallback.txt")
                .timeout(Duration.ofSeconds(3))
                .header("If-None-Match", etag),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(15)
  void returnsNotFoundWhenNeitherComposedStaticSourceContainsThePath(boolean filesystemFirst)
      throws Exception {
    var filesystem = Files.createDirectory(temporaryDirectory.resolve("filesystem"));
    var classpath = Files.createDirectory(temporaryDirectory.resolve("issue76-composed"));
    Files.writeString(filesystem.resolve("shared.txt"), "filesystem content");
    Files.writeString(classpath.resolve("shared.txt"), "classpath content");
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup21 = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        registerComposedStaticSources(app.routes(), filesystem, filesystemFirst);

        try (var test = TestServer.start(app)) {

          var control =
              test.send(
                  request -> request.path("/assets/shared.txt").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, control.statusCode());
          assertEquals(
              filesystemFirst ? "filesystem content" : "classpath content", control.body());

          var result =
              test.send(
                  request -> request.path("/assets/missing.txt").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(404, result.statusCode());
          assertEquals("Not found", result.body());
          assertTrue(result.headers().allValues("ETag").isEmpty());
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(15)
  void prefersTheFirstRegisteredStaticSourceWhenBothContainTheSamePath(boolean filesystemFirst)
      throws Exception {
    var filesystem = Files.createDirectory(temporaryDirectory.resolve("filesystem"));
    var classpath = Files.createDirectory(temporaryDirectory.resolve("issue76-composed"));
    Files.writeString(filesystem.resolve("shared.txt"), "filesystem winner");
    Files.writeString(classpath.resolve("shared.txt"), "classpath candidate");
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup22 = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        registerComposedStaticSources(app.routes(), filesystem, filesystemFirst);

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/shared.txt").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals(
              filesystemFirst ? "filesystem winner" : "classpath candidate", result.body());
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @Timeout(15)
  void fallsBackBetweenFilesystemAndClasspathSourcesAtTheSamePrefix(boolean filesystemFirst)
      throws Exception {
    var filesystem = Files.createDirectory(temporaryDirectory.resolve("filesystem"));
    var classpath = Files.createDirectory(temporaryDirectory.resolve("issue76-composed"));
    Files.writeString(filesystem.resolve("filesystem-only.txt"), "filesystem content");
    Files.writeString(classpath.resolve("classpath-only.txt"), "classpath content");
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup23 = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        registerComposedStaticSources(app.routes(), filesystem, filesystemFirst);

        try (var test = TestServer.start(app)) {

          var filesystemResult =
              test.send(
                  request ->
                      request.path("/assets/filesystem-only.txt").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, filesystemResult.statusCode());
          assertEquals("filesystem content", filesystemResult.body());

          var classpathResult =
              test.send(
                  request ->
                      request.path("/assets/classpath-only.txt").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, classpathResult.statusCode());
          assertEquals("classpath content", classpathResult.body());
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @Test
  void servesClasspathFilesBelowTheMountedPath() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup24 = app::close) {
        app.routes().classpathResources("/assets", "/");

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/static-resource.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("classpath resource", result.body().trim());
          assertEquals("text/plain", result.headers().firstValue("Content-Type").orElseThrow());
        }
      }
    }
  }

  @Test
  void closesTheMountedArchiveFilesystem() throws Exception {
    var archive = temporaryDirectory.resolve("resources.jar");
    writeArchive(archive);
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, previous)) {
      Thread.currentThread().setContextClassLoader(loader);
      var files = new StaticFiles("/assets", "/archive");
      var filesystem = Objects.requireNonNull(files.archiveFileSystem());

      assertTrue(filesystem.isOpen());

      files.close();

      assertFalse(filesystem.isOpen());
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @Test
  void closesArchiveResourcesWhenRegistrationIsAbandoned() throws Exception {
    var archive = temporaryDirectory.resolve("resources.jar");
    writeArchive(archive);
    var previous = Thread.currentThread().getContextClassLoader();

    var app = new Shoostr();

    try (Closeable appCleanup = app::close;
        var loader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, previous)) {
      Thread.currentThread().setContextClassLoader(loader);
      var routes = app.routes();
      routes.classpathResources("/assets", "/archive");
      var filesystem = registeredArchiveFilesystem(routes);

      assertTrue(filesystem.isOpen());

      app.close();

      assertFalse(filesystem.isOpen());
      assertThrows(
          IllegalStateException.class, () -> routes.classpathResources("/again", "/archive"));
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @Test
  void closesArchiveResourcesWhenStartupFails() throws Exception {
    var archive = temporaryDirectory.resolve("resources.jar");
    writeArchive(archive);
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, previous);
        var occupied = new ServerSocket(0)) {
      var app = createAppForClosesArchiveResourcesWhenStartupFails(occupied);

      try (Closeable appCleanup25 = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        var routes = app.routes();
        routes.classpathResources("/assets", "/archive");
        var filesystem = registeredArchiveFilesystem(routes);

        assertTrue(filesystem.isOpen());

        assertThrows(Exception.class, app::start);
        assertFalse(filesystem.isOpen());
        assertThrows(IllegalStateException.class, app::port);
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  private Shoostr createAppForClosesArchiveResourcesWhenStartupFails(ServerSocket occupied) {
    return new Shoostr()
        .modifyServer(nativeServer ->
            ((ServerConnector) nativeServer.getConnectors()[0]).setPort(occupied.getLocalPort()));
  }

  @Test
  void servesClasspathFilesFromAnArchive() throws Exception {
    var archive = temporaryDirectory.resolve("resources.jar");
    writeArchive(archive);
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup26 = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        var routes = app.routes();
        routes.classpathResources("/assets", "/archive");
        var filesystem = registeredArchiveFilesystem(routes);

        assertTrue(filesystem.isOpen());

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/resource.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("archived resource", result.body());

          test.close();

          assertFalse(filesystem.isOpen());
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @Test
  void supportsHeadRangesAndValidatorsForMountedFiles() throws Exception {
    var file = temporaryDirectory.resolve("site.txt");
    Files.writeString(file, "filesystem resource");

    {
      var app = new Shoostr();

      try (Closeable appCleanup27 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {

          var full =
              test.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());
          var range =
              test.send(
                  request -> request.path("/assets/site.txt").header("Range", "bytes=5-8"),
                  HttpResponse.BodyHandlers.ofString());
          var conditional =
              sendConditionalRequestForSupportsHeadRangesAndValidatorsForMountedFiles(test, full);
          final var head =
              test.send(
                  request -> request.path("/assets/site.txt").method("HEAD"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(206, range.statusCode());
          assertEquals("yste", range.body());
          assertEquals(304, conditional.statusCode());
          assertEquals(200, head.statusCode());
          assertEquals("19", head.headers().firstValue("Content-Length").orElseThrow());
        }
      }
    }
  }

  private HttpResponse<String>
      sendConditionalRequestForSupportsHeadRangesAndValidatorsForMountedFiles(
          TestServer test, HttpResponse<String> full) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/assets/site.txt")
                .header("If-None-Match", full.headers().firstValue("ETag").orElseThrow()),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @CsvSource({"false, true, HTTP_2", "true, false, HTTP_1_1", "true, true, HTTP_2"})
  @Timeout(10)
  void servesExactMountedFileBytesOverTheConfiguredProtocol(
      boolean tls, boolean http2, HttpClient.Version expectedVersion) throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "static over transport: €\n");

    var configuredOptions = new Options();
    configuredOptions.setHttp2(http2);

    {
      var app =
          new Shoostr(configuredOptions)
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup28 = app::close;
          var client = staticTransportClient(app, tls, http2)) {
        app.routes().staticFiles("/assets", temporaryDirectory);
        app.start();
        var target =
            URI.create(
                (tls ? "https" : "http") + "://127.0.0.1:" + app.port() + "/assets/site.txt");
        var result =
            client.send(
                HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(3)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(expectedVersion, result.version());
        assertEquals(200, result.statusCode());
        assertEquals("text/plain", result.headers().firstValue("Content-Type").orElseThrow());
        assertArrayEquals(
            "static over transport: €\n".getBytes(StandardCharsets.UTF_8), result.body());
        assertEquals(tls, result.sslSession().isPresent());
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"false, true, HTTP_2", "true, false, HTTP_1_1", "true, true, HTTP_2"})
  @Timeout(10)
  void returnsMountedFileHeadMetadataWithoutBytesOverTheConfiguredProtocol(
      boolean tls, boolean http2, HttpClient.Version expectedVersion) throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "static over transport: €\n");

    var configuredOptions = new Options();
    configuredOptions.setHttp2(http2);

    {
      var app =
          new Shoostr(configuredOptions)
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup29 = app::close;
          var client = staticTransportClient(app, tls, http2)) {
        app.routes().staticFiles("/assets", temporaryDirectory);
        app.start();
        var target =
            URI.create(
                (tls ? "https" : "http") + "://127.0.0.1:" + app.port() + "/assets/site.txt");
        var result =
            sendResultForReturnsMountedFileHeadMetadataWithoutBytesOverTheConfiguredProtocol(
                client, target);

        assertEquals(expectedVersion, result.version());
        assertEquals(200, result.statusCode());
        assertEquals("text/plain", result.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("27", result.headers().firstValue("Content-Length").orElseThrow());
        assertEquals(0, result.body().length);
        assertEquals(tls, result.sslSession().isPresent());
      }
    }
  }

  private HttpResponse<byte[]>
      sendResultForReturnsMountedFileHeadMetadataWithoutBytesOverTheConfiguredProtocol(
          HttpClient client, URI target) throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(target)
            .timeout(Duration.ofSeconds(3))
            .method("HEAD", HttpRequest.BodyPublishers.noBody())
            .build(),
        HttpResponse.BodyHandlers.ofByteArray());
  }

  @ParameterizedTest
  @CsvSource({"false, true, HTTP_2", "true, false, HTTP_1_1", "true, true, HTTP_2"})
  @Timeout(10)
  void returnsNotModifiedForAnUnchangedMountedFileAcrossResponseDates(
      boolean tls, boolean http2, HttpClient.Version expectedVersion) throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "static over transport: €\n");
    Files.setLastModifiedTime(
        temporaryDirectory.resolve("site.txt"),
        FileTime.from(Instant.parse("2020-01-01T00:00:00.500Z")));

    var configuredOptions = new Options();
    configuredOptions.setHttp2(http2);

    {
      var app =
          new Shoostr(configuredOptions)
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup30 = app::close;
          var client = staticTransportClient(app, tls, http2)) {
        app.beforeRouteHandler((request, response) ->
            response.setHeader(
                "Date",
                request.header("If-None-Match").isPresent()
                    ? "Wed, 01 Jan 2020 00:00:01 GMT"
                    : "Wed, 01 Jan 2020 00:00:00 GMT"));
        app.routes().staticFiles("/assets", temporaryDirectory);
        app.start();
        var target =
            URI.create(
                (tls ? "https" : "http") + "://127.0.0.1:" + app.port() + "/assets/site.txt");
        var full =
            client.send(
                HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(3)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(expectedVersion, full.version());
        assertEquals(200, full.statusCode());
        assertArrayEquals(
            "static over transport: €\n".getBytes(StandardCharsets.UTF_8), full.body());
        assertEquals(
            "Wed, 01 Jan 2020 00:00:00 GMT", full.headers().firstValue("Date").orElseThrow());
        assertEquals(
            Instant.parse("2020-01-01T00:00:00Z"),
            ZonedDateTime.parse(
                    full.headers().firstValue("Last-Modified").orElseThrow(),
                    DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant());

        var etag = full.headers().firstValue("ETag").orElseThrow();

        var conditional =
            sendConditionalRequestForReturnsNotModifiedForAnUnchangedMountedFileAcrossResponseDates(
                client, target, etag);

        assertEquals(expectedVersion, conditional.version());
        assertEquals(
            "Wed, 01 Jan 2020 00:00:01 GMT",
            conditional.headers().firstValue("Date").orElseThrow());
        assertEquals(
            304,
            conditional.statusCode(),
            () -> "Requested ETag " + etag + "; returned headers " + conditional.headers().map());
        assertEquals(etag, conditional.headers().firstValue("ETag").orElseThrow());
        assertEquals(0, conditional.body().length);
        assertEquals(tls, conditional.sslSession().isPresent());
      }
    }
  }

  private HttpResponse<byte[]>
      sendConditionalRequestForReturnsNotModifiedForAnUnchangedMountedFileAcrossResponseDates(
          HttpClient client, URI target, String etag) throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(target)
            .timeout(Duration.ofSeconds(3))
            .header("If-None-Match", etag)
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofByteArray());
  }

  @Test
  void compressesMountedFilesWhenGzipIsAccepted() throws Exception {
    var payload = "mounted-compressible-data-€\n".repeat(1024);
    Files.writeString(temporaryDirectory.resolve("site.txt"), payload);

    var configuredOptions = new Options();
    configuredOptions.setCompression(true);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup31 = app::close) {

        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {
          var result = sendResultForCompressesMountedFilesWhenGzipIsAccepted(test);

          assertEquals(200, result.statusCode());
          assertEquals("gzip", result.headers().firstValue("Content-Encoding").orElseThrow());
          assertEquals("text/plain", result.headers().firstValue("Content-Type").orElseThrow());
          assertTrue(result.headers().allValues("Vary").contains("Accept-Encoding"));

          try (var decoded = new GZIPInputStream(new ByteArrayInputStream(result.body()))) {
            assertArrayEquals(payload.getBytes(StandardCharsets.UTF_8), decoded.readAllBytes());
          }
        }
      }
    }
  }

  private HttpResponse<byte[]> sendResultForCompressesMountedFilesWhenGzipIsAccepted(
      TestServer test) throws IOException, InterruptedException {
    return test.send(request ->
        request
            .path("/assets/site.txt")
            .timeout(Duration.ofSeconds(3))
            .header("Accept-Encoding", "gzip"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"identity", "gzip;q=0"})
  void servesMountedFilesUnencodedWhenGzipIsNotAccepted(String acceptEncoding) throws Exception {
    var payload = "mounted-compressible-data-€\n".repeat(1024);
    Files.writeString(temporaryDirectory.resolve("site.txt"), payload);

    var configuredOptions = new Options();
    configuredOptions.setCompression(true);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup32 = app::close) {

        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {
          var result =
              sendResultForServesMountedFilesUnencodedWhenGzipIsNotAccepted(test, acceptEncoding);

          assertEquals(200, result.statusCode());
          assertTrue(result.headers().firstValue("Content-Encoding").isEmpty());
          assertTrue(result.headers().allValues("Vary").contains("Accept-Encoding"));
          assertArrayEquals(payload.getBytes(StandardCharsets.UTF_8), result.body());
        }
      }
    }
  }

  private HttpResponse<byte[]> sendResultForServesMountedFilesUnencodedWhenGzipIsNotAccepted(
      TestServer test, String acceptEncoding) throws IOException, InterruptedException {
    return test.send(request ->
        request
            .path("/assets/site.txt")
            .timeout(Duration.ofSeconds(3))
            .header("Accept-Encoding", acceptEncoding));
  }

  @ParameterizedTest
  @CsvSource({
    "gzip, If-None-Match, ETag",
    "identity, If-None-Match, ETag",
    "gzip, If-Modified-Since, Last-Modified",
    "identity, If-Modified-Since, Last-Modified"
  })
  void returnsNotModifiedForMountedFileValidatorsWithCompressionEnabled(
      String acceptEncoding, String requestHeader, String responseHeader) throws Exception {
    var payload = "mounted-compressible-data-€\n".repeat(1024);
    Files.writeString(temporaryDirectory.resolve("site.txt"), payload);

    var configuredOptions = new Options();
    configuredOptions.setCompression(true);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup33 = app::close) {

        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {

          var full = sendFullRequestForCompressedFileValidator(test, acceptEncoding);

          assertEquals(200, full.statusCode());
          assertEquals(
              acceptEncoding, full.headers().firstValue("Content-Encoding").orElse("identity"));

          var validator = full.headers().firstValue(responseHeader).orElseThrow();

          var conditional =
              sendConditionalRequestForCompressedFileValidator(
                  test, acceptEncoding, requestHeader, validator);

          assertEquals(304, conditional.statusCode());
          assertEquals(0, conditional.body().length);
          assertEquals(validator, conditional.headers().firstValue(responseHeader).orElseThrow());
          assertTrue(conditional.headers().allValues("Vary").contains("Accept-Encoding"));
        }
      }
    }
  }

  private HttpResponse<byte[]> sendFullRequestForCompressedFileValidator(
      TestServer test, String acceptEncoding) throws IOException, InterruptedException {
    return test.send(request ->
        request
            .path("/assets/site.txt")
            .timeout(Duration.ofSeconds(3))
            .header("Accept-Encoding", acceptEncoding));
  }

  private HttpResponse<byte[]> sendConditionalRequestForCompressedFileValidator(
      TestServer test, String acceptEncoding, String requestHeader, String validator)
      throws IOException, InterruptedException {
    return test.send(request ->
        request
            .path("/assets/site.txt")
            .timeout(Duration.ofSeconds(3))
            .header("Accept-Encoding", acceptEncoding)
            .header(requestHeader, validator));
  }

  @Test
  void givesExplicitEndpointsPrecedenceOverMountedFiles() throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "filesystem resource");

    {
      var app = new Shoostr();

      try (Closeable appCleanup34 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);
        app.routes()
            .get("/assets/site.txt", (ignoredRequest, response) -> response.text("endpoint"));

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("endpoint", result.body());
        }
      }
    }
  }

  @Test
  void composesFilesystemMountsInsidePathGroups() throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "composed resource");

    {
      var app = new Shoostr();

      try (Closeable appCleanup35 = app::close) {
        app.routes().path("/api", routes -> routes.staticFiles("assets", temporaryDirectory));

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/api/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("composed resource", result.body());
        }
      }
    }
  }

  @Test
  void doesNotExposeAnEncodedTraversalOutsideTheMountedDirectory() throws Exception {
    var publicDirectory = Files.createDirectory(temporaryDirectory.resolve("public"));
    Files.writeString(temporaryDirectory.resolve("secret.txt"), "top-secret-content");

    {
      var app = new Shoostr();

      try (Closeable appCleanup36 = app::close) {
        app.routes().staticFiles("/assets", publicDirectory);

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/%2e%2e/secret.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(400, result.statusCode());
          assertFalse(result.body().contains("top-secret-content"));
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"/%252e%252e/secret.txt", "/..%5csecret.txt", "/site.txt%00"})
  void rejectsUnsafeEncodedPathsUnderFilesystemMount(String path) throws Exception {
    var publicDirectory = Files.createDirectory(temporaryDirectory.resolve("public"));
    Files.writeString(publicDirectory.resolve("site.txt"), "public resource");
    Files.writeString(temporaryDirectory.resolve("secret.txt"), "outside-mount-secret");

    {
      var app = new Shoostr();

      try (Closeable appCleanup37 = app::close) {
        app.routes().staticFiles("/assets", publicDirectory);

        try (var test = TestServer.start(app)) {
          var allowed =
              test.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, allowed.statusCode());
          assertEquals("public resource", allowed.body());

          String rejected;

          try (var socket = new Socket(InetAddress.getAllByName("127.0.0.1")[0], app.port())) {
            socket.setSoTimeout(3000);
            var outgoing =
                "GET "
                    + ("/assets" + path)
                    + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(outgoing.getBytes(StandardCharsets.US_ASCII));
            rejected = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
          }

          assertTrue(rejected.startsWith("HTTP/1.1 400 "), rejected);
          assertFalse(rejected.contains("outside-mount-secret"));
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"/%252e%252e/secret.txt", "/..%5csecret.txt", "/site.txt%00"})
  void rejectsUnsafeEncodedPathsUnderClasspathMount(String path) throws Exception {
    var publicDirectory = Files.createDirectory(temporaryDirectory.resolve("issue76-public"));
    Files.writeString(publicDirectory.resolve("site.txt"), "public resource");
    Files.writeString(temporaryDirectory.resolve("secret.txt"), "outside-mount-secret");
    var previous = Thread.currentThread().getContextClassLoader();

    try (var loader =
        new URLClassLoader(new URL[] {temporaryDirectory.toUri().toURL()}, previous)) {
      var app = new Shoostr();

      try (Closeable appCleanup38 = app::close) {
        Thread.currentThread().setContextClassLoader(loader);
        app.routes().classpathResources("/assets", "/issue76-public");

        try (var test = TestServer.start(app)) {
          var allowed =
              test.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, allowed.statusCode());
          assertEquals("public resource", allowed.body());

          String rejected;

          try (var socket = new Socket(InetAddress.getAllByName("127.0.0.1")[0], app.port())) {
            socket.setSoTimeout(3000);
            var outgoing =
                "GET "
                    + ("/assets" + path)
                    + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(outgoing.getBytes(StandardCharsets.US_ASCII));
            rejected = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
          }

          assertTrue(rejected.startsWith("HTTP/1.1 400 "), rejected);
          assertFalse(rejected.contains("outside-mount-secret"));
        }
      }
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/site.txt:secret",
        "/C:/Windows/win.ini",
        "/C%3A/Windows/win.ini",
        "/%5c%5cserver%5cshare%5cfile",
        "/%5c%5c.%5cNUL",
        "/NUL",
        "/CON",
        "/COM1",
        "/site.txt.",
        "/site.txt%20",
        "/SITE.TXT"
      })
  void rejectsPlatformPathSyntaxAndNoncanonicalAliasesWithoutServerErrors(String path)
      throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "mounted-private-target");

    {
      var app = new Shoostr();

      try (Closeable appCleanup39 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var server = TestServer.start(app);
            var socket = new Socket(InetAddress.getLoopbackAddress(), app.port())) {
          assertEquals(200, server.send(request -> request.path("/assets/site.txt")).statusCode());

          socket.setSoTimeout(3000);
          var request =
              "GET /assets" + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
          socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
          var result = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

          assertTrue(
              result.startsWith("HTTP/1.1 400 ") || result.startsWith("HTTP/1.1 404 "), result);
          assertFalse(result.contains("mounted-private-target"));
        }
      }
    }
  }

  @Test
  void returnsNotFoundForMissingFilesAndDirectories() throws Exception {
    Files.createDirectory(temporaryDirectory.resolve("directory"));

    {
      var app = new Shoostr();

      try (Closeable appCleanup40 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {

          var missing =
              test.send(
                  request -> request.path("/assets/missing.txt"),
                  HttpResponse.BodyHandlers.ofString());
          var directory =
              test.send(
                  request -> request.path("/assets/directory"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(404, missing.statusCode());
          assertEquals(404, directory.statusCode());
        }
      }
    }
  }

  @Test
  void rejectsNamedPipesWithoutOpeningThem() throws Exception {
    var pipe = temporaryDirectory.resolve("named-pipe");
    Process process;

    try {
      process = new ProcessBuilder("mkfifo", pipe.toString()).start();
    } catch (IOException failure) {
      assumeTrue(false, "Named-pipe fixture unavailable: " + failure.getMessage());
      return;
    }

    assertTrue(process.waitFor(5, TimeUnit.SECONDS));
    assertEquals(0, process.exitValue());

    try (var peer = Files.newByteChannel(pipe, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      assertTrue(peer.isOpen());
      var app = new Shoostr();

      try (Closeable appCleanup41 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var server = TestServer.start(app)) {
          assertEquals(
              404,
              server
                  .send(
                      request -> request.path("/assets/named-pipe").timeout(Duration.ofSeconds(2)))
                  .statusCode());
        }
      }
    }
  }

  @Test
  void appliesMatchedRouteGatesToMountedFiles() throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "filesystem resource");

    {
      var app = new Shoostr();

      try (Closeable appCleanup42 = app::close) {
        app.beforeRouteHandler((ignoredRequest, ignoredResponse) -> {
          throw new UnauthorizedException();
        });
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(401, result.statusCode());
        }
      }
    }
  }

  @Test
  void reportsMountedFileRequestsToTerminalObservers() throws Exception {
    Files.writeString(temporaryDirectory.resolve("site.txt"), "filesystem resource");
    var outcome = new AtomicReference<RequestOutcome>();
    var completed = new CountDownLatch(1);

    {
      var app = new Shoostr();

      try (Closeable appCleanup43 = app::close) {
        app.afterRequest(value -> {
          outcome.set(value);
          completed.countDown();
        });
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {

          assertEquals(
              200,
              test.send(
                      request -> request.path("/assets/site.txt"),
                      HttpResponse.BodyHandlers.ofString())
                  .statusCode());
          assertTrue(completed.await(5, TimeUnit.SECONDS));
          assertEquals(200, outcome.get().statusCode());
          assertEquals("/assets", outcome.get().routePattern());
        }
      }
    }
  }

  @Test
  void reusesVerifiedBytesUntilTheFileVersionChanges() throws Exception {
    var file = Files.writeString(temporaryDirectory.resolve("site.txt"), "first");
    var original = Files.getLastModifiedTime(file);
    var app = new Shoostr();

    try (Closeable cleanup = app::close) {
      app.routes().staticFiles("/assets", temporaryDirectory);

      try (var server = TestServer.start(app)) {
        assertEquals("first", mountedText(server));

        Files.writeString(file, "other");
        Files.setLastModifiedTime(file, original);
        assertEquals("first", mountedText(server));

        Files.setLastModifiedTime(file, FileTime.fromMillis(original.toMillis() - 5000));
        assertEquals("other", mountedText(server));

        Files.writeString(file, "longer");
        Files.setLastModifiedTime(file, original);
        assertEquals("longer", mountedText(server));
      }
    }
  }

  private static String mountedText(TestServer server) throws Exception {
    var response =
        server.send(
            request -> request.path("/assets/site.txt"), HttpResponse.BodyHandlers.ofString());

    assertEquals(200, response.statusCode());
    return response.body();
  }

  @Test
  void rangesReuseCachedBytesWithoutPopulatingTheCache() throws Exception {
    var file = Files.writeString(temporaryDirectory.resolve("site.txt"), "first");
    var original = Files.getLastModifiedTime(file);
    var app = new Shoostr();

    try (Closeable cleanup = app::close) {
      app.routes().staticFiles("/assets", temporaryDirectory);

      try (var server = TestServer.start(app)) {
        assertEquals("irs", mountedInterval(server));

        Files.writeString(file, "other");
        Files.setLastModifiedTime(file, original);
        assertEquals("other", mountedText(server));

        Files.writeString(file, "third");
        Files.setLastModifiedTime(file, original);
        assertEquals("the", mountedInterval(server));
      }
    }
  }

  private static String mountedInterval(TestServer server) throws Exception {
    var response =
        server.send(
            request -> request.path("/assets/site.txt").header("Range", "bytes=1-3"),
            HttpResponse.BodyHandlers.ofString());

    assertEquals(206, response.statusCode());
    assertEquals("bytes 1-3/5", response.headers().firstValue("Content-Range").orElseThrow());
    return response.body();
  }

  @Test
  @Timeout(30)
  void retainsSelectedBytesWhenEvictedBeforeFlush() throws Exception {
    var file = Files.writeString(temporaryDirectory.resolve("site.txt"), "first");
    var original = Files.getLastModifiedTime(file);
    var staged = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var app = new Shoostr();

    try (Closeable cleanup = app::close) {
      app.beforeResponseFlush((request, response) -> {
        if ("/assets/site.txt".equals(request.path()) && staged.getCount() > 0) {
          staged.countDown();
          assertTrue(release.await(20, TimeUnit.SECONDS));
        }
      });
      app.routes().staticFiles("/assets", temporaryDirectory);

      try (var server = TestServer.start(app);
          var clients = Executors.newVirtualThreadPerTaskExecutor()) {
        var pending = clients.submit(() -> mountedText(server));

        try {
          assertTrue(staged.await(5, TimeUnit.SECONDS));
          Files.writeString(file, "other");
          Files.setLastModifiedTime(file, original);
          assertEquals("first", mountedText(server));

          fillMountCache(server);
          assertEquals("other", mountedText(server));
        } finally {
          release.countDown();
        }

        assertEquals("first", pending.get(5, TimeUnit.SECONDS));
      }
    }
  }

  private void fillMountCache(TestServer server) throws Exception {
    var bytes = new byte[1024 * 1024];
    for (int index = 0; index < 17; index++) {
      var name = index + ".bin";
      Files.write(temporaryDirectory.resolve(name), bytes);
      var result =
          server.send(
              request -> request.path("/assets/" + name), HttpResponse.BodyHandlers.discarding());
      assertEquals(200, result.statusCode());
    }
  }

  @Test
  void servesOversizedFilesFromTheCurrentChannelEvenWithAnUnchangedTimestamp() throws Exception {
    var bytes = new byte[1024 * 1024 + 1];
    var file = Files.write(temporaryDirectory.resolve("site.txt"), bytes);
    var original = Files.getLastModifiedTime(file);
    var app = new Shoostr();

    try (Closeable cleanup = app::close) {
      app.routes().staticFiles("/assets", temporaryDirectory);

      try (var server = TestServer.start(app)) {
        assertEquals(bytes.length, mountedText(server).length());
        bytes[0] = 'x';
        Files.write(file, bytes);
        Files.setLastModifiedTime(file, original);
        assertEquals('x', mountedText(server).charAt(0));
      }
    }
  }

  @Test
  void resolvesTheCurrentFilesystemFileForEachRequest() throws Exception {
    var file = temporaryDirectory.resolve("site.txt");
    Files.writeString(file, "first");

    {
      var app = new Shoostr();

      try (Closeable appCleanup44 = app::close) {
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var test = TestServer.start(app)) {

          assertEquals(
              "first",
              test.send(
                      request -> request.path("/assets/site.txt"),
                      HttpResponse.BodyHandlers.ofString())
                  .body());

          Files.writeString(file, "second");

          assertEquals(
              "second",
              test.send(
                      request -> request.path("/assets/site.txt"),
                      HttpResponse.BodyHandlers.ofString())
                  .body());
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rejectsAnAliasedMountReplacedAfterRouteAdmission(boolean warm) throws Exception {
    var publicDirectory = Files.createDirectory(temporaryDirectory.resolve("public"));
    var relocatedDirectory = temporaryDirectory.resolve("relocated");
    var externalDirectory = Files.createDirectory(temporaryDirectory.resolve("external"));
    var mounted = Files.writeString(publicDirectory.resolve("site.txt"), "mounted content");
    var external = Files.writeString(externalDirectory.resolve("site.txt"), "outside content");
    Files.setLastModifiedTime(external, Files.getLastModifiedTime(mounted));
    assertEquals(Files.size(mounted), Files.size(external));
    assertEquals(Files.getLastModifiedTime(mounted), Files.getLastModifiedTime(external));

    {
      var app = new Shoostr();
      var admissions = new AtomicInteger();

      try (Closeable appCleanup45 = app::close) {
        app.beforeRouteHandler((ignoredRequest, ignoredResponse) -> {
          if (warm && admissions.getAndIncrement() == 0) {
            return;
          }

          Files.move(publicDirectory, relocatedDirectory);
          directoryLink(publicDirectory, externalDirectory);
        });
        app.routes().staticFiles("/assets", publicDirectory);

        try (var test = TestServer.start(app)) {

          if (warm) {
            assertEquals("mounted content", mountedText(test));
          }

          var result =
              test.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(404, result.statusCode());
          assertFalse(result.body().contains("outside content"));
          assertFalse(result.body().contains("mounted content"));
        }
      }
    }
  }

  @Test
  void rejectsCachedContentWhenAdmissionRevokesReadPermission() throws Exception {
    var file = Files.writeString(temporaryDirectory.resolve("site.txt"), "mounted content");
    assumeTrue(Files.getFileStore(file).supportsFileAttributeView("posix"));
    var original = Files.getPosixFilePermissions(file);
    var denied = EnumSet.noneOf(PosixFilePermission.class);

    try {
      Files.setPosixFilePermissions(file, denied);
      assumeTrue(!Files.isReadable(file), "Privileged host bypasses read permissions");
      Files.setPosixFilePermissions(file, original);

      var app = new Shoostr();
      var admissions = new AtomicInteger();

      try (Closeable cleanup = app::close) {
        app.beforeRouteHandler((request, response) -> {
          if (admissions.incrementAndGet() == 2) {
            Files.setPosixFilePermissions(file, denied);
          }
        });
        app.routes().staticFiles("/assets", temporaryDirectory);

        try (var server = TestServer.start(app)) {
          assertEquals("mounted content", mountedText(server));
          var result =
              server.send(
                  request -> request.path("/assets/site.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(2, admissions.get());
          assertEquals(404, result.statusCode());
          assertFalse(result.body().contains("mounted content"));
        }
      }
    } finally {
      Files.setPosixFilePermissions(file, original);
    }
  }

  @Test
  @Timeout(20)
  void servesConcurrentRequestsFromTrustedReplacementDirectory() throws Exception {
    var mounted = Files.createDirectories(temporaryDirectory.resolve("mounted"));
    var outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
    for (var base : List.of(mounted, outside)) {
      Files.createDirectories(base.resolve("nested/deeper"));
      for (int index = 0; index < 4; index++) {
        for (var prefix : List.of("", "nested/deeper/")) {
          Files.writeString(
              base.resolve(prefix + "file-" + index + ".txt"),
              (base.equals(mounted) ? "mounted:" : "outside:") + prefix + index);
        }
      }
    }

    {
      var app = new Shoostr();

      try (Closeable appCleanup46 = app::close) {
        app.routes().staticFiles("/assets", mounted);
        Files.move(mounted, temporaryDirectory.resolve("relocated"));
        Files.move(outside, mounted);

        try (var test = TestServer.start(app);
            var clients = Executors.newVirtualThreadPerTaskExecutor()) {
          var ready = new CountDownLatch(8);
          var start = new CountDownLatch(1);
          var tasks = new ArrayList<Future<?>>();
          for (int worker = 0; worker < 8; worker++) {
            final int id = worker;
            tasks.add(
                clients.submit(() -> {
                  ready.countDown();

                  assertTrue(start.await(3, TimeUnit.SECONDS));

                  for (int turn = 0; turn < 16; turn++) {
                    var prefix = (turn & 1) == 0 ? "" : "nested/deeper/";
                    int index = (id + turn) % 4;
                    var response =
                        sendResponseForServesConcurrentRequestsFromTrustedReplacementDirectory(
                            test, prefix, index);

                    assertEquals(200, response.statusCode());
                    assertEquals("outside:" + prefix + index, response.body());
                  }
                  return null;
                }));
          }

          try {
            assertTrue(ready.await(3, TimeUnit.SECONDS));
          } finally {
            start.countDown();
          }

          for (var task : tasks) {
            task.get(10, TimeUnit.SECONDS);
          }
        }
      }
    }
  }

  private HttpResponse<String>
      sendResponseForServesConcurrentRequestsFromTrustedReplacementDirectory(
          TestServer test, String prefix, int index) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/assets/" + prefix + "file-" + index + ".txt")
                .timeout(Duration.ofSeconds(3)),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @CsvSource({"directory,404", "leaf,404", "missing,404"})
  void rejectsNestedSymlinkSubstitutionAndMissingParentsAfterRouteSelection(
      String change, int expectedStatus) throws Exception {
    var mounted = Files.createDirectories(temporaryDirectory.resolve("mounted/nested/deeper"));
    var outside = Files.createDirectories(temporaryDirectory.resolve("outside/deeper"));
    Files.writeString(mounted.resolve("file.txt"), "mounted content");
    Files.writeString(outside.resolve("file.txt"), "outside secret");
    var root = temporaryDirectory.resolve("mounted");

    if ("leaf".equals(change)) {
      var probe = temporaryDirectory.resolve("link-probe");
      fileLink(probe, outside.resolve("file.txt"));
      Files.delete(probe);
    }

    {
      var app = new Shoostr();

      try (Closeable appCleanup47 = app::close) {
        app.beforeRouteHandler((request, response) -> {
          if ("directory".equals(change)) {
            Files.move(root.resolve("nested"), temporaryDirectory.resolve("relocated"));
            directoryLink(root.resolve("nested"), temporaryDirectory.resolve("outside"));
          } else {
            Files.delete(mounted.resolve("file.txt"));
            if ("leaf".equals(change)) {
              fileLink(mounted.resolve("file.txt"), outside.resolve("file.txt"));
            } else {
              Files.delete(mounted);
            }
          }
        });
        app.routes().staticFiles("/assets", root);

        try (var server = TestServer.start(app)) {
          var result =
              server.send(
                  request -> request.path("/assets/nested/deeper/file.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(expectedStatus, result.statusCode());
          assertFalse(result.body().contains("outside secret"));
        }
      }
    }
  }

  @Test
  @Timeout(15)
  void completesShutdownWhileConcurrentShallowAndNestedRequestsAreAdmitted() throws Exception {
    Files.createDirectories(temporaryDirectory.resolve("nested/deeper"));
    Files.writeString(temporaryDirectory.resolve("file.txt"), "mounted content");
    Files.writeString(temporaryDirectory.resolve("nested/deeper/file.txt"), "mounted content");
    var entered = new CountDownLatch(2);
    var release = new CountDownLatch(1);

    {
      var app = new Shoostr();

      try (Closeable appCleanup48 = app::close;
          var client = HttpClient.newHttpClient()) {
        app.modifyServer(
                nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0))
            .beforeClose(release::countDown)
            .beforeRouteHandler((request, response) -> {
              entered.countDown();
              if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IOException("Request gate timed out");
              }
            });
        app.routes().staticFiles("/assets", temporaryDirectory);
        app.start();
        var origin = "http://127.0.0.1:" + app.port();
        var pending =
            createPendingForCompletesShutdownWhileConcurrentShallowAndNestedRequestsAreAdmitted(
                client, origin);

        try {
          assertTrue(entered.await(3, TimeUnit.SECONDS));

          app.close();
        } finally {
          release.countDown();
        }

        assertThrows(IllegalStateException.class, app::port);

        for (var exchange : pending) {
          try {
            var response = exchange.get(3, TimeUnit.SECONDS);
            if (response.statusCode() == 200) {
              assertEquals("mounted content", response.body());
            } else {
              assertTrue(response.statusCode() >= 400 && response.statusCode() < 600);
            }
          } catch (ExecutionException failure) {
            assertInstanceOf(IOException.class, failure.getCause());
          }
        }
      }
    }
  }

  private List<CompletableFuture<HttpResponse<String>>>
      createPendingForCompletesShutdownWhileConcurrentShallowAndNestedRequestsAreAdmitted(
          HttpClient client, String origin) {
    return Stream.of("/assets/file.txt", "/assets/nested/deeper/file.txt")
        .map(path ->
            client.sendAsync(
                HttpRequest.newBuilder(URI.create(origin + path))
                    .timeout(Duration.ofSeconds(5))
                    .build(),
                HttpResponse.BodyHandlers.ofString()))
        .toList();
  }

  @Test
  void doesNotFollowFilesystemSymlinksOutsideTheMountedDirectory() throws Exception {
    var publicDirectory = Files.createDirectory(temporaryDirectory.resolve("public"));
    var secret = temporaryDirectory.resolve("secret.txt");
    Files.writeString(secret, "top-secret-content");
    fileLink(publicDirectory.resolve("link.txt"), secret);

    {
      var app = new Shoostr();

      try (Closeable appCleanup49 = app::close) {
        app.routes().staticFiles("/assets", publicDirectory);

        try (var test = TestServer.start(app)) {

          var result =
              test.send(
                  request -> request.path("/assets/link.txt"),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(404, result.statusCode());
          assertFalse(result.body().contains("top-secret-content"));
        }
      }
    }
  }

  @Test
  void rejectsUnsafeDownloadFilenames() throws Exception {
    var file = temporaryDirectory.resolve("report.txt");
    Files.writeString(file, "download");

    {
      var app = new Shoostr();

      try (Closeable appCleanup50 = app::close) {
        String[] filenames = {"", "line\nbreak.txt", "folder/report.txt", "folder\\report.txt"};
        for (int index = 0; index < filenames.length; index++) {
          var filename = filenames[index];
          app.routes()
              .get(
                  "/download-" + index,
                  (ignoredRequest, response) -> response.attachment(file, "text/plain", filename));
        }

        try (var test = TestServer.start(app)) {

          for (int index = 0; index < filenames.length; index++) {
            var path = "/download-" + index;

            assertEquals(
                500,
                test.send(request -> request.path(path), HttpResponse.BodyHandlers.ofString())
                    .statusCode());
          }
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource("attachmentFilenames")
  void encodesDownloadFilenamesForModernAndLegacyClients(String filename, String disposition)
      throws Exception {
    var file = temporaryDirectory.resolve("report.txt");
    Files.writeString(file, "download");

    {
      var app = new Shoostr();

      try (Closeable appCleanup51 = app::close) {
        app.routes()
            .get(
                "/download",
                (ignoredRequest, response) ->
                    response
                        .attachment(file, "text/plain", filename)
                        .setHeader("X-Download", "ready"));

        try (var test = TestServer.start(app)) {

          var result =
              test.send(request -> request.path("/download"), HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("download", result.body());
          assertEquals("ready", result.headers().firstValue("X-Download").orElseThrow());
          assertEquals(
              disposition, result.headers().firstValue("Content-Disposition").orElseThrow());
        }
      }
    }
  }

  private static Stream<Arguments> attachmentFilenames() {
    return Stream.of(
        Arguments.of(
            "résumé 2026.txt",
            "attachment; filename=\"r_sum_ 2026.txt\"; "
                + "filename*=UTF-8''r%C3%A9sum%C3%A9%202026.txt"),
        Arguments.of(
            "report~.txt", "attachment; filename=\"report~.txt\"; filename*=UTF-8''report~.txt"),
        Arguments.of(
            "report%20's*.txt",
            "attachment; filename=\"report%20's*.txt\"; filename*=UTF-8''report%2520%27s%2A.txt"));
  }
}
