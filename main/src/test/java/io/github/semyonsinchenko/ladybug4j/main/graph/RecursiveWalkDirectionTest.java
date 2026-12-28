package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A walk masked at both ends starts at the end with fewer masked nodes (the SNB BI 12 shape: many
 * filtered replies, few filtered thread roots). Graph: a reply tree of {@code NODES} messages where
 * message {@code i > 0} replies to {@code (i - 1) / 2}, stored in both directions.
 */
@Timeout(300)
class RecursiveWalkDirectionTest {

  private static final int NODES = 2000;

  private static final List<CodegenOptions> MODES =
      List.of(
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED),
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));

  private static InMemoryTables replyTree() {
    TestCatalog schema =
        new TestCatalog()
            .node("M", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "R",
                "M",
                "M",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE);
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("M", "id", ids);
    for (int i = 1; i < NODES; i++) {
      builder.edge("R", i, (i - 1) / 2);
    }
    return builder.build();
  }

  /** The walks from a reply {@code m} passing {@code reply} to a root passing {@code root}. */
  private static List<String> expected(IntPredicate reply, IntPredicate root, int upper) {
    List<String> rows = new ArrayList<>();
    for (int m = 0; m < NODES; m++) {
      if (!reply.test(m)) {
        continue;
      }
      int node = m;
      for (int length = 0; length <= upper; length++) {
        if (root.test(node)) {
          rows.add(List.of((long) m, (long) node, (long) length).toString());
        }
        if (node == 0) {
          break;
        }
        node = (node - 1) / 2;
      }
    }
    rows.sort(null);
    return rows;
  }

  private static long count(IntPredicate predicate) {
    return IntStream.range(0, NODES).filter(predicate).count();
  }

  private static String extendLine(String explain) {
    for (String line : explain.split("\n")) {
      if (line.contains(" RECURSIVE_EXTEND rel=")) {
        return line;
      }
    }
    throw new AssertionError("no recursive extend: " + explain);
  }

  private static int extendId(InMemoryQueries.Outcome outcome) {
    for (var pipeline : outcome.plan().pipelines()) {
      if (pipeline.sink().type().name().equals("RECURSIVE_EXTEND")) {
        return pipeline.sink().id();
      }
    }
    throw new AssertionError("no recursive extend");
  }

  /**
   * Whichever end the plan binds, the walk runs one source per node of the smaller masked end. With
   * estimates that hold, the plan already binds the smaller end; with predicates the estimator
   * prices at its default selectivity (many replies estimated few, three roots estimated many), the
   * plan binds the replies and the walk reverses to start at the roots.
   */
  @Test
  void aWalkMaskedAtBothEndsStartsAtTheSmallerEnd() {
    record Case(
        String reply, IntPredicate replies, String root, IntPredicate roots, int reversed) {}
    List<Case> cases =
        List.of(
            new Case("m.id >= 100", m -> m >= 100, "root.id < 3", r -> r < 3, 0),
            new Case("m.id >= 1990", m -> m >= 1990, "root.id < 1500", r -> r < 1500, 0),
            new Case(
                "m.id % 2 >= 0 AND m.id % 3 >= 0",
                m -> true, "root.id % 700 = 0", r -> r % 700 == 0, 1));
    try (InMemoryTables tables = replyTree()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      for (Case c : cases) {
        String query =
            "MATCH (m:M)-[r:R*0..12]->(root:M) WHERE "
                + c.reply()
                + " AND "
                + c.root()
                + " RETURN m.id, root.id, length(r)";
        long smaller = Math.min(count(c.replies()), count(c.roots()));
        for (CodegenOptions mode : MODES) {
          for (int threads : new int[] {1, 4}) {
            InMemoryQueries.Outcome outcome =
                InMemoryQueries.execute(
                    storage, statistics, query, ExecutionOptions.withThreads(threads), mode);
            String label = mode.mode() + ", " + threads + " workers: " + query;
            String plan = outcome.plan().explain();
            assertTrue(extendLine(plan).contains(" reversible"), label + "\n" + plan);
            List<String> rows = new ArrayList<>();
            for (List<Object> row : outcome.rows()) {
              rows.add(row.toString());
            }
            rows.sort(null);
            assertEquals(expected(c.replies(), c.roots(), 12), rows, label);
            int extend = extendId(outcome);
            assertEquals(
                c.reversed(),
                outcome.profile().get(QueryProfile.Metric.REVERSED_WALKS, extend),
                label + "\n" + plan);
            assertEquals(
                smaller,
                outcome.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, extend),
                label + "\n" + plan);
          }
        }
      }
    }
  }
}
