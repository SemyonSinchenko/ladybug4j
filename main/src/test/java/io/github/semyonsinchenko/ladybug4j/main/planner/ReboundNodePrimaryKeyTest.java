package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A primary-key equality on a node a later MATCH of the same part names again (an endpoint of a
 * recursive pattern here), written as an inline property map or as a {@code WHERE} conjunct, plans
 * as a primary-key scan without the lookup candidate it replaced, and returns the shortest path
 * length of the graph below: two paths of three hops between persons 10 and 13 (10 - 11 - 12 - 13
 * and 10 - 14 - 15 - 13), so length 3 either way.
 */
class ReboundNodePrimaryKeyTest {

  private static final InMemoryStorage STORAGE = storage();

  private static InMemoryStorage storage() {
    TestCatalog catalog =
        new TestCatalog()
            .node("Person", "ID", property("ID", LogicalTypeId.INT64))
            .rel(
                "knows",
                "Person",
                "Person",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY);
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("Person", "ID", 10L, 11L, 12L, 13L, 14L, 15L);
    int[][] edges = {{0, 1}, {1, 2}, {2, 3}, {0, 4}, {4, 5}, {5, 3}};
    for (int[] edge : edges) {
      builder.edge("knows", edge[0], edge[1]);
    }
    return InMemoryStorage.of(builder.build());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "MATCH (a:Person {ID: 10}), (b:Person {ID: 13}) MATCH p = (a)-[:knows* SHORTEST 1..10]-(b)"
            + " RETURN length(p)",
        "MATCH (a:Person {ID: 10}) MATCH p = (a)-[:knows* SHORTEST 1..10]-(b:Person {ID: 13})"
            + " RETURN length(p)",
        "MATCH p = (a:Person {ID: 10})-[:knows* SHORTEST 1..10]-(b:Person {ID: 13})"
            + " RETURN length(p)",
        "MATCH (a:Person), (b:Person) WHERE a.ID = 10 AND b.ID = 13"
            + " MATCH p = (a)-[:knows* SHORTEST 1..10]-(b) RETURN length(p)",
        "MATCH (b:Person {ID: 13}), (a:Person {ID: 10}) MATCH p = (b)-[:knows* SHORTEST 1..10]-(a)"
            + " RETURN length(p)"
      })
  void primaryKeyEndpointsPlanAndReturnTheShortestLength(String query) {
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), query);
    assertTrue(plan.explain().contains("PRIMARY_KEY_SCAN"), plan.explain());
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          List.of(List.of(3L)),
          InMemoryQueries.execute(STORAGE, plan, ExecutionOptions.withThreads(threads)),
          query + " at " + threads + " workers");
    }
  }
}
