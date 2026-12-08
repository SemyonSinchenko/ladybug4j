package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenVerificationException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 136 task 7.1, query-specific-simd "Operator stage verification": in verification mode
 * every generated operator stage is checked on every batch against the interpreted operator, so a
 * clean run returns the interpreted rows ("Clean verification run"), and the injected wrong result
 * fails the query with a verification error naming the operator ("Injected wrong aggregate
 * result"), for every stage kind.
 */
@Timeout(900)
class OperatorStageVerificationTest {

  private static final int N = 30_000;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DOUBLE),
                property("s", LogicalTypeId.STRING))
            .node(
                "O",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("K", "P", "P")
            .rel("S", "P", "O")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    Object[] doubles = new Object[N];
    Object[] strings = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 37);
      doubles[i] = i % 11 == 10 ? null : (i * 7919 % 1000) / 8.0 - 60;
      strings[i] = i % 13 == 12 ? null : "name " + (i % 29) + " with a long tail";
    }
    builder
        .column("P", "id", ids)
        .column("P", "grp", groups)
        .column("P", "d", doubles)
        .column("P", "s", strings);
    builder.column("O", "id", 0L, 1L, 2L).column("O", "name", "o0", "o1", "o2");
    for (int i = 0; i < N; i++) {
      builder.edge("K", i, (i * 7 + 1) % N);
      if (i % 5 == 0) {
        builder.edge("S", i, i % 3);
      }
    }
    return InMemoryStorage.of(builder.build());
  }

  private static InMemoryQueries.Outcome run(String query, CodegenOptions options, int threads) {
    // The top-k sinks get their stage only under the opt-in rule GeneratedTopK.
    return InMemoryQueries.execute(
        STORAGE,
        STATISTICS,
        query,
        ExecutionOptions.withThreads(threads),
        options,
        InMemoryQueries.generatedTopK());
  }

  private static CodegenOptions verifying() {
    return CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER).withVerify(true);
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : rows) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }

  @Test
  void aCleanVerificationRunReturnsTheInterpretedRows() {
    List<String> queries =
        List.of(
            "MATCH (a:P) RETURN a.grp, count(*), sum(a.id), avg(a.d), min(a.d), max(a.id),"
                + " count(a.s)",
            "MATCH (a:P) RETURN a.s, a.grp % 3, count(DISTINCT a.d), sum(a.d)",
            "MATCH (a:P) RETURN DISTINCT a.s, a.grp",
            "MATCH (a:P) RETURN a.grp % 2, count(*), sum(a.id * 2), min(a.d), max(a.d + 1.0)",
            "MATCH (a:P) RETURN a.id, a.s ORDER BY a.d DESC, a.s, a.id LIMIT 40",
            "MATCH (a:P) RETURN a.id ORDER BY a.grp, a.id DESC SKIP 5 LIMIT 3000",
            "MATCH (a:P) OPTIONAL MATCH (a)-[:S]->(o:O) RETURN a.grp, count(o.name)",
            "MATCH (a:P) WHERE EXISTS { MATCH (a)-[:S]->(:O) } RETURN a.grp, count(*)",
            "MATCH (a:P)-[:K]->(b:P) RETURN a.grp, count(*), sum(b.id), max(b.d)");
    for (String query : queries) {
      for (int threads : new int[] {1, 4}) {
        String where = query + " with " + threads + " workers";
        List<String> interpreted =
            sorted(
                run(
                        query,
                        CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED),
                        threads)
                    .rows());
        InMemoryQueries.Outcome verified = run(query, verifying(), threads);
        assertEquals(interpreted, sorted(verified.rows()), where);
        assertTrue(
            Pattern.compile("(AGGREGATE|DISTINCT|TOPK|BUILD|PROBE) #\\d+ status GENERATED")
                .matcher(verified.codegenReport())
                .find(),
            () -> where + "\n" + verified.codegenReport());
      }
    }
  }

  @Test
  void anInjectedWrongResultFailsNamingTheOperator() {
    List<String[]> cases =
        List.of(
            new String[] {"MATCH (a:P) RETURN a.grp, count(*)", "AGGREGATE"},
            new String[] {
              "MATCH (a:P)-[:K]->(b:P) RETURN a.grp, count(*), sum(b.id)", "(BUILD|PROBE|AGGREGATE)"
            },
            new String[] {"MATCH (a:P) RETURN DISTINCT a.grp", "DISTINCT"},
            new String[] {"MATCH (a:P) RETURN a.id ORDER BY a.grp, a.id LIMIT 5", "TOPK"},
            new String[] {
              "MATCH (a:P) OPTIONAL MATCH (a)-[:S]->(o:O) RETURN a.grp, count(o.name)",
              "(BUILD|PROBE|AGGREGATE)"
            });
    for (String[] c : cases) {
      String query = c[0];
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class,
              () ->
                  run(query, verifying().withFault(CodegenOptions.Fault.WRONG_OPERATOR_RESULT), 1),
              query);
      Throwable cause = failure;
      while (cause != null && !(cause instanceof CodegenVerificationException)) {
        cause = cause.getCause();
      }
      CodegenVerificationException mismatch =
          assertInstanceOf(CodegenVerificationException.class, cause, String.valueOf(failure));
      assertTrue(
          Pattern.compile(c[1] + " #\\d+: ").matcher(mismatch.getMessage()).find(),
          query + ": " + mismatch.getMessage());
    }
  }
}
