package io.github.suppierk.shoostr.example.bodies;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import io.github.suppierk.shoostr.testing.TestServer;
import org.eclipse.jetty.http.HttpTester;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

class MultipartExampleTest {
    @TempDir
    Path directory;

    private static HttpResponse<String> send(TestServer test, byte[] body) throws Exception {
        return test.send(request -> request
            .path("/documents")
            .method("POST")
            .header("Content-Type", "multipart/form-data; boundary=example")
            .body(body),
            HttpResponse.BodyHandlers.ofString());
    }

    private static int statusAfterCompleteRequest(TestServer test, byte[] body) throws IOException {
        var address = test.baseUri();
        var request = completeRequest(address.getAuthority(), body);

        // The declared length alone can exceed the aggregate limit,
        // so send the whole body before the early rejection closes the connection.
        try (var socket = new Socket(address.getHost(), address.getPort())) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(request);

            var response = HttpTester.parseResponse(HttpTester.from(socket.getInputStream()));

            assertNotNull(response);
            return response.getStatus();
        }
    }

    private static byte[] completeRequest(String authority, byte[] body) {
        var request = new ByteArrayOutputStream();
        request.writeBytes(String.join("\r\n",
            "POST /documents HTTP/1.1",
            "Host: " + authority,
            "Connection: close",
            "Content-Type: multipart/form-data; boundary=example",
            "Content-Length: " + body.length,
            "",
            ""
        ).getBytes(StandardCharsets.US_ASCII));
        request.writeBytes(body);

        return request.toByteArray();
    }

    private static byte[] multipart(byte[]... parts) {
        var body = new ByteArrayOutputStream();
        for (var part : parts) {
            body.writeBytes(part);
        }
        body.writeBytes("--example--\r\n".getBytes(StandardCharsets.US_ASCII));

        return body.toByteArray();
    }

    private static byte[] part(String name, String filename, byte[] content) {
        var body = new ByteArrayOutputStream();
        var disposition =
            "--example\r\nContent-Disposition: form-data; name=\"" + name + "\"";
        if (filename != null) {
            disposition += "; filename=\"" + filename + "\"";
        }

        body.writeBytes((disposition + "\r\n\r\n")
            .getBytes(StandardCharsets.UTF_8));
        body.writeBytes(content);
        body.writeBytes("\r\n"
            .getBytes(StandardCharsets.US_ASCII));

        return body.toByteArray();
    }

    @Test
    void readsFieldAndUploadedBytes() throws Exception {
        try (var test = TestServer.start(MultipartExample.application(directory))) {
            var response = sendResponseForReadsFieldAndUploadedBytes(test);

            assertEquals(200, response.statusCode());
            assertEquals(
                "title=Notes\nfirst=notes.txt\nfiles=1\nfields=1\nbytes=3\nhex=616263",
                response.body()
            );
        }
    }

    private HttpResponse<String> sendResponseForReadsFieldAndUploadedBytes(TestServer test) throws Exception {
        return send(test, multipart(
            part("title", null, "Notes".getBytes(StandardCharsets.UTF_8)),
            part("document", "notes.txt", new byte[]{'a', 'b', 'c'})
        ));
    }

    @Test
    void preservesRepeatedFilesBinaryContentAndAnEmptyFilename() throws Exception {
        try (var test = TestServer.start(MultipartExample.application(directory))) {
            var response = sendResponseForPreservesRepeatedFilesBinaryContentAndAnEmptyFilename(test);

            assertEquals(200, response.statusCode());
            assertEquals(
                "title=A+B\nfirst=\nfiles=2\nfields=2\nbytes=4\nhex=00ff7f80",
                response.body()
            );
        }
    }

    private HttpResponse<String> sendResponseForPreservesRepeatedFilesBinaryContentAndAnEmptyFilename(TestServer test) throws Exception {
        return send(test, multipart(
            part("title", null, "A+B".getBytes(StandardCharsets.UTF_8)),
            part("document", "", new byte[]{0, -1}),
            part("document", "other.bin", new byte[]{127, -128}),
            part("attachment", "extra.txt", new byte[0])
        ));
    }

    @ParameterizedTest
    @CsvSource({
        "1024, 200",
        "1025, 413"
    })
    void enforcesThePartLimitForBothFieldsAndFiles(int size, int status) throws Exception {
        try (var test = TestServer.start(MultipartExample.application(directory))) {
            assertEquals(status, send(test,
                multipart(part("document", "data.bin", new byte[size])
            )).statusCode());
            assertEquals(status, send(test,
                multipart(part("title", null, new byte[size])
            )).statusCode());
        }

        awaitEmptyDirectory();
    }

    @ParameterizedTest
    @CsvSource({
        "8, 200",
        "9, 413"
    })
    void countsEveryMultipartPart(int count, int status) throws Exception {
        var parts = new byte[count][];
        for (var index = 0; index < count; index++) {
            parts[index] = part("title", null, new byte[0]);
        }

        try (var test = TestServer.start(MultipartExample.application(directory))) {
            assertEquals(status, send(test, multipart(parts)).statusCode());
        }
    }

    @Test
    void rejectsAggregateOverflowEvenWhenEveryPartFits() throws Exception {
        var parts = new byte[8][];
        for (var index = 0; index < parts.length; index++) {
            parts[index] = part("document", "data.bin", new byte[1024]);
        }

        try (var test = TestServer.start(MultipartExample.application(directory))) {
            assertEquals(413, statusAfterCompleteRequest(test, multipart(parts)));
        }

        awaitEmptyDirectory();
    }

    @Test
    void rejectsOversizedHeadersWithTinyContent() throws Exception {
        try (var test = TestServer.start(MultipartExample.application(directory))) {
            assertEquals(413, send(test,
                multipart(part("document", "x".repeat(1100), new byte[1]))
            ).statusCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Content-Disposition: form-data", "Content-Disposition: attachment; name=\"title\""})
    void rejectsMalformedPartMetadata(String disposition) throws Exception {
        var body = ("--example\r\n" + disposition + "\r\n\r\ntext\r\n--example--\r\n")
                .getBytes(StandardCharsets.UTF_8);

        try (var test = TestServer.start(MultipartExample.application(directory))) {
            assertEquals(400, send(test, body).statusCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "application/json",
        "text/plain; charset=ISO-8859-1"
    })
    void rejectsUnsupportedTextFieldRepresentations(String contentType) throws Exception {
        var body = ("--example\r\nContent-Disposition: form-data; name=\"title\"\r\nContent-Type: " + contentType + "\r\n\r\ntext\r\n--example--\r\n")
            .getBytes(StandardCharsets.UTF_8);

        try (var test = TestServer.start(MultipartExample.application(directory))) {
            assertEquals(415, send(test, body).statusCode());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "128, 0",
        "129, 1"
    })
    void spillsAboveTheThresholdAndCleansUpAfterTheExchange(int size, int expectedFiles) throws Exception {
        var app = MultipartExample.application(directory);

        try (Closeable appCleanup = app::close) {
            app.routes().post("/storage", (request, response) -> {
                request.files();

                try (var files = Files.list(directory)) {
                    response.text(Long.toString(files.count()));
                }
            });

            try (var test = TestServer.start(app)) {
                var response = sendResponseForSpillsAboveTheThresholdAndCleansUpAfterTheExchange(test, size);

                assertEquals(200, response.statusCode());
                assertEquals(Integer.toString(expectedFiles), response.body());

                awaitEmptyDirectory();
            }
        }
    }

    private HttpResponse<String> sendResponseForSpillsAboveTheThresholdAndCleansUpAfterTheExchange(
        TestServer test,
        int size
    ) throws IOException, InterruptedException {
        return test.send(request -> request
            .path("/storage")
            .method("POST")
            .header("Content-Type", "multipart/form-data; boundary=example")
            .body(multipart(part("document", "data.bin", new byte[size]))),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void rejectsBufferedAndStreamingAccessAfterMultipartParsing() throws Exception {
        var app = MultipartExample.application(directory);

        try (Closeable appCleanup = app::close) {
            app.routes().post("/modes", (request, response) -> {
                request.files();

                assertThrows(IllegalStateException.class, request::bodyBytes);
                assertThrows(IllegalStateException.class, request::input);

                response.text("checked");
            });

            try (var test = TestServer.start(app)) {
                var response = sendResponseForRejectsBufferedAndStreamingAccessAfterMultipartParsing(test);

                assertEquals(200, response.statusCode());
                assertEquals("checked", response.body());
            }
        }
    }

    private HttpResponse<String> sendResponseForRejectsBufferedAndStreamingAccessAfterMultipartParsing(
        TestServer test
    ) throws IOException, InterruptedException {
        return test.send(request -> request
            .path("/modes")
            .method("POST")
            .header("Content-Type", "multipart/form-data; boundary=example")
            .body(multipart(part("document", "a.txt", new byte[0]))),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void rejectsFileAsTheStorageDirectoryBeforeStartup() throws Exception {
        var file = Files.createFile(directory.resolve("not-a-directory"));

        assertThrows(IOException.class, () -> MultipartExample.application(file));
        assertThrows(NullPointerException.class, () -> MultipartExample.application(null));
    }

    private void awaitEmptyDirectory() {
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            try (var files = Files.list(directory)) {
                assertEquals(0, files.count());
            }
        });
    }
}
