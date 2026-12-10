package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The LDBC aggregate shapes and ordered plans of the native-oracle check (changes 43 and 45) over
 * the in-memory {@link BenchmarkData}: every LDBC regression query with an aggregate maps without
 * an aggregate diagnostic, q12 and q30 execute while a forced intersection fails at mapping, and an
 * {@code ORDER BY} over a nullable column puts its nulls last ascending and first descending. The
 * comparisons with native's captured results are in {@link NativeOracleTest}.
 */
class BenchmarkShapesTest {

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.inMemory(BenchmarkData.standard());
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  /**
   * Change 43 "LDBC aggregate shapes run": every LDBC regression query with an aggregate maps
   * without an aggregate diagnostic.
   */
  @Test
  void ldbcAggregateShapesMapWithoutAnAggregateDiagnostic() {
    for (int query : new int[] {12, 13, 14, 15, 16, 18, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29}) {
      PhysicalPlan plan = fixture.map(PipelineFixture.benchmarkQuery(query));
      boolean aggregate = false;
      for (int id = 0; id < plan.operatorCount(); id++) {
        aggregate |= plan.operator(id).type() == PhysicalOperatorType.AGGREGATE;
      }
      assertTrue(aggregate, "q" + query + " maps an aggregate\n" + plan.explain());
    }
  }

  /**
   * Change 141: q30 runs with the cost-based plan and with a forced intersection plan, and both
   * return its one row.
   */
  @Test
  void anAggregateQueryAndAnIntersectionExecute() {
    // No place of the data is named Berlin, so q12 counts no comment.
    PhysicalPlan q12 = fixture.map(PipelineFixture.benchmarkQuery(12));
    assertEquals(List.of(List.of("0")), NativeOracleTest.render(fixture.executeInAllModes(q12, 4)));
    PhysicalPlan q30 = fixture.map(PipelineFixture.benchmarkQuery(30));
    List<List<Object>> expected = NativeOracleTest.render(fixture.executeInAllModes(q30, 4));
    assertEquals(1, expected.size());
    LogicalPlan forced = fixture.optimizeWithIntersection(PipelineFixture.benchmarkQuery(30));
    assertNotNull(
        PhysicalMappingTest.find(
            forced.root(), operator -> operator.type() == LogicalOperatorType.INTERSECT));
    PhysicalPlan intersected = PhysicalMapper.map(forced, fixture.storage);
    for (int workers : new int[] {1, 4}) {
      assertEquals(
          expected,
          NativeOracleTest.render(fixture.executeInAllModes(intersected, workers)),
          intersected.explain());
    }
  }

  /** Change 45 "Nulls last ascending" and "Nulls first descending" over Person.birthday. */
  @Test
  void nullsLastAscendingAndFirstDescending() {
    Map<String, String> queries =
        Map.of(
            "order-nullable-asc",
            "MATCH (p:Person) RETURN p.ID, p.birthday ORDER BY p.birthday;",
            "order-nullable-desc",
            "MATCH (p:Person) RETURN p.ID, p.birthday ORDER BY p.birthday DESC;");
    for (String name : List.of("order-nullable-asc", "order-nullable-desc")) {
      PhysicalPlan plan = fixture.map(queries.get(name));
      for (int threads : new int[] {1, 4}) {
        List<List<Object>> rows = NativeOracleTest.render(fixture.execute(plan, threads));
        int firstNull = -1;
        int lastNull = -1;
        for (int i = 0; i < rows.size(); i++) {
          if (rows.get(i).get(1) == null) {
            firstNull = firstNull < 0 ? i : firstNull;
            lastNull = i;
          }
        }
        assertTrue(firstNull >= 0, name + ": the data has people without a birthday");
        if (name.endsWith("asc")) {
          assertEquals(rows.size() - 1, lastNull, name + ": nulls last");
        } else {
          assertEquals(0, firstNull, name + ": nulls first");
        }
        assertEquals(lastNull - firstNull + 1, countNulls(rows), name + ": nulls are adjacent");
      }
    }
  }

  private static long countNulls(List<List<Object>> rows) {
    return rows.stream().filter(row -> row.get(1) == null).count();
  }
}
