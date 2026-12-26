package io.github.semyonsinchenko.ladybug4j.webhdfs;

import java.time.Duration;

/**
 * How the {@code webhdfs} byte source authenticates and bounds its requests.
 *
 * @param user the {@code user.name} of simple authentication, or null to send none
 * @param delegationToken a delegation token sent as {@code delegation}, or null; it takes the place
 *     of {@code user} when both are set
 * @param requestTimeout the bound of one request, of connecting, and of waiting for a request slot
 * @param maxAttempts attempts per request, the first included, on a connection failure or a {@code
 *     500}, {@code 502}, {@code 503} or {@code 504}
 * @param maxConcurrentRequests requests in flight at once per byte-source provider
 */
public record WebHdfsConfig(
    String user,
    String delegationToken,
    Duration requestTimeout,
    int maxAttempts,
    int maxConcurrentRequests) {

  public WebHdfsConfig {
    if (user != null && user.isEmpty()) {
      user = null;
    }
    if (delegationToken != null && delegationToken.isEmpty()) {
      delegationToken = null;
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
  }

  /** Simple authentication as {@code user}; 30-second requests, 3 attempts, 16 in flight. */
  public static WebHdfsConfig simple(String user) {
    return new WebHdfsConfig(user, null, Duration.ofSeconds(30), 3, 16);
  }

  /**
   * The configuration plugin discovery uses: simple authentication as {@code HADOOP_USER_NAME} when
   * the environment sets it, otherwise none.
   */
  public static WebHdfsConfig fromEnvironment(java.util.Map<String, String> environment) {
    return simple(environment.get("HADOOP_USER_NAME"));
  }

  public WebHdfsConfig withDelegationToken(String token) {
    return new WebHdfsConfig(user, token, requestTimeout, maxAttempts, maxConcurrentRequests);
  }

  public WebHdfsConfig withRequestTimeout(Duration requestTimeout) {
    return new WebHdfsConfig(
        user, delegationToken, requestTimeout, maxAttempts, maxConcurrentRequests);
  }

  public WebHdfsConfig withMaxAttempts(int maxAttempts) {
    return new WebHdfsConfig(
        user, delegationToken, requestTimeout, maxAttempts, maxConcurrentRequests);
  }

  /** Hides the delegation token. */
  @Override
  public String toString() {
    return "WebHdfsConfig[user="
        + user
        + ", delegationToken="
        + (delegationToken == null ? "none" : "<hidden>")
        + ", requestTimeout="
        + requestTimeout
        + ", maxAttempts="
        + maxAttempts
        + ", maxConcurrentRequests="
        + maxConcurrentRequests
        + "]";
  }
}
