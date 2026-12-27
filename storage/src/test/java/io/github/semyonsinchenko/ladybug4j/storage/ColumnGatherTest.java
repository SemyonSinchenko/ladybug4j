package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@link Column#gatherValues} groups consecutive positions by segment page: one pin per group,
 * values equal to the authored column across segment and page boundaries, and no pin left behind
 * after success or failure.
 */
class ColumnGatherTest {

  private static final int ROWS = 10_000;
  private static final int SEGMENTS = 3;

  @TempDir Path dir;

  private static long valueOf(int row) {
    return row * 7L - 3;
  }

  @ParameterizedTest
  @EnumSource(
      value = SyntheticScanTable.SegmentCodec.class,
      names = {"BITPACKED", "UNCOMPRESSED"})
  void groupsPinOncePerSegmentPage(SyntheticScanTable.SegmentCodec codec) throws Exception {
    long[] values = new long[ROWS];
    for (int i = 0; i < ROWS; i++) {
      values[i] = valueOf(i);
    }
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("gather")
            .segmentsPerChunk(SEGMENTS)
            .column("v", SyntheticScanTable.INT64_TYPE, values, null, codec)
            .build(dir);
    MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
    ScanMetrics metrics = new ScanMetrics();
    try (opened;
        MemoryScope scope = MemoryScope.create("column-gather", ScopeRole.WORKER);
        PagePins pins = new PagePins(opened.cache(), 4, metrics);
        Arena arena = Arena.ofConfined()) {
      StorageMetadata.ColumnChunk chunk =
          opened.storage().nodeGroups().get(0).checkpointed().body().chunks().get(0);
      Column column =
          Column.open(
              "gather", 0, "v", SyntheticScanTable.INT64_TYPE, chunk, pins, null, ROWS, metrics);
      List<Column.Segment> segments = column.segmentsView();
      assertEquals(SEGMENTS, segments.size());
      long segmentRows = segments.get(1).startValue();
      long valuesPerPage = segments.get(0).valuesPerPage();
      // Out of order, across a page boundary, across a segment boundary, and repeated pages.
      long[] positions = {
        5,
        6,
        valuesPerPage - 1,
        valuesPerPage,
        valuesPerPage + 1,
        segmentRows - 1,
        segmentRows,
        segmentRows + 1,
        ROWS - 1,
        20,
        21,
        2 * segmentRows + valuesPerPage,
        ROWS - 2
      };
      int groups = 0;
      long previousKey = -1;
      for (long position : positions) {
        int segment = (int) (position / segmentRows);
        // Bit-packed segments derive their own bit width, so each has its own page geometry.
        long key =
            segment * 1_000_000L
                + (position - segment * segmentRows) / segments.get(segment).valuesPerPage();
        if (key != previousKey) {
          groups++;
          previousKey = key;
        }
      }
      MemorySegment slots = arena.allocate((long) positions.length * 8);
      for (int i = 0; i < positions.length; i++) {
        slots.set(NativeLayouts.LE_LONG, (long) i * 8, positions[i]);
      }
      long pinsBefore = metrics.pagePins();
      long decodedBefore = metrics.valuesDecoded();
      column.gatherValues(slots, positions.length, slots);
      for (int i = 0; i < positions.length; i++) {
        assertEquals(
            valueOf((int) positions[i]),
            slots.get(NativeLayouts.LE_LONG, (long) i * 8),
            "position " + positions[i]);
      }
      assertEquals(groups, metrics.pagePins() - pinsBefore, "one pin per page group");
      assertEquals(positions.length, metrics.valuesDecoded() - decodedBefore);
      assertEquals(0, pins.outstandingPins());

      slots.set(NativeLayouts.LE_LONG, 0, 5);
      slots.set(NativeLayouts.LE_LONG, 8, segmentRows);
      slots.set(NativeLayouts.LE_LONG, 16, ROWS);
      assertThrows(FormatException.class, () -> column.gatherValues(slots, 3, slots));
      assertEquals(0, pins.outstandingPins());
      pins.endWindow();
    }
  }
}
