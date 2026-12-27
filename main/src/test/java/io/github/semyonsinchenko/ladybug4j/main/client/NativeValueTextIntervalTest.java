package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Stored intervals, top level and nested, render through {@link NativeValueText} as native's {@code
 * lbug_value_to_string} printed them in the fixture's {@code api-captures.json}.
 */
class NativeValueTextIntervalTest {

  private static final Path FIXTURE = NativeFixtures.path("node-scan/interval-db");

  @SuppressWarnings("unchecked")
  private static Map<String, Object> capture(String label) {
    Map<String, Object> captures =
        (Map<String, Object>) BinderFixtures.MiniJson.parse(FIXTURE.resolve("api-captures.json"));
    return (Map<String, Object>) ((Map<String, Object>) captures.get("results")).get(label);
  }

  @Test
  @SuppressWarnings("unchecked")
  void capturedTopLevelCellsRenderAsNativeText() {
    MemoryGovernor governor = new MemoryGovernor(1L << 24, new MemoryMetrics());
    int checked = 0;
    for (String label : List.of("top-level-N", "rel-R", "list-leaves", "map-leaves")) {
      List<Object> rows = (List<Object>) capture(label).get("rows");
      for (Object row : rows) {
        List<Object> cells = (List<Object>) row;
        List<Object> cell = (List<Object>) cells.getLast();
        // Native crashes formatting micros of INT64_MIN, so such a cell has no captured text.
        if (cell == null || cell.get(3) == null) {
          continue;
        }
        try (MemoryScope scope = MemoryScope.create("interval-text", ScopeRole.WORKER)) {
          DataChunkState state = DataChunkState.create(1, governor, scope);
          try (ValueVector vector =
              ValueVector.allocate(
                  VectorLayout.forPhysicalType(PhysicalTypeId.INTERVAL),
                  1,
                  state,
                  governor,
                  scope)) {
            vector.setInt128(
                0,
                IntervalMath.word0(
                    ((Number) cell.get(0)).intValue(), ((Number) cell.get(1)).intValue()),
                ((Number) cell.get(2)).longValue());
            vector.setBaseAndCount(0, 1);
            assertEquals(
                cell.get(3),
                NativeValueText.render(vector.view(), 0, LogicalType.of(LogicalTypeId.INTERVAL)),
                label);
            checked++;
          } finally {
            state.close();
          }
        }
      }
    }
    assertTrue(checked > 1000, checked + " cells");
  }

  /** The nested capture covers LIST, ARRAY, STRUCT, MAP and UNION of intervals. */
  @Test
  @SuppressWarnings("unchecked")
  void capturedNestedCellsRenderAsNativeText() {
    List<Object> expected = (List<Object>) capture("nested-text-N").get("rows");
    List<List<String>> actual = new ArrayList<>();
    try (Database database =
            Database.open(FIXTURE.resolve("interval-db"), DatabaseOptions.defaults());
        Connection connection = database.connect();
        QueryResult result =
            connection.query(
                "MATCH (n:N) RETURN n.id, n.li, n.ai, n.si, n.mi, n.ui ORDER BY n.id")) {
      ResultBatch batch;
      while ((batch = result.next()) != null) {
        try (ResultBatch current = batch) {
          for (int row = 0; row < current.rowCount(); row++) {
            List<String> cells = new ArrayList<>();
            cells.add(Long.toString(current.getLong(row, 0)));
            for (int column = 1; column < current.columnCount(); column++) {
              cells.add(
                  current.isNull(row, column)
                      ? null
                      : NativeValueText.render(
                          current.nestedView(column), row, current.columnLogicalType(column)));
            }
            actual.add(cells);
          }
        }
      }
    }
    assertEquals(expected.size(), actual.size());
    for (int row = 0; row < actual.size(); row++) {
      assertEquals(expected.get(row), actual.get(row), "row " + row);
    }
  }
}
