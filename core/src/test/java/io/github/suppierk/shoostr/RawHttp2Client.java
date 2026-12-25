package io.github.suppierk.shoostr;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.hpack.HpackDecoder;

// Sends field blocks that conforming HTTP/2 clients refuse to encode.
final class RawHttp2Client implements Closeable {
  private static final int DATA = 0;
  private static final int HEADERS = 1;
  private static final int RST_STREAM = 3;
  private static final int SETTINGS = 4;
  private static final int GOAWAY = 7;
  private static final int ENABLE_CONNECT_PROTOCOL = 8;
  private static final int CANCEL = 8;
  private static final int ACK = 1;
  private static final int END_STREAM = 1;
  private static final int END_HEADERS = 4;

  private final Socket socket;
  private final DataInputStream input;
  private final HpackDecoder decoder;
  private final List<String> terminations;
  private final boolean extendedConnectEnabled;
  private int nextStream;

  RawHttp2Client(int port) throws IOException {
    this.socket = new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), port);

    try {
      this.socket.setSoTimeout(3000);
      this.input = new DataInputStream(socket.getInputStream());
      this.decoder = new HpackDecoder(16_384, System::nanoTime);
      this.terminations = new ArrayList<>();
      this.nextStream = 1;
      socket
          .getOutputStream()
          .write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      send(SETTINGS, 0, 0, new byte[0]);
      this.extendedConnectEnabled = receiveServerSettings();
    } catch (IOException | RuntimeException | Error failure) {
      closeAfter(failure);
      throw failure;
    }
  }

  private void closeAfter(Throwable failure) {
    try {
      socket.close();
    } catch (IOException closeFailure) {
      failure.addSuppressed(closeFailure);
    }
  }

  private boolean receiveServerSettings() throws IOException {
    var lengthAndType = input.readInt();
    if ((lengthAndType & 0xff) != SETTINGS) {
      throw new IOException("The server connection preface must start with SETTINGS");
    }

    input.skipNBytes(5);
    var settings = ByteBuffer.wrap(input.readNBytes(lengthAndType >>> 8));
    var enabled = false;
    while (settings.hasRemaining()) {
      var identifier = settings.getShort();
      var value = settings.getInt();
      enabled |= identifier == ENABLE_CONNECT_PROTOCOL && value == 1;
    }

    send(SETTINGS, ACK, 0, new byte[0]);

    return enabled;
  }

  boolean extendedConnectEnabled() {
    return extendedConnectEnabled;
  }

  static List<Map.Entry<String, String>> get(String path) {
    return request("GET", path);
  }

  static List<Map.Entry<String, String>> request(String method, String path) {
    return List.of(
        Map.entry(":method", method),
        Map.entry(":scheme", "http"),
        Map.entry(":authority", "localhost"),
        Map.entry(":path", path));
  }

  static List<Map.Entry<String, String>> connect(String path) {
    return List.of(
        Map.entry(":method", "CONNECT"),
        Map.entry(":protocol", "websocket"),
        Map.entry(":scheme", "http"),
        Map.entry(":authority", "localhost"),
        Map.entry(":path", path));
  }

  Reply exchange(
      List<Map.Entry<String, String>> pseudoFields, List<Map.Entry<String, String>> fields)
      throws Exception {
    return receive(sendRequest(pseudoFields, fields, END_STREAM), END_STREAM);
  }

  Reply exchange(
      List<Map.Entry<String, String>> pseudoFields,
      List<Map.Entry<String, String>> fields,
      byte[] body)
      throws Exception {
    var stream = sendRequest(pseudoFields, fields, 0);
    send(DATA, END_STREAM, stream, body);

    return receive(stream, END_STREAM);
  }

  Reply open(List<Map.Entry<String, String>> pseudoFields, List<Map.Entry<String, String>> fields)
      throws Exception {
    return receive(sendRequest(pseudoFields, fields, 0), END_HEADERS);
  }

  void openWithoutReply(List<Map.Entry<String, String>> pseudoFields) throws IOException {
    sendRequest(pseudoFields, List.of(), 0);
  }

  void cancelLatestStream() throws IOException {
    var cancel = ByteBuffer.allocate(4).putInt(CANCEL).array();
    send(RST_STREAM, 0, nextStream - 2, cancel);
  }

  private int sendRequest(
      List<Map.Entry<String, String>> pseudoFields,
      List<Map.Entry<String, String>> fields,
      int endStream)
      throws IOException {
    var block = new ByteArrayOutputStream();
    pseudoFields.forEach(field -> encode(block, field));
    fields.forEach(field -> encode(block, field));
    var stream = nextStream;
    nextStream += 2;
    send(HEADERS, END_HEADERS | endStream, stream, block.toByteArray());

    return stream;
  }

  private static void encode(ByteArrayOutputStream block, Map.Entry<String, String> field) {
    var literalWithoutIndexing = 0;
    block.write(literalWithoutIndexing);
    encode(block, field.getKey());
    encode(block, field.getValue());
  }

  private static void encode(ByteArrayOutputStream block, String text) {
    var bytes = text.getBytes(StandardCharsets.ISO_8859_1);
    if (bytes.length > 126) {
      throw new IllegalArgumentException("Test fields use one-byte HPACK lengths");
    }

    block.write(bytes.length);
    block.writeBytes(bytes);
  }

  private void send(int type, int flags, int stream, byte[] payload) throws IOException {
    var frame = ByteBuffer.allocate(9 + payload.length);
    frame.putInt(payload.length << 8 | type).put((byte) flags).putInt(stream).put(payload);
    socket.getOutputStream().write(frame.array());
  }

  private Reply receive(int stream, int terminalFlag) throws Exception {
    MetaData.Response response = null;
    var body = new ByteArrayOutputStream();
    while (true) {
      var lengthAndType = input.readInt();
      final var flags = input.readUnsignedByte();
      var target = input.readInt();
      var payload = input.readNBytes(lengthAndType >>> 8);
      var type = lengthAndType & 0xff;
      if (type == RST_STREAM || type == GOAWAY) {
        var error = ByteBuffer.wrap(payload).getInt(type == GOAWAY ? 4 : 0);
        terminations.add((type == GOAWAY ? "GOAWAY " : "RST_STREAM " + target + " ") + error);
      }

      if (target != stream) {
        continue;
      }

      switch (type) {
        case HEADERS -> response = (MetaData.Response) decoder.decode(ByteBuffer.wrap(payload));
        case DATA -> body.writeBytes(payload);
        case RST_STREAM ->
            throw new IOException("Stream reset " + ByteBuffer.wrap(payload).getInt());
        default -> {
          continue;
        }
      }

      if ((flags & terminalFlag) != 0 && response != null) {
        return new Reply(
            response.getStatus(),
            response.getHttpFields(),
            body.toString(StandardCharsets.ISO_8859_1));
      }
    }
  }

  List<String> terminations() {
    return List.copyOf(terminations);
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }

  record Reply(int status, HttpFields fields, String body) {}
}
