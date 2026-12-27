package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The deterministic negative CSR corpus must be rejected before any relationship row is published,
 * and a rejected open must leave no page lease behind.
 */
class CsrNegativeTest {

  @TempDir Path tempDir;

  @SuppressWarnings("unchecked")
  @Test
  void eachMutatedFixtureFailsBeforePublication() {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    List<Map<String, Object>> negatives = (List<Map<String, Object>>) manifest.get("negatives");
    for (Map<String, Object> negative : negatives) {
      String name = (String) negative.get("name");
      String before =
          NodeScanFixtures.sha256(CsrFixtures.root().resolve((String) negative.get("file")));
      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () -> exerciseDegree(CsrFixtures.root().resolve((String) negative.get("file"))),
              "negative fixture " + name + " was accepted");
      assertDeterministicDiagnostic(name, failure);
      assertExpectedViolation((String) negative.get("expectedViolation"), failure);
      assertNamesDirectionAndSource(name, failure);
      assertEquals(
          before,
          NodeScanFixtures.sha256(CsrFixtures.root().resolve((String) negative.get("file"))),
          "negative fixture " + name + " changed during the read");
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  void eachMutatedFixtureFailsDuringExpansion() {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    List<Map<String, Object>> negatives = (List<Map<String, Object>>) manifest.get("negatives");
    for (Map<String, Object> negative : negatives) {
      String name = (String) negative.get("name");
      java.nio.file.Path path = CsrFixtures.root().resolve((String) negative.get("file"));
      String before = NodeScanFixtures.sha256(path);
      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () -> exerciseExpansion(path),
              "negative fixture " + name + " expanded children");
      assertDeterministicDiagnostic(name, failure);
      assertExpectedViolation((String) negative.get("expectedViolation"), failure);
      assertNamesDirectionAndSource(name, failure);
      assertEquals(before, NodeScanFixtures.sha256(path), "negative fixture " + name + " changed");
    }
  }

  private static void assertDeterministicDiagnostic(String name, RuntimeException failure) {
    assertTrue(
        failure instanceof FormatException || failure instanceof UnsupportedFeatureException,
        "negative fixture " + name + " failed with an unexpected type: " + failure.getClass());
    assertTrue(
        failure.getMessage() != null && !failure.getMessage().isBlank(),
        "negative fixture " + name + " has no deterministic diagnostic");
  }

  private static void assertNamesDirectionAndSource(String name, RuntimeException failure) {
    String message = failure.getMessage();
    assertTrue(
        message.contains("page "),
        "negative fixture " + name + " omits the source location: " + message);
    if (message.contains("group ")) {
      assertTrue(
          message.contains("fwd"), "negative fixture " + name + " omits the direction: " + message);
    }
  }

  private static void assertExpectedViolation(String expected, RuntimeException failure) {
    String message = failure.getMessage();
    boolean matched =
        switch (expected) {
          case "offset past the data rows or non-monotonic list window" ->
              message.contains("corrupt CSR") || message.contains("leaves region end");
          case "offsets descend after a populated list",
              "list start + length crosses the region end offset" ->
              message.contains("corrupt CSR");
          case "chunked group starts at row 1 instead of 0" ->
              message.contains("starts at row 1 instead of 0");
          case "body column count differs from the catalog column count" ->
              message.contains("relationship columns") || message.contains("vector element count");
          case "page range leaves the data-file page count" -> message.contains("data-file pages");
          case "offset and length header value counts disagree" ->
              message.contains("header counts disagree") || message.contains("over 131072");
          default -> false;
        };
    assertTrue(matched, "expected violation '" + expected + "' but got: " + message);
  }

  private static void exerciseDegree(java.nio.file.Path path) {
    try (CsrFixtures.Opened opened = CsrFixtures.openPath(path, "dr")) {
      // The deletes fixture has 12 bound source nodes; staying in range reaches the mutated
      // header window instead of failing on a deliberately out-of-range bound node.
      for (int node = 0; node < 12; node++) {
        opened
            .table()
            .degree(TestReads.snapshot(opened.table()), TestReads.GOVERNOR, RelDirection.FWD, node);
      }
    }
  }

  private static void exerciseExpansion(java.nio.file.Path path) {
    try (MemoryScope scope = MemoryScope.create("csr-negative-expansion", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
        bound.setVector(0, ids);
        bound.reset(12);
        for (int node = 0; node < 12; node++) {
          ids.setId(node, new InternalId(0, node));
        }
        out.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        try (CsrFixtures.Opened opened = CsrFixtures.openPath(path, "dr")) {
          try (RelTableScanState scan =
              opened
                  .table()
                  .scan(
                      TestReads.snapshot(opened.table()),
                      RelDirection.FWD,
                      List.of(0, 1),
                      governor,
                      scope)) {
            scan.init(ids);
            while (scan.next(out) >= 0) {
              // A negative fixture must not publish even one child.
            }
          }
        }
      } finally {
        bound.close();
        out.close();
      }
    }
  }

  @Test
  void corruptHeaderValueCountIsRejected() {
    assertThrows(
        RuntimeException.class,
        () -> exerciseDegree(CsrFixtures.root().resolve("negatives/header-value-count-mismatch")));
  }

  @Test
  void corruptPageRangeIsRejectedByName() {
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () ->
                exerciseDegree(
                    CsrFixtures.root().resolve("negatives/data-page-range-out-of-file")));
    assertTrue(
        failure.getMessage().contains("page range"),
        "unexpected diagnostic: " + failure.getMessage());
  }

  @Test
  void unsupportedBooleanHeaderCodecIsRejectedBeforePages() {
    assertOpenRejected(
        smallTable("header-boolean").headerCodec(SyntheticCsrTable.CodecKind.BOOLEAN_BITPACKING),
        "unsupported codec");
  }

  @Test
  void unsupportedAlpHeaderCodecIsRejectedBeforePages() {
    assertOpenRejected(
        smallTable("header-alp").headerCodec(SyntheticCsrTable.CodecKind.ALP), "unsupported codec");
  }

  @Test
  void truncatedHeaderPageRangeIsRejectedBeforePages() {
    assertOpenRejected(smallTable("header-truncated").headerPageRangePastFile(), "page range");
  }

  @Test
  void nonUint64HeaderTypeIsRejected() {
    assertOpenRejected(
        smallTable("header-int64-type").headerType(SyntheticScanTable.INT64_TYPE),
        "instead of UINT64");
  }

  @Test
  void headerValueCountMismatchIsRejected() {
    assertOpenRejected(
        smallTable("header-count").offsetValueCountDelta(1), "header counts disagree");
  }

  @Test
  void oversizedHeaderValueCountIsRejected() {
    assertOpenRejected(
        smallTable("header-over-max")
            .offsetValueCountDelta(CsrGroup.MAX_HEADER_VALUES)
            .lengthValueCountDelta(CsrGroup.MAX_HEADER_VALUES),
        "over " + CsrGroup.MAX_HEADER_VALUES);
  }

  @Test
  void headerNullChunkIsRejected() {
    assertOpenRejected(smallTable("header-null").headerNullChunk(), "null side-chunk");
  }

  @Test
  void dataColumnCountMismatchIsRejected() {
    assertOpenRejected(smallTable("data-extra-column").extraDataColumn(), "relationship columns");
    assertOpenRejected(smallTable("data-missing-column").omitIdColumn(), "relationship columns");
  }

  @Test
  void dataRowCountMismatchIsRejected() {
    assertOpenRejected(smallTable("data-rows").dataRowCount(99), "segments cover");
  }

  @Test
  void nonMonotonicHeaderOffsetFailsBeforePublication() {
    assertScanRejected(
        threeNodeTable("header-nonmonotonic").offset(RelDirection.FWD, 1, 1), "corrupt CSR window");
  }

  @Test
  void listOverrunFailsBeforePublication() {
    assertScanRejected(
        smallTable("header-overrun").length(RelDirection.FWD, 0, 10), "corrupt CSR window");
  }

  @Test
  void aRejectedHeaderWindowIsRejectedByEveryLaterCount() {
    // A window that fails the header rule is never recorded as validated, so a repeated count
    // decodes its offsets again and fails the same way.
    try (SyntheticCsrTable.Built built =
        threeNodeTable("header-nonmonotonic-count").offset(RelDirection.FWD, 1, 1).build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      for (int attempt = 0; attempt < 2; attempt++) {
        FormatException failure =
            assertThrows(
                FormatException.class,
                () ->
                    table.count(
                        TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0, 3));
        assertTrue(
            failure.getMessage().contains("corrupt CSR window"),
            "unexpected diagnostic: " + failure.getMessage());
      }
      assertEquals(0, built.cache().status().outstandingPins(), "a failed count keeps no pin");
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void headerOffsetPastDataRowsFailsBeforePublication() {
    assertScanRejected(
        threeNodeTable("header-past-rows").offset(RelDirection.FWD, 0, 99), "leaves region end");
  }

  @Test
  void shortTerminalOffsetIsRejectedAtOpen() {
    assertOpenRejected(
        smallTable("header-short-terminal").offset(RelDirection.FWD, 1, 2),
        "final CSR region end 2 differs");
  }

  @Test
  void highBitHeaderOffsetIsRejectedBeforePublication() {
    assertScanRejected(
        threeNodeTable("header-high-bit").offset(RelDirection.FWD, 0, Long.MIN_VALUE),
        "group 0 node 0: corrupt CSR window");
    // Expansion and degree share one header rule and diagnostic.
    assertDegreeRejected(
        threeNodeTable("header-high-bit-degree").offset(RelDirection.FWD, 0, Long.MIN_VALUE),
        "group 0 node 0: corrupt CSR window");
  }

  @Test
  void nonConstantDataSegmentWithoutPagesIsRejected() {
    assertOpenRejected(
        smallTable("data-no-pages").dataPageRangeAbsent(),
        "non-constant segment declares no pages");
  }

  @Test
  void unsupportedPropertyDataCodecUsesTheStableUnsupportedDiagnostic() {
    try (SyntheticCsrTable.Built built =
        smallTable("property-codec").int64Property("w").unsupportedPropertyCodec().build(tempDir)) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, built::open);
      assertEquals("LBJ-storage-rel-table", failure.diagnosticId());
      assertTrue(
          failure.getMessage().contains("unsupported codec"),
          "unexpected diagnostic: " + failure.getMessage());
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  @Test
  void laterDataSegmentTypeMismatchIsRejectedAtOpen() {
    assertOpenRejected(
        smallTable("data-later-type").splitNeighborSegmentType(),
        "neighbor column is not INTERNAL_ID");
  }

  private SyntheticCsrTable.Builder smallTable(String name) {
    long[][] fwd = new long[2][];
    fwd[0] = new long[] {1, 2};
    fwd[1] = new long[] {0};
    return SyntheticCsrTable.relationship(name, 100, 2, 2)
        .direction(RelDirection.FWD, fwd)
        .nextRelOffset(3);
  }

  private SyntheticCsrTable.Builder threeNodeTable(String name) {
    long[][] fwd = new long[3][];
    fwd[0] = new long[] {1, 2};
    fwd[1] = new long[0];
    fwd[2] = new long[] {0};
    return SyntheticCsrTable.relationship(name, 101, 2, 2)
        .direction(RelDirection.FWD, fwd)
        .nextRelOffset(3);
  }

  private void assertOpenRejected(SyntheticCsrTable.Builder builder, String expected) {
    try (SyntheticCsrTable.Built built = builder.build(tempDir)) {
      RuntimeException failure = assertThrows(RuntimeException.class, built::open);
      assertTrue(
          failure.getMessage().contains(expected),
          "unexpected diagnostic: " + failure.getMessage());
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  private void assertDegreeRejected(SyntheticCsrTable.Builder builder, String expected) {
    try (SyntheticCsrTable.Built built = builder.build(tempDir)) {
      RelTable table = built.open().tables().get(0);
      FormatException failure =
          assertThrows(
              FormatException.class,
              () ->
                  table.degree(TestReads.snapshot(table), TestReads.GOVERNOR, RelDirection.FWD, 0));
      assertTrue(
          failure.getMessage().contains(expected),
          "unexpected diagnostic: " + failure.getMessage());
      assertEquals(0, built.cache().status().outstandingPins(), "a failed degree keeps no pin");
      assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
    }
  }

  private void assertScanRejected(SyntheticCsrTable.Builder builder, String expected) {
    try (MemoryScope scope = MemoryScope.create("csr-header-negative", ScopeRole.QUERY);
        SyntheticCsrTable.Built built = builder.build(tempDir)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RelTable table = built.open().tables().get(0);
      DataChunk out = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      try {
        out.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        out.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.internalId(), out.capacity(), out.state(), governor, scope));
        DataChunk bound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        try {
          ValueVector ids =
              ValueVector.allocate(
                  VectorLayout.internalId(), bound.capacity(), bound.state(), governor, scope);
          bound.setVector(0, ids);
          bound.reset(2);
          ids.setId(0, new InternalId(table.srcTableId(), 0));
          ids.setId(1, new InternalId(table.srcTableId(), 1));
          try (RelTableScanState scan =
              table.scan(
                  TestReads.snapshot(table), RelDirection.FWD, List.of(0, 1), governor, scope)) {
            scan.init(ids);
            FormatException failure = assertThrows(FormatException.class, () -> scan.next(out));
            assertTrue(
                failure.getMessage().contains(expected),
                "unexpected diagnostic: " + failure.getMessage());
            assertTrue(
                failure.getMessage().contains(" group ") && failure.getMessage().contains(" node "),
                "diagnostic names no group and node: " + failure.getMessage());
            assertEquals(0, out.rowCount());
            assertEquals(0, scan.frames().outstandingPins());
            assertEquals(0, built.cache().status().outstandingPins(), "a failed expansion");
            // A failed batch is not resumable, and a fresh init never serves unvalidated headers.
            assertThrows(IllegalStateException.class, () -> scan.next(out));
            scan.init(ids);
            FormatException again = assertThrows(FormatException.class, () -> scan.next(out));
            assertEquals(failure.getMessage(), again.getMessage());
            assertEquals(0, out.rowCount());
            assertEquals(0, scan.frames().outstandingPins());
          }
          assertEquals(TestPageCaches.CACHE_LEASES, built.file().outstandingLeases());
        } finally {
          bound.close();
        }
      } finally {
        out.close();
      }
    }
  }

  @Test
  void negativeNextRelOffsetIsRejectedAtOpen() {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("negative-next", 500, 2, 2)
            .direction(RelDirection.FWD, fwd)
            .nextRelOffset(Long.MIN_VALUE)
            .build(tempDir)) {
      FormatException failure = assertThrows(FormatException.class, built::open);
      assertTrue(
          failure.getMessage().contains("high bit set"),
          "unexpected diagnostic: " + failure.getMessage());
      assertTrue(failure.getMessage().contains("synthetic inner relationship table"));
    }
  }

  @Test
  void corruptDirectionDeclarationFailsWithSourceLocation() {
    long[][] fwd = new long[1][];
    fwd[0] = new long[] {1};
    try (SyntheticCsrTable.Built built =
        SyntheticCsrTable.relationship("bad-direction", 501, 2, 2)
            .direction(RelDirection.FWD, fwd)
            .storageDirectionCode(3)
            .build(tempDir)) {
      FormatException failure = assertThrows(FormatException.class, built::open);
      assertTrue(
          failure.getMessage().contains("unknown storage direction code 3"),
          "unexpected diagnostic: " + failure.getMessage());
      assertTrue(
          failure.getMessage().contains("page ")
              || failure.getMessage().contains("synthetic inner relationship table"),
          "corrupt direction diagnostic omits the source location: " + failure.getMessage());
    }
  }

  @Test
  void negativeFixtureDirectoryIsNotEmpty() {
    try (var stream = java.nio.file.Files.list(CsrFixtures.root().resolve("negatives"))) {
      long count = stream.filter(java.nio.file.Files::isRegularFile).count();
      assertEquals(7, count);
    } catch (java.io.IOException e) {
      fail(e);
    }
  }
}
