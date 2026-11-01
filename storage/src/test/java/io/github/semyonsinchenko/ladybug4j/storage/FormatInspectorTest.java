package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FormatInspectorTest {

  @Test
  void pendingWriteArtifactsRefuseInspectionBeforeAnyRead(@TempDir Path tempDir) throws Exception {
    // The spec scenario: beside an active WAL, frozen WAL, or shadow artifact, catalog inspection
    // refuses without mutation. Each case gets its own directory with one artifact class present.
    for (String suffix : List.of(".wal", ".wal.checkpoint", ".shadow")) {
      Path dir = tempDir.resolve(suffix.replace('.', '-'));
      Files.createDirectories(dir);
      Path database = Fixtures.copy("databases/fixture-db", dir);
      byte[] pristine = Files.readAllBytes(database);
      Path artifact = Path.of(database + suffix);
      Files.writeString(artifact, "pending bytes");
      PendingWalArtifacts.PendingArtifactException failure =
          assertThrows(
              PendingWalArtifacts.PendingArtifactException.class,
              () -> FormatInspector.inspect(database),
              suffix);
      assertTrue(failure.getMessage().contains(Path.of(database + suffix).toString()), suffix);
      assertTrue(
          failure
              .getMessage()
              .contains(
                  suffix.equals(".wal")
                      ? "active-wal"
                      : suffix.equals(".wal.checkpoint") ? "frozen-wal" : "shadow"),
          failure.getMessage());
      // The refusal must not touch the database or the artifact.
      assertTrue(java.util.Arrays.equals(pristine, Files.readAllBytes(database)), suffix);
      assertEquals("pending bytes", Files.readString(artifact), suffix);
    }
  }

  @Test
  void aCleanPathStillDecodesBesideNoArtifacts(@TempDir Path tempDir) {
    FormatInspector.Report report =
        FormatInspector.inspect(Fixtures.copy("databases/fixture-db", tempDir));
    assertTrue(report.catalogDecoded());
  }

  @Test
  void validFixturesReportTheirRecordedValues(@TempDir Path tempDir) throws Exception {
    FormatInspector.Report small =
        FormatInspector.inspect(Fixtures.copy("databases/fixture-db", tempDir));
    assertEquals("F0", small.compatibilityLevel());
    assertEquals("v0.22.1", small.nativeTag());
    assertEquals(49, small.storageVersion());
    assertEquals(2, small.headerFormatVersion());
    assertEquals("9161d910-b29b-4756-9ef9-51a03e15939f", small.databaseId());
    assertEquals(81920, small.fileSizeBytes());
    assertEquals(4096, small.pageSize());
    assertEquals(20, small.filePageCount());
    assertEquals(20, small.dataFileNumPages());
    assertEquals(2, small.opaqueRanges().size());
    assertEquals(new FormatInspector.OpaqueRange("catalog", 17, 1), small.opaqueRanges().get(0));
    assertEquals(new FormatInspector.OpaqueRange("metadata", 18, 2), small.opaqueRanges().get(1));

    FormatInspector.Report multi =
        FormatInspector.inspect(Fixtures.copy("databases/fixture-db-multi", tempDir));
    assertEquals(180224, multi.fileSizeBytes());
    assertEquals(44, multi.filePageCount());
    assertEquals(new FormatInspector.OpaqueRange("catalog", 41, 1), multi.opaqueRanges().get(0));
  }

  @Test
  void csrSectionReportsGroupsDirectionsAndGeometryWithoutDataPages() {
    FormatInspector.Report report = FormatInspector.inspect(CsrFixtures.db("csr-scan-db"));
    FormatInspector.CsrScanReport csr = report.csrScan();
    assertTrue(csr != null, "catalog-decoded reports carry a CSR section");
    assertEquals("IMPLEMENTED", csr.supportStatus());
    assertTrue(!csr.isEmpty(), "the fixture carries relationship groups");
    FormatInspector.CsrScanReport.GroupScan knows = null;
    for (FormatInspector.CsrScanReport.GroupScan group : csr.groups()) {
      if ("knows".equals(group.groupName())) {
        knows = group;
      }
    }
    assertTrue(knows != null, "the knows group is reported");
    assertEquals(1, knows.inners().size());
    List<String> directions = new java.util.ArrayList<>();
    for (FormatInspector.CsrScanReport.DirectionScan direction :
        knows.inners().get(0).directions()) {
      directions.add(direction.direction());
      assertTrue(direction.nodeGroups() > 0, direction.direction());
      assertTrue(direction.headerValues() > 0, direction.direction());
      assertTrue(direction.dataRows() > 0, direction.direction());
      assertTrue(!direction.columnCodecs().isEmpty(), direction.direction());
    }
    assertEquals(List.of("fwd", "bwd"), directions);
  }

  @Test
  void corruptFixturesFailDeterministically(@TempDir Path tempDir) {
    assertCorrupt("header/corrupt-magic.bin", "LBUG", FormatException.class, tempDir);
    for (String version : new String[] {"47", "48", "50"}) {
      assertCorrupt(
          "header/storage-version-" + version + ".bin",
          "storage version " + version,
          UnsupportedFormatException.class,
          tempDir);
    }
    assertCorrupt(
        "header/header-format-version-1.bin",
        "header format version 1",
        UnsupportedFormatException.class,
        tempDir);
    assertCorrupt(
        "header/catalog-range-beyond-file.bin", "data-file pages", FormatException.class, tempDir);
    assertCorrupt(
        "header/metadata-range-overflow.bin", "page range", FormatException.class, tempDir);
    assertCorrupt(
        "header/datapages-beyond-file.bin", "data-file pages", FormatException.class, tempDir);
    for (String size :
        new String[] {"0", "3", "4", "11", "12", "27", "28", "43", "44", "45", "48"}) {
      // A truncated page is not a page-structured file; the source rejects before decode.
      assertCorrupt("header/truncated-to-" + size + ".bin", "", FormatException.class, tempDir);
    }
  }

  private static void assertCorrupt(
      String fixture, String messagePart, Class<? extends RuntimeException> type, Path tempDir) {
    Path copy = Fixtures.copy(fixture, tempDir);
    RuntimeException failure = assertThrows(type, () -> FormatInspector.inspect(copy), fixture);
    if (!messagePart.isEmpty()) {
      assertTrue(failure.getMessage().contains(messagePart), fixture + ": " + failure);
    }
  }

  @Test
  void inspectionNeverModifiesTheFile(@TempDir Path tempDir) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    for (String fixture :
        new String[] {
          "databases/fixture-db",
          "databases/fixture-db-multi",
          "header/storage-version-48.bin",
          "header/corrupt-magic.bin"
        }) {
      Path copy = Fixtures.copy(fixture, tempDir);
      byte[] before = java.nio.file.Files.readAllBytes(copy);
      try {
        FormatInspector.inspect(copy);
      } catch (RuntimeException failure) {
        // Failures are fine; mutation is not.
      }
      byte[] after = java.nio.file.Files.readAllBytes(copy);
      assertTrue(java.util.Arrays.equals(before, after), fixture + " changed under inspection");
      assertEquals(hex(digest.digest(before)), hex(digest.digest(after)));
    }
  }

  private static String hex(byte[] bytes) {
    StringBuilder out = new StringBuilder();
    for (byte b : bytes) {
      out.append(String.format("%02x", b));
    }
    return out.toString();
  }

  @Test
  void absentRangesAreAllowedAndOmittedFromOpaquePayloads(@TempDir Path tempDir) throws Exception {
    // A header with absent (INVALID_PAGE_IDX, 0) catalog and metadata ranges is well-formed:
    // native createInitialHeader starts there.
    byte[] valid = Fixtures.bytes("header/valid-page-zero.bin");
    byte[] absent = java.util.Arrays.copyOf(valid, valid.length);
    long packedCatalog = 0xFFFFFFFFL | (0L << 32);
    long packedMetadata = 0xFFFFFFFFL | (0L << 32);
    for (int i = 0; i < 8; i++) {
      absent[12 + i] = (byte) (packedCatalog >>> (8 * i));
      absent[20 + i] = (byte) (packedMetadata >>> (8 * i));
    }
    // dataFileNumPages stays 20: ranges are absent, which fits any geometry. The synthetic
    // file carries all 20 pages so the geometry validation passes.
    byte[] file = new byte[20 * NativeFormat.PAGE_SIZE];
    System.arraycopy(absent, 0, file, 0, absent.length);
    Path copy = tempDir.resolve("absent-ranges.bin");
    try {
      java.nio.file.Files.write(copy, file);
      FormatInspector.Report report = FormatInspector.inspect(copy);
      assertEquals(20, report.dataFileNumPages());
      assertTrue(report.opaqueRanges().isEmpty());
    } finally {
      java.nio.file.Files.deleteIfExists(copy);
    }
  }
}
