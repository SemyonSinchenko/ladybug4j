package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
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
   * without an aggregate diagnostic. A query still needing an operator of a later change fails with
   * that operator's diagnostic: intersect (q30).
   */
  @Test
  void ldbcAggregateShapesMapWithoutAnAggregateDiagnostic() {
    for (int query : new int[] {12, 13, 14, 15, 16, 18, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29}) {
      try {
        PhysicalPlan plan = fixture.map(PipelineFixture.benchmarkQuery(query));
        boolean aggregate = false;
        for (int id = 0; id < plan.operatorCount(); id++) {
          aggregate |= plan.operator(id).type() == PhysicalOperatorType.AGGREGATE;
        }
        assertTrue(aggregate, "q" + query + " maps an aggregate\n" + plan.explain());
      } catch (UnsupportedFeatureException unsupported) {
        assertNotEquals("LBJ-processor-aggregate", unsupported.diagnosticId(), "q" + query);
        assertEquals("LBJ-processor-intersect", unsupported.diagnosticId(), "q" + query);
      }
    }
  }

  @Test
  void anAggregateQueryExecutesAndAnIntersectionStillFailsAtMapping() {
    // No place of the data is named Berlin, so q12 counts no comment.
    PhysicalPlan q12 = fixture.map(PipelineFixture.benchmarkQuery(12));
    assertEquals(List.of(List.of("0")), NativeOracleTest.render(fixture.executeInAllModes(q12, 4)));
    // Cost-based join order offers no intersection until change 141, so q30 closes its triangle
    // through a hash join and runs; the LDBC compatibility suite compares it with native.
    PhysicalPlan q30 = fixture.map(PipelineFixture.benchmarkQuery(30));
    assertEquals(1, NativeOracleTest.render(fixture.executeInAllModes(q30, 4)).size());
    // COUNT(DISTINCT c.ID) counts c._ID, so no hash join for c.ID sits above the intersection, as
    // in native v0.22.1: the fragment is the intersection itself.
    LogicalPlan forced = fixture.optimizeWithIntersection(PipelineFixture.benchmarkQuery(30));
    LogicalOperator intersection =
        PhysicalMappingTest.find(
            forced.root(), operator -> operator.type() == LogicalOperatorType.INTERSECT);
    assertNotNull(intersection);
    UnsupportedFeatureException intersect =
        assertThrows(UnsupportedFeatureException.class, () -> fixture.mapFragment(intersection));
    assertEquals("LBJ-processor-intersect", intersect.diagnosticId());
    UnsupportedFeatureException whole =
        assertThrows(
            UnsupportedFeatureException.class, () -> PhysicalMapper.map(forced, fixture.storage));
    assertEquals("LBJ-processor-intersect", whole.diagnosticId());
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
