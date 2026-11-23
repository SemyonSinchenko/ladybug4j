package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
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
 * fixtures/native-v49/pipeline/pipeline-fixture-manifest.json}, including the ID-keyed hash-join
 * and semi-masker queries, maps without a deferred operator (each {@code hj-} query to at least one
 * hash join and one semi masker), and its result multiset with 1 and 4 workers equals the result
 * the released {@code liblbug} v0.22.1 returned on the same database, rendered as the native value
 * printer renders it, {@code INT128} sums exactly and {@code DOUBLE} averages with six decimals.
 * The {@code agg-} queries (change 43) cover the runnable LDBC aggregate shapes and grouped,
 * ungrouped, {@code DISTINCT}, factorized, and empty-input aggregates. The {@code distinct-}
 * queries (change 44) cover the LDBC distinct shapes and single-key, multi-key, null-key,
 * factorized, over-aggregate, empty-input, and capped distincts; a capped entry names its uncapped
 * entry and is compared by row count, pairwise-distinct rows, and inclusion in the uncapped entry's
 * rows, since native's choice of rows under a limit without {@code ORDER BY} is not a contract. The
 * {@code order-} queries (change 45) keep native row order and are compared under the order-by tie
 * contract ({@link #assertOrderedResult}). A plan forced to hold an intersection fails at mapping
 * with that operator's diagnostic.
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
    if (entry.containsKey("ordered")) {
      assertOrderedResult(entry, entries, actual, label);
      return;
    }
    if (Boolean.TRUE.equals(entry.get("countOnly"))) {
      // A limit over an unordered pattern may keep any rows; only the count is stable.
      assertEquals(rows(entry).size(), actual.size(), label + ": row count");
      return;
    }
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
      if (name.equals(GQL_ACYCLIC)) {
        continue;
      }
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
                if (name.startsWith("lkp-")) {
                  assertLookupShape(name, plan);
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
   * An {@code lkp-} query maps the primary-key lookup join native {@code v0.22.1} plans for it, and
   * no hash join, so a planner change cannot silently fall back to the hash path.
   */
  private static void assertLookupShape(String name, PhysicalPlan plan) {
    boolean lookup = false;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperatorType type = plan.operator(id).type();
      lookup |= type == PhysicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP;
      assertTrue(type != PhysicalOperatorType.HASH_JOIN_PROBE, name + "\n" + plan.explain());
    }
    assertTrue(lookup, name + " maps no lookup join\n" + plan.explain());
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

  /**
   * The ACYCLIC oracle entry, kept as native evidence: native's rule never compares the last two
   * nodes and keeps every walk of length 1 to 3 from its person. GQL ACYCLIC (change 135.17, D12)
   * keeps no repeated node, the end nodes included, so it is compared with a computed expectation.
   */
  private static final String GQL_ACYCLIC = "rec-acyclic-1-3";

  /**
   * Change 135.17 D12: the {@link #GQL_ACYCLIC} count equals the count of the walks whose {@code
   * is_acyclic(p)} is true, in every mode with 1 and 4 workers, and is below native's count, which
   * equals the walk count.
   */
  @Test
  void acyclicCountsTheWalksThatAreAcyclic() {
    Map<String, Map<String, Object>> entries = byName();
    List<List<Object>> nativeCount = rows(entries.get(GQL_ACYCLIC));
    assertEquals(rows(entries.get("rec-walk-1-3")), nativeCount, "native keeps every walk");
    String acyclic = (String) entries.get(GQL_ACYCLIC).get("query");
    String filtered =
        "MATCH p = (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1000007 AND is_acyclic(p)"
            + " RETURN count(*);";
    for (int threads : new int[] {1, 4}) {
      List<List<Object>> expected =
          render(fixture.executeInAllModes(fixture.map(filtered), threads));
      List<List<Object>> actual = render(fixture.executeInAllModes(fixture.map(acyclic), threads));
      assertEquals(expected, actual, threads + " workers");
      long count = Long.parseLong(actual.getFirst().getFirst().toString());
      assertTrue(count > 0, "the person has acyclic paths");
      assertTrue(
          count < Long.parseLong(nativeCount.getFirst().getFirst().toString()),
          "some walk repeats a node");
    }
  }

  @Test
  void anAggregateQueryExecutesAndAnIntersectionStillFailsAtMapping() {
    PhysicalPlan q12 = fixture.map(PipelineFixture.benchmarkQuery(12));
    assertEquals(List.of(List.of("0")), render(fixture.executeInAllModes(q12, 4)));
    // Cost-based join order offers no intersection until change 141, so q30 closes its triangle
    // through a hash join and runs; the LDBC compatibility suite compares it with native.
    PhysicalPlan q30 = fixture.map(PipelineFixture.benchmarkQuery(30));
    assertEquals(1, render(fixture.executeInAllModes(q30, 4)).size());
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

  /** Rows rendered as the native value printer renders them; NULL stays null. */
  /** The declared keys of an ordered entry: result column and direction. */
  @SuppressWarnings("unchecked")
  private static List<int[]> orderedKeys(Map<String, Object> entry) {
    List<int[]> keys = new ArrayList<>();
    for (Map<String, Object> key : (List<Map<String, Object>>) entry.get("ordered")) {
      keys.add(
          new int[] {
            ((Number) key.get("column")).intValue(),
            Boolean.TRUE.equals(key.get("descending")) ? 1 : 0
          });
    }
    return keys;
  }

  /**
   * Native value order of two rendered values of one column: a null is greater than every value,
   * integers numerically, Booleans false first, and other text as UTF-8 bytes (ISO dates order as
   * text).
   */
  private static int compareRendered(Object a, Object b) {
    if (a == null || b == null) {
      return a == null ? (b == null ? 0 : 1) : -1;
    }
    String left = a.toString();
    String right = b.toString();
    if (left.matches("-?\\d+") && right.matches("-?\\d+")) {
      return new BigDecimal(left).compareTo(new BigDecimal(right));
    }
    return java.util.Arrays.compareUnsigned(
        left.getBytes(java.nio.charset.StandardCharsets.UTF_8),
        right.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static List<Object> keyTuple(List<Object> row, List<int[]> keys) {
    List<Object> tuple = new ArrayList<>();
    for (int[] key : keys) {
      tuple.add(row.get(key[0]));
    }
    return tuple;
  }

  /**
   * The order-by tie contract against an ordered entry (change 45 design D10), with the keys the
   * entry declares:
   *
   * <ol>
   *   <li>{@code actual} is ordered by the keys, nulls last ascending and first descending;
   *   <li>its sequence of key tuples equals native's;
   *   <li>every tied run not at a window edge holds the same rows as native's;
   *   <li>a tied run at a window edge of an entry with a {@code full} entry holds a subset of that
   *       key's rows in the full entry.
   * </ol>
   */
  static void assertOrderedResult(
      Map<String, Object> entry,
      Map<String, Map<String, Object>> entries,
      List<List<Object>> actual,
      String label) {
    List<int[]> keys = orderedKeys(entry);
    for (int i = 1; i < actual.size(); i++) {
      for (int[] key : keys) {
        int order = compareRendered(actual.get(i - 1).get(key[0]), actual.get(i).get(key[0]));
        if (order != 0) {
          assertTrue(
              key[1] == 1 ? order > 0 : order < 0,
              label
                  + ": rows "
                  + actual.get(i - 1)
                  + " and "
                  + actual.get(i)
                  + " are out of order");
          break;
        }
      }
    }
    List<List<Object>> expected = rows(entry);
    List<List<Object>> expectedKeys = new ArrayList<>();
    List<List<Object>> actualKeys = new ArrayList<>();
    for (List<Object> row : expected) {
      expectedKeys.add(keyTuple(row, keys));
    }
    for (List<Object> row : actual) {
      actualKeys.add(keyTuple(row, keys));
    }
    assertEquals(expectedKeys, actualKeys, label + ": key tuples");
    String full = (String) entry.get("full");
    int start = 0;
    while (start < actual.size()) {
      List<Object> key = actualKeys.get(start);
      int stop = start;
      while (stop < actual.size() && actualKeys.get(stop).equals(key)) {
        stop++;
      }
      boolean edge = start == 0 || stop == actual.size();
      if (full != null && edge) {
        assertTrue(entries.containsKey(full), label + ": no full entry " + full);
        List<List<Object>> candidates = new ArrayList<>();
        for (List<Object> row : rows(entries.get(full))) {
          if (keyTuple(row, keys).equals(key)) {
            candidates.add(row);
          }
        }
        for (List<Object> row : actual.subList(start, stop)) {
          assertTrue(
              candidates.remove(row), label + ": " + row + " is not a row of its run in " + full);
        }
      } else {
        assertEquals(
            canonical(expected.subList(start, stop)),
            canonical(actual.subList(start, stop)),
            label + ": tied run of " + key);
      }
      start = stop;
    }
  }

  @Test
  void everyOrderOracleQueryIsCovered() {
    List<String> names = new ArrayList<>();
    Map<String, String> full = new LinkedHashMap<>();
    for (Map<String, Object> result : results()) {
      String name = (String) result.get("name");
      if (name.startsWith("order-")) {
        names.add(name);
        assertTrue(result.containsKey("ordered"), name + " declares its keys");
      }
      if (result.containsKey("full")) {
        full.put(name, (String) result.get("full"));
      }
    }
    assertEquals(
        List.of(
            "order-ldbc-q11",
            "order-ldbc-q11-full",
            "order-ldbc-q17",
            "order-ldbc-q19",
            "order-int64-desc",
            "order-string-ties",
            "order-nullable-asc",
            "order-nullable-desc",
            "order-mixed-directions",
            "order-bool-expression",
            "order-long-strings",
            "order-long-strings-full",
            "order-factorized-knows",
            "order-factorized-window",
            "order-factorized-window-full",
            "order-skip-limit",
            "order-skip-limit-full",
            "order-skip-only",
            "order-limit-zero",
            "order-over-aggregate",
            "order-over-distinct",
            "order-empty"),
        names);
    assertEquals(
        Map.of(
            "order-ldbc-q11", "order-ldbc-q11-full",
            "order-long-strings", "order-long-strings-full",
            "order-factorized-window", "order-factorized-window-full",
            "order-skip-limit", "order-skip-limit-full"),
        full);
  }

  /**
   * Change 45 "LDBC ordered shapes run": the LDBC regression queries 11, 17, and 19, as the
   * workload states them, return their captured native results under the tie contract with 1 and 4
   * workers.
   */
  @Test
  void ldbcOrderedShapesRun() {
    Map<String, Map<String, Object>> entries = byName();
    for (int query : new int[] {11, 17, 19}) {
      String name = String.format("order-ldbc-q%02d", query);
      PhysicalPlan plan = fixture.map(PipelineFixture.benchmarkQuery(query));
      assertTrue(plan.explain().contains("TOP_K Order By: "), plan.explain());
      for (int threads : new int[] {1, 4}) {
        assertOrderedResult(
            entries.get(name),
            entries,
            render(fixture.executeInAllModes(plan, threads)),
            "q" + query + " with " + threads + " workers");
      }
    }
  }

  /**
   * Change 45 "Ordered plans execute": a full sort, a top-k, and a top-k over a grouped aggregate
   * return their captured results under the tie contract.
   */
  @Test
  void orderedPlansExecute() {
    Map<String, Map<String, Object>> entries = byName();
    Map<String, PhysicalOperatorType> sinks =
        Map.of(
            "order-int64-desc", PhysicalOperatorType.ORDER_BY,
            "order-long-strings", PhysicalOperatorType.TOP_K,
            "order-over-aggregate", PhysicalOperatorType.TOP_K);
    for (Map.Entry<String, PhysicalOperatorType> sink : sinks.entrySet()) {
      Map<String, Object> entry = entries.get(sink.getKey());
      PhysicalPlan plan = fixture.map((String) entry.get("query"));
      List<PhysicalOperatorType> types = new ArrayList<>();
      for (int id = 0; id < plan.operatorCount(); id++) {
        types.add(plan.operator(id).type());
      }
      assertTrue(types.contains(sink.getValue()), sink.getKey() + "\n" + plan.explain());
      if (sink.getKey().equals("order-over-aggregate")) {
        assertTrue(types.contains(PhysicalOperatorType.AGGREGATE_SCAN), plan.explain());
      }
      for (int threads : new int[] {1, 4}) {
        assertOrderedResult(
            entry, entries, render(fixture.execute(plan, threads)), sink.getKey() + " " + threads);
      }
    }
  }

  /** Change 45 "Nulls last ascending" and "Nulls first descending" over Person.birthday. */
  @Test
  void nullsLastAscendingAndFirstDescending() {
    Map<String, Map<String, Object>> entries = byName();
    for (String name : List.of("order-nullable-asc", "order-nullable-desc")) {
      PhysicalPlan plan = fixture.map((String) entries.get(name).get("query"));
      for (int threads : new int[] {1, 4}) {
        List<List<Object>> rows = render(fixture.execute(plan, threads));
        int firstNull = -1;
        int lastNull = -1;
        for (int i = 0; i < rows.size(); i++) {
          if (rows.get(i).get(1) == null) {
            firstNull = firstNull < 0 ? i : firstNull;
            lastNull = i;
          }
        }
        assertTrue(firstNull >= 0, name + ": the fixture has people without a birthday");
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
