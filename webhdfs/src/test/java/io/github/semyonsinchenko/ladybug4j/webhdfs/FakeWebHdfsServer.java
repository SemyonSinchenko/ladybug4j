package io.github.semyonsinchenko.ladybug4j.webhdfs;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A WebHDFS name node and data node on loopback for tests: {@code GETFILESTATUS} of files and
 * directories, and {@code OPEN}, which the name node redirects ({@code 307}) to the data node path
 * {@code /datanode}, as HDFS does; {@link #failNext} answers the next requests with {@code 503}.
 * Records the last {@code user.name} and {@code delegation} parameters.
 */
final class FakeWebHdfsServer implements AutoCloseable {

  private final HttpServer server;
  private final Map<String, byte[]> files = new ConcurrentHashMap<>();
  private final AtomicInteger failures = new AtomicInteger();
  final AtomicInteger opens = new AtomicInteger();
  final AtomicInteger redirects = new AtomicInteger();
  volatile String lastUser;
  volatile String lastDelegation;

  FakeWebHdfsServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/webhdfs/v1", this::nameNode);
    server.createContext("/datanode", this::dataNode);
    server.start();
  }

  String authority() {
    return "127.0.0.1:" + server.getAddress().getPort();
  }

  void put(String path, byte[] bytes) {
    files.put(path, bytes);
  }

  void failNext(int count) {
    failures.set(count);
  }

  private void nameNode(HttpExchange exchange) throws IOException {
    try (exchange) {
      Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
      lastUser = query.get("user.name");
      lastDelegation = query.get("delegation");
      if (failures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        reply(exchange, 503, "{\"RemoteException\":{\"exception\":\"RetriableException\"}}");
        return;
      }
      String path = exchange.getRequestURI().getRawPath().substring("/webhdfs/v1".length());
      byte[] bytes = files.get(path);
      boolean directory =
          bytes == null && files.keySet().stream().anyMatch(name -> name.startsWith(path + "/"));
      if (bytes == null && !directory) {
        reply(
            exchange,
            404,
            "{\"RemoteException\":{\"exception\":\"FileNotFoundException\",\"message\":\"File"
                + " does not exist\"}}");
        return;
      }
      switch (query.get("op")) {
        case "GETFILESTATUS" ->
            reply(
                exchange,
                200,
                "{\"FileStatus\":{\"accessTime\":0,\"blockSize\":134217728,\"fileId\":"
                    + (16_386 + path.hashCode() % 1000)
                    + ",\"length\":"
                    + (directory ? 0 : bytes.length)
                    + ",\"modificationTime\":1000,\"owner\":\"hdfs\",\"pathSuffix\":\"\","
                    + "\"permission\":\"644\",\"replication\":1,\"type\":\""
                    + (directory ? "DIRECTORY" : "FILE")
                    + "\"}}");
        case "OPEN" -> {
          redirects.incrementAndGet();
          exchange
              .getResponseHeaders()
              .set(
                  "Location",
                  "http://"
                      + authority()
                      + "/datanode"
                      + path
                      + "?"
                      + exchange.getRequestURI().getRawQuery());
          exchange.sendResponseHeaders(307, -1);
        }
        default -> reply(exchange, 400, "{}");
      }
    }
  }

  private void dataNode(HttpExchange exchange) throws IOException {
    try (exchange) {
      opens.incrementAndGet();
      String path = exchange.getRequestURI().getRawPath().substring("/datanode".length());
      Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
      byte[] bytes = files.get(path);
      int offset = Integer.parseInt(query.get("offset"));
      int length = Math.min(Integer.parseInt(query.get("length")), bytes.length - offset);
      exchange.sendResponseHeaders(200, length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(bytes, offset, length);
      }
    }
  }

  private static Map<String, String> query(String raw) {
    Map<String, String> values = new HashMap<>();
    for (String pair : raw.split("&")) {
      int equals = pair.indexOf('=');
      values.put(
          pair.substring(0, equals),
          java.net.URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
    }
    return values;
  }

  private static void reply(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
