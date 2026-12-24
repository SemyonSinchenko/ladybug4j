package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * An unweighted shortest-path search whose destinations are bound by a filter ends after the level
 * that reaches the last of them: the rows equal a plain-Java breadth-first reference (length and,
 * for every tied path, their number), and the search reports fewer levels than the whole
 * breadth-first search from the same source.
 *
 * <p>The graph is a 40-node chain {@code 0 - 1 - ... - 39} with 20 seeded extra edges among nodes
 * 20 and above, and node 40 without edges, so node 0's search runs over more than 20 levels while
 * nearby destinations sit a few hops away.
 */
class ShortestPathDestinationStopTest {

  private static final int CHAIN = 40;
  private static final int NODES = 41;
  private static final int UPPER = 30;
  private static final int[][] EDGES = edges();

  private static int[][] edges() {
    List<int[]> edges = new ArrayList<>();
    for (int i = 0; i + 1 < CHAIN; i++) edges.add(new int[] {i, i + 1});
    Random random = new Random(103);
    for (int i = 0; i < 20; i++) {
      edges.add(new int[] {20 + random.nextInt(20), 20 + random.nextInt(20)});
    }
    return edges.toArray(int[][]::new);
  }

  private static InMemoryTables tables() {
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
                property("eid", LogicalTypeId.INT64));
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog).column("N", "id", ids);
    for (int e = 0; e < EDGES.length; e++) builder.edge("E", EDGES[e][0], EDGES[e][1], (long) e);
    return builder.build();
  }

  /**
   * Hop distance and the number of fewest-hop walks from {@code source}, by breadth-first search.
   */
  private static long[][] reference(int source, boolean undirected) {
    long[] distance = new long[NODES];
    long[] paths = new long[NODES];
    Arrays.fill(distance, -1);
    distance[source] = 0;
    paths[source] = 1;
    ArrayDeque<Integer> queue = new ArrayDeque<>(List.of(source));
    while (!queue.isEmpty()) {
      int node = queue.poll();
      for (int[] edge : EDGES) {
        for (int side = 0; side < (undirected ? 2 : 1); side++) {
          int from = side == 0 ? edge[0] : edge[1];
          int to = side == 0 ? edge[1] : edge[0];
          if (from != node) continue;
          if (distance[to] < 0) {
            distance[to] = distance[node] + 1;
            queue.add(to);
          }
          if (distance[to] == distance[node] + 1) paths[to] += paths[node];
        }
      }
    }
    return new long[][] {distance, paths};
  }

  private static int extendId(InMemoryQueries.Outcome outcome) {
    for (var pipeline : outcome.plan().pipelines()) {
      if (pipeline.sink().type().name().equals("RECURSIVE_EXTEND")) {
        return pipeline.sink().id();
      }
    }
    throw new AssertionError("no recursive extend in " + outcome.plan().explain());
  }

  private static InMemoryQueries.Outcome run(InMemoryStorage storage, String query, int threads) {
    return InMemoryQueries.execute(
        storage,
        InMemoryStatistics.of(storage),
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
  }

  private static long levels(InMemoryQueries.Outcome outcome) {
    return outcome.profile().get(QueryProfile.Metric.RECURSIVE_LEVELS, extendId(outcome));
  }

  @Test
  void boundDestinationsEndTheSearchWithTheReferenceResult() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      int[][] pairs = {{0, 3}, {0, 1}, {5, 9}, {0, 25}, {22, 35}, {0, 39}, {0, 40}, {7, 7}};
      for (boolean undirected : new boolean[] {false, true}) {
        String arrow = undirected ? "-" : "->";
        for (int[] pair : pairs) {
          long[][] expected = reference(pair[0], undirected);
          long distance = pair[1] == pair[0] ? -1 : expected[0][pair[1]];
          if (distance > UPPER) distance = -1;
          for (String kind : new String[] {"SHORTEST", "ALL SHORTEST"}) {
            String query =
                "MATCH (a:N {id: "
                    + pair[0]
                    + "}), (b:N {id: "
                    + pair[1]
                    + "}) MATCH (a)-[e:E* "
                    + kind
                    + " 1.."
                    + UPPER
                    + "]"
                    + arrow
                    + "(b) RETURN length(e), count(*);";
            List<Object> row =
                distance < 0
                    ? null
                    : List.of(distance, kind.startsWith("ALL") ? expected[1][pair[1]] : 1L);
            for (int threads : new int[] {1, 3}) {
              InMemoryQueries.Outcome outcome = run(storage, query, threads);
              List<List<Object>> rows = new ArrayList<>();
              for (List<Object> actual : outcome.rows()) {
                List<Object> normalized = new ArrayList<>();
                for (Object value : actual) normalized.add(((Number) value).longValue());
                rows.add(normalized);
              }
              assertEquals(row == null ? List.of() : List.of(row), rows, query);
              if (distance >= 0) {
                // Levels 0 to the destination's distance, and not one more.
                assertEquals(distance + 1, levels(outcome), query + ": levels");
              }
            }
          }
        }
      }
    }
  }

  /** Destinations that are not bound to a few nodes keep every level. */
  @Test
  void unboundDestinationsRunEveryLevel() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String query = "MATCH (a:N {id: 0})-[e:E* SHORTEST 1.." + UPPER + "]->(b:N) RETURN count(*);";
      long[] distance = reference(0, false)[0];
      long reached = 0;
      long eccentricity = 0;
      for (long d : distance) {
        if (d > 0 && d <= UPPER) reached++;
        eccentricity = Math.max(eccentricity, Math.min(d, UPPER));
      }
      InMemoryQueries.Outcome outcome = run(storage, query, 1);
      assertEquals(reached, ((Number) outcome.rows().getFirst().getFirst()).longValue());
      assertTrue(
          eccentricity > 20 && levels(outcome) >= eccentricity + 1, "levels " + levels(outcome));
    }
  }
}
