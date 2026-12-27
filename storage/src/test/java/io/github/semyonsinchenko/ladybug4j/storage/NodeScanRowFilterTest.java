package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Scan predicates with late materialization: the predicate slots decode first, the rest only at the
 * rows that pass, and the emitted rows equal a scan followed by the same filter.
 */
class NodeScanRowFilterTest {

  private static final int ROWS = 5000;

  @TempDir Path tempDir;

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("row-filter-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  /** A filter over slot {@code slot}'s int64 values, or its strings' first byte for slot 2. */
  private record TestFilter(int slot, IntPredicate keepRowValue) implements ScanRowFilter {

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public int stages() {
      return 1;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return reads(slot);
    }

    @Override
    public boolean reads(int candidate) {
      return candidate == slot;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      VectorView view = output.vector(slot).view();
      int passing = 0;
      for (int row = 0; row < count; row++) {
        int value =
            slot == 2
                ? view.data().get(ValueLayout.JAVA_BYTE, view.utf8Start(row))
                : (int) view.getLong(row);
        if (view.isValid(row) && keepRowValue.test(value)) {
          kept[passing++] = row;
        }
      }
      return passing;
    }
  }

  /** Stage 0 keeps v % 3 == 0, stage 1 keeps the rows whose string in slot 2 is non-null. */
  private record TwoStages(boolean[] seenNullStrings) implements ScanRowFilter {

    @Override
    public boolean active() {
      return true;
    }

    @Override
    public int stages() {
      return 2;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return slot == (stage == 0 ? 0 : 2);
    }

    @Override
    public boolean reads(int slot) {
      return slot == 0 || slot == 2;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      int passing = 0;
      if (stage == 0) {
        VectorView v = output.vector(0).view();
        for (int row = 0; row < count; row++) {
          if (v.getLong(row) % 3 == 0) {
            kept[passing++] = row;
          }
        }
        return passing;
      }
      VectorView s = output.vector(2).view();
      for (int row = 0; row < count; row++) {
        if (s.isValid(row)) {
          kept[passing++] = row;
        } else {
          seenNullStrings[0] = true;
        }
      }
      return passing;
    }
  }

  /** Drops every row of the first batch it filters, then declines every later batch. */
  private static final class DeclinesAfterFirst implements ScanRowFilter {
    private int calls;

    @Override
    public boolean active() {
      return calls++ == 0;
    }

    @Override
    public int stages() {
      return 1;
    }

    @Override
    public boolean reads(int stage, int slot) {
      return reads(slot);
    }

    @Override
    public boolean reads(int slot) {
      return slot == 2;
    }

    @Override
    public int filter(int stage, DataChunk output, int count, int[] kept) {
      return 0;
    }
  }

  /** Columns v = i, w = 10 i, s = "r" + (i % 10), with s null where i % 7 == 0. */
  private SyntheticScanTable.Opened table() {
    long[] v = new long[ROWS];
    long[] w = new long[ROWS];
    long[] s = new long[ROWS];
    boolean[] nulls = new boolean[ROWS];
    for (int i = 0; i < ROWS; i++) {
      v[i] = i;
      w[i] = 10L * i;
      nulls[i] = i % 7 == 0;
      s[i] = nulls[i] ? 0 : SyntheticScanTable.encodeString("r" + (i % 10));
    }
    return SyntheticScanTable.named("rowfilter")
        .column(
            "v", SyntheticScanTable.INT64_TYPE, v, null, SyntheticScanTable.SegmentCodec.BITPACKED)
        .column(
            "w", SyntheticScanTable.INT64_TYPE, w, null, SyntheticScanTable.SegmentCodec.BITPACKED)
        .column(
            "s",
            SyntheticScanTable.STRING_TYPE,
            s,
            nulls,
            SyntheticScanTable.SegmentCodec.DICTIONARY)
        .build(tempDir);
  }

  private DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    return chunk;
  }

  /** The rows of every batch as "v w s" strings, and the scan's metrics. */
  private record Scanned(List<String> rows, ScanMetrics metrics) {}

  private Scanned scan(NodeTable table, SemiMask mask, ScanRowFilter filter) {
    List<String> rows = new ArrayList<>();
    try (NodeTableScanState scan = TestReads.scan(table, List.of(0, 1, 2), mask, filter)) {
      DataChunk chunk = chunkFor(scan);
      try {
        while (scan.next(chunk)) {
          assertTrue(chunk.rowCount() > 0, "no empty batch is emitted");
          VectorView v = chunk.vector(0).view();
          VectorView w = chunk.vector(1).view();
          VectorView s = chunk.vector(2).view();
          for (int row = 0; row < chunk.rowCount(); row++) {
            String text = "null";
            if (s.isValid(row)) {
              byte[] bytes = new byte[(int) (s.utf8End(row) - s.utf8Start(row))];
              MemorySegment.copy(
                  s.data(), ValueLayout.JAVA_BYTE, s.utf8Start(row), bytes, 0, bytes.length);
              text = new String(bytes, StandardCharsets.UTF_8);
            }
            rows.add(v.getLong(row) + " " + w.getLong(row) + " " + text);
          }
        }
        return new Scanned(rows, scan.metrics());
      } finally {
        chunk.close();
      }
    }
  }

  private static List<String> expected(IntPredicate keepIndex) {
    List<String> rows = new ArrayList<>();
    for (int i = 0; i < ROWS; i++) {
      if (keepIndex.test(i)) {
        rows.add(i + " " + (10L * i) + " " + (i % 7 == 0 ? "null" : "r" + (i % 10)));
      }
    }
    return rows;
  }

  @Test
  void someRowsPassAndTheOtherColumnsDecodeOnlyThere() {
    SyntheticScanTable.Opened opened = table();
    try (PageFile file = opened.file();
        opened) {
      Scanned all = scan(opened.table(), null, null);
      Scanned filtered = scan(opened.table(), null, new TestFilter(0, value -> value % 3 == 0));
      assertEquals(expected(i -> true), all.rows());
      assertEquals(expected(i -> i % 3 == 0), filtered.rows());
      long survivors = filtered.rows().size();
      assertEquals(ROWS - survivors, filtered.metrics().rowsDroppedByPredicates());
      // v decodes every row once and compacts to the survivors; w and s decode only the
      // survivors, so the whole scan decodes less than without the predicate.
      assertTrue(filtered.metrics().valuesDecoded() < all.metrics().valuesDecoded());
    }
  }

  @Test
  void aFixedWidthPredicateSlotCompactsToTheSurvivorsInsteadOfDecodingAgain() {
    SyntheticScanTable.Opened opened = table();
    try (PageFile file = opened.file();
        opened) {
      Scanned filtered = scan(opened.table(), null, new TestFilter(0, value -> value % 3 == 0));
      assertEquals(expected(i -> i % 3 == 0), filtered.rows());
      long survivors = filtered.rows().size();
      assertEquals(survivors * Long.BYTES, filtered.metrics().bytesCopied(CopyReason.COMPACT));
      // v decodes each row once; w decodes only the survivors, through spans that also decode
      // the rows between them; s decodes the survivors' strings.
      Scanned all = scan(opened.table(), null, null);
      assertTrue(
          filtered.metrics().valuesDecoded() < all.metrics().valuesDecoded(),
          "the predicate slot does not decode a second time");
    }
  }

  @Test
  void everyRowPassesWithoutDecodingTwice() {
    SyntheticScanTable.Opened opened = table();
    try (PageFile file = opened.file();
        opened) {
      Scanned all = scan(opened.table(), null, null);
      Scanned filtered = scan(opened.table(), null, new TestFilter(1, value -> value >= 0));
      assertEquals(expected(i -> true), filtered.rows());
      assertEquals(0, filtered.metrics().rowsDroppedByPredicates());
      assertEquals(all.metrics().valuesDecoded(), filtered.metrics().valuesDecoded());
    }
  }

  @Test
  void noRowPassesAndNoBatchIsEmitted() {
    SyntheticScanTable.Opened opened = table();
    try (PageFile file = opened.file();
        opened) {
      Scanned all = scan(opened.table(), null, null);
      Scanned filtered = scan(opened.table(), null, new TestFilter(0, value -> value < 0));
      assertTrue(filtered.rows().isEmpty());
      assertEquals(ROWS, filtered.metrics().rowsDroppedByPredicates());
      assertEquals(ROWS, filtered.metrics().valuesDecoded(), "only the predicate column decodes");
      assertTrue(filtered.metrics().pagesRead() < all.metrics().pagesRead());
    }
  }

  @Test
  void aStringPredicateSlotDecodesAgainAtTheSurvivors() {
    SyntheticScanTable.Opened opened = table();
    try (PageFile file = opened.file();
        opened) {
      // Every non-null string starts with 'r', so the rows that pass are the non-null ones.
      Scanned filtered = scan(opened.table(), null, new TestFilter(2, value -> value == 'r'));
      assertEquals(expected(i -> i % 7 != 0), filtered.rows());
      assertEquals(ROWS - filtered.rows().size(), filtered.metrics().rowsDroppedByPredicates());
    }
  }

  @Test
  void aLaterStageDecodesItsSlotOnlyAtTheEarlierSurvivors() {
    SyntheticScanTable.Opened opened = table();
    try (PageFile file = opened.file();
        opened) {
      Scanned single = scan(opened.table(), null, new TestFilter(2, value -> value == 'r'));
      boolean[] seenNull = new boolean[1];
      Scanned staged = scan(opened.table(), null, new TwoStages(seenNull));
      assertEquals(expected(i -> i % 3 == 0 && i % 7 != 0), staged.rows());
      assertTrue(seenNull[0], "stage 1 sees the null strings of the stage-0 survivors");
      // The string slot decodes at a third of the rows, not at all of them.
      assertTrue(staged.metrics().valuesDecoded() < single.metrics().valuesDecoded());
    }
  }

  @Test
  void aDeclinedBatchAfterAFullyDroppedOneDecodesTheStringSlotAfresh() {
    SyntheticScanTable.Opened opened = table();
    try (PageFile file = opened.file();
        opened) {
      // The first 2048-row batch is dropped inside the same call that then decodes the second,
      // whose string slot must restart from an empty vector (a past failure on LDBC q08).
      Scanned filtered = scan(opened.table(), null, new DeclinesAfterFirst());
      assertEquals(expected(i -> i >= 2048), filtered.rows());
    }
  }

  @Test
  void theSemiMaskAppliesBeforeThePredicates() {
    SyntheticScanTable.Opened opened = table();
    try (PageFile file = opened.file();
        opened) {
      SemiMask mask = TestSemiMasks.create(ROWS - 1);
      for (int i = 0; i < ROWS; i += 5) {
        mask.mask(i);
      }
      mask.enable();
      Scanned filtered = scan(opened.table(), mask, new TestFilter(0, value -> value % 2 == 0));
      assertEquals(expected(i -> i % 5 == 0 && i % 2 == 0), filtered.rows());
      assertEquals(ROWS / 5 - filtered.rows().size(), filtered.metrics().rowsDroppedByPredicates());
      assertFalse(filtered.rows().isEmpty());
    }
  }
}
