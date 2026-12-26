package io.github.semyonsinchenko.ladybug4j.webhdfs;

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
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WebHdfsByteSourcesTest {

  private static byte[] file(int size) {
    byte[] bytes = new byte[size];
    for (int i = 0; i < size; i++) {
      bytes[i] = (byte) (i * 13 + 5);
    }
    return bytes;
  }

  private static WebHdfsConfig config() {
    return new WebHdfsConfig("alice", null, Duration.ofSeconds(5), 3, 4);
  }

  @Test
  void readsFollowTheDataNodeRedirectAndStopAtTheEnd() throws IOException {
    byte[] bytes = file(10_000);
    try (FakeWebHdfsServer server = new FakeWebHdfsServer()) {
      server.put("/data/graph.db", bytes);
      WebHdfsByteSources hdfs = WebHdfsByteSources.webhdfs(config());
      String location = "webhdfs://" + server.authority() + "/data/graph.db";
      try (ByteSource source = hdfs.open(location)) {
        assertEquals(10_000, source.sizeBytes());
        byte[] dest = new byte[105];
        assertEquals(100, source.read(dest, 5, 100, 4090));
        assertArrayEquals(Arrays.copyOfRange(bytes, 4090, 4190), Arrays.copyOfRange(dest, 5, 105));
        ByteBuffer direct = ByteBuffer.allocateDirect(64);
        assertEquals(40, source.read(direct, 9_960));
        assertEquals(0, direct.position());
        assertEquals(bytes[9_999], direct.get(39));
        int opens = server.opens.get();
        assertEquals(0, source.read(dest, 0, 5, 10_000));
        assertEquals(opens, server.opens.get(), "a read at the end sends nothing");
      }
      assertEquals(2, server.redirects.get());
      assertEquals("alice", server.lastUser);
    }
  }

  @Test
  void versionsAndExistenceComeFromTheFileStatus() throws IOException {
    try (FakeWebHdfsServer server = new FakeWebHdfsServer()) {
      server.put("/vol1/bucket1/db", file(7));
      WebHdfsByteSources hdfs = WebHdfsByteSources.webhdfs(config());
      String base = "webhdfs://" + server.authority();
      SourceVersion version = hdfs.version(base + "/vol1/bucket1/db");
      assertEquals(7, version.sizeBytes());
      assertEquals(1_000_000_000L, version.modifiedNanos());
      assertTrue(version.identity() instanceof Long);
      assertTrue(hdfs.exists(base + "/vol1/bucket1/db"));
      assertFalse(hdfs.exists(base + "/vol1/bucket1/db.wal"));
      assertThrows(NoSuchFileException.class, () -> hdfs.version(base + "/missing"));
      IOException directory =
          assertThrows(IOException.class, () -> hdfs.open(base + "/vol1/bucket1"));
      assertTrue(directory.getMessage().contains("not a file"), directory.getMessage());
    }
  }

  @Test
  void serverErrorsAreRetriedWithinTheAttemptBound() throws IOException {
    try (FakeWebHdfsServer server = new FakeWebHdfsServer()) {
      server.put("/a", file(100));
      WebHdfsByteSources hdfs = WebHdfsByteSources.webhdfs(config());
      String location = "webhdfs://" + server.authority() + "/a";
      try (ByteSource source = hdfs.open(location)) {
        server.failNext(2);
        assertEquals(10, source.read(new byte[10], 0, 10, 0));
        server.failNext(3);
        IOException failure =
            assertThrows(IOException.class, () -> source.read(new byte[10], 0, 10, 0));
        assertTrue(failure.getMessage().contains("503"), failure.getMessage());
        assertTrue(failure.getMessage().contains("RetriableException"), failure.getMessage());
      }
    }
  }

  @Test
  void aDelegationTokenTakesThePlaceOfTheUserName() throws IOException {
    try (FakeWebHdfsServer server = new FakeWebHdfsServer()) {
      server.put("/a", file(10));
      WebHdfsByteSources hdfs = WebHdfsByteSources.webhdfs(config().withDelegationToken("t0k+n"));
      assertTrue(hdfs.exists("webhdfs://" + server.authority() + "/a"));
      assertEquals("t0k+n", server.lastDelegation);
      assertNull(server.lastUser);
      assertFalse(hdfs.config().toString().contains("t0k+n"));
    }
  }

  @Test
  void locationsNeedTheSchemeAHostAndAFilePath() throws IOException {
    WebHdfsByteSources hdfs = WebHdfsByteSources.webhdfs(config());
    for (String bad :
        new String[] {
          "hdfs://nn:9870/a",
          "webhdfs:///a",
          "webhdfs://nn:9870",
          "webhdfs://nn:9870/",
          "webhdfs://nn:9870/dir/",
          "webhdfs://user@nn:9870/a",
          "webhdfs://nn:9870/a?op=DELETE",
          "webhdfs://nn:9870/a#x"
        }) {
      assertThrows(IOException.class, () -> hdfs.uri(bad, "OPEN", null), bad);
    }
    assertEquals(
        URI.create("http://nn:9870/webhdfs/v1/data/a%20b?op=OPEN&user.name=alice&offset=1"),
        hdfs.uri("webhdfs://nn:9870/data/a%20b", "OPEN", "&offset=1"));
    assertEquals(
        URI.create("https://nn:9871/webhdfs/v1/a?op=GETFILESTATUS"),
        WebHdfsByteSources.swebhdfs(WebHdfsConfig.simple(null))
            .uri("swebhdfs://nn:9871/a", "GETFILESTATUS", null));
  }

  @Test
  void theEnvironmentNamesTheUser() {
    assertEquals("bob", WebHdfsConfig.fromEnvironment(Map.of("HADOOP_USER_NAME", "bob")).user());
    assertNull(WebHdfsConfig.fromEnvironment(Map.of()).user());
  }
}
