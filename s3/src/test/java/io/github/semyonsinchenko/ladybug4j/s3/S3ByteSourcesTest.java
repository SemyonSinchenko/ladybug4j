package io.github.semyonsinchenko.ladybug4j.s3;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.NoSuchFileException;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

class S3ByteSourcesTest {

  private static byte[] object(int size) {
    byte[] bytes = new byte[size];
    for (int i = 0; i < size; i++) {
      bytes[i] = (byte) (i * 31 + 7);
    }
    return bytes;
  }

  @Test
  void rangedReadsReturnTheObjectsBytesAndStopAtItsEnd() throws IOException {
    byte[] bytes = object(10_000);
    try (FakeS3Server server = new FakeS3Server()) {
      server.put("bucket", "dir/obj.bin", bytes);
      S3ByteSources s3 = new S3ByteSources(server.config());
      try (ByteSource source = s3.open("s3://bucket/dir/obj.bin")) {
        assertEquals(10_000, source.sizeBytes());
        byte[] dest = new byte[110];
        assertEquals(100, source.read(dest, 10, 100, 4090));
        assertArrayEquals(Arrays.copyOfRange(bytes, 4090, 4190), Arrays.copyOfRange(dest, 10, 110));

        ByteBuffer direct = ByteBuffer.allocateDirect(64).position(8);
        assertEquals(30, source.read(direct, 9_970), "clipped at the end of the object");
        assertEquals(8, direct.position(), "position unchanged");
        for (int i = 0; i < 30; i++) {
          assertEquals(bytes[9_970 + i], direct.get(8 + i));
        }
        int gets = server.gets.get();
        assertEquals(0, source.read(dest, 0, 10, 10_000));
        assertEquals(gets, server.gets.get(), "a read at the end sends nothing");
      }
      assertEquals(0, server.badSignatures.get());
    }
  }

  @Test
  void versionsAndExistenceComeFromHead() throws IOException {
    try (FakeS3Server server = new FakeS3Server()) {
      server.put("bucket", "a", object(5));
      S3ByteSources s3 = new S3ByteSources(server.config());
      SourceVersion version = s3.version("s3://bucket/a");
      assertEquals("\"v1\"", version.identity());
      assertEquals(5, version.sizeBytes());
      assertEquals(0, version.modifiedNanos());
      assertTrue(s3.exists("s3://bucket/a"));
      assertFalse(s3.exists("s3://bucket/a.wal"));
      assertThrows(NoSuchFileException.class, () -> s3.version("s3://bucket/missing"));
      assertThrows(NoSuchFileException.class, () -> s3.open("s3://bucket/missing"));
    }
  }

  @Test
  void throttlesAreRetriedWithinTheAttemptBound() throws IOException {
    try (FakeS3Server server = new FakeS3Server()) {
      server.put("bucket", "a", object(100));
      S3ByteSources s3 = new S3ByteSources(server.config());
      try (ByteSource source = s3.open("s3://bucket/a")) {
        server.failNext(2);
        assertEquals(10, source.read(new byte[10], 0, 10, 0));
        server.failNext(3);
        IOException failure =
            assertThrows(IOException.class, () -> source.read(new byte[10], 0, 10, 0));
        assertTrue(failure.getMessage().contains("503"), failure.getMessage());
      }
    }
  }

  @Test
  void aReplacedObjectFailsTheNextRead() throws IOException {
    try (FakeS3Server server = new FakeS3Server()) {
      server.put("bucket", "a", object(100));
      S3ByteSources s3 = new S3ByteSources(server.config());
      try (ByteSource source = s3.open("s3://bucket/a")) {
        server.replace("bucket", "a");
        IOException failure =
            assertThrows(IOException.class, () -> source.read(new byte[10], 0, 10, 0));
        assertTrue(failure.getMessage().contains("changed since it was opened"));
      }
    }
  }

  @Test
  void aWrongSignatureNamesTheS3ErrorCode() throws IOException {
    try (FakeS3Server server = new FakeS3Server()) {
      server.put("bucket", "a", object(100));
      S3Config wrongKey =
          new S3Config(
              server.endpoint(),
              FakeS3Server.REGION,
              true,
              new S3Credentials("AKIDTEST", "wrong", "session-token"),
              java.time.Duration.ofSeconds(5),
              1,
              4);
      S3ByteSources good = new S3ByteSources(server.config());
      try (ByteSource source = good.open("s3://bucket/a")) {
        S3Object forged =
            new S3Object(
                new S3ByteSources(wrongKey),
                "s3://bucket/a",
                URI.create(server.endpoint() + "/bucket/a"),
                "\"v1\"",
                100);
        IOException failure =
            assertThrows(IOException.class, () -> forged.read(new byte[10], 0, 10, 0));
        assertTrue(failure.getMessage().contains("SignatureDoesNotMatch"), failure.getMessage());
        assertEquals(10, source.read(new byte[10], 0, 10, 0));
      }
    }
  }

  @Test
  void locationsNeedAValidBucketAndAKey() {
    S3ByteSources s3 = new S3ByteSources(S3Config.aws("eu-west-1", null));
    assertThrows(IOException.class, () -> s3.uri("s3://Bad_Bucket/key"));
    assertThrows(IOException.class, () -> s3.uri("s3://bucket"));
    assertThrows(IOException.class, () -> s3.uri("s3://bucket/"));
    assertThrows(IOException.class, () -> s3.uri("s3://evil.com@bucket/key"));
    assertThrows(IOException.class, () -> s3.uri("gs://bucket/key"));
  }

  @Test
  void awsUsesVirtualHostsAndEndpointsUsePaths() throws IOException {
    assertEquals(
        URI.create("https://my-bucket.s3.eu-west-1.amazonaws.com/a/b%20c"),
        new S3ByteSources(S3Config.aws("eu-west-1", null)).uri("s3://my-bucket/a/b c"));
    S3Config local =
        S3Config.aws("eu-west-1", null).withEndpoint(URI.create("http://localhost:9000/"), true);
    assertEquals(
        URI.create("http://localhost:9000/my-bucket/key"),
        new S3ByteSources(local).uri("s3://my-bucket/key"));
  }

  @Test
  void theEnvironmentConfiguresCredentialsRegionAndEndpoint() {
    S3Config config =
        S3Config.fromEnvironment(
            Map.of(
                "AWS_ACCESS_KEY_ID", "AKID",
                "AWS_SECRET_ACCESS_KEY", "secret",
                "AWS_DEFAULT_REGION", "ap-south-1",
                "AWS_ENDPOINT_URL", "http://minio:9000"));
    assertEquals("AKID", config.credentials().accessKeyId());
    assertNull(config.credentials().sessionToken());
    assertEquals("ap-south-1", config.region());
    assertEquals(URI.create("http://minio:9000"), config.endpoint());
    assertTrue(config.pathStyle());

    S3Config anonymous = S3Config.fromEnvironment(Map.of());
    assertNull(anonymous.credentials());
    assertEquals(S3Config.DEFAULT_REGION, anonymous.region());
    assertNull(anonymous.endpoint());
  }
}
