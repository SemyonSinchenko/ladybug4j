package io.github.semyonsinchenko.ladybug4j.s3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SigV4Test {

  /**
   * The "GET Object" example of the S3 SigV4 documentation (header-based authentication): bucket
   * {@code examplebucket}, key {@code test.txt}, range {@code bytes=0-9}, 2013-05-24, us-east-1.
   */
  @Test
  void theDocumentedGetObjectExampleSignsAsPublished() {
    Map<String, String> headers =
        SigV4.sign(
            "GET",
            URI.create("https://examplebucket.s3.amazonaws.com/test.txt"),
            Map.of("range", "bytes=0-9"),
            Instant.parse("2013-05-24T00:00:00Z"),
            "us-east-1",
            new S3Credentials(
                "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", null));
    assertEquals(
        "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,"
            + " SignedHeaders=host;range;x-amz-content-sha256;x-amz-date,"
            + " Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
        headers.get("authorization"));
    assertEquals("20130524T000000Z", headers.get("x-amz-date"));
    assertFalse(headers.containsKey("x-amz-security-token"));
  }

  @Test
  void keysArePercentEncodedExceptUnreservedCharactersAndSlashes() {
    assertEquals("a/b%20c/%C3%A9~_.-", SigV4.encodePath("a/b c/é~_.-"));
    assertEquals("x%2By%3D%3F", SigV4.encodePath("x+y=?"));
  }

  @Test
  void credentialsNeverPrintTheSecret() {
    String text = new S3Credentials("AKID", "very-secret", "tok3n").toString();
    assertFalse(text.contains("very-secret"));
    assertFalse(text.contains("tok3n"));
  }
}
