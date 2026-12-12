package io.github.suppierk.shoostr;

import static java.nio.charset.StandardCharsets.US_ASCII;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpTester;

/** Deterministic HTTP inputs and independent wire expectations for the paired benchmarks. */
final class ReferenceExchange {
  static final String TEXT = "text/plain;charset=utf-8";
  static final String JSON = "application/json";
  static final String BINARY = "application/octet-stream";
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private final byte[] request;
  private final String type;
  private final byte[] expected;

  /**
   * Prepares a request outside measurement.
   *
   * @param path target path
   * @param type media type
   * @param input POST payload or empty for GET
   * @param expected expected response bytes
   */
  private ReferenceExchange(String path, String type, byte[] input, byte[] expected) {
    this.type = type;
    this.expected = expected;
    String method = input.length == 0 ? "GET" : "POST";
    String headers = method + " " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n";
    if (input.length != 0) {
      headers += "Content-Type: " + type + "\r\nContent-Length: " + input.length + "\r\n";
    }

    byte[] prefix = (headers + "\r\n").getBytes(US_ASCII);
    this.request = ByteBuffer.allocate(prefix.length + input.length).put(prefix).put(input).array();
  }

  /**
   * Builds the replay corpus for one workload.
   *
   * @param workload case name
   * @param seed reproducible input seed
   * @return examples in replay order
   * @throws IllegalArgumentException if the case is unknown
   */
  static ReferenceExchange[] corpus(String workload, long seed) {
    Random random = new Random(seed);
    return switch (workload) {
      case "plain" ->
          new ReferenceExchange[] {
            new ReferenceExchange(
                "/plaintext", TEXT, new byte[0], "Hello, World!".getBytes(US_ASCII))
          };
      case "smallFile", "largeFile" -> {
        boolean small = "smallFile".equals(workload);
        String path = small ? "/static/small.bin" : "/static/large.bin";
        yield new ReferenceExchange[] {
          new ReferenceExchange(path, BINARY, new byte[0], binary(random, small ? 1024 : 131072))
        };
      }
      case "smallEcho", "largeEcho", "receipt" -> dynamic(workload, random);
      default -> throw new IllegalArgumentException(workload);
    };
  }

  /**
   * Prepares two warmup and four measurement examples.
   *
   * @param workload echo or receipt case
   * @param random seeded input source
   * @return six distinct examples
   */
  private static ReferenceExchange[] dynamic(String workload, Random random) {
    var examples = new ReferenceExchange[6];
    for (int i = 0; i < examples.length; i++) {
      if ("receipt".equals(workload)) {
        int[] values = random.ints(8, 0, 999).toArray();
        // Distinct sums modulo eight make a stale receipt detectable.
        values[0] = 8 * random.nextInt(125);
        int sum = Arrays.stream(values).sum();
        int change = Math.floorMod(i - sum, 8);
        values[0] += change;
        String answer = "{\"count\":8,\"sum\":" + (sum + change) + "}";
        examples[i] =
            new ReferenceExchange(
                "/receipt",
                JSON,
                Arrays.toString(values).getBytes(US_ASCII),
                answer.getBytes(US_ASCII));
      } else {
        byte[] body = binary(random, "smallEcho".equals(workload) ? 1024 : 20480);
        body[2] = (byte) i;
        examples[i] = new ReferenceExchange("/echo", BINARY, body, body);
      }
    }
    return examples;
  }

  /**
   * Includes zero and high-bit bytes in every binary fixture.
   *
   * @param random seeded input source
   * @param length payload size in bytes
   * @return generated payload
   */
  private static byte[] binary(Random random, int length) {
    byte[] data = new byte[length];
    random.nextBytes(data);
    data[0] = 0;
    data[1] = (byte) 255;
    return data;
  }

  /**
   * Computes the same receipt for both servers.
   *
   * @param body JSON array of integers
   * @return encoded count and sum
   * @throws IOException if JSON processing fails
   */
  static byte[] receipt(byte[] body) throws IOException {
    int[] values = MAPPER.readValue(body, int[].class);
    var result = MAPPER.createObjectNode();
    result.put("count", values.length);
    result.put("sum", Arrays.stream(values).sum());
    return MAPPER.writeValueAsBytes(result);
  }

  /**
   * Creates a fresh cursor over the prepared input.
   *
   * @return request buffer
   */
  ByteBuffer request() {
    return ByteBuffer.wrap(request);
  }

  /**
   * Copies the static fixture for the temporary root.
   *
   * @return file contents
   */
  byte[] fileBytes() {
    return expected.clone();
  }

  /**
   * Exports the request without the JMH connection-close header and its exact expected body.
   *
   * @param directory caller-owned output directory
   * @param index corpus position
   * @throws IOException if a fixture cannot be written
   */
  void export(Path directory, int index) throws IOException {
    var parsed = HttpTester.parseRequest(request());
    String metadata = parsed.getMethod() + " " + parsed.getURI() + " " + type;
    Files.writeString(directory.resolve(index + ".meta"), metadata);
    byte[] body = parsed.getContentBytes();
    Files.write(directory.resolve(index + ".in"), body == null ? new byte[0] : body);
    Files.write(directory.resolve(index + ".out"), expected);
  }

  /**
   * Checks a complete response before timing.
   *
   * @param wire serialized response
   * @throws IllegalStateException if framing, status, type or body differs
   */
  void verify(ByteBuffer wire) {
    var response = HttpTester.parseResponse(wire);
    if (response == null
        || !response.isComplete()
        || response.getStatus() != 200
        || !type.equalsIgnoreCase(response.get(HttpHeader.CONTENT_TYPE))
        || !Integer.toString(expected.length).equals(response.get(HttpHeader.CONTENT_LENGTH))
        || response.contains(HttpHeader.TRANSFER_ENCODING)
        || !Arrays.equals(expected, response.getContentBytes())) {
      throw new IllegalStateException("Invalid reference response: " + response);
    }
  }
}
