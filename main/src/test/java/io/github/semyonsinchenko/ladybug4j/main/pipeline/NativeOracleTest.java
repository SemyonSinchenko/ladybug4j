package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * The native-oracle check (stage 19 tasks 1.3 and 6.3, stage 20 task 5.2): every query of {@code
 * fixtures/native-v47/pipeline/pipeline-fixture-manifest.json}, including the ID-keyed hash-join
 * and semi-masker queries, maps without a deferred operator (each {@code hj-} query to at least one
 * hash join and one semi masker), and its result multiset with 1 and 4 workers equals the result
 * the released {@code liblbug} v0.21.1 returned on the same database, rendered as the native value
 * printer renders it, {@code INT128} sums exactly and {@code DOUBLE} averages with six decimals.
 * The {@code agg-} queries (change 43) cover the runnable LDBC aggregate shapes and grouped,
 * ungrouped, {@code DISTINCT}, factorized, and empty-input aggregates. The {@code distinct-}
 * queries (change 44) cover the LDBC distinct shapes and single-key, multi-key, null-key,
 * factorized, over-aggregate, empty-input, and capped distincts; a capped entry names its uncapped
 * entry and is compared by row count, pairwise-distinct rows, and inclusion in the uncapped entry's
 * rows, since native's choice of rows under a limit without {@code ORDER BY} is not a contract. A
 * query still needing an intersect fails at prepare with that operator's diagnostic.
 */
class NativeOracleTest {

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.benchmark();
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  @SuppressWarnings("unchecked")
  static List<Map<String, Object>> results() {
    Map<String, Object> manifest =
        (Map<String, Object>)
            BinderFixtures.MiniJson.parse(
                PipelineFixture.fixture("pipeline/pipeline-fixture-manifest.json"));
    return (List<Map<String, Object>>)
        ((Map<String, Object>) manifest.get("oracle")).get("results");
  }

  /** Every oracle entry by name, in manifest order. */
  static Map<String, Map<String, Object>> byName() {
    Map<String, Map<String, Object>> entries = new LinkedHashMap<>();
    for (Map<String, Object> result : results()) {
      entries.put((String) result.get("name"), result);
    }
    return entries;
  }

  @SuppressWarnings("unchecked")
  private static List<List<Object>> rows(Map<String, Object> entry) {
    return (List<List<Object>>) entry.get("rows");
  }

  /**
   * Asserts {@code actual} against oracle {@code entry}: multiset equality, or, for a capped
   * distinct, the captured row count, pairwise-distinct rows, and each row in the uncapped entry.
   */
  static void assertOracleResult(
      Map<String, Object> entry,
      Map<String, Map<String, Object>> entries,
      List<List<Object>> actual,
      String label) {
    String uncapped = (String) entry.get("uncapped");
    if (uncapped == null) {
      assertEquals(canonical(rows(entry)), canonical(actual), label);
      return;
    }
    assertTrue(entries.containsKey(uncapped), label + ": no uncapped entry " + uncapped);
    assertEquals(rows(entry).size(), actual.size(), label + ": row count");
    assertEquals(actual.size(), new HashSet<>(actual).size(), label + ": pairwise distinct");
    HashSet<List<Object>> all = new HashSet<>(rows(entries.get(uncapped)));
    for (List<Object> row : actual) {
      assertTrue(all.contains(row), label + ": " + row + " is not a row of " + uncapped);
    }
  }

  /**
   * Executes the plan of oracle {@code entry} in every mode, or, for a capped distinct, once: the
   * rows a limit keeps from an unordered distinct may differ between modes and runs.
   */
  private static PipelineFixture.Run execute(
      Map<String, Object> entry, PhysicalPlan plan, int threads) {
    return entry.containsKey("uncapped")
        ? fixture.execute(plan, threads)
        : fixture.executeInAllModes(plan, threads);
  }

  @TestFactory
  List<DynamicTest> everyOracleQueryMatchesTheNativeResult() {
    List<DynamicTest> tests = new ArrayList<>();
    Map<String, Map<String, Object>> entries = byName();
    assertFalse(entries.isEmpty());
    for (Map<String, Object> result : entries.values()) {
      String name = (String) result.get("name");
      String query = (String) result.get("query");
      tests.add(
          DynamicTest.dynamicTest(
              name,
              () -> {
                PhysicalPlan plan = fixture.map(query);
                if (name.startsWith("hj-")) {
                  assertJoinShape(name, plan);
                }
                if (name.startsWith("distinct-")) {
                  assertDistinctShape(name, plan);
                }
                for (int threads : new int[] {1, 4}) {
                  assertOracleResult(
                      result,
                      entries,
                      render(execute(result, plan, threads)),
                      name + " with " + threads + " workers");
                }
              }));
    }
    return tests;
  }

  /**
   * A {@code distinct-} query maps a hash aggregate without aggregates, and a capped one shows its
   * cap, so a planner change cannot silently remove the distinct.
   */
  private static void assertDistinctShape(String name, PhysicalPlan plan) {
    boolean distinct = false;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      distinct |=
          operator.type() == PhysicalOperatorType.AGGREGATE
              && operator.describe().contains(" aggregates=[]");
    }
    assertTrue(distinct, name + " maps no distinct\n" + plan.explain());
    boolean capped = byName().get(name).containsKey("uncapped");
    assertEquals(capped, plan.explain().contains("distinctLimit="), name + "\n" + plan.explain());
  }

  /**
   * An {@code hj-} query maps at least one hash join and one semi masker, and a {@code two-key} or
   * {@code multi-key} query a join on two keys, so a planner change cannot make it joinless.
   */
  private static void assertJoinShape(String name, PhysicalPlan plan) {
    int probes = 0;
    int maskers = 0;
    boolean twoKeys = false;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator.type() == PhysicalOperatorType.HASH_JOIN_PROBE) {
        probes++;
        String keys = operator.describe();
        twoKeys |= keys.substring(0, keys.indexOf(']')).contains(", ");
      } else if (operator.type() == PhysicalOperatorType.SEMI_MASKER) {
        maskers++;
      }
    }
    assertTrue(probes > 0, name + " maps no hash join\n" + plan.explain());
    assertTrue(maskers > 0, name + " maps no semi masker\n" + plan.explain());
    if (name.contains("two-key") || name.contains("multi-key")) {
      assertTrue(twoKeys, name + " maps no two-key join\n" + plan.explain());
    }
    if (name.contains("two-maskers")) {
      assertTrue(maskers >= 2, name + " maps " + maskers + " semi maskers\n" + plan.explain());
    }
  }

  @Test
  void everyHashJoinOracleQueryIsCovered() {
    List<String> names = new ArrayList<>();
    for (Map<String, Object> result : results()) {
      String name = (String) result.get("name");
      if (name.startsWith("hj-")) {
        names.add(name);
      }
    }
    assertEquals(
        List.of(
            "hj-neighbour-property",
            "hj-duplicate-build-keys",
            "hj-two-key-cycle",
            "hj-two-key-triangle",
            "hj-stacked-joins",
            "hj-multi-key-two-maskers",
            "hj-empty-build"),
        names);
  }

  @Test
  void everyAggregateOracleQueryIsCovered() {
    List<String> names = new ArrayList<>();
    for (Map<String, Object> result : results()) {
      String name = (String) result.get("name");
      if (name.startsWith("agg-")) {
        names.add(name);
      }
    }
    assertEquals(
        List.of(
            "agg-ldbc-q12",
            "agg-ldbc-q16",
            "agg-ldbc-q20",
            "agg-ldbc-q21",
            "agg-grouped-count-star",
            "agg-every-function-ungrouped",
            "agg-bool-and-distinct-ungrouped",
            "agg-every-function-grouped",
            "agg-grouped-distinct-knows",
            "agg-factorized-knows",
            "agg-empty-ungrouped",
            "agg-empty-grouped"),
        names);
  }

  @Test
  void everyDistinctOracleQueryIsCovered() {
    List<String> names = new ArrayList<>();
    Map<String, String> uncapped = new LinkedHashMap<>();
    for (Map<String, Object> result : results()) {
      String name = (String) result.get("name");
      if (name.startsWith("distinct-")) {
        names.add(name);
      }
      if (result.containsKey("uncapped")) {
        uncapped.put(name, (String) result.get("uncapped"));
      }
    }
    assertEquals(
        List.of(
            "distinct-ldbc-q05",
            "distinct-ldbc-q05-uncapped",
            "distinct-ldbc-q07",
            "distinct-ldbc-q08",
            "distinct-ldbc-q10",
            "distinct-single-string",
            "distinct-multi-key",
            "distinct-nullable",
            "distinct-factorized-knows",
            "distinct-over-aggregate",
            "distinct-empty",
            "distinct-capped",
            "distinct-capped-uncapped"),
        names);
    assertEquals(
        Map.of(
            "distinct-ldbc-q05", "distinct-ldbc-q05-uncapped",
            "distinct-capped", "distinct-capped-uncapped"),
        uncapped);
  }

  /**
   * Change 44 "LDBC distinct shapes run": the LDBC regression queries 5, 7, 8, and 10, as the
   * workload states them, return their captured native results with 1 and 4 workers.
   */
  @Test
  void ldbcDistinctShapesRun() {
    Map<String, Map<String, Object>> entries = byName();
    for (int query : new int[] {5, 7, 8, 10}) {
      String name = String.format("distinct-ldbc-q%02d", query);
      PhysicalPlan plan = fixture.map(PipelineFixture.benchmarkQuery(query));
      for (int threads : new int[] {1, 4}) {
        assertOracleResult(
            entries.get(name),
            entries,
            render(execute(entries.get(name), plan, threads)),
            "q" + query + " with " + threads + " workers");
      }
    }
  }

  /**
   * Change 43 "LDBC aggregate shapes run": every LDBC regression query with an aggregate maps
   * without an aggregate diagnostic. Queries still needing an operator of a later change fail with
   * that operator's diagnostic: ORDER BY (q11, q17, q19, LIMIT over a sort) or intersect (q30).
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
  void anAggregateQueryExecutesAndTheIntersectQueryStillFailsAtPrepare() {
    PhysicalPlan q12 = fixture.map(PipelineFixture.benchmarkQuery(12));
    assertEquals(List.of(List.of("0")), render(fixture.executeInAllModes(q12, 4)));
    LogicalOperator intersectJoin =
        PhysicalMappingTest.find(
            fixture.optimize(PipelineFixture.benchmarkQuery(30)).root(),
            operator ->
                operator instanceof LogicalOperator.HashJoin join
                    && PhysicalMappingTest.find(
                            join, child -> child.type() == LogicalOperatorType.INTERSECT)
                        != null);
    UnsupportedFeatureException intersect =
        assertThrows(UnsupportedFeatureException.class, () -> fixture.mapFragment(intersectJoin));
    assertEquals("LBJ-processor-intersect", intersect.diagnosticId());
    UnsupportedFeatureException q30 =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> fixture.map(PipelineFixture.benchmarkQuery(30)));
    assertEquals("LBJ-processor-intersect", q30.diagnosticId());
  }

  /** Rows rendered as the native value printer renders them; NULL stays null. */
  static List<List<Object>> render(PipelineFixture.Run run) {
    List<List<Object>> rendered = new ArrayList<>();
    for (List<Object> row : run.rows()) {
      List<Object> values = new ArrayList<>();
      for (int column = 0; column < row.size(); column++) {
        values.add(render(row.get(column), run.types().get(column)));
      }
      rendered.add(values);
    }
    return rendered;
  }

  static Object render(Object value, LogicalTypeId type) {
    if (value == null) {
      return null;
    }
    return switch (type) {
      case DATE -> LocalDate.ofEpochDay((Long) value).toString();
      case BOOL -> ((Boolean) value) ? "True" : "False";
      case INTERNAL_ID -> ((InternalId) value).tableId() + ":" + ((InternalId) value).offset();
      case DOUBLE -> renderDouble((Double) value);
      default -> value.toString();
    };
  }

  /**
   * Native {@code std::to_string(double)}: {@code %f}, six decimals of the exact binary value
   * rounded half to even, as glibc prints it.
   */
  static String renderDouble(double value) {
    String digits = new BigDecimal(value).setScale(6, RoundingMode.HALF_EVEN).toPlainString();
    boolean negativeZero = Double.doubleToRawLongBits(value) < 0 && !digits.startsWith("-");
    return negativeZero ? "-" + digits : digits;
  }

  /** Rows sorted with NULL first and values compared as rendered text: the manifest's order. */
  static List<List<Object>> canonical(List<List<Object>> rows) {
    List<List<Object>> sorted = new ArrayList<>(rows);
    Comparator<List<Object>> order =
        (left, right) -> {
          for (int i = 0; i < Math.min(left.size(), right.size()); i++) {
            Object a = left.get(i);
            Object b = right.get(i);
            int compared =
                a == null
                    ? (b == null ? 0 : -1)
                    : b == null ? 1 : a.toString().compareTo(b.toString());
            if (compared != 0) {
              return compared;
            }
          }
          return Integer.compare(left.size(), right.size());
        };
    sorted.sort(order);
    return sorted;
  }
}
