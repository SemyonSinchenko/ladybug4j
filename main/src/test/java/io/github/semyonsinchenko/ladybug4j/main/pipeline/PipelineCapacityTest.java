package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 151.4, `processor/pipeline-runtime` "Vector capacity per pipeline": a pipeline with an
 * extend runs at 1,024 rows and says so in `EXPLAIN`, a scan-only pipeline keeps the execution
 * capacity, and results equal across execution capacities, so mixed capacities meet at the pipeline
 * boundaries.
 */
class PipelineCapacityTest {

  @Test
  void extendPipelinesUse1024RowsAndResultsDoNotChange() {
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel("E", "N", "N", property("w", LogicalTypeId.INT64));
    int nodes = 5000;
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    for (int i = 0; i < nodes; i++) {
      for (int d = 1; d <= 3; d++) {
        builder.edge("E", i, (i + d) % nodes, (long) (i % 7));
      }
    }
    try (InMemoryTables tables = builder.build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String filtered =
          "MATCH (a:N)-[e:E]->(b:N) WHERE e.w > 2 RETURN a.id % 10 AS k, count(*) ORDER BY k";
      for (Pipeline pipeline :
          InMemoryQueries.map(storage, InMemoryStatistics.of(storage), filtered).pipelines()) {
        assertTrue(!pipeline.boundNodeBatches(), "an extend that owns e.w > 2 keeps 2,048");
      }
      String query =
          "MATCH (a:N)-[e:E]->(b:N) WHERE b.id > 2 RETURN a.id % 10 AS k, count(*) ORDER BY k";
      PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
      int bound = 0;
      int other = 0;
      for (Pipeline pipeline : plan.pipelines()) {
        if (pipeline.boundNodeBatches()) {
          bound++;
          assertEquals(1024, pipeline.vectorCapacity(2048));
          assertEquals(512, pipeline.vectorCapacity(512));
        } else {
          other++;
          assertEquals(4096, pipeline.vectorCapacity(4096));
        }
      }
      assertTrue(bound >= 1 && other >= 1, plan.explain());
      for (String line : plan.explain().split("\n")) {
        if (line.startsWith("PIPELINE ")) {
          boolean extend = false;
          for (Pipeline pipeline : plan.pipelines()) {
            if (line.startsWith("PIPELINE " + pipeline.id() + " ")) {
              extend = pipeline.boundNodeBatches();
            }
          }
          assertEquals(extend, line.endsWith(" capacity=1024"), line);
        }
      }
      List<String> results = new ArrayList<>();
      for (int capacity : new int[] {1024, 2048, 4096, 8192}) {
        results.add(
            InMemoryQueries.execute(
                    storage, plan, ExecutionOptions.withThreads(4).withVectorCapacity(capacity))
                .toString());
      }
      for (String result : results) {
        assertEquals(results.getFirst(), result);
      }
    }
  }
}
