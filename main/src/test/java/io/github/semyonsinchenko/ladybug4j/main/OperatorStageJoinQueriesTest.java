package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 136 task 3.3, id-hash-join spec "Every join mode and variant": queries whose plans hold
 * inner, left, mark and count hash joins return the interpreted rows in eager mode with 1 and 4
 * workers; every build reports a generated key hash stage, every unflat-key probe one too, and each
 * generated operator counts its generated rows.
 */
@Timeout(900)
class OperatorStageJoinQueriesTest {

  private static final int N = 3000;

  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64))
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
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
    }
    builder.column("P", "id", ids).column("P", "grp", groups);
    builder.column("O", "id", 0L, 1L, 2L).column("O", "name", "o0", "o1", "o2");
    for (int i = 0; i < N; i++) {
      if (i % 3 != 2) {
        builder.edge("K", i, (i * 7 + 1) % N);
      }
      if (i % 5 == 0) {
        builder.edge("S", i, i % 3);
      }
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static InMemoryQueries.Outcome run(String query, CodegenOptions.Mode mode, int threads) {
    return InMemoryQueries.executeRepeatedly(
            storage,
            InMemoryStatistics.of(storage),
            query,
            ParameterValues.empty(),
            ExecutionOptions.withThreads(threads),
            CodegenOptions.defaults().withMode(mode),
            1)
        .getFirst();
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : rows) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }

  /**
   * Task 4.3, hash-aggregate spec "Factorized count and sum generated": aggregates over a
   * factorized neighbour group, grouped by a flat key and ungrouped, return the interpreted rows in
   * eager mode; the grouped sink runs generated and copies no more bytes than the interpreted sink,
   * and the ungrouped one, with no computed argument to fuse, keeps its interpreted update.
   */
  @Test
  void factorizedAggregatesFoldTheMultiplicityWithoutFlattening() {
    List<String> queries =
        List.of(
            "MATCH (a:P)-[:K]->(b:P) RETURN a.grp, count(*), count(b.grp), sum(b.id), avg(b.id),"
                + " min(b.id), max(b.grp)",
            "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P) RETURN a.grp, count(*), sum(c.id), min(b.id)",
            "MATCH (a:P)-[:K]->(b:P) RETURN count(*), sum(b.id), avg(b.grp), max(b.id)");
    for (String query : queries) {
      for (int threads : new int[] {1, 4}) {
        String where = query + " with " + threads + " workers";
        InMemoryQueries.Outcome interpreted = run(query, CodegenOptions.Mode.INTERPRETED, threads);
        InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, threads);
        assertEquals(sorted(interpreted.rows()), sorted(eager.rows()), where);
        int sink = -1;
        for (int id = 0; id < eager.plan().operatorCount(); id++) {
          PhysicalOperator operator = eager.plan().operator(id);
          if (operator != null
              && operator.type() == PhysicalOperatorType.AGGREGATE
              && operator.isSink()) {
            sink = id;
          }
        }
        int aggregate = sink;
        assertTrue(aggregate >= 0, where);
        if (query.contains("RETURN count(*)")) {
          assertFalse(
              eager.codegenReport().contains("AGGREGATE #" + aggregate + " "),
              () -> where + "\n" + eager.codegenReport());
          continue;
        }
        assertTrue(
            eager.codegenReport().contains("AGGREGATE #" + aggregate + " status GENERATED"),
            () -> where + "\n" + eager.codegenReport());
        assertTrue(
            eager.profile().get(QueryProfile.Metric.GENERATED_BATCHES, aggregate) > 0, where);
        assertEquals(
            interpreted.profile().get(QueryProfile.Metric.BYTES_COPIED, aggregate),
            eager.profile().get(QueryProfile.Metric.BYTES_COPIED, aggregate),
            where);
      }
    }
  }

  @Test
  void everyJoinModeReturnsTheInterpretedRowsWithGeneratedKeyHashing() {
    List<String> queries =
        List.of(
            "MATCH (a:P) OPTIONAL MATCH (a)-[:S]->(o:O) RETURN a.id, o.name",
            "MATCH (a:P) WHERE EXISTS { MATCH (a)-[:S]->(:O) } RETURN a.id",
            "MATCH (a:P) RETURN a.id, COUNT { MATCH (a)-[:K]->(:P) }",
            "MATCH (a:P)-[:K]->(b:P) WITH b MATCH (b)-[:S]->(o:O) RETURN b.id, o.name",
            "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P) WHERE a.grp = c.grp RETURN count(*)",
            "MATCH (a:P)-[:S]->(o:O)<-[:S]-(b:P) WHERE a.id < b.id RETURN count(*)");
    int builds = 0;
    int probes = 0;
    List<String> joinModes = new ArrayList<>();
    for (String query : queries) {
      for (int threads : new int[] {1, 4}) {
        String where = query + " with " + threads + " workers";
        InMemoryQueries.Outcome interpreted = run(query, CodegenOptions.Mode.INTERPRETED, threads);
        InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, threads);
        assertEquals(sorted(interpreted.rows()), sorted(eager.rows()), where);
        assertEquals(interpreted.plan().explain(), eager.plan().explain(), where);
        QueryProfile profile = eager.profile();
        for (int id = 0; id < eager.plan().operatorCount(); id++) {
          PhysicalOperator operator = eager.plan().operator(id);
          if (operator == null) {
            continue;
          }
          String report = eager.codegenReport();
          if (operator.type() == PhysicalOperatorType.HASH_JOIN_BUILD) {
            builds++;
            assertTrue(
                report.contains("BUILD #" + id + " status GENERATED"), () -> where + "\n" + report);
            assertEquals(
                profile.get(QueryProfile.Metric.GENERATED_BATCHES, id),
                profile.get(QueryProfile.Metric.BATCHES, id),
                where);
          }
          if (operator.type() == PhysicalOperatorType.HASH_JOIN_PROBE) {
            String description = operator.describe();
            // An inner probe prints no join mode.
            joinModes.add(
                description.contains("join=")
                    ? description.replaceAll(".*join=(\\w+).*", "$1")
                    : "INNER");
            if (description.contains("key=unflat")) {
              probes++;
              assertTrue(
                  report.contains("PROBE #" + id + " status GENERATED"),
                  () -> where + "\n" + report);
            }
          }
        }
      }
    }
    assertTrue(builds > 0, "the queries plan hash-join builds");
    assertTrue(probes > 0, "some probe hashes an unflat key");
    assertTrue(
        new java.util.HashSet<>(joinModes).containsAll(List.of("INNER", "LEFT", "MARK", "COUNT")),
        joinModes::toString);
  }
}
