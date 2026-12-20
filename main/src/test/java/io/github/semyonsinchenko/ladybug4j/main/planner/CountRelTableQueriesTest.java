package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The physical relationship-table count (processor relational-operators "Direct relationship-table
 * count"): a keyless one-hop count that the default sequence rewrites into {@code COUNT_REL_TABLE}
 * runs and equals the enumerated count, with deleted edges, multi-edges, self-loops and several
 * morsels of bound nodes, at one and several workers.
 */
@Timeout(300)
class CountRelTableQueriesTest {

  private static final int AS = 5000;
  private static final int BS = 40;

  private static InMemoryTables tables;
  private static InMemoryStorage storage;
  private static PlannerStatistics statistics;

  @BeforeAll
  static void openTables() {
    TestCatalog catalog =
        new TestCatalog()
            .node("A", "id", property("id", LogicalTypeId.INT64))
            .node("B", "id", property("id", LogicalTypeId.INT64))
            .node("C", "id", property("id", LogicalTypeId.INT64))
            .rel("AB", "A", "B")
            .rel("AC", "A", "C")
            .rel("BB", "B", "B");
    Object[] aIds = new Object[AS];
    for (int i = 0; i < AS; i++) {
      aIds[i] = (long) i;
    }
    Object[] bIds = new Object[BS];
    for (int i = 0; i < BS; i++) {
      bIds[i] = (long) i;
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("A", "id", aIds)
            .column("B", "id", bIds)
            .column("C", "id", new Object[] {0L, 1L, 2L});
    Random random = new Random(48);
    List<Integer> deleted = new ArrayList<>();
    for (int e = 0; e < 9000; e++) {
      int a = random.nextInt(AS);
      int b = random.nextInt(BS);
      builder.edge("AB", a, b);
      if (e % 3 == 0) {
        // A multi-edge: the same pair twice.
        builder.edge("AB", a, b);
        e++;
      }
      if (e % 17 == 0) {
        deleted.add(e);
      }
    }
    builder.deletedEdges("AB", deleted.stream().mapToInt(Integer::intValue).toArray());
    for (int e = 0; e < 700; e++) {
      builder.edge("AC", random.nextInt(AS), random.nextInt(3));
    }
    for (int b = 0; b < BS; b++) {
      // A self-loop on every fifth node.
      builder.edge("BB", b, b % 5 == 0 ? b : (b * 7 + 1) % BS);
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
    statistics = InMemoryStatistics.of(storage);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  /** A pass that keeps the plan, standing in for the relationship-count rewrite. */
  private static final OptimizerPass IDENTITY =
      new OptimizerPass() {
        @Override
        public String nativeName() {
          return "CountRelTableOptimizer";
        }

        @Override
        public boolean isNative() {
          return true;
        }

        @Override
        public Status status() {
          return Status.PLACEHOLDER;
        }

        @Override
        public LogicalOperator apply(LogicalOperator root, PassContext context) {
          return root;
        }
      };

  private static InMemoryQueries.Outcome run(String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
        storage,
        statistics,
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults(),
        sequence);
  }

  private static boolean counted(InMemoryQueries.Outcome outcome) {
    for (Pipeline pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.COUNT_REL_TABLE) {
          return true;
        }
      }
    }
    return false;
  }

  @Test
  void aOneHopCountEqualsTheEnumeratedCount() {
    List<String> queries =
        List.of(
            "MATCH (a:A)-[:AB]->(b:B) RETURN count(*)",
            "MATCH (b:B)<-[:AB]-(a:A) RETURN count(*)",
            "MATCH (a:A)-[r:AB]->(b:B) RETURN count(r)",
            // A second relationship table of the same bound table.
            "MATCH (a:A)-[:AC]->(c:C) RETURN count(*)",
            // Self-loops count once.
            "MATCH (x:B)-[:BB]->(y:B) RETURN count(*)");
    PassSequence enumerated =
        PassSequence.nativeOrder().replace("CountRelTableOptimizer", IDENTITY);
    for (String query : queries) {
      for (int threads : new int[] {1, 4}) {
        InMemoryQueries.Outcome direct = run(query, PassSequence.nativeOrder(), threads);
        InMemoryQueries.Outcome expected = run(query, enumerated, threads);
        assertTrue(counted(direct), query);
        assertTrue(!counted(expected), query);
        assertEquals(expected.rows(), direct.rows(), query + " at " + threads + " workers");
      }
    }
  }

  @Test
  void aCountOverAnEmptyTableIsZero() {
    InMemoryTables empty =
        InMemoryTables.builder(
                new TestCatalog()
                    .node("A", "id", property("id", LogicalTypeId.INT64))
                    .node("B", "id", property("id", LogicalTypeId.INT64))
                    .rel("AB", "A", "B"))
            .column("A", "id", new Object[] {1L})
            .column("B", "id", new Object[] {})
            .build();
    try (empty) {
      InMemoryStorage emptyStorage = InMemoryStorage.of(empty);
      InMemoryQueries.Outcome outcome =
          InMemoryQueries.execute(
              emptyStorage,
              InMemoryStatistics.of(emptyStorage),
              "MATCH (a:A)-[:AB]->(b:B) RETURN count(*)",
              ExecutionOptions.withThreads(2),
              CodegenOptions.defaults(),
              PassSequence.nativeOrder());
      assertTrue(counted(outcome));
      assertEquals(List.of(List.of(0L)), outcome.rows());
    }
  }

  @Test
  void anLsqbShapedOneHopCountOverANativeDatabaseEqualsTheEnumeratedCount() {
    for (int threads : new int[] {1, 4}) {
      try (Database database =
              Database.open(
                  NativeFixtures.benchmarkDatabase(),
                  DatabaseOptions.defaults().withExecution(ExecutionOptions.withThreads(threads)));
          Connection connection = database.connect()) {
        // count(p.ID) reads a property, so the default sequence enumerates it.
        long direct = count(connection, "MATCH (:Tag)<-[:hasInterest]-(p:Person) RETURN count(*)");
        long enumerated =
            count(connection, "MATCH (:Tag)<-[:hasInterest]-(p:Person) RETURN count(p.ID)");
        assertTrue(direct > 0);
        assertEquals(enumerated, direct, threads + " workers");
      }
    }
  }

  private static long count(Connection connection, String query) {
    try (QueryResults.Rows rows = QueryResults.materialize(connection.query(query))) {
      List<Object[]> values = rows.rows();
      assertEquals(1, values.size(), query);
      return ((Number) values.getFirst()[0]).longValue();
    }
  }
}
