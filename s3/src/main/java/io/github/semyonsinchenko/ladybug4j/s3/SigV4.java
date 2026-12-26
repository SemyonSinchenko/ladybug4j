package io.github.semyonsinchenko.ladybug4j.s3;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * AWS Signature Version 4 for S3 requests without a body or a query string: the canonical request
 * over {@code host} and every given header, the string to sign, and the derived signing key
 * (AWS4-HMAC-SHA256, service {@code s3}).
 */
final class SigV4 {

  /** The SHA-256 of an empty payload, sent as {@code x-amz-content-sha256}. */
  static final String EMPTY_PAYLOAD_SHA256 =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  private static final DateTimeFormatter AMZ_DATE =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

  private SigV4() {}

  /**
   * The headers that sign a {@code method} request for {@code uri} at {@code now}: {@code
   * x-amz-date}, {@code x-amz-content-sha256}, {@code x-amz-security-token} for a session, and
   * {@code authorization}. {@code headers} holds the other headers to sign, with lower-case names;
   * the URI's raw path must already be percent-encoded as S3 expects.
   */
  static Map<String, String> sign(
      String method,
      URI uri,
      Map<String, String> headers,
      Instant now,
      String region,
      S3Credentials credentials) {
    String amzDate = AMZ_DATE.format(now);
    String date = amzDate.substring(0, 8);
    TreeMap<String, String> signed = new TreeMap<>(headers);
    signed.put("host", hostHeader(uri));
    signed.put("x-amz-content-sha256", EMPTY_PAYLOAD_SHA256);
    signed.put("x-amz-date", amzDate);
    if (credentials.sessionToken() != null) {
      signed.put("x-amz-security-token", credentials.sessionToken());
    }
    StringBuilder canonicalHeaders = new StringBuilder();
    for (Map.Entry<String, String> header : signed.entrySet()) {
      canonicalHeaders.append(header.getKey()).append(':').append(header.getValue().strip());
      canonicalHeaders.append('\n');
    }
    String signedHeaders = String.join(";", signed.keySet());
    String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    String canonicalRequest =
        method
            + '\n'
            + path
            + "\n\n"
            + canonicalHeaders
            + '\n'
            + signedHeaders
            + '\n'
            + EMPTY_PAYLOAD_SHA256;
    String scope = date + '/' + region + "/s3/aws4_request";
    String stringToSign =
        "AWS4-HMAC-SHA256\n" + amzDate + '\n' + scope + '\n' + sha256Hex(canonicalRequest);
    byte[] key =
        hmac(
            hmac(
                hmac(
                    hmac(
                        ("AWS4" + credentials.secretAccessKey()).getBytes(StandardCharsets.UTF_8),
                        date),
                    region),
                "s3"),
            "aws4_request");
    String signature = HexFormat.of().formatHex(hmac(key, stringToSign));
    TreeMap<String, String> result = new TreeMap<>();
    result.put("x-amz-date", amzDate);
    result.put("x-amz-content-sha256", EMPTY_PAYLOAD_SHA256);
    if (credentials.sessionToken() != null) {
      result.put("x-amz-security-token", credentials.sessionToken());
    }
    result.put(
        "authorization",
        "AWS4-HMAC-SHA256 Credential="
            + credentials.accessKeyId()
            + '/'
            + scope
            + ", SignedHeaders="
            + signedHeaders
            + ", Signature="
            + signature);
    return result;
  }

  /** The {@code Host} header the JDK client sends for {@code uri}: the port only when explicit. */
  static String hostHeader(URI uri) {
    return uri.getPort() == -1 ? uri.getHost() : uri.getHost() + ':' + uri.getPort();
  }

  /**
   * Percent-encodes an object key for the request path as S3 canonicalizes it: every byte except
   * the unreserved characters and {@code /}.
   */
  static String encodePath(String key) {
    StringBuilder out = new StringBuilder();
    for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xFF;
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '_'
          || c == '.'
          || c == '~'
          || c == '/') {
        out.append((char) c);
      } else {
        out.append('%').append(HexFormat.of().withUpperCase().toHexDigits((byte) c));
      }
    }
    return out.toString();
  }

  private static String sha256Hex(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  private static byte[] hmac(byte[] key, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HmacSHA256 is unavailable", e);
    }
  }
}
