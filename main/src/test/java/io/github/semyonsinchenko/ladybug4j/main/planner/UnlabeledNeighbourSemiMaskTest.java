package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A semi mask on an unlabeled node reached by an extension covers the tables of the extension's
 * neighbour entries, not every node table the node's internal ID lists (SNB Interactive ic3 shape:
 * {@code (person)-[:KNOWS*1..2]-(friend)-[:IS_LOCATED_IN]->(city)}).
 */
@Timeout(300)
class UnlabeledNeighbourSemiMaskTest {

  private static final InMemoryTables TABLES = tables();

  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);

  @AfterAll
  static void close() {
    TABLES.close();
  }

  private static InMemoryTables tables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .node("Post", "id", property("id", LogicalTypeId.INT64))
            .node("Tag", "id", property("id", LogicalTypeId.INT64))
            .rel("KNOWS", "Person", "Person")
            .rel("IS_LOCATED_IN", "Person", "City")
            .rel("POST_LOCATED_IN", "Post", "City")
            .rel("HAS_TAG", "Post", "Tag")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    long[] people = new long[200];
    for (int i = 0; i < people.length; i++) {
      people[i] = i;
    }
    builder.column("Person", "id", boxed(people));
    builder.column("City", "id", 1000L, 1001L, 1002L);
    builder.column("Post", "id", 2000L, 2001L);
    builder.column("Tag", "id", 3000L);
    for (int i = 0; i < people.length; i++) {
      builder.edge("IS_LOCATED_IN", i, i % 3);
      builder.edge("KNOWS", i, (i + 1) % people.length);
      builder.edge("KNOWS", i, (i + 7) % people.length);
    }
    builder.edge("POST_LOCATED_IN", 0, 0);
    builder.edge("HAS_TAG", 0, 0);
    return builder.build();
  }

  private static Object[] boxed(long[] values) {
    Object[] result = new Object[values.length];
    for (int i = 0; i < values.length; i++) {
      result[i] = values[i];
    }
    return result;
  }

  private static void check(String cypher, List<List<Object>> expected) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(
            expected,
            InMemoryQueries.execute(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
                .rows(),
            cypher + " " + mode + " x" + threads);
      }
    }
  }

  @Test
  void anExtensionTargetUsesItsNeighbourEntries() {
    // Person 5 knows 6 and 12 and is known by 4 and 198: four friends, each in one city.
    check(
        "MATCH (p:Person {id: 5}) WITH p MATCH (p)-[:KNOWS]-(f)-[:IS_LOCATED_IN]->(c)"
            + " RETURN count(*)",
        List.of(List.of(4L)));
  }

  @Test
  void aRecursiveTargetUsesItsNeighbourEntries() {
    check(
        "MATCH (p:Person {id: 5}) WITH p MATCH (p)-[:KNOWS*1..2]-(f)-[:IS_LOCATED_IN]->(c)"
            + " WHERE NOT p = f WITH DISTINCT f RETURN count(*)",
        List.of(List.of(12L)));
  }
}
