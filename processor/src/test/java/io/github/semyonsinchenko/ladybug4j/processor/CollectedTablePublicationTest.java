package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The publication API of a collected table: retains outlive the table and return its bytes. */
class CollectedTablePublicationTest {

  private static final int ROWS = 5;

  /** A one-table result of an {@code INT64} column with a null and a {@code STRING} column. */
  private static CollectedTable collected(MemoryGovernor governor, MemoryScope vectors) {
    VectorLayout longs = VectorLayout.fixedWidth(8, true);
    VectorLayout strings = VectorLayout.utf8(true);
    DataChunkState state = DataChunkState.create(ROWS, governor, vectors);
    ValueVector ids = ValueVector.allocate(longs, ROWS, state, governor, vectors);
    ValueVector names = ValueVector.allocate(strings, ROWS, state, governor, vectors);
    MemoryScope sink = MemoryScope.create("sink", ScopeRole.SINK);
    RowBuffer buffer = new RowBuffer(List.of(longs, strings), governor, sink);
    try {
      ids.setBaseAndCount(0, ROWS);
      names.setBaseAndCount(0, ROWS);
      for (int i = 0; i < ROWS; i++) {
        ids.setLong(i, 10L * i);
        names.appendUtf8(i, ("name" + i).getBytes(StandardCharsets.UTF_8));
      }
      ids.setNull(3);
      int[] all = {0, 1, 2, 3, 4};
      buffer.append(
          new VectorView[] {ids.view(), names.view()}, new int[] {0, 0}, new int[][] {all}, ROWS);
    } finally {
      ids.close();
      names.close();
      state.close();
    }
    MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
    List<BufferLease> retains = sink.transferToResult(result);
    Map<Long, BufferLease> byAllocation = new HashMap<>();
    for (BufferLease retain : retains) {
      byAllocation.put(retain.allocationId(), retain);
    }
    buffer.adoptResultRetains(byAllocation);
    sink.close();
    return new CollectedTable(
        List.of("id", "name"),
        List.of(LogicalTypeId.INT64, LogicalTypeId.STRING),
        List.of(buffer),
        result,
        retains);
  }

  @Test
  void retainsKeepTheBytesReadableAfterCloseAndClosingThemReturnsTheBytes() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope vectors = MemoryScope.create("vectors", ScopeRole.QUERY)) {
      CollectedTable table = collected(governor, vectors);
      long retained = table.retainedBytes();
      List<CollectedTable.PublishedTable> published = table.publish();
      assertEquals(1, published.size());
      CollectedTable.PublishedTable worker = published.getFirst();
      assertEquals(ROWS, worker.rows());
      CollectedTable.PublishedColumn ids = worker.columns().get(0);
      CollectedTable.PublishedColumn names = worker.columns().get(1);
      assertEquals(CollectedTable.ColumnForm.FIXED, ids.form());
      assertEquals(8, ids.width());
      assertNull(ids.offsets());
      assertNull(ids.bytes());
      assertEquals(CollectedTable.ColumnForm.STRING, names.form());
      assertNotNull(names.offsets());
      assertEquals(25, names.stringBytes());
      assertTrue(ids.values().segment().isReadOnly());
      assertEquals(5, worker.retains().size(), "validity and values, validity, offsets, and bytes");

      long before = governor.outstandingBytes();
      table.close();
      assertEquals(before, governor.outstandingBytes(), "the retains keep the bytes accounted");
      // The governor scopes segments by owner: the retains keep the owners' arenas open.
      assertEquals(40L, ids.values().segment().get(NativeLayouts.LE_LONG, 32));
      assertEquals(
          0b10111, ids.validity().segment().get(ValueLayout.JAVA_BYTE, 0), "row 3 is null");
      assertEquals(25L, names.offsets().segment().get(NativeLayouts.LE_LONG, 8L * ROWS));
      assertEquals('n', names.bytes().segment().get(ValueLayout.JAVA_BYTE, 20));
      assertThrows(IllegalStateException.class, table::publish);

      for (PublicationRetain retain : worker.retains()) {
        retain.close();
      }
      assertEquals(before - retained, governor.outstandingBytes());
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void aSecondPublicationIsIndependent() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope vectors = MemoryScope.create("vectors", ScopeRole.QUERY)) {
      CollectedTable table = collected(governor, vectors);
      List<PublicationRetain> first = table.publish().getFirst().retains();
      List<PublicationRetain> second = table.publish().getFirst().retains();
      for (PublicationRetain retain : first) {
        retain.close();
      }
      table.close();
      assertTrue(governor.outstandingBytes() > 0);
      for (PublicationRetain retain : second) {
        retain.close();
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }
}
