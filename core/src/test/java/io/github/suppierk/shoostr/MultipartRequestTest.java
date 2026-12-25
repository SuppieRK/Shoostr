package io.github.suppierk.shoostr;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.suppierk.shoostr.http.exceptions.BadRequestException;
import io.github.suppierk.shoostr.http.exceptions.ContentTooLargeException;
import io.github.suppierk.shoostr.testing.TestServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.jetty.http.HttpTester;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class MultipartRequestTest {
  private static final String BOUNDARY = "multipart-test-boundary";
  private static final String FILE_DISPOSITION =
      "form-data; name=\"document\"; filename=\"report.txt\"";
  private static final byte[] BINARY_CONTENT = {0, 1, -1, 127, -128};
  @TempDir Path temporaryDirectory;

  @Test
  void snapshotsMultipartLimitsForEachApplicationBeforeStartup() throws Exception {
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(8L);
    multipart.setMaxBytes(4096L);
    var options = new Options();
    options.setMultipart(multipart);
    var first = multipartSnapshotApplication(options);

    try (Closeable firstCleanup = first::close) {
      multipart.setMaxFileBytes(4L);
      var second = multipartSnapshotApplication(options);

      try (Closeable secondCleanup = second::close) {
        options.getMultipart().setMaxFileBytes(1L);

        try (var firstServer = TestServer.start(first);
            var secondServer = TestServer.start(second)) {
          var accepted = sendSnapshotFile(firstServer, "123456");

          assertEquals(200, accepted.statusCode());
          assertEquals("6", new String(accepted.body(), StandardCharsets.UTF_8));
          assertEquals(413, sendSnapshotFile(secondServer, "123456").statusCode());
          assertEquals(200, sendSnapshotFile(secondServer, "123").statusCode());
        }
      }
    }
  }

  private Shoostr multipartSnapshotApplication(Options options) {
    return new Shoostr(options)
        .routes(routes ->
            routes.post(
                "/snapshot",
                (request, response) ->
                    response.text(Long.toString(request.file("document").orElseThrow().size()))));
  }

  private HttpResponse<byte[]> sendSnapshotFile(TestServer test, String content)
      throws IOException, InterruptedException {
    return test.send(request ->
        request
            .path("/snapshot")
            .method("POST")
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .body(fileBody(content)));
  }

  private static void assertNoUploads(Request request) throws IOException {
    var files = request.files();
    var namedFiles = request.files("document");

    assertEquals(Map.of(), files);
    assertEquals(List.of(), namedFiles);
    assertTrue(request.file("document").isEmpty());
    assertThrows(UnsupportedOperationException.class, () -> files.put("document", namedFiles));
    assertThrows(UnsupportedOperationException.class, namedFiles::clear);
  }

  private static byte[] body() {
    return body(BOUNDARY);
  }

  private static byte[] body(String boundary) {
    return ("--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\nreport\r\n--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"document\"; filename=\"report.txt\"\r\n"
            + "Content-Type: text/plain\r\n\r\ncontents\r\n--"
            + boundary
            + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] repeatedFilesBody() {
    return ("--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"document\";"
            + " filename=\"first.txt\"\r\n\r\n"
            + "first\r\n--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"document\";"
            + " filename=\"second.txt\"\r\n\r\n"
            + "second\r\n--"
            + BOUNDARY
            + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] repeatedTextBody() {
    return ("--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"tag\"\r\n\r\nfirst\r\n--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"tag\"\r\n\r\nsecond\r\n--"
            + BOUNDARY
            + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] fileBody(String content) {
    return fileBody("report.txt", content);
  }

  private static byte[] fileBody(String fileName, String content) {
    return ("--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"document\"; filename=\""
            + fileName
            + "\"\r\n\r\n"
            + content
            + "\r\n--"
            + BOUNDARY
            + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] binaryBody() throws IOException {
    var output = new ByteArrayOutputStream();
    output.write(
        ("--"
                + BOUNDARY
                + "\r\nContent-Disposition: form-data; name=\"document\";"
                + " filename=\"binary.bin\"\r\n\r\n")
            .getBytes(StandardCharsets.UTF_8));
    output.write(BINARY_CONTENT);
    output.write(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));

    return output.toByteArray();
  }

  private static byte[] malformedBody() {
    return ("--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"document\";"
            + " filename=\"report.txt\"\r\n\r\n"
            + "contents")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] emptyFilenameBody() {
    return ("--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"document\"; filename=\"\"\r\n\r\n"
            + "contents\r\n--"
            + BOUNDARY
            + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] textFieldBody(String contentType) {
    return ("--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"title\"\r\n"
            + "Content-Type: "
            + contentType
            + "\r\n\r\n"
            + "report\r\n--"
            + BOUNDARY
            + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] invalidMetadataBody() {
    return ("--"
            + BOUNDARY
            + "\r\nContent-Disposition: attachment; filename=\"report.txt\"\r\n\r\ncontents\r\n--"
            + BOUNDARY
            + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] wrongDispositionBody() {
    return partBody("Content-Disposition: attachment; name=\"document\"");
  }

  private static byte[] missingDispositionBody() {
    return partBody("Content-Type: text/plain");
  }

  private static byte[] missingNameBody() {
    return partBody("Content-Disposition: form-data");
  }

  private static byte[] emptyNameBody() {
    return partBody("Content-Disposition: form-data; name=\"\"");
  }

  private static byte[] partBody(String headers) {
    return ("--" + BOUNDARY + "\r\n" + headers + "\r\n\r\ncontents\r\n--" + BOUNDARY + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static void awaitFile(Path directory, boolean expected) {
    await()
        .pollInterval(Duration.ofMillis(20))
        .atMost(Duration.ofSeconds(1))
        .untilAsserted(() -> {
          try (var files = Files.list(directory)) {
            assertEquals(expected, files.findAny().isPresent());
          }
        });
  }

  private static List<Path> awaitSpoolFiles(Path directory, int expected) {
    return await()
        .pollInterval(Duration.ofMillis(20))
        .atMost(Duration.ofSeconds(3))
        .until(
            () -> {
              try (var files = Files.list(directory)) {
                return files.toList();
              }
            },
            files -> files.size() == expected);
  }

  private static void sendMultipartPrefix(
      Socket socket, int port, String path, byte[] body, int withheld) throws IOException {
    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1000);
    socket.setSoTimeout(3000);
    socket
        .getOutputStream()
        .write(
            ("POST "
                    + path
                    + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "Content-Type: multipart/form-data; boundary="
                    + BOUNDARY
                    + "\r\nContent-Length: "
                    + body.length
                    + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
    socket.getOutputStream().write(body, 0, body.length - withheld);
    socket.getOutputStream().flush();
  }

  private static void writeChunk(OutputStream output, byte[] chunk) throws IOException {
    output.write(Integer.toHexString(chunk.length).getBytes(StandardCharsets.UTF_8));
    output.write("\r\n".getBytes(StandardCharsets.UTF_8));
    output.write(chunk);
    output.write("\r\n".getBytes(StandardCharsets.UTF_8));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "text/plain",
        "application/json",
        "application/x-www-form-urlencoded",
        "multipart/mixed",
        "multipart/form-data-extra",
        "multipart/form-data-extra; boundary=test",
        " \t ; boundary=multipart/form-data"
      })
  void preservesNonmultipartBodyBytesWhenFileAccessorsAreCalledFirst(String contentType)
      throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup = app::close) {
        app.routes()
            .post(
                "/files",
                (request, response) -> {
                  assertNoUploads(request);

                  response.body("application/octet-stream", request.bodyBytes());
                });

        try (var test = TestServer.start(app)) {

          var result =
              sendResultForPreservesNonmultipartBodyBytesWhenFileAccessorsAreCalledFirst(
                  test, contentType);

          assertEquals(200, result.statusCode());
          assertArrayEquals(BINARY_CONTENT, result.body());
        }
      }
    }
  }

  private HttpResponse<byte[]>
      sendResultForPreservesNonmultipartBodyBytesWhenFileAccessorsAreCalledFirst(
          TestServer test, String contentType) throws IOException, InterruptedException {
    return test.send(request -> {
      request.path("/files").timeout(Duration.ofSeconds(3)).method("POST").body(BINARY_CONTENT);
      if (!contentType.isEmpty()) {
        request.header("Content-Type", contentType);
      }
    });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"", "text/plain", "application/json", "application/x-www-form-urlencoded"})
  void allowsNonmultipartFileAccessAfterBufferedBodyConsumption(String contentType)
      throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup1 = app::close) {
        app.routes()
            .post(
                "/files",
                (request, response) -> {
                  request.bodyBytes();

                  assertNoUploads(request);

                  response.body("application/octet-stream", request.bodyBytes());
                });

        try (var test = TestServer.start(app)) {

          var result =
              sendResultForAllowsNonmultipartFileAccessAfterBufferedBodyConsumption(
                  test, contentType);

          assertEquals(200, result.statusCode());
          assertArrayEquals(BINARY_CONTENT, result.body());
        }
      }
    }
  }

  private HttpResponse<byte[]>
      sendResultForAllowsNonmultipartFileAccessAfterBufferedBodyConsumption(
          TestServer test, String contentType) throws IOException, InterruptedException {
    return test.send(request -> {
      request.path("/files").timeout(Duration.ofSeconds(3)).method("POST").body(BINARY_CONTENT);
      if (!contentType.isEmpty()) {
        request.header("Content-Type", contentType);
      }
    });
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void preservesNonmultipartInputRegardlessOfFileAccessOrder(boolean filesFirst) throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup2 = app::close) {
        app.routes()
            .post(
                "/files",
                (request, response) -> {
                  if (filesFirst) {
                    assertNoUploads(request);
                  }

                  try (var input = request.input()) {
                    var content = input.readAllBytes();
                    if (!filesFirst) {
                      assertNoUploads(request);
                    }

                    assertEquals(-1, input.read());

                    response.body("application/octet-stream", content);
                  }
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForPreservesNonmultipartInputRegardlessOfFileAccessOrder(test);

          assertEquals(200, result.statusCode());
          assertArrayEquals(BINARY_CONTENT, result.body());
        }
      }
    }
  }

  private HttpResponse<byte[]> sendResultForPreservesNonmultipartInputRegardlessOfFileAccessOrder(
      TestServer test) throws IOException, InterruptedException {
    return test.send(request ->
        request
            .path("/files")
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "application/octet-stream")
            .method("POST")
            .body(BINARY_CONTENT));
  }

  @Test
  void returnsNoUploadsForBodylessRequestWithoutContentType() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup3 = app::close) {
        app.routes()
            .get(
                "/files",
                (request, response) -> {
                  assertNoUploads(request);

                  response.text(request.bodyText());
                });

        try (var test = TestServer.start(app)) {
          var result =
              test.send(
                  request -> request.path("/files").timeout(Duration.ofSeconds(3)),
                  HttpResponse.BodyHandlers.ofString());

          assertEquals(200, result.statusCode());
          assertEquals("", result.body());
        }
      }
    }
  }

  @Test
  void preservesNonmultipartUtf8TextAfterFileLookup() throws Exception {
    var content = "café + %23\n";

    {
      var app = new Shoostr();

      try (Closeable appCleanup4 = app::close) {
        app.routes()
            .post(
                "/files",
                (request, response) -> {
                  assertNoUploads(request);

                  response.text(request.bodyText());
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForPreservesNonmultipartUtf8TextAfterFileLookup(test, content);

          assertEquals(200, result.statusCode());
          assertEquals(content, result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForPreservesNonmultipartUtf8TextAfterFileLookup(
      TestServer test, String content) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/files")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "text/plain")
                .method("POST")
                .body(content.getBytes(StandardCharsets.UTF_8)),
        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  @Test
  void keepsMultipartWithoutFilesExclusiveFromRawBodyAccess() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup5 = app::close) {
        app.routes()
            .post(
                "/files",
                (request, response) -> {
                  assertNoUploads(request);
                  assertThrows(IllegalStateException.class, request::bodyBytes);

                  response.text(request.formParam("document").orElseThrow());
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForKeepsMultipartWithoutFilesExclusiveFromRawBodyAccess(test);

          assertEquals(200, result.statusCode());
          assertEquals("contents", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForKeepsMultipartWithoutFilesExclusiveFromRawBodyAccess(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/files")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(partBody("Content-Disposition: form-data; name=\"document\"")),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "multipart/form-data",
        "multipart/form-data; boundary=" + BOUNDARY,
        "multipart/form-data; boundary=\"unterminated"
      })
  void rejectsDeclaredMalformedMultipartDuringFileLookup(String contentType) throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup6 = app::close) {
        app.routes()
            .post(
                "/files",
                (request, response) -> response.text(Integer.toString(request.files().size())));

        try (var test = TestServer.start(app)) {
          var result =
              sendResultForRejectsDeclaredMalformedMultipartDuringFileLookup(test, contentType);

          assertEquals(400, result.statusCode());
          assertEquals("Bad Request", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsDeclaredMalformedMultipartDuringFileLookup(
      TestServer test, String contentType) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/files")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", contentType)
                .method("POST")
                .body(malformedBody()),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rejectsInvalidBoundariesEvenWhenTheBodyMatches(boolean chunked) throws Exception {
    try (var server = boundaryServer()) {
      assertBoundary(server, chunked, "boundary=a@b", "a@b", 400);
      assertBoundary(server, chunked, "boundary=\"a@b\"", "a@b", 400);
      assertBoundary(server, chunked, "boundary=a:b", "a:b", 400);
      assertBoundary(server, chunked, "boundary=a*b", "a*b", 400);
      assertBoundary(server, chunked, "boundary", "abc", 400);
      assertBoundary(server, chunked, "boundary=\"abc \"", "abc ", 400);
      assertBoundary(server, chunked, "boundary=\"\"", "", 400);
      assertBoundary(server, chunked, "boundary=", "", 400);
      assertBoundary(server, chunked, "boundary=x; Boundary=y", "x", 400);
      var tooLong = "x".repeat(71);
      assertBoundary(server, chunked, "boundary=" + tooLong, tooLong, 400);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void acceptsValidBoundariesAndPreservesTheirCase(boolean chunked) throws Exception {
    try (var server = boundaryServer()) {
      assertBoundary(server, chunked, "boundary=x", "x", 200);
      assertBoundary(server, chunked, "BoUnDaRy=aBc", "aBc", 200);
      assertBoundary(server, chunked, "boundary=\"a:b c\"", "a:b c", 200);
      assertBoundary(server, chunked, "boundary=\"a\\:b\"", "a:b", 200);
      assertBoundary(server, chunked, "info=\"x;boundary=z\"; boundary=abc", "abc", 200);
      var longest = "aB".repeat(35);
      assertBoundary(server, chunked, "boundary=" + longest, longest, 200);
    }
  }

  private static TestServer boundaryServer() throws Exception {
    var app = new Shoostr();
    app.routes()
        .post(
            "/files",
            (request, response) ->
                response.text(request.file("document").orElseThrow().fileName()));
    app.routes()
        .post(
            "/fields",
            (request, response) -> response.text(request.formParam("title").orElseThrow()));
    return TestServer.start(app);
  }

  private static void assertBoundary(
      TestServer server, boolean chunked, String parameters, String boundary, int expectedStatus)
      throws IOException {
    var base = server.baseUri();
    var address = new InetSocketAddress(base.getHost(), base.getPort());
    var bytes = body(boundary);

    for (var path : List.of("/files", "/fields")) {
      var request = boundaryRequest(base.resolve(path), parameters, bytes, chunked);

      // An invalid boundary can trigger a 400 before a streaming client finishes its last chunk.
      try (var socket = new Socket()) {
        socket.connect(address, 3000);
        socket.setSoTimeout(3000);
        socket.getOutputStream().write(request);

        var result = HttpTester.parseResponse(HttpTester.from(socket.getInputStream()));

        assertNotNull(result, path + " with " + parameters);
        assertEquals(expectedStatus, result.getStatus(), path + " with " + parameters);
      }
    }
  }

  private static byte[] boundaryRequest(URI uri, String parameters, byte[] bytes, boolean chunked)
      throws IOException {
    var output = new ByteArrayOutputStream();
    var framing = chunked ? "Transfer-Encoding: chunked" : "Content-Length: " + bytes.length;

    output.write(boundaryHeaders(uri, parameters, framing).getBytes(StandardCharsets.US_ASCII));
    if (chunked) {
      writeChunk(output, bytes);
      writeChunk(output, new byte[0]);
    } else {
      output.write(bytes);
    }

    return output.toByteArray();
  }

  private static String boundaryHeaders(URI uri, String parameters, String framing) {
    return
        """
        POST %s HTTP/1.1\r
        Host: %s\r
        Connection: close\r
        Content-Type: multipart/form-data; %s\r
        %s\r
        \r
        """
        .formatted(uri.getPath(), uri.getAuthority(), parameters, framing);
  }

  @Test
  void sendsContinueBeforeReceivingAndPreservingBinaryMultipartUpload() throws Exception {
    var body = binaryBody();

    {
      var app =
          new Shoostr()
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup7 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  var upload = request.file("document").orElseThrow();

                  assertEquals("document", upload.name());
                  assertEquals("binary.bin", upload.fileName());
                  assertEquals(5, upload.size());

                  try (var content = upload.content()) {
                    response.body("application/octet-stream", content.readAllBytes());
                  }
                });
        app.start();

        try (var socket = new Socket()) {
          socket.setSoTimeout(3000);
          socket.connect(
              new InetSocketAddress(InetAddress.getAllByName("127.0.0.1")[0], app.port()), 3000);
          var output = socket.getOutputStream();
          var input = HttpTester.from(socket.getInputStream());
          output.write(
              ("POST /upload HTTP/1.1\r\nHost: localhost\r\n"
                      + "Expect: 100-continue\r\n"
                      + "Content-Type: multipart/form-data; boundary="
                      + BOUNDARY
                      + "\r\nContent-Length: "
                      + body.length
                      + "\r\nConnection: close\r\n\r\n")
                  .getBytes(StandardCharsets.US_ASCII));
          output.flush();

          var interim = HttpTester.parseResponse(input);

          assertNotNull(interim);
          assertEquals(100, interim.getStatus());

          output.write(body);
          output.flush();
          var result = HttpTester.parseResponse(input);

          assertNotNull(result);
          assertEquals(200, result.getStatus());
          assertEquals("application/octet-stream", result.get("Content-Type"));
          assertArrayEquals(BINARY_CONTENT, result.getContentBytes());
        }
      }
    }
  }

  @Test
  void preservesLargeUtf8MultipartFieldAsTextAndCleansItsTemporaryStorage() throws Exception {
    var content = "é".repeat(95 * 1024);
    var directory = Files.createDirectory(temporaryDirectory.resolve("large-text"));
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(250_000L);
    multipart.setMaxBytes(300_000L);
    multipart.setMaxParts(2);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(1024L);
    multipart.setTemporaryDirectory(directory);
    var completed = new CompletableFuture<Void>();
    var body =
        createBodyForPreservesLargeUtf8MultipartFieldAsTextAndCleansItsTemporaryStorage(content);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup8 = app::close) {
        app.afterRequest(ignored -> completed.complete(null));
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  var fields = request.formParamMap();

                  assertEquals(Map.of("document", List.of(content)), fields);
                  assertTrue(request.files().isEmpty());

                  try (var files = Files.list(directory)) {
                    assertTrue(files.findAny().isPresent());
                  }

                  response.text(request.formParam("document").orElseThrow());
                });

        try (var test = TestServer.start(app)) {

          var result =
              sendResultForPreservesLargeUtf8MultipartFieldAsTextAndCleansItsTemporaryStorage(
                  test, body);

          assertEquals(200, result.statusCode());
          assertArrayEquals(content.getBytes(StandardCharsets.UTF_8), result.body());

          completed.get(3, TimeUnit.SECONDS);
          awaitFile(directory, false);
        }
      }
    }
  }

  private byte[] createBodyForPreservesLargeUtf8MultipartFieldAsTextAndCleansItsTemporaryStorage(
      String content) {
    return ("--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"document\"\r\n\r\n"
            + content
            + "\r\n--"
            + BOUNDARY
            + "--\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private HttpResponse<byte[]>
      sendResultForPreservesLargeUtf8MultipartFieldAsTextAndCleansItsTemporaryStorage(
          TestServer test, byte[] body) throws IOException, InterruptedException {
    return test.send(request ->
        request
            .path("/upload")
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .method("POST")
            .body(body));
  }

  @Test
  void preservesSameSizedNamedMultipartPartAsFileAndCleansItsTemporaryStorage() throws Exception {
    var content = "é".repeat(95 * 1024);
    var directory = Files.createDirectory(temporaryDirectory.resolve("large-file"));
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(250_000L);
    multipart.setMaxBytes(300_000L);
    multipart.setMaxParts(2);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(1024L);
    multipart.setTemporaryDirectory(directory);
    var storageEmptyAtObservation = new CompletableFuture<Boolean>();

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup9 = app::close) {
        app.afterRequest(ignoredRequestOutcome -> {
          try (var files = Files.list(directory)) {
            storageEmptyAtObservation.complete(files.findAny().isEmpty());
          } catch (IOException failure) {
            storageEmptyAtObservation.completeExceptionally(failure);
          }
        });
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  assertTrue(request.formParamMap().isEmpty());
                  assertEquals(1, request.files().size());
                  assertEquals(1, request.files("document").size());

                  var upload = request.file("document").orElseThrow();

                  assertEquals("document", upload.name());
                  assertEquals("report.txt", upload.fileName());
                  assertEquals(194_560, upload.size());

                  try (var files = Files.list(directory)) {
                    assertTrue(files.findAny().isPresent());
                  }

                  try (var input = upload.content()) {
                    response.body("application/octet-stream", input.readAllBytes());
                  }
                });

        try (var test = TestServer.start(app)) {

          var result =
              sendResultForPreservesSameSizedNamedMultipartPartAsFileAndCleansItsTemporaryStorage(
                  test, content);

          assertEquals(200, result.statusCode());
          assertArrayEquals(content.getBytes(StandardCharsets.UTF_8), result.body());

          assertTrue(storageEmptyAtObservation.get(3, TimeUnit.SECONDS));
        }
      }
    }
  }

  private HttpResponse<byte[]>
      sendResultForPreservesSameSizedNamedMultipartPartAsFileAndCleansItsTemporaryStorage(
          TestServer test, String content) throws IOException, InterruptedException {
    return test.send(request ->
        request
            .path("/upload")
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .method("POST")
            .body(fileBody(content)));
  }

  @Test
  void readsMultipartTextAndFileFields() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup10 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  var upload = request.file("document").orElseThrow();

                  assertTrue(request.file("missing").isEmpty());

                  response.text(
                      request.formParam("title").orElseThrow()
                          + "|"
                          + upload.name()
                          + "|"
                          + upload.fileName()
                          + "|"
                          + new String(upload.content().readAllBytes(), StandardCharsets.UTF_8));
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForReadsMultipartTextAndFileFields(test);

          assertEquals(200, result.statusCode());
          assertEquals("report|document|report.txt|contents", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForReadsMultipartTextAndFileFields(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void confinesCachedMultipartMapsToTheirHandlerThreadAndLifetime() throws Exception {
    var retained = new AtomicReference<Request>();
    var app = new Shoostr();

    try (Closeable appCleanup = app::close) {
      app.routes()
          .post(
              "/upload",
              (request, response) -> {
                assertFalse(request.files().isEmpty());
                assertFalse(request.formParamMap().isEmpty());
                retained.set(request);

                try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                  workers
                      .submit(() -> assertCachedMultipartMapsUnavailable(request))
                      .get(3, TimeUnit.SECONDS);
                }

                response.text("ok");
              });

      try (var server = TestServer.start(app)) {
        var result = sendResultForReadsMultipartTextAndFileFields(server);

        assertEquals(200, result.statusCode());
        assertEquals("ok", result.body());
        assertCachedMultipartMapsUnavailable(retained.get());
      }
    }
  }

  private void assertCachedMultipartMapsUnavailable(Request request) {
    assertThrows(IllegalStateException.class, request::files);
    assertThrows(IllegalStateException.class, request::formParamMap);
  }

  @Test
  void preservesBinaryUploadContent() throws Exception {
    var body = binaryBody();

    {
      var app = new Shoostr();

      try (Closeable appCleanup11 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  assertArrayEquals(
                      BINARY_CONTENT,
                      request.file("document").orElseThrow().content().readAllBytes());

                  response.text("binary");
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForPreservesBinaryUploadContent(test, body);

          assertEquals(200, result.statusCode());
          assertEquals("binary", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForPreservesBinaryUploadContent(
      TestServer test, byte[] body) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void spillsOnlyUploadsAboveTheMemoryThresholdToTheConfiguredDirectory() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-threshold-test");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(8L);
    multipart.setTemporaryDirectory(directory);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    try {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup12 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  request.file("document");

                  try (var files = Files.list(directory)) {
                    response.text(Long.toString(files.count()));
                  }
                });

        try (var test = TestServer.start(app)) {
          var inMemory = sendInMemoryRequestForUploadSpill(test);

          assertEquals(200, inMemory.statusCode());
          assertEquals("0", inMemory.body());

          awaitFile(directory, false);
          var onDisk = sendOnDiskRequestForUploadSpill(test);

          assertEquals(200, onDisk.statusCode());
          assertEquals("1", onDisk.body());

          awaitFile(directory, false);
        }
      }
    } finally {
      Files.deleteIfExists(directory);
    }
  }

  private HttpResponse<String> sendInMemoryRequestForUploadSpill(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(fileBody("12345678")),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> sendOnDiskRequestForUploadSpill(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(fileBody("123456789")),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void treatsHostileFilenamesAsMetadataInsteadOfDestinationPaths() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-filename-test");
    final var destination = directory.resolve("saved.bin");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(directory);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    try {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup13 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  var upload = request.file("document").orElseThrow();
                  upload.persistTo(destination);
                  response.text(upload.fileName());
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForTreatsHostileFilenamesAsMetadataInsteadOfDestinationPaths(test);

          assertEquals(200, result.statusCode());
          assertEquals("../../outside.txt", result.body());
          assertEquals("contents", Files.readString(destination));

          try (var files = Files.list(directory)) {
            assertEquals(1, files.count());
          }
        }
      }
    } finally {
      Files.deleteIfExists(destination);
      Files.deleteIfExists(directory);
    }
  }

  private HttpResponse<String>
      sendResultForTreatsHostileFilenamesAsMetadataInsteadOfDestinationPaths(TestServer test)
          throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(fileBody("../../outside.txt", "contents")),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsMultipartAccessAfterRawBodyAccess() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup14 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  request.bodyBytes();

                  assertThrows(IllegalStateException.class, () -> request.file("document"));

                  response.text("exclusive");
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsMultipartAccessAfterRawBodyAccess(test);

          assertEquals(200, result.statusCode());
          assertEquals("exclusive", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsMultipartAccessAfterRawBodyAccess(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsRawBodyAccessAfterMultipartAccess() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup15 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  request.file("document");

                  assertThrows(IllegalStateException.class, request::bodyBytes);

                  response.text("exclusive");
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsRawBodyAccessAfterMultipartAccess(test);

          assertEquals(200, result.statusCode());
          assertEquals("exclusive", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsRawBodyAccessAfterMultipartAccess(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @ValueSource(strings = {"multipart/form-data", "Multipart/Form-Data", "MuLtIpArT/FoRm-DaTa \t"})
  void preservesRepeatedMultipartTextFieldsInArrivalOrder(String type) throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup16 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  var values = request.formParamMap().get("tag");

                  assertNotNull(values);
                  assertThrows(UnsupportedOperationException.class, values::clear);

                  response.text(String.join(",", request.formParams("tag")));
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForPreservesRepeatedMultipartTextFieldsInArrivalOrder(test, type);

          assertEquals(200, result.statusCode());
          assertEquals("first,second", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForPreservesRepeatedMultipartTextFieldsInArrivalOrder(
      TestServer test, String type) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", type + "; boundary=" + BOUNDARY)
                .method("POST")
                .body(repeatedTextBody()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void restoresInterruptionWhileWaitingForIncompleteMultipartInput() throws Exception {
    var observed = new CompletableFuture<Boolean>();
    var app = interruptedMultipartApplication(observed);

    try (Closeable appCleanup = app::close;
        var server = TestServer.start(app);
        var socket = new Socket()) {
      socket.connect(
          new InetSocketAddress(InetAddress.getLoopbackAddress(), server.baseUri().getPort()),
          3000);
      var output = socket.getOutputStream();
      output.write(interruptedMultipartPrefix().getBytes(StandardCharsets.US_ASCII));
      output.flush();

      assertTrue(observed.get(3, TimeUnit.SECONDS));
    }
  }

  private Shoostr interruptedMultipartApplication(CompletableFuture<Boolean> observed) {
    return new Shoostr()
        .routes(routes ->
            routes.post(
                "/upload",
                (request, response) -> {
                  Thread.currentThread().interrupt();

                  try {
                    var failure = assertThrows(IOException.class, request::files);
                    assertInstanceOf(InterruptedException.class, failure.getCause());
                    observed.complete(Thread.currentThread().isInterrupted());
                  } catch (Throwable failure) {
                    observed.completeExceptionally(failure);
                  } finally {
                    Thread.interrupted();
                  }

                  response.status(204);
                }));
  }

  private String interruptedMultipartPrefix() {
    var content =
        "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\npartial";

    return "POST /upload HTTP/1.1\r\nHost: localhost\r\n"
        + "Content-Type: multipart/form-data; boundary="
        + BOUNDARY
        + "\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
        + Integer.toHexString(content.length())
        + "\r\n"
        + content
        + "\r\n";
  }

  @Test
  void persistsAnUploadBeyondRequestCompletion() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-request-test");
    var destination = directory.resolve("saved.txt");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(directory);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup17 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  assertEquals(
                      destination, request.file("document").orElseThrow().persistTo(destination));
                  response.text("saved");
                });

        try (var test = TestServer.start(app)) {
          var result = sendFileUpload(test);

          assertEquals(200, result.statusCode());
          assertEquals("saved", result.body());
        }
      }
    }

    try {
      assertEquals("contents", Files.readString(destination));
    } finally {
      Files.deleteIfExists(destination);
      Files.deleteIfExists(directory);
    }
  }

  private HttpResponse<String> sendFileUpload(TestServer test)
      throws IOException, InterruptedException {
    return sendFileUpload(test, fileBody("contents"));
  }

  private HttpResponse<String> sendFileUpload(TestServer test, byte[] body)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"application/octet-stream", "Text/Plain; charset=UTF-8; profile=\"Example\"", ""})
  void preservesTheClientDeclaredFilePartContentType(String contentType) throws Exception {
    var body =
        partBody("Content-Disposition: " + FILE_DISPOSITION + "\r\nContent-Type: " + contentType);

    assertUploadContentType(body, Optional.of(contentType));
  }

  @Test
  void returnsEmptyWhenTheFilePartOmitsContentType() throws Exception {
    assertUploadContentType(fileBody("contents"), Optional.empty());
  }

  private void assertUploadContentType(byte[] body, Optional<String> expected) throws Exception {
    assertUploadHeaders(
        body,
        upload -> {
          var expectedValues = expected.stream().toList();
          var headers = upload.headerMap();

          assertEquals(expected, upload.header("cOnTeNt-TyPe"));
          assertEquals(expectedValues, upload.headers("content-type"));
          assertEquals(expected.isPresent(), headers.containsKey("CONTENT-TYPE"));
          assertEquals(expectedValues, headers.getOrDefault("CONTENT-TYPE", List.of()));
        });
  }

  @Test
  void preservesRepeatedFilePartHeadersWithoutSplittingValues() throws Exception {
    assertUploadHeaders(repeatedFilePartHeadersBody(), this::assertRepeatedFilePartHeaders);
  }

  private byte[] repeatedFilePartHeadersBody() {
    return partBody(
        "Content-Disposition: "
            + FILE_DISPOSITION
            + "\r\n"
            + "Content-Type: text/plain; profile=\"first,second\"\r\n"
            + "content-type: application/octet-stream");
  }

  private void assertRepeatedFilePartHeaders(Upload upload) {
    var values = List.of("text/plain; profile=\"first,second\"", "application/octet-stream");
    var headers = upload.headerMap();

    assertEquals(Optional.of(FILE_DISPOSITION), upload.header("content-disposition"));
    assertEquals(Optional.of(values.getFirst()), upload.header("CONTENT-TYPE"));
    assertEquals(List.of(FILE_DISPOSITION), headers.get("content-disposition"));
    assertEquals(2, headers.size());
    assertSame(headers, upload.headerMap());

    var headerValues = upload.headers("Content-Type");
    var snapshotValues = headers.get("content-type");

    assertEquals(values, headerValues);
    assertEquals(values, snapshotValues);

    assertThrows(UnsupportedOperationException.class, headerValues::clear);
    assertThrows(UnsupportedOperationException.class, snapshotValues::clear);
    assertThrows(UnsupportedOperationException.class, headers::clear);
    assertThrows(NullPointerException.class, () -> upload.header(null));
    assertThrows(NullPointerException.class, () -> upload.headers(null));
  }

  private void assertUploadHeaders(byte[] body, Consumer<Upload> assertions) throws Exception {
    var app = new Shoostr();

    try (Closeable appCleanup = app::close) {
      app.routes()
          .post(
              "/upload",
              (request, response) -> {
                var upload = request.file("document").orElseThrow();

                assertions.accept(upload);

                response.text("uploaded");
              });

      try (var test = TestServer.start(app)) {
        var result = sendFileUpload(test, body);

        assertEquals(200, result.statusCode());
        assertEquals("uploaded", result.body());
      }
    }
  }

  @Test
  void confinesUploadOperationsToTheirHandlerThreadAndLifetime() throws Exception {
    var retained = new AtomicReference<Upload>();
    var foreignDestination = temporaryDirectory.resolve("foreign.txt");
    var completedDestination = temporaryDirectory.resolve("completed.txt");

    try (var owner = Executors.newSingleThreadExecutor()) {
      var app = new Shoostr();

      try (Closeable appCleanup = app::close) {
        app.onRequestHeaders((request, ignoredResponse) ->
            request.attribute("uploadHeaders", request.file("document").orElseThrow().headerMap()));
        app.routes()
            .post(
                "/upload",
                owner,
                (request, response) -> {
                  var upload = request.file("document").orElseThrow();
                  retained.set(upload);

                  assertEquals("document", upload.name());
                  assertEquals(8, upload.size());
                  assertEquals("report.txt", upload.fileName());
                  assertSame(request.attribute("uploadHeaders").orElseThrow(), upload.headerMap());

                  try (var foreign = Executors.newVirtualThreadPerTaskExecutor()) {
                    foreign
                        .submit(() -> assertUploadUnavailable(upload, foreignDestination))
                        .get(3, TimeUnit.SECONDS);
                  }

                  response.text("ready");
                });

        try (var test = TestServer.start(app)) {
          var result = sendFileUpload(test);

          assertEquals(200, result.statusCode());
          assertEquals("ready", result.body());

          owner
              .submit(() -> assertUploadUnavailable(retained.get(), completedDestination))
              .get(3, TimeUnit.SECONDS);
        }
      }
    }
  }

  private void assertUploadUnavailable(Upload upload, Path destination) {
    assertThrows(IllegalStateException.class, upload::name);
    assertThrows(IllegalStateException.class, upload::fileName);
    assertThrows(IllegalStateException.class, () -> upload.header("Content-Type"));
    assertThrows(IllegalStateException.class, () -> upload.headers("Content-Type"));
    assertThrows(IllegalStateException.class, upload::headerMap);
    assertThrows(IllegalStateException.class, upload::size);
    assertThrows(
        IllegalStateException.class,
        () -> {
          try (var content = upload.content()) {
            // Close unexpected content as well so mutation failures cannot leak it.
          }
        });
    assertThrows(IllegalStateException.class, () -> upload.persistTo(destination));
    assertFalse(Files.exists(destination));
  }

  @Test
  void releasesOwnedUploadStreamsAfterServerCleanup() throws Exception {
    var retained = new AtomicReference<Upload>();
    var multipart = new MultipartOptions();
    multipart.setMaxMemoryPartBytes(16_384L);
    var options = new Options();
    options.setMultipart(multipart);
    var app = new Shoostr(options);

    try (Closeable appCleanup = app::close) {
      app.routes()
          .post(
              "/upload",
              (request, response) -> {
                var upload = request.file("document").orElseThrow();
                retained.set(upload);

                try (var content = upload.content()) {
                  assertNotNull(content);
                  assertEquals(1, ownedUploadStreamCount(upload));
                }

                response.text("ready");
              });

      try (var test = TestServer.start(app)) {
        var result = sendFileUpload(test);

        assertEquals(200, result.statusCode());
        assertEquals("ready", result.body());
      }

      assertEquals(0, ownedUploadStreamCount(retained.get()));
    }
  }

  private int ownedUploadStreamCount(Upload upload) throws ReflectiveOperationException {
    var guardField = Upload.class.getDeclaredField("streamsLock");
    guardField.setAccessible(true);
    var guard = (ReentrantLock) Objects.requireNonNull(guardField.get(upload));
    var streamsField = Upload.class.getDeclaredField("streams");
    streamsField.setAccessible(true);
    var streams = (List<?>) Objects.requireNonNull(streamsField.get(upload));

    guard.lock();

    try {
      return streams.size();
    } finally {
      guard.unlock();
    }
  }

  @Test
  void rejectsReadingRetainedUploadContentAfterHandlerCompletion() throws Exception {
    var retained = new AtomicReference<InputStream>();

    {
      var app = new Shoostr();

      try (Closeable appCleanup18 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  retained.set(request.file("document").orElseThrow().content());
                  response.text("ready");
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsReadingRetainedUploadContentAfterHandlerCompletion(test);

          assertEquals(200, result.statusCode());
          assertThrows(IllegalStateException.class, retained.get()::read);
        }
      }
    }
  }

  private HttpResponse<String>
      sendResultForRejectsReadingRetainedUploadContentAfterHandlerCompletion(TestServer test)
          throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsSkippingUploadContentOutsideItsHandlerLifetime() throws Exception {
    var retained = new AtomicReference<InputStream>();

    {
      var app = new Shoostr();

      try (Closeable appCleanup19 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  var content = request.file("document").orElseThrow().content();
                  retained.set(content);

                  try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    executor
                        .submit(
                            () -> assertThrows(IllegalStateException.class, () -> content.skip(2)))
                        .get(3, TimeUnit.SECONDS);
                    executor
                        .submit(() ->
                            assertThrows(IllegalStateException.class, () -> content.skipNBytes(2)))
                        .get(3, TimeUnit.SECONDS);
                  }

                  content.skipNBytes(3);

                  assertEquals("tents", new String(content.readAllBytes(), StandardCharsets.UTF_8));

                  response.text("ready");
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsSkippingUploadContentOutsideItsHandlerLifetime(test);

          assertEquals(200, result.statusCode());
          assertEquals("ready", result.body());

          var closedInput = retained.get();

          assertThrows(IllegalStateException.class, () -> closedInput.skip(1));
          assertThrows(IllegalStateException.class, () -> closedInput.skipNBytes(1));
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsSkippingUploadContentOutsideItsHandlerLifetime(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsMultipartBodiesExceedingTheAggregateLimit() throws Exception {
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(100L);
    multipart.setMaxBytes(100L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(16_384L);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup20 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> response.text(request.formParam("title").orElseThrow()));

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsMultipartBodiesExceedingTheAggregateLimit(test);

          assertEquals(413, result.statusCode());
          assertEquals("Content Too Large", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsMultipartBodiesExceedingTheAggregateLimit(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void acceptsFixedLengthMultipartBodiesWithinTheMultipartAggregateLimit() throws Exception {
    var content = "x".repeat(2_000_000);

    {
      var app = new Shoostr();

      try (Closeable appCleanup21 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) ->
                    response.text(Long.toString(request.file("document").orElseThrow().size())));

        try (var test = TestServer.start(app)) {
          var result =
              sendResultForAcceptsFixedLengthMultipartBodiesWithinTheMultipartAggregateLimit(
                  test, content);

          assertEquals(200, result.statusCode());
          assertEquals("2000000", result.body());
        }
      }
    }
  }

  private HttpResponse<String>
      sendResultForAcceptsFixedLengthMultipartBodiesWithinTheMultipartAggregateLimit(
          TestServer test, String content) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(fileBody(content)),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsChunkedMultipartBodiesExceedingTheAggregateLimit() throws Exception {
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(100L);
    multipart.setMaxBytes(100L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(16_384L);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app =
          new Shoostr(configuredOptions)
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup22 = app::close;
          var client = HttpClient.newHttpClient()) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> response.text(request.formParam("title").orElseThrow()));
        app.start();
        var result =
            sendResultForRejectsChunkedMultipartBodiesExceedingTheAggregateLimit(client, app);

        assertEquals(413, result.statusCode());
        assertEquals("Content Too Large", result.body());
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsChunkedMultipartBodiesExceedingTheAggregateLimit(
      HttpClient client, Shoostr app) throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/upload"))
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body())))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void cleansUpAndRepeatsLimitRejectionsWithoutPublishingPartialParts() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-limit-test");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(100L);
    multipart.setMaxBytes(100L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(directory);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    try {
      var app =
          new Shoostr(configuredOptions)
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup23 = app::close;
          var client = HttpClient.newHttpClient()) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  assertThrows(ContentTooLargeException.class, request::files);
                  assertThrows(ContentTooLargeException.class, request::formParamMap);

                  response.text("rejected");
                });
        app.start();
        var result =
            sendResultForCleansUpAndRepeatsLimitRejectionsWithoutPublishingPartialParts(
                client, app);

        assertEquals(200, result.statusCode());
        assertEquals("rejected", result.body());

        awaitFile(directory, false);
      }
    } finally {
      Files.deleteIfExists(directory);
    }
  }

  private HttpResponse<String>
      sendResultForCleansUpAndRepeatsLimitRejectionsWithoutPublishingPartialParts(
          HttpClient client, Shoostr app) throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/upload"))
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .POST(
                HttpRequest.BodyPublishers.ofInputStream(
                    () -> new ByteArrayInputStream(fileBody("x".repeat(200)))))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void cleansUpTemporaryPartsCreatedBeforeChunkedLimitRejection() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-chunked-limit-test");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(directory);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    try {
      var app =
          new Shoostr(configuredOptions)
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup24 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  assertThrows(ContentTooLargeException.class, request::files);
                  assertThrows(ContentTooLargeException.class, request::formParamMap);

                  response.text("rejected");
                });
        app.start();

        try (var socket = new Socket(InetAddress.getAllByName("127.0.0.1")[0], app.port())) {
          socket.setSoTimeout(3000);
          var output = socket.getOutputStream();
          output.write(
              ("POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                      + "Connection: close\r\nTransfer-Encoding: chunked\r\n"
                      + "Content-Type: multipart/form-data; boundary="
                      + BOUNDARY
                      + "\r\n\r\n")
                  .getBytes(StandardCharsets.UTF_8));
          writeChunk(
              output,
              ("--"
                      + BOUNDARY
                      + "\r\nContent-Disposition: form-data; name=\"document\";"
                      + " filename=\"report.txt\"\r\n\r\n"
                      + "x".repeat(100))
                  .getBytes(StandardCharsets.UTF_8));
          output.flush();
          awaitFile(directory, true);
          writeChunk(output, "x".repeat(1000).getBytes(StandardCharsets.UTF_8));
          output.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
          output.flush();
          var response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

          assertTrue(response.startsWith("HTTP/1.1 200"));
          assertTrue(response.endsWith("rejected"));

          awaitFile(directory, false);
        }
      }
    } finally {
      Files.deleteIfExists(directory);
    }
  }

  @Test
  void rejectsFilesExceedingThePerFileLimit() throws Exception {
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(3L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(16_384L);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup25 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) ->
                    response.text(request.file("document").orElseThrow().fileName()));

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsFilesExceedingThePerFileLimit(test);

          assertEquals(413, result.statusCode());
          assertEquals("Content Too Large", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsFilesExceedingThePerFileLimit(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(fileBody("contents")),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsMultipartRequestsExceedingThePartLimit() throws Exception {
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(1);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(16_384L);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup26 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> response.text(request.files("document").toString()));

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsMultipartRequestsExceedingThePartLimit(test);

          assertEquals(413, result.statusCode());
          assertEquals("Content Too Large", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsMultipartRequestsExceedingThePartLimit(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(repeatedFilesBody()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsMultipartPartsExceedingTheHeaderLimit() throws Exception {
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(10);
    multipart.setMaxMemoryPartBytes(16_384L);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup27 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) ->
                    response.text(request.file("document").orElseThrow().fileName()));

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsMultipartPartsExceedingTheHeaderLimit(test);

          assertEquals(413, result.statusCode());
          assertEquals("Content Too Large", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsMultipartPartsExceedingTheHeaderLimit(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsMultipartRequestsWithoutBoundary() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup28 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> response.text(request.formParam("title").orElseThrow()));

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsMultipartRequestsWithoutBoundary(test);

          assertEquals(400, result.statusCode());
          assertEquals("Bad Request", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsMultipartRequestsWithoutBoundary(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data")
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "text/plain; charset=ISO-8859-1",
        "application/json",
        "application/json; charset=UTF-8"
      })
  void rejectsUnsupportedMultipartTextFieldRepresentations(String contentType) throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup29 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> response.text(request.formParam("title").orElseThrow()));

        try (var test = TestServer.start(app)) {
          var result = sendMultipartTextField(test, contentType);

          assertEquals(415, result.statusCode());
          assertEquals("Unsupported Media Type", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendMultipartTextField(TestServer test, String contentType)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(textFieldBody(contentType)),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsEveryAccessorAfterMultipartMetadataValidationFails() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup30 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  assertThrows(BadRequestException.class, request::files);
                  assertThrows(BadRequestException.class, request::formParamMap);

                  response.text("rejected");
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForRejectsEveryAccessorAfterMultipartMetadataValidationFails(test);

          assertEquals(200, result.statusCode());
          assertEquals("rejected", result.body());
        }
      }
    }
  }

  private HttpResponse<String>
      sendResultForRejectsEveryAccessorAfterMultipartMetadataValidationFails(TestServer test)
          throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(invalidMetadataBody()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void rejectsEachRequiredMultipartMetadataBranch() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup31 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  assertThrows(BadRequestException.class, request::files);
                  assertThrows(BadRequestException.class, request::formParamMap);

                  response.text("rejected");
                });

        try (var test = TestServer.start(app)) {

          for (var body :
              List.of(
                  wrongDispositionBody(),
                  missingDispositionBody(),
                  missingNameBody(),
                  emptyNameBody())) {
            var result = sendResultForRejectsEachRequiredMultipartMetadataBranch(test, body);

            assertEquals(200, result.statusCode());
            assertEquals("rejected", result.body());
          }
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRejectsEachRequiredMultipartMetadataBranch(
      TestServer test, byte[] body) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void deletesTemporaryUploadsAfterMalformedMultipartInput() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-cleanup-test");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(directory);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup32 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) ->
                    response.text(request.file("document").orElseThrow().fileName()));

        try (var test = TestServer.start(app)) {
          var result = sendResultForDeletesTemporaryUploadsAfterMalformedMultipartInput(test);

          assertEquals(400, result.statusCode());
          assertEquals("Bad Request", result.body());

          awaitFile(directory, false);
        }
      }
    }

    try {
      awaitFile(directory, false);
    } finally {
      Files.deleteIfExists(directory);
    }
  }

  private HttpResponse<String> sendResultForDeletesTemporaryUploadsAfterMalformedMultipartInput(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(malformedBody()),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("bodiesThatFailParsing")
  void answersTheNextRequestOnTheConnectionAfterParsingFails(
      String failure, int expectedStatus, byte[] rejectedBody) throws Exception {
    try (var server = TestServer.start(limitedUploadApplication(false));
        var socket = new Socket()) {
      var port = server.baseUri().getPort();
      socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 3000);
      socket.setSoTimeout(3000);
      var input = HttpTester.from(socket.getInputStream());

      socket.getOutputStream().write(persistentUpload(rejectedBody));
      var rejected = HttpTester.parseResponse(input);

      assertNotNull(rejected);
      assertEquals(expectedStatus, rejected.getStatus());
      assertNull(rejected.get("Connection"));

      socket.getOutputStream().write(persistentUpload(fileBody("next")));
      var next = HttpTester.parseResponse(input);

      assertNotNull(next, "The connection closed without notice");
      assertEquals(200, next.getStatus());
      assertEquals("report.txt", next.getContent());

      awaitFile(temporaryDirectory, false);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("bodiesThatFailParsing")
  void answersTheNextHttp2RequestAfterParsingFails(
      String failure, int expectedStatus, byte[] rejectedBody) throws Exception {
    var request = RawHttp2Client.request("POST", "/upload");
    var fields = List.of(Map.entry("content-type", "multipart/form-data; boundary=" + BOUNDARY));

    try (var server = TestServer.start(limitedUploadApplication(true));
        var client = new RawHttp2Client(server.baseUri().getPort())) {
      assertEquals(expectedStatus, client.exchange(request, fields, rejectedBody).status());

      var next = client.exchange(request, fields, fileBody("next"));

      assertEquals(200, next.status());
      assertEquals("report.txt", next.body());
      assertEquals(List.of(), client.terminations());

      awaitFile(temporaryDirectory, false);
    }
  }

  private static Stream<Arguments> bodiesThatFailParsing() {
    var storedPart =
        "--" + BOUNDARY + "\r\nContent-Disposition: " + FILE_DISPOSITION + "\r\n\r\nkept";
    var nextPart = "\r\n--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"title\"";
    var end = "\r\n--" + BOUNDARY + "--\r\n";

    return Stream.of(
        failedParsing("part size", 413, storedPart + "x".repeat(100) + end),
        failedParsing("part count", 413, storedPart + (nextPart + "\r\n\r\n").repeat(2) + end),
        failedParsing(
            "part headers",
            413,
            storedPart + nextPart + "\r\nX: " + "x".repeat(200) + "\r\n\r\n" + end),
        failedParsing("missing closing boundary", 400, storedPart + nextPart + "\r\n\r\npartial"));
  }

  private static Arguments failedParsing(String failure, int expectedStatus, String body) {
    return Arguments.of(failure, expectedStatus, body.getBytes(StandardCharsets.US_ASCII));
  }

  private Shoostr limitedUploadApplication(boolean http2) {
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(100L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(2);
    multipart.setMaxPartHeadersBytes(200);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(temporaryDirectory);

    var options = new Options();
    options.setMultipart(multipart);
    options.setHttp2(http2);

    return new Shoostr(options)
        .routes(routes ->
            routes.post(
                "/upload",
                (request, response) ->
                    response.text(request.file("document").orElseThrow().fileName())));
  }

  private static byte[] persistentUpload(byte[] body) {
    var request = new ByteArrayOutputStream();
    request.writeBytes(persistentUploadHeaders(body.length).getBytes(StandardCharsets.US_ASCII));
    request.writeBytes(body);

    return request.toByteArray();
  }

  private static String persistentUploadHeaders(int contentLength) {
    return
        """
        POST /upload HTTP/1.1\r
        Host: localhost\r
        Content-Type: multipart/form-data; boundary=%s\r
        Content-Length: %d\r
        \r
        """
        .formatted(BOUNDARY, contentLength);
  }

  @Test
  void deletesTemporaryUploadsAfterHandlerFailure() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-cleanup-test");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(directory);
    var firstByte = new AtomicInteger(-1);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup33 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, ignoredResponse) -> {
                  var content = request.file("document").orElseThrow().content();
                  firstByte.set(content.read());
                  throw new IllegalStateException("expected failure");
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForDeletesTemporaryUploadsAfterHandlerFailure(test);

          assertEquals(500, result.statusCode());
          assertEquals("Internal Server Error", result.body());
          assertEquals('c', firstByte.get());

          awaitFile(directory, false);
        }
      }
    }

    try {
      awaitFile(directory, false);
    } finally {
      Files.deleteIfExists(directory);
    }
  }

  private HttpResponse<String> sendResultForDeletesTemporaryUploadsAfterHandlerFailure(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void deletesTemporaryUploadsAfterSuccessfulResponse() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-cleanup-test");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(directory);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup34 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) ->
                    response.text(request.file("document").orElseThrow().fileName()));

        try (var test = TestServer.start(app)) {
          var result = sendResultForDeletesTemporaryUploadsAfterSuccessfulResponse(test);

          assertEquals(200, result.statusCode());
          assertEquals("report.txt", result.body());

          awaitFile(directory, false);
        }
      }
    }

    try {
      awaitFile(directory, false);
    } finally {
      Files.deleteIfExists(directory);
    }
  }

  private HttpResponse<String> sendResultForDeletesTemporaryUploadsAfterSuccessfulResponse(
      TestServer test) throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void reportsTemporaryUploadStorageFailuresThroughConfiguredExceptionHandling(boolean mapped)
      throws Exception {
    var storage = Files.createTempFile(temporaryDirectory, "multipart-storage-test", ".tmp");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(storage);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    try {
      var app = new Shoostr(configuredOptions);

      try (Closeable appCleanup35 = app::close) {
        if (mapped) {
          app.exception(
              IOException.class,
              (failure, request, response) -> response.status(507).text("Storage unavailable"));
        }

        app.routes()
            .post(
                "/upload",
                (request, response) ->
                    response.text(request.file("document").orElseThrow().fileName()));

        try (var test = TestServer.start(app)) {
          var result =
              sendResultForReportsServerErrorsWhenTemporaryUploadStorageCannotBeCreated(test);

          assertEquals(mapped ? 507 : 500, result.statusCode());
          assertEquals(mapped ? "Storage unavailable" : "Internal Server Error", result.body());
        }
      }
    } finally {
      Files.deleteIfExists(storage);
    }
  }

  private HttpResponse<String>
      sendResultForReportsServerErrorsWhenTemporaryUploadStorageCannotBeCreated(TestServer test)
          throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(body()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void deletesTemporaryUploadsAfterClientDisconnect() throws Exception {
    var directory = Files.createTempDirectory(temporaryDirectory, "multipart-cleanup-test");
    var multipart = new MultipartOptions();
    multipart.setMaxFileBytes(1000L);
    multipart.setMaxBytes(1000L);
    multipart.setMaxParts(100);
    multipart.setMaxPartHeadersBytes(8192);
    multipart.setMaxMemoryPartBytes(0L);
    multipart.setTemporaryDirectory(directory);

    var configuredOptions = new Options();
    configuredOptions.setMultipart(multipart);

    try {
      var app =
          new Shoostr(configuredOptions)
              .modifyServer(
                  nativeServer -> ((ServerConnector) nativeServer.getConnectors()[0]).setPort(0));

      try (Closeable appCleanup36 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) ->
                    response.text(request.file("document").orElseThrow().fileName()));
        app.start();

        try (var socket = new Socket(InetAddress.getAllByName("127.0.0.1")[0], app.port())) {
          var prefix =
              "--"
                  + BOUNDARY
                  + "\r\nContent-Disposition: form-data; name=\"document\";"
                  + " filename=\"report.txt\"\r\n\r\ncontents";
          var request =
              "POST /upload HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                  + "Content-Type: multipart/form-data; boundary="
                  + BOUNDARY
                  + "\r\nContent-Length: 1000\r\n\r\n"
                  + prefix;
          socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
          socket.getOutputStream().flush();
          awaitFile(directory, true);
        }

        awaitFile(directory, false);
      }
    } finally {
      Files.deleteIfExists(directory);
    }
  }

  @Test
  void abortingOneSpilledUploadPreservesAnotherUntilItsHandlerCompletes() throws Exception {
    for (var repeat = 0; repeat < 2; repeat++) {
      var directory = Files.createDirectory(temporaryDirectory.resolve("overlap-" + repeat));
      var multipart = new MultipartOptions();
      multipart.setMaxFileBytes(16_384L);
      multipart.setMaxBytes(32_768L);
      multipart.setMaxParts(2);
      multipart.setMaxPartHeadersBytes(8192);
      multipart.setMaxMemoryPartBytes(128L);
      multipart.setTemporaryDirectory(directory);
      var abandonedPublished = new AtomicBoolean();
      var abandonedCompleted = new CompletableFuture<Void>();
      var survivorCompleted = new CompletableFuture<Void>();
      var survivorParsed = new CountDownLatch(1);
      var releaseSurvivor = new CountDownLatch(1);
      var abandonedBody = fileBody("abandoned.txt", "A".repeat(8192));
      var survivorContent = "survivor".repeat(1024).getBytes(StandardCharsets.US_ASCII);
      var survivorBody = fileBody("survivor.txt", "survivor".repeat(1024));
      var closingBoundary = ("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.US_ASCII);

      var configuredOptions = new Options();
      configuredOptions.setMultipart(multipart);

      {
        var app = new Shoostr(configuredOptions);

        try (Closeable appCleanup37 = app::close) {
          app.afterRequest(outcome -> {
            if ("/abandon".equals(outcome.routePattern())) {
              abandonedCompleted.complete(null);
            } else if ("/survive".equals(outcome.routePattern())) {
              survivorCompleted.complete(null);
            }
          });
          app.routes()
              .post(
                  "/abandon",
                  (request, response) -> {
                    request.files();
                    abandonedPublished.set(true);
                    response.text("unexpected publication");
                  });
          app.routes()
              .post(
                  "/survive",
                  (request, response) -> {
                    var upload = request.file("document").orElseThrow();
                    survivorParsed.countDown();

                    assertTrue(releaseSurvivor.await(5, TimeUnit.SECONDS));

                    try (var content = upload.content()) {
                      response
                          .setHeader("X-Upload-Name", upload.fileName())
                          .body("application/octet-stream", content.readAllBytes());
                    }
                  });
          app.routes().get("/healthy", (ignoredRequest, response) -> response.text("healthy"));

          try (var test = TestServer.start(app)) {
            try (var abandoned = new Socket();
                var survivor = new Socket()) {
              try {
                sendMultipartPrefix(
                    abandoned, app.port(), "/abandon", abandonedBody, closingBoundary.length);
                var abandonedSpool = awaitSpoolFiles(directory, 1).getFirst();
                sendMultipartPrefix(
                    survivor, app.port(), "/survive", survivorBody, closingBoundary.length);
                final var survivorSpool =
                    awaitSpoolFiles(directory, 2).stream()
                        .filter(path -> !path.equals(abandonedSpool))
                        .findFirst()
                        .orElseThrow();
                survivor.getOutputStream().write(closingBoundary);
                survivor.getOutputStream().flush();

                assertTrue(survivorParsed.await(3, TimeUnit.SECONDS));

                abandoned.close();
                abandonedCompleted.get(3, TimeUnit.SECONDS);
                await()
                    .atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertFalse(Files.exists(abandonedSpool)));

                assertFalse(abandonedPublished.get());
                assertEquals(List.of(survivorSpool), awaitSpoolFiles(directory, 1));
                assertTrue(Files.exists(survivorSpool));
                assertFalse(survivorCompleted.isDone());

                releaseSurvivor.countDown();
                var response = HttpTester.parseResponse(survivor.getInputStream());

                assertNotNull(response);
                assertEquals(200, response.getStatus());
                assertEquals("survivor.txt", response.get("X-Upload-Name"));
                assertArrayEquals(survivorContent, response.getContentBytes());

                survivorCompleted.get(3, TimeUnit.SECONDS);
                awaitFile(directory, false);
              } finally {
                releaseSurvivor.countDown();
              }
            }

            var healthy =
                test.send(
                    request -> request.path("/healthy").timeout(Duration.ofSeconds(1)),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, healthy.statusCode());
            assertEquals("healthy", healthy.body());
          }
        }
      }
    }
  }

  @Test
  void retainsRepeatedUploadsInArrivalOrder() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup38 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) -> {
                  var uploads = request.files().get("document");

                  assertNotNull(uploads);
                  assertThrows(UnsupportedOperationException.class, uploads::clear);

                  response.text(
                      request.files("document").stream()
                          .map(Upload::fileName)
                          .collect(Collectors.joining(",")));
                });

        try (var test = TestServer.start(app)) {
          var result = sendResultForRetainsRepeatedUploadsInArrivalOrder(test);

          assertEquals(200, result.statusCode());
          assertEquals("first.txt,second.txt", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForRetainsRepeatedUploadsInArrivalOrder(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(repeatedFilesBody()),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void treatsAnEmptyFilenameAsAnUpload() throws Exception {
    {
      var app = new Shoostr();

      try (Closeable appCleanup39 = app::close) {
        app.routes()
            .post(
                "/upload",
                (request, response) ->
                    response.text("<" + request.file("document").orElseThrow().fileName() + ">"));

        try (var test = TestServer.start(app)) {
          var result = sendResultForTreatsAnEmptyFilenameAsAnUpload(test);

          assertEquals(200, result.statusCode());
          assertEquals("<>", result.body());
        }
      }
    }
  }

  private HttpResponse<String> sendResultForTreatsAnEmptyFilenameAsAnUpload(TestServer test)
      throws IOException, InterruptedException {
    return test.send(
        request ->
            request
                .path("/upload")
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .method("POST")
                .body(emptyFilenameBody()),
        HttpResponse.BodyHandlers.ofString());
  }
}
