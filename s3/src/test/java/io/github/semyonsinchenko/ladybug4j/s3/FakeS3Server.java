package io.github.semyonsinchenko.ladybug4j.s3;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A path-style S3 endpoint on loopback for tests: {@code HEAD} and ranged {@code GET} of objects
 * put by bucket and key, {@code If-Match} on a per-object entity tag that {@link #replace} changes,
 * and a SigV4 check that recomputes each request's signature from the headers it received. {@link
 * #failNext} answers the next requests with {@code 503}.
 */
final class FakeS3Server implements AutoCloseable {

  static final S3Credentials CREDENTIALS =
      new S3Credentials("AKIDTEST", "secret/test+key", "session-token");
  static final String REGION = "eu-test-1";

  private record StoredObject(byte[] bytes, String etag) {}

  private final HttpServer server;
  private final Map<String, StoredObject> objects = new ConcurrentHashMap<>();
  private final AtomicInteger failures = new AtomicInteger();
  final AtomicInteger requests = new AtomicInteger();
  final AtomicInteger gets = new AtomicInteger();
  final AtomicInteger badSignatures = new AtomicInteger();

  FakeS3Server() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::handle);
    server.start();
  }

  URI endpoint() {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
  }

  S3Config config() {
    return new S3Config(
        endpoint(), REGION, true, CREDENTIALS, java.time.Duration.ofSeconds(5), 3, 4);
  }

  void put(String bucket, String key, byte[] bytes) {
    objects.put("/" + bucket + "/" + key, new StoredObject(bytes, "\"v1\""));
  }

  /** Same bytes under a new entity tag, as a replaced object. */
  void replace(String bucket, String key) {
    objects.computeIfPresent(
        "/" + bucket + "/" + key,
        (path, stored) -> new StoredObject(stored.bytes(), "\"v" + System.nanoTime() + "\""));
  }

  void failNext(int count) {
    failures.set(count);
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      requests.incrementAndGet();
      if (!signatureMatches(exchange)) {
        badSignatures.incrementAndGet();
        reply(exchange, 403, "<Error><Code>SignatureDoesNotMatch</Code></Error>");
        return;
      }
      if (failures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        reply(exchange, 503, "<Error><Code>SlowDown</Code></Error>");
        return;
      }
      StoredObject stored = objects.get(exchange.getRequestURI().getRawPath());
      if (stored == null) {
        reply(exchange, 404, "<Error><Code>NoSuchKey</Code></Error>");
        return;
      }
      String ifMatch = exchange.getRequestHeaders().getFirst("If-Match");
      if (ifMatch != null && !ifMatch.equals(stored.etag())) {
        reply(exchange, 412, "<Error><Code>PreconditionFailed</Code></Error>");
        return;
      }
      exchange.getResponseHeaders().set("ETag", stored.etag());
      exchange
          .getResponseHeaders()
          .set(
              "Last-Modified",
              DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.EPOCH.atZone(ZoneOffset.UTC)));
      if (exchange.getRequestMethod().equals("HEAD")) {
        exchange.getResponseHeaders().set("Content-Length", Long.toString(stored.bytes().length));
        exchange.sendResponseHeaders(200, -1);
        return;
      }
      gets.incrementAndGet();
      String range = exchange.getRequestHeaders().getFirst("Range");
      String[] bounds = range.substring("bytes=".length()).split("-");
      int first = Integer.parseInt(bounds[0]);
      int last = Math.min(Integer.parseInt(bounds[1]), stored.bytes().length - 1);
      exchange
          .getResponseHeaders()
          .set("Content-Range", "bytes " + first + "-" + last + "/" + stored.bytes().length);
      exchange.sendResponseHeaders(206, last - first + 1);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(stored.bytes(), first, last - first + 1);
      }
    }
  }

  private static boolean signatureMatches(HttpExchange exchange) {
    String authorization = exchange.getRequestHeaders().getFirst("Authorization");
    String amzDate = exchange.getRequestHeaders().getFirst("X-Amz-Date");
    if (authorization == null || amzDate == null) {
      return false;
    }
    TreeMap<String, String> signed = new TreeMap<>();
    for (String name : new String[] {"range", "if-match"}) {
      String value = exchange.getRequestHeaders().getFirst(name);
      if (value != null) {
        signed.put(name, value);
      }
    }
    URI uri =
        URI.create(
            "http://"
                + exchange.getRequestHeaders().getFirst("Host")
                + exchange.getRequestURI().getRawPath());
    Instant at =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC)
            .parse(amzDate, Instant::from);
    String expected =
        SigV4.sign(exchange.getRequestMethod(), uri, signed, at, REGION, CREDENTIALS)
            .get("authorization");
    return expected.equals(authorization)
        && CREDENTIALS
            .sessionToken()
            .equals(exchange.getRequestHeaders().getFirst("X-Amz-Security-Token"));
  }

  private static void reply(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    if (exchange.getRequestMethod().equals("HEAD")) {
      exchange.sendResponseHeaders(status, -1);
      return;
    }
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
