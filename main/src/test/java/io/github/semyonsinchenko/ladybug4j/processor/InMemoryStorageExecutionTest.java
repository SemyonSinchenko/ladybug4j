package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.CsrDeletesInMemory;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The scan, extend, and primary-key lookup operators run unchanged over in-memory tables: plans
 * over {@link InMemoryStorage} use the operator types of the same plans over the native view of the
 * fixture the data was transcribed from, and return hand-checked rows.
 */
class InMemoryStorageExecutionTest {

  private static List<PhysicalOperatorType> types(PhysicalPlan plan) {
    List<PhysicalOperatorType> types = new ArrayList<>();
    for (int id = 0; id < plan.operatorCount(); id++) {
      types.add(plan.operator(id).type());
    }
    return types;
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  private static void assertSameOperators(String query, List<PhysicalOperatorType> required) {
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    PhysicalPlan memory = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    try (PipelineFixture fixture =
        PipelineFixture.open(NativeFixtures.path("csr-scan/csr-deletes-db/csr-deletes-db"))) {
      assertEquals(types(fixture.map(query)), types(memory), query);
    }
    assertTrue(types(memory).containsAll(required), query + ": " + types(memory));
  }

  @Test
  void nodeScanAndExtendRunOverInMemoryTables() {
    String query = "MATCH (a:del)-[e:dr]->(b:del) RETURN a.id, e.w, b.id;";
    assertSameOperators(
        query, List.of(PhysicalOperatorType.SCAN_NODE_TABLE, PhysicalOperatorType.SCAN_REL_TABLE));
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    assertEquals(
        sorted(
            List.of(
                List.of(0L, 1L, 1L),
                List.of(0L, 2L, 2L),
                List.of(0L, 4L, 4L),
                List.of(0L, 5L, 5L),
                List.of(0L, 6L, 6L),
                List.of(0L, 7L, 7L),
                List.of(1L, 103L, 3L),
                List.of(1L, 104L, 4L),
                List.of(3L, 304L, 4L),
                List.of(4L, 405L, 5L),
                List.of(6L, 607L, 7L),
                List.of(6L, 608L, 8L))),
        sorted(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query)));
  }

  @Test
  void primaryKeyLookupAndExtendRunOverInMemoryTables() {
    String query = "MATCH (a:del)-[e:dr]->(b:del) WHERE a.id = 6 RETURN a.id, e.w, b.id;";
    assertSameOperators(
        query,
        List.of(
            PhysicalOperatorType.PRIMARY_KEY_SCAN_NODE_TABLE, PhysicalOperatorType.SCAN_REL_TABLE));
    InMemoryStorage storage = CsrDeletesInMemory.storage();
    assertEquals(
        sorted(List.of(List.of(6L, 607L, 7L), List.of(6L, 608L, 8L))),
        sorted(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query)));
  }
}
