package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Timestamp vectors are 8-byte little-endian counts in the type's unit (vector-memory "Timestamp
 * values are INT64 ticks").
 */
class TimestampVectorTest {

  private static final List<LogicalTypeId> TIMESTAMPS =
      List.of(
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  /** 2020-01-01 00:00:01 UTC in each type's unit, in {@link #TIMESTAMPS} order. */
  private static final long[] UNITS = {
    1577836801000000L, 1577836801L, 1577836801000L, 1577836801000000000L, 1577836801000000L
  };

  @Test
  void oneInstantIsStoredInEachTypesUnit() {
    try (MemoryScope scope = MemoryScope.create("timestamps", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(1, governor, scope);
      for (int i = 0; i < TIMESTAMPS.size(); i++) {
        VectorLayout layout = NestedVectors.layoutOf(LogicalType.of(TIMESTAMPS.get(i)));
        assertEquals(8, layout.byteWidth(), TIMESTAMPS.get(i).name());
        ValueVector vector = ValueVector.allocate(layout, 1, state, governor, scope);
        vector.setLong(0, UNITS[i]);
        assertEquals(UNITS[i], vector.getLong(0), TIMESTAMPS.get(i).name());
        vector.close();
      }
    }
  }

  @Test
  void extremeValuesAreValues() {
    long[] values = {Long.MIN_VALUE, -1, 0, Long.MAX_VALUE};
    try (MemoryScope scope = MemoryScope.create("timestamp-ns", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      int rows = values.length + 1;
      DataChunkState state = DataChunkState.create(rows, governor, scope);
      VectorLayout layout = NestedVectors.layoutOf(LogicalType.of(LogicalTypeId.TIMESTAMP_NS));
      ValueVector vector = ValueVector.allocate(layout, rows, state, governor, scope);
      for (int row = 0; row < values.length; row++) {
        vector.setLong(row, values[row]);
      }
      vector.setNull(values.length);
      for (int row = 0; row < values.length; row++) {
        assertEquals(values[row], vector.getLong(row), "row " + row);
        assertFalse(vector.isNull(row), "row " + row);
      }
      assertTrue(vector.isNull(values.length));
      vector.close();
    }
  }
}
