package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The pipeline-runtime spec "Flat-key probes load chain heads per flatten run": flat-key hash
 * probes above a flatten, with keys in one chunk and in two flattened chunks, in mark and left
 * modes, return the hand-computed rows at 1 and 4 workers in every codegen mode.
 */
@Timeout(600)
class FlatProbeRunHeadsTest {

  static final int PEOPLE = 3_000;

  /** A mark probe keyed on two chunks, each under its own flatten. */
  static final String ANTI =
      "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P) WHERE NOT (a)-[:K]->(c) RETURN count(*)";

  /** Inner and left probes keyed on one flattened chunk. */
  static final String LEFT =
      "MATCH (a:P)-[:K]->(b:P) OPTIONAL MATCH (b)-[:L]->(m:M) RETURN count(*), count(m)";

  private static final InMemoryStorage STORAGE = storage(PEOPLE);

  /** The targets of person {@code person}'s K edges, with repeats. */
  static long[] knows(int person, int people) {
    long[] targets = new long[1 + person % 7];
    for (int out = 0; out < targets.length; out++) {
      targets[out] = (person * 31L + out * 17L + 1) % people;
    }
    return targets;
  }

  /** The number of L edges of person {@code person}. */
  static int likes(int person) {
    return person % 3 != 0 ? 2 : 0;
  }

  static InMemoryStorage storage(int people) {
    TestCatalog schema =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .node("M", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .rel("L", "P", "M");
    Object[] ids = new Object[people];
    for (int i = 0; i < people; i++) {
      ids[i] = (long) i;
    }
    int messages = people / 2;
    Object[] messageIds = new Object[messages];
    for (int i = 0; i < messages; i++) {
      messageIds[i] = (long) i;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema).column("P", "id", ids).column("M", "id", messageIds);
    for (int i = 0; i < people; i++) {
      for (long target : knows(i, people)) {
        tables.edge("K", i, target);
      }
      if (likes(i) > 0) {
        tables.edge("L", i, (i * 13L) % messages);
        tables.edge("L", i, (i * 5L + 1) % messages);
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static long expectedAnti() {
    long count = 0;
    for (int a = 0; a < PEOPLE; a++) {
      long[] fromA = knows(a, PEOPLE);
      for (long b : fromA) {
        for (long c : knows((int) b, PEOPLE)) {
          boolean edge = false;
          for (long target : fromA) {
            edge |= target == c;
          }
          if (!edge) {
            count++;
          }
        }
      }
    }
    return count;
  }

  private static List<Object> expectedLeft() {
    long rows = 0;
    long matches = 0;
    for (int a = 0; a < PEOPLE; a++) {
      for (long b : knows(a, PEOPLE)) {
        rows += Math.max(1, likes((int) b));
        matches += likes((int) b);
      }
    }
    return List.of(rows, matches);
  }

  private static void assertRows(String query, List<Object> expected) {
    for (int threads : new int[] {1, 4}) {
      for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
        InMemoryQueries.Outcome outcome =
            InMemoryQueries.execute(
                STORAGE,
                InMemoryStatistics.of(STORAGE),
                query,
                ExecutionOptions.withThreads(threads),
                CodegenOptions.defaults().withMode(mode));
        String where = query + " at " + threads + " workers in " + mode;
        assertEquals(List.of(expected), outcome.rows(), where);
        assertFlatProbeAboveFlatten(outcome, where);
      }
    }
  }

  private static void assertFlatProbeAboveFlatten(InMemoryQueries.Outcome outcome, String where) {
    boolean flatProbe = false;
    boolean flatten = false;
    for (int id = 0; id < outcome.plan().operatorCount(); id++) {
      PhysicalOperator operator = outcome.plan().operator(id);
      if (operator == null) {
        continue;
      }
      flatProbe |=
          operator.type() == PhysicalOperatorType.HASH_JOIN_PROBE
              && operator.describe().contains("key=flat");
      flatten |= operator.type() == PhysicalOperatorType.FLATTEN;
    }
    assertTrue(flatProbe && flatten, () -> where + "\n" + outcome.plan().explain());
  }

  @Test
  void aMarkProbeKeyedOnTwoFlattenedChunksReturnsTheHandCountedRows() {
    String explain =
        InMemoryQueries.execute(
                STORAGE,
                InMemoryStatistics.of(STORAGE),
                ANTI,
                ExecutionOptions.withThreads(1),
                CodegenOptions.defaults())
            .plan()
            .explain();
    assertTrue(explain.contains("join=MARK") && explain.contains("at [2:0, 1:0]"), explain);
    assertRows(ANTI, List.of(expectedAnti()));
  }

  @Test
  void innerAndLeftProbesKeyedOnOneFlattenedChunkReturnTheHandCountedRows() {
    assertRows(LEFT, expectedLeft());
  }
}
