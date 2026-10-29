package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds collected result tables from Java values for tests outside this package, through the same
 * row buffers, appends, and result transfer as the result collector.
 */
public final class CollectedTables {

  private CollectedTables() {}

  /**
   * A collected table with one worker table per element of {@code workers}. A worker table is one
   * array per column, all of the same length, whose element type follows the column's logical type:
   * {@code Long[]} for {@code INT64}, {@code Integer[]} for {@code INT32} and {@code DATE} (days),
   * {@code Boolean[]} for {@code BOOL}, {@code String[]} for {@code STRING}, and {@code
   * InternalId[]} for {@code INTERNAL_ID}; a {@code null} element is a null cell. Every buffer is
   * reserved by {@code governor}.
   */
  public static CollectedTable of(
      List<String> names,
      List<LogicalTypeId> types,
      List<List<Object[]>> workers,
      MemoryGovernor governor) {
    List<VectorLayout> layouts = new ArrayList<>(types.size());
    for (LogicalTypeId type : types) {
      layouts.add(layout(type));
    }
    List<RowBuffer> tables = new ArrayList<>();
    for (List<Object[]> worker : workers) {
      RowBuffer table =
          new RowBuffer(
              layouts, governor, MemoryScope.create("test sink " + tables.size(), ScopeRole.SINK));
      tables.add(table);
      append(table, layouts, types, worker, governor);
    }
    MemoryScope result = MemoryScope.create("test result", ScopeRole.RESULT);
    List<BufferLease> retains = new ArrayList<>();
    for (RowBuffer table : tables) {
      List<BufferLease> moved = table.scope().transferToResult(result);
      retains.addAll(moved);
      Map<Long, BufferLease> byAllocation = new HashMap<>();
      for (BufferLease retain : moved) {
        byAllocation.put(retain.allocationId(), retain);
      }
      table.adoptResultRetains(byAllocation);
      table.scope().close();
    }
    return new CollectedTable(names, types, tables, result, retains);
  }

  private static VectorLayout layout(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> VectorLayout.fixedWidth(8, true);
      case INT32, DATE -> VectorLayout.fixedWidth(4, true);
      case BOOL -> VectorLayout.booleanLayout(true);
      case STRING -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId(true);
      default -> throw new IllegalArgumentException("no test layout for " + type);
    };
  }

  private static void append(
      RowBuffer table,
      List<VectorLayout> layouts,
      List<LogicalTypeId> types,
      List<Object[]> columns,
      MemoryGovernor governor) {
    int rows = columns.isEmpty() ? 0 : columns.getFirst().length;
    int chunk = Limits.DEFAULT_VECTOR_CAPACITY;
    int[] positions = new int[chunk];
    for (int i = 0; i < chunk; i++) {
      positions[i] = i;
    }
    for (int start = 0; start < rows; start += chunk) {
      int count = Math.min(chunk, rows - start);
      try (MemoryScope vectors = MemoryScope.create("test vectors", ScopeRole.QUERY)) {
        DataChunkState state = DataChunkState.create(chunk, governor, vectors);
        List<ValueVector> vectorList = new ArrayList<>();
        try {
          VectorView[] views = new VectorView[columns.size()];
          for (int c = 0; c < columns.size(); c++) {
            ValueVector vector =
                ValueVector.allocate(layouts.get(c), chunk, state, governor, vectors);
            vectorList.add(vector);
            vector.setBaseAndCount(0, count);
            for (int i = 0; i < count; i++) {
              set(vector, types.get(c), columns.get(c)[start + i], i);
            }
            views[c] = vector.view();
          }
          table.append(views, new int[columns.size()], new int[][] {positions}, count);
        } finally {
          for (ValueVector vector : vectorList) {
            vector.close();
          }
          state.close();
        }
      }
    }
  }

  private static void set(ValueVector vector, LogicalTypeId type, Object value, int index) {
    if (value == null) {
      if (type == LogicalTypeId.STRING) {
        vector.appendUtf8(index, new byte[0]);
      }
      vector.setNull(index);
      return;
    }
    switch (type) {
      case INT64 -> vector.setLong(index, (Long) value);
      case INT32, DATE -> vector.setInt(index, (Integer) value);
      case BOOL -> vector.setBoolean(index, (Boolean) value);
      case STRING -> vector.appendUtf8(index, ((String) value).getBytes(StandardCharsets.UTF_8));
      case INTERNAL_ID -> vector.setId(index, (InternalId) value);
      default -> throw new IllegalArgumentException("no test value for " + type);
    }
  }
}
