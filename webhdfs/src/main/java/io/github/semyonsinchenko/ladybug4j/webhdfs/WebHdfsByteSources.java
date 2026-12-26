package io.github.semyonsinchenko.ladybug4j.webhdfs;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code webhdfs} byte source: serves {@code webhdfs://host:port/path} (HTTP) or {@code
 * swebhdfs://host:port/path} (HTTPS) through the WebHDFS REST API of an HDFS name node, or of an
 * Apache Ozone HttpFS gateway, which speaks the same API ({@code /volume/bucket/key} paths).
 * Versions come from {@code GETFILESTATUS} (file ID, length, modification time); reads are {@code
 * OPEN} with an offset and length, following the name node's redirect to a data node. Requests use
 * simple authentication ({@code user.name}) or a delegation token, are bounded by the configured
 * timeout, retried on connection failures and server errors with a bounded back-off, and limited in
 * number per provider.
 *
 * <p>WebHDFS has no conditional read: a file replaced while a database reads it is caught by the
 * database's own version check at each query, not by the read itself.
 */
public final class WebHdfsByteSources implements ByteSourceProvider {

  /** The scheme of plain-HTTP WebHDFS. */
  public static final String SCHEME = "webhdfs";

  /** The scheme of WebHDFS over HTTPS. */
  public static final String SECURE_SCHEME = "swebhdfs";

  /** Response bytes kept for a status or an error; a longer body fails or is cut. */
  private static final int JSON_BODY_BYTES = 64 * 1024;

  private static final long MAX_BACKOFF_MILLIS = 2000;
  private static final Pattern EXCEPTION =
      Pattern.compile("\"exception\"\\s*:\\s*\"([^\"]{1,128})\"");

  private final String scheme;
  private final WebHdfsConfig config;
  private final HttpClient client;
  private final Semaphore requestSlots;

  private WebHdfsByteSources(String scheme, WebHdfsConfig config) {
    this.scheme = scheme;
    this.config = config;
    this.client =
        HttpClient.newBuilder()
            .connectTimeout(config.requestTimeout())
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    this.requestSlots = new Semaphore(config.maxConcurrentRequests(), true);
  }

  /** The {@code webhdfs://} provider (plain HTTP). */
  public static WebHdfsByteSources webhdfs(WebHdfsConfig config) {
    return new WebHdfsByteSources(SCHEME, config);
  }

  /** The {@code swebhdfs://} provider (HTTPS). */
  public static WebHdfsByteSources swebhdfs(WebHdfsConfig config) {
    return new WebHdfsByteSources(SECURE_SCHEME, config);
  }

  /** The provider plugin discovery loads: {@code webhdfs://}, configured from the environment. */
  public static WebHdfsByteSources provider() {
    return webhdfs(WebHdfsConfig.fromEnvironment(System.getenv()));
  }

  public WebHdfsConfig config() {
    return config;
  }

  @Override
  public String scheme() {
    return scheme;
  }

  /**
   * The file's ID, length and modification time from {@code GETFILESTATUS}.
   *
   * @throws NoSuchFileException when nothing exists at the location
   * @throws IOException when the location is a directory or the status cannot be read
   */
  @Override
  public SourceVersion version(String location) throws IOException {
    ByteBuffer body = ByteBuffer.allocate(JSON_BODY_BYTES);
    HttpResponse<Long> response = send(uri(location, "GETFILESTATUS", null), body, location);
    if (response.statusCode() == 404) {
      throw new NoSuchFileException(location);
    }
    String json = requireStatus(response, 200, location, body);
    if (!"FILE".equals(field(json, "type"))) {
      throw new IOException(location + " is not a file (type " + field(json, "type") + ")");
    }
    long length = number(json, "length", location);
    long modified = number(json, "modificationTime", location);
    String fileId = field(json, "fileId");
    return new SourceVersion(
        fileId == null ? null : Long.valueOf(fileId),
        length,
        TimeUnit.MILLISECONDS.toNanos(modified));
  }

  @Override
  public boolean exists(String location) throws IOException {
    ByteBuffer body = ByteBuffer.allocate(JSON_BODY_BYTES);
    HttpResponse<Long> response = send(uri(location, "GETFILESTATUS", null), body, location);
    if (response.statusCode() == 404) {
      return false;
    }
    requireStatus(response, 200, location, body);
    return true;
  }

  /**
   * Opens the file at {@code location}, pinning the length {@code GETFILESTATUS} reports.
   *
   * @throws NoSuchFileException when nothing exists at the location
   */
  @Override
  public ByteSource open(String location) throws IOException {
    SourceVersion version = version(location);
    uri(location, "OPEN", null);
    return new WebHdfsFile(this, location, version.sizeBytes());
  }

  /**
   * Reads {@code target.remaining()} bytes at {@code offset}, clipped to {@code size}, with one
   * {@code OPEN}; returns the bytes copied into {@code target} from its position.
   */
  long readRange(String location, long size, ByteBuffer target, long offset) throws IOException {
    if (offset < 0) {
      throw new IOException("negative offset " + offset);
    }
    if (offset >= size || !target.hasRemaining()) {
      return 0;
    }
    long length = Math.min(target.remaining(), size - offset);
    ByteBuffer window = target.duplicate();
    window.limit(window.position() + (int) length);
    ByteBuffer errorBody = ByteBuffer.allocate(JSON_BODY_BYTES);
    HttpResponse<Long> response =
        send(
            uri(location, "OPEN", "&offset=" + offset + "&length=" + length),
            info -> new CopyingSubscriber(info.statusCode() == 200 ? window : errorBody),
            location);
    if (response.statusCode() == 404) {
      throw new NoSuchFileException(location);
    }
    requireStatus(response, 200, location, errorBody);
    if (response.body() != length) {
      throw new IOException(
          "OPEN " + location + " returned " + response.body() + " of " + length + " bytes");
    }
    return length;
  }

  private HttpResponse<Long> send(URI uri, ByteBuffer body, String location) throws IOException {
    return send(uri, info -> new CopyingSubscriber(body.clear()), location);
  }

  /** Sends one {@code GET} with the configured retries, timeout and request-slot bound. */
  private HttpResponse<Long> send(URI uri, HttpResponse.BodyHandler<Long> handler, String location)
      throws IOException {
    IOException failure = null;
    for (int attempt = 1; ; attempt++) {
      acquireSlot(location);
      try {
        HttpRequest request =
            HttpRequest.newBuilder(uri).timeout(config.requestTimeout()).GET().build();
        HttpResponse<Long> response = client.send(request, handler);
        if (!retryable(response.statusCode()) || attempt >= config.maxAttempts()) {
          return response;
        }
        failure = new IOException(location + " returned " + response.statusCode());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException(location + " interrupted");
      } catch (IOException e) {
        failure = e;
      } finally {
        requestSlots.release();
      }
      if (attempt >= config.maxAttempts()) {
        throw new IOException(location + " failed after " + attempt + " attempt(s)", failure);
      }
      try {
        Thread.sleep(Math.min(MAX_BACKOFF_MILLIS, 100L << (attempt - 1)));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException(location + " interrupted");
      }
    }
  }

  private void acquireSlot(String location) throws IOException {
    try {
      if (!requestSlots.tryAcquire(config.requestTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
        throw new IOException(
            location
                + ": no request slot within "
                + config.requestTimeout().toMillis()
                + " ms ("
                + config.maxConcurrentRequests()
                + " in flight)");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException(location + " interrupted");
    }
  }

  private static boolean retryable(int status) {
    return status == 500 || status == 502 || status == 503 || status == 504;
  }

  /** The body as text when the status is {@code expected}; otherwise fails naming the exception. */
  private static String requireStatus(
      HttpResponse<Long> response, int expected, String location, ByteBuffer body)
      throws IOException {
    String text = new String(body.array(), 0, body.position(), StandardCharsets.UTF_8);
    if (response.statusCode() == expected) {
      if (response.body() > body.capacity()) {
        throw new IOException(location + ": response longer than " + body.capacity() + " bytes");
      }
      return text;
    }
    Matcher exception = EXCEPTION.matcher(text);
    throw new IOException(
        location
            + " returned "
            + response.statusCode()
            + (exception.find() ? " (" + exception.group(1) + ")" : ""));
  }

  /**
   * The request URI of {@code operation} on {@code location}: {@code
   * http[s]://host:port/webhdfs/v1/<path>?op=...}, with the configured authentication.
   */
  URI uri(String location, String operation, String extra) throws IOException {
    URI parsed;
    try {
      parsed = new URI(location);
    } catch (URISyntaxException e) {
      throw new IOException("invalid " + scheme + " location: " + location, e);
    }
    if (!scheme.equals(parsed.getScheme())
        || parsed.getHost() == null
        || parsed.getRawUserInfo() != null
        || parsed.getRawQuery() != null
        || parsed.getRawFragment() != null
        || parsed.getPath() == null
        || parsed.getPath().length() < 2
        || parsed.getPath().endsWith("/")) {
      throw new IOException(
          "a " + scheme + " location is " + scheme + "://host:port/path to a file: " + location);
    }
    StringBuilder query = new StringBuilder("?op=").append(operation);
    if (config.delegationToken() != null) {
      query.append("&delegation=").append(encode(config.delegationToken()));
    } else if (config.user() != null) {
      query.append("&user.name=").append(encode(config.user()));
    }
    if (extra != null) {
      query.append(extra);
    }
    String port = parsed.getPort() == -1 ? "" : ":" + parsed.getPort();
    return URI.create(
        (scheme.equals(SECURE_SCHEME) ? "https://" : "http://")
            + parsed.getHost()
            + port
            + "/webhdfs/v1"
            + parsed.getRawPath()
            + query);
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  /** The raw value of a top-level JSON string or number field, or null. */
  private static String field(String json, String name) {
    Matcher matcher =
        Pattern.compile("\"" + name + "\"\\s*:\\s*(\"([^\"]{0,256})\"|(-?[0-9]{1,19}))")
            .matcher(json);
    if (!matcher.find()) {
      return null;
    }
    return matcher.group(2) != null ? matcher.group(2) : matcher.group(3);
  }

  private static long number(String json, String name, String location) throws IOException {
    String value = field(json, name);
    try {
      long parsed = Long.parseLong(value);
      if (parsed < 0) {
        throw new NumberFormatException(value);
      }
      return parsed;
    } catch (NumberFormatException e) {
      throw new IOException(location + ": file status has no valid " + name, e);
    }
  }

  /**
   * Copies a response body into one buffer, from its position up to its limit, and counts every
   * byte received; bytes beyond the limit are discarded, so a count above the room marks a body of
   * the wrong length.
   */
  private static final class CopyingSubscriber implements HttpResponse.BodySubscriber<Long> {

    private final ByteBuffer target;
    private final CompletableFuture<Long> done = new CompletableFuture<>();
    private long received;

    CopyingSubscriber(ByteBuffer target) {
      this.target = target;
    }

    @Override
    public CompletionStage<Long> getBody() {
      return done;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      subscription.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
      for (ByteBuffer item : items) {
        int count = Math.min(item.remaining(), target.remaining());
        target.put(target.position(), item, item.position(), count);
        target.position(target.position() + count);
        received += item.remaining();
      }
    }

    @Override
    public void onError(Throwable throwable) {
      done.completeExceptionally(throwable);
    }

    @Override
    public void onComplete() {
      done.complete(received);
    }
  }
}
