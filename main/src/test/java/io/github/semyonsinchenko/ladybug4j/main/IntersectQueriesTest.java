package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Change 141: a cycle closed through an intersection returns the rows of the same query closed
 * through a hash join and of a brute-force count over the edge list, with triangles, self-loops,
 * parallel edges, nodes without neighbours, a hub whose list spans several build batches, and a
 * cross product of parallel edges larger than one batch, with one and four workers; spilled
 * intersect builds are read back or fail with the memory diagnostic.
 */
@Timeout(600)
class IntersectQueriesTest {

  private static final int N = 3_000;
  private static final int PARALLEL = 60;
  // Internal IDs, not properties: with the nodes' properties projected, the statistics-free
  // enumeration of this graph retains no intersection plan.
  private static final String TRIANGLES =
      "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P), (a)-[:K]->(c) RETURN ID(a), ID(b), ID(c)";

  private static final List<int[]> EDGES = edges();
  private static final InMemoryStorage STORAGE = storage(N, EDGES);
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  @TempDir Path spillRoot;

  /**
   * Each node {@code i} below {@code N - 100} points to {@code i + 1}, {@code i + 2} and {@code i +
   * 3}; every seventh repeats its edge to {@code i + 2}, every fiftieth has a self-loop; node 0
   * points to every other node; node 1 has {@link #PARALLEL} parallel edges to 3, and node 2 as
   * many to 3; the last 100 nodes point nowhere.
   */
  private static List<int[]> edges() {
    List<int[]> edges = new ArrayList<>();
    for (int i = 0; i < N - 100; i++) {
      for (int step = 1; step <= 3; step++) {
        edges.add(new int[] {i, (i + step) % N});
      }
      if (i % 7 == 0) {
        edges.add(new int[] {i, (i + 2) % N});
      }
      if (i % 50 == 0) {
        edges.add(new int[] {i, i});
      }
    }
    for (int j = 4; j < N; j++) {
      edges.add(new int[] {0, j});
    }
    for (int k = 0; k < PARALLEL; k++) {
      edges.add(new int[] {1, 3});
      edges.add(new int[] {2, 3});
    }
    return edges;
  }

  private static InMemoryStorage storage(int nodes, List<int[]> edges) {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
    }
    builder.column("P", "id", ids);
    for (int[] edge : edges) {
      builder.edge("K", edge[0], edge[1]);
    }
    return InMemoryStorage.of(builder.build());
  }

  /** Every directed triangle {@code a->b->c, a->c} of {@code edges}, one row per edge triple. */
  private static List<String> bruteForceTriangles(int nodes, List<int[]> edges) {
    List<List<Integer>> out = new ArrayList<>();
    List<Map<Integer, Integer>> multiplicity = new ArrayList<>();
    for (int i = 0; i < nodes; i++) {
      out.add(new ArrayList<>());
      multiplicity.add(new HashMap<>());
    }
    for (int[] edge : edges) {
      out.get(edge[0]).add(edge[1]);
      multiplicity.get(edge[0]).merge(edge[1], 1, Integer::sum);
    }
    List<String> rows = new ArrayList<>();
    for (int a = 0; a < nodes; a++) {
      for (int b : out.get(a)) {
        for (int c : out.get(b)) {
          int closing = multiplicity.get(a).getOrDefault(c, 0);
          for (int k = 0; k < closing; k++) {
            rows.add(List.of((long) a, (long) b, (long) c).toString());
          }
        }
      }
    }
    rows.sort(null);
    return rows;
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> out = new ArrayList<>();
    for (List<Object> row : rows) {
      out.add(row.toString());
    }
    out.sort(null);
    return out;
  }

  private static boolean intersects(LogicalOperator plan) {
    if (plan instanceof LogicalOperator.Intersect) {
      return true;
    }
    for (LogicalOperator child : plan.children()) {
      if (intersects(child)) {
        return true;
      }
    }
    return false;
  }

  private static PhysicalPlan intersectionPlan(InMemoryStorage storage, String query) {
    PhysicalPlan plan =
        InMemoryQueries.mapJoinOrder(
            storage, InMemoryStatistics.of(storage), query, IntersectQueriesTest::intersects);
    assertTrue(count(plan, PhysicalOperatorType.INTERSECT) == 1, plan.explain());
    return plan;
  }

  private static int count(PhysicalPlan plan, PhysicalOperatorType type) {
    int count = 0;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator != null && operator.type() == type) {
        count++;
      }
    }
    return count;
  }

  @Test
  void trianglesEqualTheHashJoinClosureAndTheBruteForceCount() {
    int triangles = bruteForceTriangles(N, EDGES).size();
    PhysicalPlan hashJoin =
        InMemoryQueries.mapJoinOrder(STORAGE, STATISTICS, TRIANGLES, plan -> !intersects(plan));
    assertEquals(0, count(hashJoin, PhysicalOperatorType.INTERSECT), hashJoin.explain());
    PhysicalPlan intersection = intersectionPlan(STORAGE, TRIANGLES);
    List<String> expected =
        sorted(InMemoryQueries.execute(STORAGE, hashJoin, ExecutionOptions.withThreads(1)));
    assertEquals(triangles, expected.size(), hashJoin.explain());
    for (int threads : new int[] {1, 4}) {
      ExecutionOptions options = ExecutionOptions.withThreads(threads);
      assertEquals(
          expected,
          sorted(InMemoryQueries.execute(STORAGE, hashJoin, options)),
          "hash join, " + threads + " workers");
      assertEquals(
          expected,
          sorted(InMemoryQueries.execute(STORAGE, intersection, options)),
          intersection.explain() + "\n" + threads + " workers");
    }
  }

  @Test
  void countsAndRelationshipIdsKeepEveryPairOfParallelEdges() {
    String count = "MATCH (a:P)-[e1:K]->(b:P)-[e2:K]->(c:P), (a)-[e3:K]->(c) RETURN count(*)";
    List<String> expected = bruteForceTriangles(N, EDGES);
    PhysicalPlan plan = intersectionPlan(STORAGE, count);
    String ids =
        "MATCH (a:P)-[e1:K]->(b:P)-[e2:K]->(c:P), (a)-[e3:K]->(c)"
            + " WHERE a.id = 1 AND c.id = 3 RETURN ID(e2), ID(e3)";
    PhysicalPlan idPlan = intersectionPlan(STORAGE, ids);
    for (int threads : new int[] {1, 4}) {
      ExecutionOptions options = ExecutionOptions.withThreads(threads);
      assertEquals(
          List.of(List.of((long) expected.size())),
          InMemoryQueries.execute(STORAGE, plan, options),
          plan.explain());
      // 1->2->3 closed by 1->3: 61 edges 2->3 and 61 edges 1->3 (one step edge each plus the
      // parallel ones), every pair once, more rows than one batch.
      int pairCount = (PARALLEL + 1) * (PARALLEL + 1);
      List<String> pairs = sorted(InMemoryQueries.execute(STORAGE, idPlan, options));
      assertEquals(pairCount, pairs.size(), idPlan.explain());
      assertEquals(pairCount, new java.util.HashSet<>(pairs).size(), "distinct pairs");
    }
  }

  /** The native v0.22.1 defect reproduction (design D2): 4 rows, where native returns 2. */
  @Test
  void parallelEdgesGiveTheCypherCount() {
    List<int[]> edges = List.of(new int[] {0, 1}, new int[] {1, 2}, new int[] {1, 2});
    List<int[]> all = new ArrayList<>(edges);
    all.add(new int[] {0, 2});
    all.add(new int[] {0, 2});
    InMemoryStorage storage = storage(3, all);
    String count = "MATCH (a:P)-[e1:K]->(b:P)-[e2:K]->(c:P), (a)-[e3:K]->(c) RETURN count(*)";
    assertEquals(
        List.of(List.of(4L)),
        InMemoryQueries.execute(
            storage, intersectionPlan(storage, count), ExecutionOptions.withThreads(1)));
  }

  /**
   * A large intersect build over {@code K} (three edges per node) next to a small one over {@code
   * S} (one edge per ten nodes), intersected on {@code b}, with four workers: under small limits
   * the builds spill and the read-back fails with the memory diagnostic (a spilled build needs its
   * bytes back, design D5), a larger limit returns the rows; nothing is left behind either way.
   */
  @Test
  void spilledBuildsAreReadBackOrFailWithTheMemoryDiagnostic() {
    int nodes = 200_000;
    CatalogSnapshot catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .rel("S", "P", "P")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
      for (int step = 1; step <= 3; step++) {
        builder.edge("K", i, (i + step) % nodes);
      }
      if (i % 10 == 0) {
        builder.edge("S", i, i + 1);
      }
    }
    builder.column("P", "id", ids);
    InMemoryStorage storage = InMemoryStorage.of(builder.build());
    String count = "MATCH (a:P)-[:S]->(b:P)-[:K]->(c:P), (a)-[:K]->(c) RETURN count(*)";
    // Without SIP, so no probe-to-build accumulate holds the probe side; intersected on b.
    PhysicalPlan plan =
        InMemoryQueries.mapJoinOrder(
            storage,
            InMemoryStatistics.of(storage),
            count,
            candidate -> intersectsOn(candidate, "b"),
            false);
    ExecutionOptions options = ExecutionOptions.withThreads(4);
    List<List<Object>> expected = InMemoryQueries.execute(storage, plan, options);
    // Each a with an S edge to a + 1 closes through c = a + 2 and c = a + 3.
    assertEquals(List.of(List.of(2L * (nodes / 10))), expected, plan.explain());
    long spilledAndFailed = 0;
    int returned = 0;
    for (long mib : new long[] {12, 20, 64}) {
      ExecutionContext[] started = {null};
      try {
        List<List<Object>> actual =
            InMemoryQueries.executeSpilling(
                storage,
                plan,
                options,
                InMemoryQueries.Spilling.of(spillRoot, mib << 20)
                    .onStart(context -> started[0] = context),
                profile -> {});
        assertEquals(expected, actual, mib + " MiB");
        returned++;
      } catch (QueryExecutionException failure) {
        assertEquals("LBJ-processor-memory-limit", failure.diagnosticId(), failure.toString());
        spilledAndFailed += buildTotal(plan, started[0].profile());
      }
      assertNoSpillFiles();
    }
    assertTrue(spilledAndFailed > 0, "small limits spill the builds before the read-back fails");
    assertTrue(returned > 0, "a larger limit returns the rows");
  }

  private static boolean intersectsOn(LogicalOperator plan, String node) {
    if (plan instanceof LogicalOperator.Intersect intersect) {
      return intersect.intersectNodeId().render().startsWith(node + ".");
    }
    for (LogicalOperator child : plan.children()) {
      if (intersectsOn(child, node)) {
        return true;
      }
    }
    return false;
  }

  private static long buildTotal(PhysicalPlan plan, QueryProfile profile) {
    long total = 0;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator != null && operator.type() == PhysicalOperatorType.INTERSECT_BUILD) {
        total += profile.get(QueryProfile.Metric.SPILLED_RUNS, id);
      }
    }
    return total;
  }

  private void assertNoSpillFiles() {
    try (Stream<Path> files = Files.walk(spillRoot)) {
      assertEquals(List.of(), files.filter(Files::isRegularFile).toList(), "spill files left");
    } catch (IOException failure) {
      throw new AssertionError(failure);
    }
  }
}
