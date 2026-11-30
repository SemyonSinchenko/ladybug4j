package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 135.17 D12, GQL {@code ACYCLIC}: no node appears twice in a path, its end nodes included.
 * Over seeded small multigraphs with cycles, self-loops and parallel edges, in every codegen mode
 * with 1 and 4 workers, forward, backward and undirected patterns of bounds 1..1 to 1..4 return
 * exactly the paths of a plain-Java reference that enumerates every walk and keeps those whose
 * nodes are pairwise distinct; on directed patterns every row's {@code is_acyclic(p)} is true.
 */
@Timeout(300)
class AcyclicDivergenceQueriesTest {

  private static final int NODES = 5;

  private static final List<CodegenOptions.Mode> MODES = List.of(CodegenOptions.Mode.values());

  private enum Direction {
    FWD("-[:E* ACYCLIC 1..%d]->"),
    BWD("<-[:E* ACYCLIC 1..%d]-"),
    BOTH("-[:E* ACYCLIC 1..%d]-");

    final String pattern;

    Direction(String pattern) {
      this.pattern = pattern;
    }
  }

  private static InMemoryTables build(List<int[]> edges) {
    TestCatalog catalog =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("w", LogicalTypeId.INT64));
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog).column("N", "id", ids);
    for (int e = 0; e < edges.size(); e++) {
      builder.edge("E", edges.get(e)[0], edges.get(e)[1], (long) e);
    }
    return builder.build();
  }

  /** A seeded multigraph: random edges, about one in four a self-loop, some doubled. */
  private static List<int[]> randomEdges(long seed) {
    Random random = new Random(seed);
    List<int[]> edges = new ArrayList<>();
    for (int e = 0; e < 2 * NODES; e++) {
      int from = random.nextInt(NODES);
      int to = random.nextInt(4) == 0 ? from : random.nextInt(NODES);
      edges.add(new int[] {from, to});
      if (random.nextInt(4) == 0) edges.add(new int[] {from, to});
    }
    return edges;
  }

  /** Every {@code a, b, length} of the reference, rendered and sorted. */
  private static List<String> reference(List<int[]> edges, Direction direction, int upper) {
    List<String> rows = new ArrayList<>();
    for (int source = 0; source < NODES; source++) {
      int[] path = new int[upper + 1];
      path[0] = source;
      walk(edges, direction, upper, path, 0, rows);
    }
    rows.sort(null);
    return rows;
  }

  private static void walk(
      List<int[]> edges, Direction direction, int upper, int[] path, int depth, List<String> out) {
    if (depth > 0 && distinct(path, depth)) out.add(path[0] + "," + path[depth] + "," + depth);
    if (depth == upper) return;
    for (int[] edge : edges) {
      if (direction != Direction.BWD && edge[0] == path[depth]) {
        path[depth + 1] = edge[1];
        walk(edges, direction, upper, path, depth + 1, out);
      }
      if (direction != Direction.FWD && edge[1] == path[depth]) {
        path[depth + 1] = edge[0];
        walk(edges, direction, upper, path, depth + 1, out);
      }
    }
  }

  private static boolean distinct(int[] path, int length) {
    for (int i = 0; i <= length; i++)
      for (int j = i + 1; j <= length; j++) if (path[i] == path[j]) return false;
    return true;
  }

  private static List<List<Object>> run(
      InMemoryStorage storage, String query, CodegenOptions.Mode mode, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    CodegenBackend backend =
        new CodegenBackend(
            CodegenOptions.defaults()
                .withMode(mode)
                .withAdaptiveTimeBudget(java.time.Duration.ZERO));
    try {
      StatementStages stages = backend.prepare(plan);
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("change 135.17 D12 queries", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                ExecutionOptions.withThreads(threads),
                stages.bindingsForExecution());
        ResultBatches.Drained table;
        try {
          table = ResultBatches.execute(scheduler, plan, context);
        } finally {
          scope.close();
        }
        try (table) {
          return PipelineFixture.rows(table);
        }
      } finally {
        assertEquals(0, governor.outstandingBytes(), query);
        governor.close();
      }
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }

  @Test
  void acyclicPathsEqualTheReferenceInEveryModeAndDirection() {
    int checkedRows = 0;
    for (long seed = 0; seed < 3; seed++) {
      List<int[]> edges = randomEdges(1351712L + seed);
      try (InMemoryTables tables = build(edges)) {
        InMemoryStorage storage = InMemoryStorage.of(tables);
        for (Direction direction : Direction.values()) {
          for (int upper = 1; upper <= 4; upper++) {
            List<String> expected = reference(edges, direction, upper);
            boolean directed = direction != Direction.BOTH;
            String query =
                "MATCH p = (a:N)"
                    + String.format(direction.pattern, upper)
                    + "(b:N) RETURN a.id, b.id, length(p)"
                    + (directed ? ", is_acyclic(p)" : "");
            for (CodegenOptions.Mode mode : MODES) {
              for (int threads : new int[] {1, 4}) {
                List<String> actual = new ArrayList<>();
                for (List<Object> row : run(storage, query, mode, threads)) {
                  actual.add(row.get(0) + "," + row.get(1) + "," + row.get(2));
                  if (directed) assertEquals(Boolean.TRUE, row.get(3), query + " " + row);
                }
                actual.sort(null);
                assertEquals(
                    expected, actual, "seed " + seed + " " + query + " " + mode + " x" + threads);
                checkedRows += actual.size();
              }
            }
          }
        }
      }
    }
    assertTrue(checkedRows > 0, "the seeded graphs have acyclic paths");
  }

  /** A self-loop path repeats its node, so a self-loop alone is no ACYCLIC path. */
  @Test
  void aSelfLoopIsNotAcyclic() {
    try (InMemoryTables tables = build(List.of(new int[] {0, 0}, new int[] {0, 1}))) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (CodegenOptions.Mode mode : MODES) {
        List<List<Object>> rows =
            run(
                storage,
                "MATCH p = (a:N)-[:E* ACYCLIC 1..3]->(b:N) WHERE a.id = 0 RETURN b.id, length(p)",
                mode,
                1);
        assertEquals(List.of(List.of(1L, 1L)), rows, mode.toString());
      }
    }
  }
}
