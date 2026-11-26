package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * High-degree CSR lists of the native {@code csr-scan-db} through mapped pipelines (stage 19): each
 * forward list is emitted once in native adjacency order, as its committed capture holds it, and
 * both directions together hold the forward and backward captures with one and four workers.
 */
class CsrAdjacencyOrderTest {

  @SuppressWarnings("unchecked")
  private static List<String> expectedWeights(String direction, int node) {
    Path file =
        NativeFixtures.path(
            "csr-scan/csr-scan-db/knows-" + direction + "-list-" + node + ".expected.json");
    if (!java.nio.file.Files.isRegularFile(file)) {
      return List.of();
    }
    Map<String, Object> capture = (Map<String, Object>) BinderFixtures.MiniJson.parse(file);
    int column = ((List<Object>) capture.get("columns")).indexOf("e.w");
    List<String> weights = new ArrayList<>();
    for (Object row : (List<Object>) capture.get("rows")) {
      weights.add((String) ((List<Object>) row).get(column));
    }
    return weights;
  }

  @ParameterizedTest
  @CsvSource({"0", "1", "8", "10", "11", "3099"})
  void highDegreeListsAreEmittedOnceInAdjacencyOrder(int node) {
    try (PipelineFixture fixture = PipelineFixture.open(PipelineExecutionTest.csrDatabase())) {
      PhysicalPlan forward =
          fixture.map(
              "MATCH (a:person)-[e:knows]->(b:person) WHERE a.id = " + node + " RETURN e.w");
      PipelineFixture.Run run = fixture.execute(forward, 1);
      List<String> weights = new ArrayList<>();
      for (List<Object> row : run.rows()) {
        weights.add(row.get(0).toString());
      }
      assertEquals(expectedWeights("fwd", node), weights, "forward list of " + node);
      int extend = PipelineExecutionTest.first(forward, PhysicalOperatorType.SCAN_REL_TABLE).id();
      assertEquals(weights.size(), run.profile().get(QueryProfile.Metric.EXPANSIONS, extend));
      PhysicalPlan both =
          fixture.map("MATCH (a:person)-[e:knows]-(b:person) WHERE a.id = " + node + " RETURN e.w");
      List<String> expected = new ArrayList<>(expectedWeights("fwd", node));
      expected.addAll(expectedWeights("bwd", node));
      expected.sort(null);
      for (int threads : new int[] {1, 4}) {
        List<String> all = new ArrayList<>();
        for (List<Object> row : fixture.execute(both, threads).rows()) {
          all.add(row.get(0).toString());
        }
        all.sort(null);
        assertEquals(expected, all, "both directions of " + node);
      }
    }
  }
}
