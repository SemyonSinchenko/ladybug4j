package io.github.semyonsinchenko.ladybug4j.s3;

import java.net.URI;
import java.time.Duration;
import java.util.Map;

/**
 * Where and how the {@code s3} byte source sends its requests.
 *
 * @param endpoint the service endpoint such as {@code http://localhost:9000} for an S3-compatible
 *     store, or null for AWS ({@code https://<bucket>.s3.<region>.amazonaws.com})
 * @param region the signing region
 * @param pathStyle whether the bucket goes into the path ({@code <endpoint>/<bucket>/<key>}) rather
 *     than the host name; always false for AWS without an endpoint
 * @param credentials the signing key, or null for anonymous unsigned requests (public buckets)
 * @param requestTimeout the bound of one request, of connecting, and of waiting for a request slot
 * @param maxAttempts attempts per request, the first included, on a connection failure, a throttle
 *     ({@code 429}, {@code 503}) or a server error ({@code 500}, {@code 502}, {@code 504})
 * @param maxConcurrentRequests requests in flight at once per byte-source provider
 */
public record S3Config(
    URI endpoint,
    String region,
    boolean pathStyle,
    S3Credentials credentials,
    Duration requestTimeout,
    int maxAttempts,
    int maxConcurrentRequests) {

  /** The default region when neither the configuration nor the environment names one. */
  public static final String DEFAULT_REGION = "us-east-1";

  public S3Config {
    if (region == null || region.isEmpty()) {
      throw new IllegalArgumentException("region is empty");
    }
    if (requestTimeout == null || requestTimeout.isNegative() || requestTimeout.isZero()) {
      throw new IllegalArgumentException("request timeout must be positive");
    }
    if (maxAttempts < 1 || maxAttempts > 10) {
      throw new IllegalArgumentException("max attempts must be between 1 and 10");
    }
    if (maxConcurrentRequests < 1) {
      throw new IllegalArgumentException("max concurrent requests must be positive");
    }
    if (endpoint == null) {
      pathStyle = false;
    } else if (!"http".equals(endpoint.getScheme()) && !"https".equals(endpoint.getScheme())) {
      throw new IllegalArgumentException("endpoint must be an http or https URI: " + endpoint);
    }
  }

  /**
   * AWS in {@code region} with {@code credentials}; 30-second requests, 3 attempts, 16 in flight.
   */
  public static S3Config aws(String region, S3Credentials credentials) {
    return new S3Config(null, region, false, credentials, Duration.ofSeconds(30), 3, 16);
  }

  /**
   * The configuration the AWS SDKs read from the environment: {@code AWS_ACCESS_KEY_ID}, {@code
   * AWS_SECRET_ACCESS_KEY} and {@code AWS_SESSION_TOKEN}; {@code AWS_REGION} or {@code
   * AWS_DEFAULT_REGION}; and {@code AWS_ENDPOINT_URL_S3} or {@code AWS_ENDPOINT_URL}, which selects
   * path-style requests. Without an access key, requests are anonymous. Profile files, instance
   * metadata and single sign-on are not read.
   */
  public static S3Config fromEnvironment(Map<String, String> environment) {
    String region = first(environment, "AWS_REGION", "AWS_DEFAULT_REGION");
    String endpoint = first(environment, "AWS_ENDPOINT_URL_S3", "AWS_ENDPOINT_URL");
    String keyId = environment.get("AWS_ACCESS_KEY_ID");
    S3Credentials credentials =
        keyId == null || keyId.isEmpty()
            ? null
            : new S3Credentials(
                keyId,
                environment.get("AWS_SECRET_ACCESS_KEY"),
                environment.get("AWS_SESSION_TOKEN"));
    return new S3Config(
        endpoint == null ? null : URI.create(endpoint),
        region == null ? DEFAULT_REGION : region,
        endpoint != null,
        credentials,
        Duration.ofSeconds(30),
        3,
        16);
  }

  public S3Config withEndpoint(URI endpoint, boolean pathStyle) {
    return new S3Config(
        endpoint,
        region,
        pathStyle,
        credentials,
        requestTimeout,
        maxAttempts,
        maxConcurrentRequests);
  }

  public S3Config withRequestTimeout(Duration requestTimeout) {
    return new S3Config(
        endpoint,
        region,
        pathStyle,
        credentials,
        requestTimeout,
        maxAttempts,
        maxConcurrentRequests);
  }

  public S3Config withMaxAttempts(int maxAttempts) {
    return new S3Config(
        endpoint,
        region,
        pathStyle,
        credentials,
        requestTimeout,
        maxAttempts,
        maxConcurrentRequests);
  }

  private static String first(Map<String, String> environment, String name, String fallback) {
    String value = environment.get(name);
    if (value == null || value.isEmpty()) {
      value = environment.get(fallback);
    }
    return value == null || value.isEmpty() ? null : value;
  }
}
