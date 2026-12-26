package io.github.semyonsinchenko.ladybug4j.s3;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The {@code s3} byte source: serves {@code s3://bucket/key} from S3 or an S3-compatible store.
 * Versions and existence come from {@code HEAD}; reads are ranged {@code GET}s with {@code
 * If-Match} on the entity tag seen at open, so an object replaced while a database reads it fails
 * the read instead of mixing two versions. Requests are signed with SigV4 when credentials are
 * configured, bounded by the configured timeout, retried on connection failures, throttling and
 * server errors with a bounded back-off, and limited in number per provider.
 *
 * <p>Register it through the database options, for example {@code
 * DatabaseOptions.defaults().withByteSource(new S3ByteSources(S3Config.aws("eu-west-1",
 * credentials)))}, or let plugin discovery load {@link #provider()}, which reads the standard AWS
 * environment variables.
 *
 * <p>Threading: one provider serves many sources and threads at once; it keeps no per-database
 * state. Response bodies are copied straight into the caller's buffer; the provider never retains
 * it.
 */
public final class S3ByteSources implements ByteSourceProvider {

  /** The URI scheme this provider serves. */
  public static final String SCHEME = "s3";

  /** Error response bytes kept for a diagnostic; the rest of an error body is discarded. */
  private static final int ERROR_BODY_BYTES = 4096;

  private static final long MAX_BACKOFF_MILLIS = 2000;
  private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");
  private static final Pattern ERROR_CODE = Pattern.compile("<Code>([^<]{1,128})</Code>");

  private final S3Config config;
  private final HttpClient client;
  private final Semaphore requestSlots;
  private final Supplier<Instant> clock;

  /** A provider for {@code config}, with its own HTTP client. */
  public S3ByteSources(S3Config config) {
    this(config, Instant::now);
  }

  S3ByteSources(S3Config config, Supplier<Instant> clock) {
    this.config = config;
    this.clock = clock;
    this.client =
        HttpClient.newBuilder()
            .connectTimeout(config.requestTimeout())
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    this.requestSlots = new Semaphore(config.maxConcurrentRequests(), true);
  }

  /**
   * The provider plugin discovery loads: configured from the standard AWS environment variables.
   */
  public static S3ByteSources provider() {
    return new S3ByteSources(S3Config.fromEnvironment(System.getenv()));
  }

  public S3Config config() {
    return config;
  }

  @Override
  public String scheme() {
    return SCHEME;
  }

  /**
   * The object's entity tag, size and last-modified time from {@code HEAD}.
   *
   * @throws NoSuchFileException when the object does not exist
   */
  @Override
  public SourceVersion version(String location) throws IOException {
    HttpResponse<Long> response = head(location);
    if (response.statusCode() == 404) {
      throw new NoSuchFileException(location);
    }
    requireStatus(response, 200, location, null);
    return new SourceVersion(
        response.headers().firstValue("etag").orElse(null),
        response.headers().firstValueAsLong("content-length").orElse(-1),
        lastModifiedNanos(response.headers().firstValue("last-modified").orElse(null)));
  }

  @Override
  public boolean exists(String location) throws IOException {
    HttpResponse<Long> response = head(location);
    if (response.statusCode() == 404) {
      return false;
    }
    requireStatus(response, 200, location, null);
    return true;
  }

  /**
   * Opens the object at {@code location}, pinning the entity tag and size {@code HEAD} reports.
   *
   * @throws NoSuchFileException when the object does not exist
   */
  @Override
  public ByteSource open(String location) throws IOException {
    SourceVersion version = version(location);
    if (version.sizeBytes() < 0) {
      throw new IOException("HEAD " + location + " reported no content length");
    }
    return new S3Object(
        this, location, uri(location), (String) version.identity(), version.sizeBytes());
  }

  /**
   * Reads {@code target.remaining()} bytes at {@code offset} of the object, clipped to its size,
   * with one ranged {@code GET} pinned to {@code etag}; returns the bytes copied into {@code
   * target}, starting at its position.
   */
  long readRange(String location, URI uri, String etag, long size, ByteBuffer target, long offset)
      throws IOException {
    if (offset < 0) {
      throw new IOException("negative offset " + offset);
    }
    if (offset >= size || !target.hasRemaining()) {
      return 0;
    }
    long length = Math.min(target.remaining(), size - offset);
    long last = offset + length - 1;
    TreeMap<String, String> headers = new TreeMap<>();
    headers.put("range", "bytes=" + offset + '-' + last);
    if (etag != null) {
      headers.put("if-match", etag);
    }
    String expectedRange = "bytes " + offset + '-' + last + '/';
    ByteBuffer errorBody = ByteBuffer.allocate(ERROR_BODY_BYTES);
    HttpResponse<Long> response =
        send(
            "GET",
            uri,
            headers,
            info -> {
              if (info.statusCode() != 206) {
                return new CopyingSubscriber(errorBody.clear());
              }
              String contentRange = info.headers().firstValue("content-range").orElse("");
              if (!contentRange.startsWith(expectedRange)) {
                return new FailingSubscriber(
                    new IOException(
                        "GET "
                            + location
                            + " answered range '"
                            + contentRange
                            + "' for bytes "
                            + offset
                            + '-'
                            + last));
              }
              ByteBuffer window = target.duplicate();
              window.limit(window.position() + (int) length);
              return new CopyingSubscriber(window);
            },
            location);
    if (response.statusCode() == 412) {
      throw new IOException(location + " changed since it was opened (entity tag " + etag + ")");
    }
    if (response.statusCode() == 404) {
      throw new NoSuchFileException(location);
    }
    requireStatus(response, 206, location, errorBody);
    if (response.body() != length) {
      throw new IOException(
          "GET " + location + " returned " + response.body() + " of " + length + " bytes");
    }
    return length;
  }

  private HttpResponse<Long> head(String location) throws IOException {
    return send(
        "HEAD",
        uri(location),
        Map.of(),
        info -> new CopyingSubscriber(ByteBuffer.allocate(0)),
        location);
  }

  /**
   * Sends one request with the configured retries, timeout and request-slot bound. A response is
   * retried when its status is a throttle or a transient server error and attempts remain; the last
   * response is returned whatever its status.
   */
  private HttpResponse<Long> send(
      String method,
      URI uri,
      Map<String, String> headers,
      HttpResponse.BodyHandler<Long> handler,
      String location)
      throws IOException {
    IOException failure = null;
    for (int attempt = 1; ; attempt++) {
      acquireSlot(method, location);
      try {
        HttpResponse<Long> response = client.send(request(method, uri, headers), handler);
        if (!retryable(response.statusCode()) || attempt >= config.maxAttempts()) {
          return response;
        }
        failure = new IOException(method + ' ' + location + " returned " + response.statusCode());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException(method + ' ' + location + " interrupted");
      } catch (IOException e) {
        failure = e;
      } finally {
        requestSlots.release();
      }
      if (attempt >= config.maxAttempts()) {
        throw new IOException(
            method + ' ' + location + " failed after " + attempt + " attempt(s)", failure);
      }
      try {
        Thread.sleep(Math.min(MAX_BACKOFF_MILLIS, 100L << (attempt - 1)));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException(method + ' ' + location + " interrupted");
      }
    }
  }

  private void acquireSlot(String method, String location) throws IOException {
    try {
      if (!requestSlots.tryAcquire(config.requestTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
        throw new IOException(
            method
                + ' '
                + location
                + ": no request slot within "
                + config.requestTimeout().toMillis()
                + " ms ("
                + config.maxConcurrentRequests()
                + " in flight)");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException(method + ' ' + location + " interrupted");
    }
  }

  private HttpRequest request(String method, URI uri, Map<String, String> headers) {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(uri)
            .timeout(config.requestTimeout())
            .method(method, HttpRequest.BodyPublishers.noBody());
    headers.forEach(builder::header);
    if (config.credentials() != null) {
      SigV4.sign(method, uri, headers, clock.get(), config.region(), config.credentials())
          .forEach(builder::header);
    }
    return builder.build();
  }

  private static boolean retryable(int status) {
    return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
  }

  private static void requireStatus(
      HttpResponse<Long> response, int expected, String location, ByteBuffer errorBody)
      throws IOException {
    if (response.statusCode() == expected) {
      return;
    }
    String code = "";
    if (errorBody != null) {
      String text = new String(errorBody.array(), 0, errorBody.position(), StandardCharsets.UTF_8);
      var matcher = ERROR_CODE.matcher(text);
      if (matcher.find()) {
        code = " (" + matcher.group(1) + ")";
      }
    }
    throw new IOException(
        response.request().method() + ' ' + location + " returned " + response.statusCode() + code);
  }

  /** The request URI of {@code location}: {@code s3://bucket/key} on the configured endpoint. */
  URI uri(String location) throws IOException {
    String prefix = SCHEME + "://";
    if (!location.startsWith(prefix)) {
      throw new IOException("not an s3 location: " + location);
    }
    String rest = location.substring(prefix.length());
    int slash = rest.indexOf('/');
    if (slash <= 0 || slash == rest.length() - 1) {
      throw new IOException("s3 location needs a bucket and a key: " + location);
    }
    String bucket = rest.substring(0, slash);
    if (!BUCKET.matcher(bucket).matches()) {
      throw new IOException("invalid bucket name in " + location);
    }
    String key = SigV4.encodePath(rest.substring(slash + 1));
    URI endpoint = config.endpoint();
    if (endpoint == null) {
      return URI.create("https://" + bucket + ".s3." + config.region() + ".amazonaws.com/" + key);
    }
    String base = endpoint.toString();
    if (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    if (config.pathStyle()) {
      return URI.create(base + '/' + bucket + '/' + key);
    }
    String port = endpoint.getPort() == -1 ? "" : ":" + endpoint.getPort();
    return URI.create(
        endpoint.getScheme() + "://" + bucket + '.' + endpoint.getHost() + port + '/' + key);
  }

  private static long lastModifiedNanos(String header) {
    if (header == null) {
      return 0;
    }
    try {
      Instant instant =
          ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
      return TimeUnit.SECONDS.toNanos(instant.getEpochSecond()) + instant.getNano();
    } catch (DateTimeParseException e) {
      return 0;
    }
  }

  /**
   * Copies a response body into one buffer, from its position up to its limit, and counts the
   * bytes; bytes beyond the limit are discarded and make the copied count exceed the room, which
   * the caller reports as a wrong-length body.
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

  /** Discards a response body and fails the response with {@code failure}. */
  private static final class FailingSubscriber implements HttpResponse.BodySubscriber<Long> {

    private final CompletableFuture<Long> done = new CompletableFuture<>();
    private final IOException failure;

    FailingSubscriber(IOException failure) {
      this.failure = failure;
    }

    @Override
    public CompletionStage<Long> getBody() {
      return done;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      subscription.cancel();
      done.completeExceptionally(failure);
    }

    @Override
    public void onNext(List<ByteBuffer> items) {}

    @Override
    public void onError(Throwable throwable) {
      done.completeExceptionally(failure);
    }

    @Override
    public void onComplete() {
      done.completeExceptionally(failure);
    }
  }
}
