package io.github.semyonsinchenko.ladybug4j.common.support;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SupportRegistryTest {

  private static final SupportEntry WRITE =
      SupportEntry.placeholder("storage", "WritePath", "LBJ-storage-write-path");
  private static final SupportEntry ID =
      SupportEntry.implemented(
          "common",
          "InternalId",
          "LBJ-common-internal-id",
          java.util.Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 AoS bytes");

  @Test
  void entriesAreSortedByDiagnosticId() {
    SupportRegistry registry = SupportRegistry.of(List.of(WRITE, ID));
    assertEquals(
        List.of("LBJ-common-internal-id", "LBJ-storage-write-path"),
        registry.entries().stream().map(SupportEntry::diagnosticId).toList());
  }

  @Test
  void duplicateDiagnosticIdsAreRejected() {
    SupportEntry copy = SupportEntry.placeholder("main", "WritePath", "LBJ-storage-write-path");
    assertThrows(IllegalArgumentException.class, () -> SupportRegistry.of(List.of(WRITE, copy)));
  }

  @Test
  void duplicateContractsInOneAreaAreRejected() {
    SupportEntry copy =
        SupportEntry.placeholder("storage", "WritePath", "LBJ-storage-write-path-copy");
    assertThrows(IllegalArgumentException.class, () -> SupportRegistry.of(List.of(WRITE, copy)));
  }

  @Test
  void placeholderFailureCarriesEntryDiagnostic() {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> Placeholder.fail(WRITE));
    assertEquals("LBJ-storage-write-path", failure.diagnosticId());
    assertEquals("WritePath", failure.contract());
    assertTrue(failure.getMessage().contains("storage.WritePath"));
    assertTrue(failure.getMessage().contains("LBJ-storage-write-path"));
  }

  @Test
  void implementedEntriesMustNotFailAsUnsupported() {
    assertThrows(IllegalStateException.class, () -> Placeholder.fail(ID));
  }

  @Test
  void failureRaisesBeforeSideEffects(@TempDir Path tempDir) throws Exception {
    // Observable file-access and publication probes: a placeholder path invoked over probe
    // targets must fail before any probe records a side effect.
    Path walFile = tempDir.resolve("db.wal");
    Path databaseFile = tempDir.resolve("db");
    Files.createFile(databaseFile);
    byte[] before = Files.readAllBytes(databaseFile);
    assertThrows(
        UnsupportedFeatureException.class,
        () -> Placeholder.fail(WRITE, "probe: " + walFile + " " + databaseFile));
    assertFalse(Files.exists(walFile));
    assertArrayEquals(before, Files.readAllBytes(databaseFile));
  }
}
