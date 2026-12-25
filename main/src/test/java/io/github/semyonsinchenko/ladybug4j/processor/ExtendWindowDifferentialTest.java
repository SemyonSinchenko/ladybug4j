package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanRelTable;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The fused extend (bound group flattened in place, each bound node served as a range of one
 * decoded batch) against a row-by-row Java reference over a seeded graph: empty lists, short lists,
 * hubs at and around the batch capacity and longer than two batches, nullable edge properties, both
 * directions, two hops (unsorted bound batches), a scan predicate, grouping, an optional match and
 * a limit.
 */
class ExtendWindowDifferentialTest {

  private static final int NODES = 3000;
  private static final int[] HUBS = {7, 1500, 2999};
  private static final int[] HUB_DEGREES = {2048, 2049, 5000};

  private static InMemoryStorage storage;
  private static final List<long[]> EDGES = new ArrayList<>();
  private static final List<long[]> S_EDGES = new ArrayList<>();

  @BeforeAll
  static void build() {
    Random random = new Random(1351);
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel("R", "N", "N", property("w", LogicalTypeId.INT64))
            .rel("S", "N", "N", property("w", LogicalTypeId.INT64));
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    for (int src = 0; src < NODES; src++) {
      int degree = random.nextInt(4) == 0 ? 0 : random.nextInt(8);
      if (src == 11) {
        degree = 2047;
      }
      for (int h = 0; h < HUBS.length; h++) {
        if (HUBS[h] == src) {
          degree = HUB_DEGREES[h];
        }
      }
      for (int i = 0; i < degree; i++) {
        long dst = random.nextInt(NODES);
        long w = random.nextInt(1000);
        boolean nullW = random.nextInt(10) == 0;
        EDGES.add(new long[] {src, dst, nullW ? Long.MIN_VALUE : w});
      }
    }
    // The builder takes edges in relationship-offset order grouped by source.
    for (long[] edge : EDGES) {
      builder.edge("R", edge[0], edge[1], edge[2] == Long.MIN_VALUE ? null : edge[2]);
    }
    for (int src = 0; src < NODES; src += 3) {
      for (int i = 0; i < src % 5; i++) {
        long[] edge = {src, random.nextInt(NODES), random.nextInt(10) == 0 ? Long.MIN_VALUE : i};
        S_EDGES.add(edge);
        builder.edge("S", edge[0], edge[1], edge[2] == Long.MIN_VALUE ? null : edge[2]);
      }
    }
    storage = InMemoryStorage.of(builder.build());
  }

  private static List<List<Object>> run(String query) {
    return sorted(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), query));
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  /** Rows as text: aggregates return their own numeric types (a sum of INT64 is wider). */
  private static String text(List<List<Object>> rows) {
    return rows.toString();
  }

  private static Object w(long[] edge) {
    return edge[2] == Long.MIN_VALUE ? null : edge[2];
  }

  @Test
  void theFusedExtendIsMappedForSingleDirectionScans() {
    PhysicalPlan plan =
        InMemoryQueries.map(
            storage,
            InMemoryStatistics.of(storage),
            "MATCH (a:N)-[e:R]->(b:N) RETURN a.id, e.w, b.id;");
    boolean fused = false;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator instanceof ScanRelTable scan) {
        fused |= scan.flattensBound();
      }
      assertTrue(operator.type() != PhysicalOperatorType.FLATTEN, "no FLATTEN below the extend");
    }
    assertTrue(fused, "the extend flattens its bound group in place");
  }

  @Test
  void oneHopForward() {
    List<List<Object>> expected = new ArrayList<>();
    for (long[] edge : EDGES) {
      expected.add(java.util.Arrays.asList(edge[0], w(edge), edge[1]));
    }
    assertEquals(sorted(expected), run("MATCH (a:N)-[e:R]->(b:N) RETURN a.id, e.w, b.id;"));
  }

  @Test
  void oneHopBackward() {
    List<List<Object>> expected = new ArrayList<>();
    for (long[] edge : EDGES) {
      expected.add(List.of(edge[1], edge[0]));
    }
    assertEquals(sorted(expected), run("MATCH (a:N)<-[e:R]-(b:N) RETURN a.id, b.id;"));
  }

  @Test
  void scanPredicateOnTheEdgeProperty() {
    long expected = EDGES.stream().filter(e -> e[2] != Long.MIN_VALUE && e[2] > 700).count();
    assertEquals(
        List.of(List.of(expected)),
        run("MATCH (a:N)-[e:R]->(b:N) WHERE e.w > 700 RETURN count(*);"));
  }

  /** Edges of {@code edges} whose weight passes {@code keep}; a null weight never passes. */
  private static long count(List<long[]> edges, java.util.function.LongPredicate keep) {
    return edges.stream().filter(e -> e[2] != Long.MIN_VALUE && keep.test(e[2])).count();
  }

  @Test
  void ownedPredicatesInBothDirectionsAndUndirected() {
    long kept = count(EDGES, w -> w < 300);
    assertEquals(
        List.of(List.of(kept)), run("MATCH (a:N)<-[e:R]-(b:N) WHERE e.w < 300 RETURN count(*);"));
    assertEquals(
        List.of(List.of(2 * kept)),
        run("MATCH (a:N)-[e:R]-(b:N) WHERE e.w < 300 RETURN count(*);"));
  }

  @Test
  void anUnselectiveOwnedPredicateIsAppliedToEveryBatch() {
    long kept = count(EDGES, w -> w > 50);
    assertEquals(
        List.of(List.of(kept)), run("MATCH (a:N)-[e:R]->(b:N) WHERE e.w > 50 RETURN count(*);"));
  }

  @Test
  void anOwnedNullTestKeepsOnlyNullWeights() {
    long nulls = EDGES.stream().filter(e -> e[2] == Long.MIN_VALUE).count();
    assertTrue(nulls > 0, "the graph has null weights");
    assertEquals(
        List.of(List.of(nulls)),
        run("MATCH (a:N)-[e:R]->(b:N) WHERE e.w IS NULL RETURN count(*);"));
  }

  @Test
  void ownedPredicatesOnBothHopsOfATwoHopPattern() {
    List<List<long[]>> outgoing = new ArrayList<>();
    for (int i = 0; i < NODES; i++) {
      outgoing.add(new ArrayList<>());
    }
    for (long[] edge : EDGES) {
      outgoing.get((int) edge[0]).add(edge);
    }
    long paths = 0;
    for (long[] first : EDGES) {
      if (first[2] == Long.MIN_VALUE || first[2] >= 500) {
        continue;
      }
      for (long[] second : outgoing.get((int) first[1])) {
        if (second[2] != Long.MIN_VALUE && second[2] > 900) {
          paths++;
        }
      }
    }
    assertEquals(
        List.of(List.of(paths)),
        run(
            "MATCH (a:N)-[e:R]->(b:N)-[f:R]->(c:N) WHERE e.w < 500 AND f.w > 900 "
                + "RETURN count(*);"));
  }

  @Test
  void ownedPredicatesOverTwoRelationshipTables() {
    long kept = count(EDGES, w -> w < 2) + count(S_EDGES, w -> w < 2);
    assertEquals(
        List.of(List.of(kept)), run("MATCH (a:N)-[e:R|S]->(b:N) WHERE e.w < 2 RETURN count(*);"));
  }

  @Test
  void groupedPerBoundNode() {
    long[] counts = new long[NODES];
    long[] sums = new long[NODES];
    boolean[] anyWeight = new boolean[NODES];
    for (long[] edge : EDGES) {
      counts[(int) edge[0]]++;
      if (edge[2] != Long.MIN_VALUE) {
        sums[(int) edge[0]] += edge[2];
        anyWeight[(int) edge[0]] = true;
      }
    }
    List<List<Object>> expected = new ArrayList<>();
    for (int node = 0; node < NODES; node++) {
      if (counts[node] > 0) {
        expected.add(
            java.util.Arrays.asList(
                (long) node, counts[node], anyWeight[node] ? sums[node] : null));
      }
    }
    assertEquals(
        text(sorted(expected)),
        text(run("MATCH (a:N)-[e:R]->(b:N) RETURN a.id, count(*), sum(e.w);")));
  }

  @Test
  void twoHopsOverUnsortedBoundBatches() {
    long[] outDegree = new long[NODES];
    for (long[] edge : EDGES) {
      outDegree[(int) edge[0]]++;
    }
    long paths = 0;
    long endSum = 0;
    List<List<Long>> adjacency = new ArrayList<>();
    for (int i = 0; i < NODES; i++) {
      adjacency.add(new ArrayList<>());
    }
    for (long[] edge : EDGES) {
      adjacency.get((int) edge[0]).add(edge[1]);
    }
    for (long[] edge : EDGES) {
      for (long c : adjacency.get((int) edge[1])) {
        paths++;
        endSum += c;
      }
    }
    assertEquals(
        text(List.of(List.of(paths, endSum))),
        text(run("MATCH (a:N)-[:R]->(b:N)-[:R]->(c:N) RETURN count(*), sum(c.id);")));
  }

  @Test
  void bothDirectionsUseThePerNodePath() {
    assertEquals(
        List.of(List.of(2L * EDGES.size())), run("MATCH (a:N)-[e:R]-(b:N) RETURN count(*);"));
  }

  @Test
  void optionalMatchKeepsNodesWithoutNeighbours() {
    long[] counts = new long[NODES];
    for (long[] edge : EDGES) {
      counts[(int) edge[0]]++;
    }
    long rows = 0;
    for (int node = 0; node < NODES; node++) {
      rows += Math.max(1, counts[node]);
    }
    assertEquals(
        List.of(List.of(rows)),
        run("MATCH (a:N) OPTIONAL MATCH (a)-[e:R]->(b:N) RETURN count(*);"));
  }

  @Test
  void limitStopsInsideAWindow() {
    List<List<Object>> rows =
        InMemoryQueries.execute(
            storage,
            InMemoryStatistics.of(storage),
            "MATCH (a:N)-[e:R]->(b:N) RETURN a.id, b.id LIMIT 37;");
    assertEquals(37, rows.size());
  }
}
