package io.github.semyonsinchenko.ladybug4j.s3;

/**
 * An access key for SigV4 signing, with the session token of temporary credentials or null. {@link
 * #toString()} never shows the secret or the token.
 */
public record S3Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {

  public S3Credentials {
    if (accessKeyId == null || accessKeyId.isEmpty()) {
      throw new IllegalArgumentException("access key id is empty");
    }
    if (secretAccessKey == null || secretAccessKey.isEmpty()) {
      throw new IllegalArgumentException("secret access key is empty");
    }
    if (sessionToken != null && sessionToken.isEmpty()) {
      sessionToken = null;
    }
  }

  @Override
  public String toString() {
    return "S3Credentials[accessKeyId="
        + accessKeyId
        + ", secretAccessKey=<hidden>, sessionToken=<hidden>]";
  }
}
