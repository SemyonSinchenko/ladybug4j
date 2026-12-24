package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Bound runs: chained extends of one flat bound node (a star around {@code x}) capture the parents
 * their upstream extend serves at once and serve each requested parent as a range of shared decoded
 * batches. Results against a row-by-row Java reference over a seeded graph with empty lists, short
 * lists, lists at and around the batch capacity and longer than two batches (parents spanning
 * batches, served again after an intermediate hop), one and four workers, grouping, a limit, an
 * optional match and a null bound node.
 */
class BoundRunDifferentialTest {

  private static final int NODES = 3000;

  private static InMemoryStorage storage;
  private static List<List<Integer>> outR;
  private static List<List<Integer>> outS;
  private static List<List<Integer>> outT;
  private static List<List<Integer>> inT;
  private static List<List<Integer>> outU;

  @BeforeAll
  static void build() {
    Random random = new Random(106);
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel("R", "N", "N")
            .rel("S", "N", "N")
            .rel("T", "N", "N")
            .rel("U", "N", "N");
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    outR = lists();
    outS = lists();
    outT = lists();
    inT = lists();
    outU = lists();
    for (int src = 0; src < NODES; src++) {
      int r = random.nextInt(4) == 0 ? 0 : 1 + random.nextInt(4);
      int s = random.nextInt(3) == 0 ? 0 : 1 + random.nextInt(5);
      int t = random.nextInt(5) == 0 ? 0 : 1 + random.nextInt(3);
      // Hubs at, around and well past a batch of 2,048 children.
      if (src == 40 || src == 41) {
        s = 2047 + (src - 40);
      }
      if (src == 1200) {
        s = 5000;
      }
      if (src == 2999) {
        t = 4100;
      }
      for (int i = 0; i < r; i++) {
        addEdge(builder, "R", outR, null, src, random.nextInt(NODES));
      }
      for (int i = 0; i < s; i++) {
        addEdge(builder, "S", outS, null, src, random.nextInt(NODES));
      }
      for (int i = 0; i < t; i++) {
        addEdge(builder, "T", outT, inT, src, random.nextInt(NODES));
      }
      if (src % 7 == 0) {
        addEdge(builder, "U", outU, null, src, random.nextInt(NODES));
      }
    }
    storage = InMemoryStorage.of(builder.build());
  }

  private static List<List<Integer>> lists() {
    List<List<Integer>> lists = new ArrayList<>();
    for (int i = 0; i < NODES; i++) {
      lists.add(new ArrayList<>());
    }
    return lists;
  }

  private static void addEdge(
      InMemoryTables.Builder builder,
      String rel,
      List<List<Integer>> out,
      List<List<Integer>> in,
      int src,
      int dst) {
    builder.edge(rel, src, dst);
    out.get(src).add(dst);
    if (in != null) {
      in.get(dst).add(src);
    }
  }

  private static InMemoryQueries.Outcome execute(String query, int threads) {
    return InMemoryQueries.execute(
        storage,
        InMemoryStatistics.of(storage),
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  private static long runs(InMemoryQueries.Outcome outcome) {
    return outcome.profile().total(QueryProfile.Metric.BOUND_RUNS);
  }

  @Test
  void aStarCountMatchesAtOneAndFourWorkers() {
    long expected = 0;
    for (int x = 0; x < NODES; x++) {
      expected += (long) outR.get(x).size() * outS.get(x).size() * inT.get(x).size();
    }
    String query = "MATCH (x:N)-[:R]->(a:N), (x)-[:S]->(b:N), (x)<-[:T]-(c:N) RETURN count(*);";
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome outcome = execute(query, threads);
      assertEquals(List.of(List.of(expected)), outcome.rows(), threads + " workers");
      assertTrue(
          runs(outcome) > 0, "the chained extends serve bound runs\n" + outcome.plan().explain());
    }
  }

  @Test
  void starRowsMatchRowByRow() {
    List<List<Object>> expected = new ArrayList<>();
    for (int x = 0; x < NODES; x++) {
      for (int a : outR.get(x)) {
        for (int b : outS.get(x)) {
          expected.add(Arrays.asList((long) x, (long) a, (long) b));
        }
      }
    }
    String query = "MATCH (x:N)-[:R]->(a:N), (x)-[:S]->(b:N) RETURN x.id, a.id, b.id;";
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome outcome = execute(query, threads);
      assertEquals(sorted(expected), sorted(outcome.rows()), threads + " workers");
      assertTrue(runs(outcome) > 0, "the chained extend serves bound runs");
    }
  }

  @Test
  void anIntermediateHopRepeatsTheBoundNode() {
    long expected = 0;
    for (int x = 0; x < NODES; x++) {
      long hop = 0;
      for (int a : outR.get(x)) {
        hop += outS.get(a).size();
      }
      expected += hop * outT.get(x).size() * outS.get(x).size();
    }
    assertEquals(
        List.of(List.of(expected)),
        execute(
                "MATCH (x:N)-[:R]->(a:N)-[:S]->(d:N), (x)-[:T]->(c:N), (x)-[:S]->(e:N) "
                    + "RETURN count(*);",
                1)
            .rows());
  }

  @Test
  void groupedCountsPerBoundNode() {
    List<List<Object>> expected = new ArrayList<>();
    for (int x = 0; x < NODES; x++) {
      long count = (long) outR.get(x).size() * outS.get(x).size() * outT.get(x).size();
      if (count > 0) {
        expected.add(List.of((long) x, count));
      }
    }
    assertEquals(
        sorted(expected),
        sorted(
            execute(
                    "MATCH (x:N)-[:R]->(a:N), (x)-[:S]->(b:N), (x)-[:T]->(c:N) "
                        + "RETURN x.id, count(*);",
                    4)
                .rows()));
  }

  @Test
  void aLimitStopsEarlyWithValidRows() {
    Set<List<Object>> valid = new HashSet<>();
    for (int x = 0; x < NODES; x++) {
      for (int a : outR.get(x)) {
        for (int b : outS.get(x)) {
          valid.add(Arrays.asList((long) x, (long) a, (long) b));
        }
      }
    }
    List<List<Object>> rows =
        execute("MATCH (x:N)-[:R]->(a:N), (x)-[:S]->(b:N) RETURN x.id, a.id, b.id LIMIT 100;", 1)
            .rows();
    assertEquals(100, rows.size());
    for (List<Object> row : rows) {
      assertTrue(valid.contains(row), "row " + row);
    }
  }

  @Test
  void anOptionalStarKeepsUnmatchedBoundNodes() {
    long expected = 0;
    for (int x = 0; x < NODES; x++) {
      long product = (long) outR.get(x).size() * outS.get(x).size();
      expected += product > 0 ? product : 1;
    }
    assertEquals(
        List.of(List.of(expected)),
        execute("MATCH (x:N) OPTIONAL MATCH (x)-[:R]->(a:N), (x)-[:S]->(b:N) RETURN count(*);", 4)
            .rows());
  }

  @Test
  void aNullBoundNodeHasNoNeighbours() {
    // (y) is null for six of seven x; the star around y then contributes the optional row only.
    long expected = 0;
    for (int x = 0; x < NODES; x++) {
      if (outU.get(x).isEmpty()) {
        expected++;
        continue;
      }
      for (int y : outU.get(x)) {
        long product = (long) outR.get(y).size() * outS.get(y).size();
        expected += product > 0 ? product : 1;
      }
    }
    assertEquals(
        List.of(List.of(expected)),
        execute(
                "MATCH (x:N) OPTIONAL MATCH (x)-[:U]->(y:N) "
                    + "OPTIONAL MATCH (y)-[:R]->(a:N), (y)-[:S]->(b:N) RETURN count(*);",
                1)
            .rows());
  }
}
