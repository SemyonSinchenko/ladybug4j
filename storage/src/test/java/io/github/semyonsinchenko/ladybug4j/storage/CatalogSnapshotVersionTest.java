package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Durable catalog identity of {@link CatalogReader#readSnapshot} (task 4.1). */
class CatalogSnapshotVersionTest {

  @SuppressWarnings("unchecked")
  private static CatalogSnapshot snapshot(String name, Path tempDir) {
    Map<String, Object> manifest =
        (Map<String, Object>)
            FormatLedger.tinyJson(
                new String(
                    Fixtures.bytes("catalog/catalog-manifest.json"), StandardCharsets.UTF_8));
    Map<String, Object> database =
        (Map<String, Object>) ((Map<String, Object>) manifest.get("databases")).get(name);
    Path path =
        CatalogFixtures.rebuild(
            (Map<String, Object>) database.get("header"), name, tempDir.resolve(name + "-dir"));
    try (PageFile file = PageFile.open(path)) {
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      CatalogSnapshot snapshot = CatalogReader.readSnapshot(file, header);
      assertEquals(0, file.outstandingLeases());
      assertEquals(header.databaseIdString(), snapshot.version().databaseId());
      return snapshot;
    }
  }

  @Test
  void repeatedReadsOfOneDatabaseHaveEqualVersions(@TempDir Path tempDir) throws Exception {
    java.nio.file.Files.createDirectories(tempDir.resolve("a/bench-schema-only-db-dir"));
    java.nio.file.Files.createDirectories(tempDir.resolve("b/bench-schema-only-db-dir"));
    CatalogSnapshot first = snapshot("bench-schema-only-db", tempDir.resolve("a"));
    CatalogSnapshot second = snapshot("bench-schema-only-db", tempDir.resolve("b"));
    assertEquals(first.version(), second.version());
    assertEquals(first.catalog(), second.catalog());
    assertEquals(first, second);
  }

  @Test
  void differentCatalogBytesHaveDifferentVersions(@TempDir Path tempDir) throws Exception {
    java.nio.file.Files.createDirectories(tempDir.resolve("bench-db-dir"));
    java.nio.file.Files.createDirectories(tempDir.resolve("bench-index-db-dir"));
    CatalogSnapshot plain = snapshot("bench-db", tempDir);
    CatalogSnapshot indexed = snapshot("bench-index-db", tempDir);
    assertNotEquals(plain.version().catalogSha256(), indexed.version().catalogSha256());
    assertNotEquals(plain.version(), indexed.version());
  }
}
