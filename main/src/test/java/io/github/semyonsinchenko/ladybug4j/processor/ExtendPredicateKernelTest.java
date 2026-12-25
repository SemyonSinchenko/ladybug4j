package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanRelTable;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The generated kernel of an extend's owned predicates against the interpreted predicates and a
 * row-by-row Java reference, over a seeded graph with hubs at and around the batch capacity, empty
 * lists and null properties: every mode (interpreted, eager, adaptive) returns the reference's
 * rows, and a conjunct that may raise, owned behind its guards, raises exactly where the reference
 * evaluates it on a failing row, with the same error in every mode.
 *
 * <p>Planted edges: every 97th has {@code w = 0} under a false guard ({@code x = -1}), every 83rd
 * {@code w = 0} under a null guard ({@code x} null), and every 89th the overflowing {@code w =
 * 10,000,000} under a null guard. Other weights are in {@code [1, 1000)}.
 */
class ExtendPredicateKernelTest {

  private static final int NODES = 2000;
  private static final long HUGE = 10_000_000L;
  private static final List<Edge> EDGES = new ArrayList<>();
  private static InMemoryStorage storage;

  private static final CodegenBackend INTERPRETED =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
  private static final CodegenBackend EAGER =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
  private static final CodegenBackend ADAPTIVE =
      new CodegenBackend(
          CodegenOptions.defaults()
              .withMode(CodegenOptions.Mode.ADAPTIVE)
              .withAdaptiveTimeBudget(java.time.Duration.ZERO));

  /** One relationship: endpoints and properties, null for a null property. */
  private record Edge(long src, long dst, Long w, Double x, String s, Long ts) {}

  private static final long HOUR = 3_600_000_000L;
  private static final long DAY = 24 * HOUR;
  private static final long EPOCH_2024 = 1_704_067_200_000_000L;

  /**
   * Bound-side node properties, derived from the node ID so the seeded edges stay as they were:
   * {@code k} null at every 7th node, {@code z} zero at every 11th, and the timestamp {@code c}
   * null at every 13th.
   */
  private static Long k(long node) {
    return node % 7 == 0 ? null : (node * 37) % 1000;
  }

  private static long z(long node) {
    return node % 11 == 0 ? 0 : 1 + node % 5;
  }

  private static Long c(long node) {
    return node % 13 == 0 ? null : EPOCH_2024 + node * HOUR;
  }

  /** The relationship timestamp: null at every 10th edge, else up to 14 days after {@code c}. */
  private static Long ts(long src, int edge) {
    return edge % 10 == 0 ? null : EPOCH_2024 + src * HOUR + ((edge * 7919L) % (14 * 24)) * HOUR;
  }

  @BeforeAll
  static void build() {
    storage = graph(NODES, 1352, true);
  }

  @AfterAll
  static void closeBackends() {
    PipelineFixture.closeBackend(ADAPTIVE);
  }

  private static InMemoryStorage graph(int nodes, long seed, boolean record) {
    Random random = new Random(seed);
    TestCatalog schema =
        new TestCatalog()
            .node(
                "N",
                "id",
                property("id", LogicalTypeId.INT64),
                property("k", LogicalTypeId.INT64),
                property("z", LogicalTypeId.INT64),
                property("c", LogicalTypeId.TIMESTAMP))
            .rel(
                "R",
                "N",
                "N",
                property("w", LogicalTypeId.INT64),
                property("x", LogicalTypeId.DOUBLE),
                property("s", LogicalTypeId.STRING),
                property("ts", LogicalTypeId.TIMESTAMP));
    Object[] ids = new Object[nodes];
    Object[] ks = new Object[nodes];
    Object[] zs = new Object[nodes];
    Object[] cs = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
      ks[i] = k(i);
      zs[i] = z(i);
      cs[i] = c(i);
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(schema)
            .column("N", "id", ids)
            .column("N", "k", ks)
            .column("N", "z", zs)
            .column("N", "c", cs);
    String[] channels = {"api", "web", "branch"};
    int edge = 0;
    for (int src = 0; src < nodes; src++) {
      int degree = random.nextInt(3) == 0 ? 0 : random.nextInt(6);
      if (src == 5) {
        degree = 2048;
      } else if (src == nodes / 2) {
        degree = 2049;
      } else if (src == nodes - 1) {
        degree = 4100;
      }
      for (int i = 0; i < degree; i++, edge++) {
        Long w = random.nextInt(12) == 0 ? null : (long) (1 + random.nextInt(999));
        Double x = random.nextInt(12) == 0 ? null : random.nextDouble() * 100;
        if (edge % 97 == 0) {
          w = 0L;
          x = -1.0;
        } else if (edge % 83 == 0) {
          w = 0L;
          x = null;
        } else if (edge % 89 == 0) {
          w = HUGE;
          x = null;
        }
        String s = channels[random.nextInt(channels.length)];
        long dst = random.nextInt(nodes);
        Long ts = ts(src, edge);
        builder.edge("R", src, dst, w, x, s, ts);
        if (record) {
          EDGES.add(new Edge(src, dst, w, x, s, ts));
        }
      }
    }
    return InMemoryStorage.of(builder.build());
  }

  private static boolean positive(Double x) {
    return x != null && x > 0.0;
  }

  /** A query, the reference's kept edges, and the error substring when the reference fails. */
  private record Case(String where, Predicate<Edge> keeps, String error) {

    String query() {
      return "MATCH (a:N)-[e:R]->(b:N) WHERE " + where + " RETURN a.id, b.id, e.w;";
    }

    List<List<Object>> expected() {
      List<List<Object>> rows = new ArrayList<>();
      for (Edge edge : EDGES) {
        if (keeps.test(edge)) {
          rows.add(Arrays.asList(edge.src(), edge.dst(), edge.w()));
        }
      }
      return sorted(rows);
    }
  }

  /** Error-free predicates: comparisons, null tests, DOUBLE arithmetic, AND/OR in one conjunct. */
  private static final List<Case> ERROR_FREE =
      List.of(
          new Case("e.w < 100", e -> e.w() != null && e.w() < 100, null),
          new Case(
              "e.x * 2.0 + 1.0 > 150.0", e -> e.x() != null && e.x() * 2.0 + 1.0 > 150.0, null),
          new Case(
              "e.x * 1.08 > 50.0 AND e.w >= 10",
              e -> e.x() != null && e.x() * 1.08 > 50.0 && e.w() != null && e.w() >= 10,
              null),
          new Case(
              "e.x IS NULL OR e.w = 7", e -> e.x() == null || (e.w() != null && e.w() == 7), null),
          new Case(
              "(((e.x * 2.0 + 1.0) * 0.5 - 3.0) * 1.5 < 10.0 AND e.w > 500) OR e.x > 95.0",
              e -> {
                Boolean left =
                    and(
                        e.x() == null ? null : ((e.x() * 2.0 + 1.0) * 0.5 - 3.0) * 1.5 < 10.0,
                        e.w() == null ? null : e.w() > 500);
                return Boolean.TRUE.equals(or(left, e.x() == null ? null : e.x() > 95.0));
              },
              null),
          new Case(
              "CASE WHEN e.w < 100 THEN 5 WHEN e.x > 50.0 THEN 2 WHEN e.s = 'api' THEN 1"
                  + " ELSE 0 END >= 2",
              e -> (e.w() != null && e.w() < 100) || (e.x() != null && e.x() > 50.0),
              null));

  /**
   * Conjuncts that may raise, owned behind their guards: division and INT64 multiplication that
   * would fail at rows a false or null earlier conjunct drops, a DECIMAL cast that would overflow
   * there, a CASE branch that may raise, and OR short-circuit; then the same failures at kept rows.
   */
  private static final List<Case> RAISING =
      List.of(
          new Case(
              "e.x > 0.0 AND 1000 / e.w > 1",
              e -> positive(e.x()) && e.w() != null && 1000 / e.w() > 1,
              null),
          new Case(
              "e.x > 0.0 AND e.w * 1000000000000000 > 5",
              e -> positive(e.x()) && e.w() != null && e.w() > 0,
              null),
          new Case(
              "e.x > 0.0 AND CAST(e.w AS DECIMAL(6,2)) + CAST(e.w AS DECIMAL(6,2))"
                  + " > CAST(1000 AS DECIMAL(6,2))",
              e -> positive(e.x()) && e.w() != null && e.w() > 500,
              null),
          new Case(
              "CASE WHEN e.x > 0.0 THEN e.w * 1000000000000000 ELSE 0 END > 5",
              e -> positive(e.x()) && e.w() != null && e.w() > 0,
              null),
          new Case(
              "e.x IS NULL OR e.w * 1000000000000000 > 5",
              e -> e.x() == null || (e.w() != null && e.w() > 0),
              null),
          new Case(
              "e.x IS NULL AND e.w * 1000000000000000 > 5", e -> false, "not within INT64 range"),
          new Case("e.x IS NULL AND 1000 / e.w > 1", e -> false, "Divide by zero"),
          new Case(
              "e.x IS NULL AND CAST(e.w AS DECIMAL(6,2)) > 50",
              e -> false,
              "To Decimal Cast Failed"));

  /**
   * Conjuncts over bound-side values, evaluated per served parent: the bound node's nullable {@code
   * k}, zero-or-positive {@code z} and timestamp {@code c} against the relationship; the a05 shape
   * ({@code e.ts - a.c < INTERVAL}); a flat subexpression computed once per parent; a CASE and an
   * OR over a null bound value; divisions guarded by a bound-side conjunct; and failures at kept
   * rows, one of them in the flat subexpression alone.
   */
  private static final List<Case> BOUND_SIDE =
      List.of(
          new Case(
              "e.w > a.k", e -> e.w() != null && k(e.src()) != null && e.w() > k(e.src()), null),
          new Case(
              "e.w + a.k < 600 AND e.w > 10",
              e -> e.w() != null && k(e.src()) != null && e.w() + k(e.src()) < 600 && e.w() > 10,
              null),
          new Case(
              "e.ts - a.c < INTERVAL('7 days')",
              e -> e.ts() != null && c(e.src()) != null && e.ts() - c(e.src()) < 7 * DAY,
              null),
          new Case(
              "e.ts > a.c + INTERVAL('3 days') AND e.w < 900",
              e ->
                  e.ts() != null
                      && c(e.src()) != null
                      && e.ts() > c(e.src()) + 3 * DAY
                      && e.w() != null
                      && e.w() < 900,
              null),
          new Case(
              "CASE WHEN a.k IS NULL THEN e.w > 500 ELSE e.w < a.k END",
              e -> e.w() != null && (k(e.src()) == null ? e.w() > 500 : e.w() < k(e.src())),
              null),
          new Case(
              "e.w > a.k OR a.k IS NULL",
              e -> k(e.src()) == null || (e.w() != null && e.w() > k(e.src())),
              null),
          new Case(
              "e.w > a.k AND 1000 / (e.w - a.k) > 1",
              e ->
                  e.w() != null
                      && k(e.src()) != null
                      && e.w() > k(e.src())
                      && 1000 / (e.w() - k(e.src())) > 1,
              null),
          new Case(
              "e.w * a.z > 100 AND e.w / a.z > 1",
              e -> e.w() != null && e.w() * z(e.src()) > 100 && e.w() / z(e.src()) > 1,
              null),
          new Case("e.w >= 0 AND e.w / a.z > 1", e -> false, "Divide by zero"),
          new Case("e.w > 1000 / a.z", e -> false, "Divide by zero"));

  private static Boolean and(Boolean left, Boolean right) {
    if (Boolean.FALSE.equals(left) || Boolean.FALSE.equals(right)) {
      return false;
    }
    return left == null || right == null ? null : true;
  }

  private static Boolean or(Boolean left, Boolean right) {
    if (Boolean.TRUE.equals(left) || Boolean.TRUE.equals(right)) {
      return true;
    }
    return left == null || right == null ? null : false;
  }

  @Test
  void everyModeReturnsTheReferenceRowsForErrorFreePredicates() {
    for (Case c : ERROR_FREE) {
      assertModesAgree(c);
    }
  }

  /**
   * Temporal a05's shape over this graph: the extend owns the relation predicate against the bound
   * node's timestamp, no filter stays, and the counts equal the reference's in every mode.
   */
  @Test
  void aRelationPredicateOverTheBoundNodeIsOwned() {
    String query =
        "MATCH (a:N)-[t:R]->(:N) WHERE t.ts - a.c < INTERVAL('7 days')"
            + " RETURN count(*) AS transfers, count(DISTINCT a) AS accounts;";
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    String explain = plan.explain();
    assertTrue(
        explain.contains("predicates=[LESS_THAN(-(t.ts,a.c),TO_INTERVAL(7 days))]"), explain);
    assertFalse(explain.contains("FILTER"), explain);
    long transfers = 0;
    java.util.Set<Long> accounts = new java.util.HashSet<>();
    for (Edge edge : EDGES) {
      Long c = c(edge.src());
      if (edge.ts() != null && c != null && edge.ts() - c < 7 * DAY) {
        transfers++;
        accounts.add(edge.src());
      }
    }
    for (CodegenBackend backend : List.of(INTERPRETED, EAGER, ADAPTIVE)) {
      Outcome outcome = executeIn(plan, backend);
      assertNull(outcome.error(), backend.options().mode().name());
      assertEquals(
          List.of(Arrays.asList(transfers, (long) accounts.size())),
          outcome.rows(),
          backend.options().mode().name());
    }
  }

  /**
   * A chain whose first relationship is flattened before the second extends: {@code t1.w} is a
   * bound-side value of the second extend, which owns {@code t2.w > t1.w} and evaluates it per
   * served {@code (b, t1)} parent.
   */
  @Test
  void aFlatEarlierRelationshipIsABoundSideValue() {
    String query =
        "MATCH (a:N)-[t1:R]->(b:N)-[t2:R]->(c:N) WHERE a.id < 40 AND t2.w > t1.w"
            + " RETURN a.id, b.id, c.id, t2.w;";
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    String explain = plan.explain();
    assertTrue(explain.contains("predicates=[GREATER_THAN(t2.w,t1.w)]"), explain);
    assertFalse(explain.contains("FILTER predicate=GREATER_THAN(t2.w,t1.w)"), explain);
    java.util.Map<Long, List<Edge>> out = new java.util.HashMap<>();
    for (Edge edge : EDGES) {
      out.computeIfAbsent(edge.src(), ignored -> new ArrayList<>()).add(edge);
    }
    List<List<Object>> expected = new ArrayList<>();
    for (Edge first : EDGES) {
      if (first.src() >= 40 || first.w() == null) {
        continue;
      }
      for (Edge second : out.getOrDefault(first.dst(), List.of())) {
        if (second.w() != null && second.w() > first.w()) {
          expected.add(Arrays.asList(first.src(), first.dst(), second.dst(), second.w()));
        }
      }
    }
    for (CodegenBackend backend : List.of(INTERPRETED, EAGER, ADAPTIVE)) {
      Outcome outcome = executeIn(plan, backend);
      assertNull(outcome.error(), backend.options().mode().name());
      assertEquals(sorted(expected), outcome.rows(), backend.options().mode().name());
    }
  }

  /**
   * Temporal b01's shape: the plan extends {@code t1} and {@code t2} from the same bound node, so
   * {@code t1} is a sibling unflat list, not a bound-side value, and the relating conjuncts stay
   * above the extends: the window conjuncts as a band (pipeline-runtime "Band pre-filter under a
   * filter chain"), the amount comparison as a filter.
   */
  @Test
  void aSiblingExtendsListIsNotABoundSideValue() {
    String query =
        "MATCH (a:N)-[t1:R]->(b:N)-[t2:R]->(c:N) WHERE t2.ts > t1.ts"
            + " AND t2.ts - t1.ts < INTERVAL('6 hours') AND t2.w < t1.w RETURN count(*) AS pairs;";
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    String explain = plan.explain();
    assertTrue(
        explain.contains(
            "FILTER band value=1:1 terms=[LESS_THAN(-(t2.ts,t1.ts),TO_INTERVAL(6 hours)),"
                + " GREATER_THAN(t2.ts,t1.ts)]"),
        explain);
    assertTrue(explain.contains("FILTER predicate=LESS_THAN(t2.w,t1.w)"), explain);
    assertFalse(explain.contains("predicates=["), explain);
    java.util.Map<Long, List<Edge>> out = new java.util.HashMap<>();
    for (Edge edge : EDGES) {
      out.computeIfAbsent(edge.src(), ignored -> new ArrayList<>()).add(edge);
    }
    long pairs = 0;
    for (Edge first : EDGES) {
      for (Edge second : out.getOrDefault(first.dst(), List.of())) {
        if (first.ts() != null
            && second.ts() != null
            && second.ts() > first.ts()
            && second.ts() - first.ts() < 6 * HOUR
            && first.w() != null
            && second.w() != null
            && second.w() < first.w()) {
          pairs++;
        }
      }
    }
    Outcome outcome = executeIn(plan, INTERPRETED);
    assertNull(outcome.error());
    assertEquals(List.of(List.of(pairs)), outcome.rows());
  }

  @Test
  void boundSideConjunctsAreOwnedAndEveryModeReturnsTheReference() {
    for (Case c : BOUND_SIDE) {
      assertModesAgree(c);
    }
  }

  /**
   * The other direction: the bound node is the relationship's destination, so the plan extends
   * backward from {@code a} (a selective {@code a.id} range starts the plan there) and the
   * bound-side value is the destination's {@code k}.
   */
  @Test
  void aBackwardExtendOwnsBoundSideConjuncts() {
    String query =
        "MATCH (a:N)<-[e:R]-(b:N) WHERE a.id < 1200 AND e.w < a.k RETURN a.id, b.id, e.w;";
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    String explain = plan.explain();
    assertTrue(explain.contains("direction=BWD"), explain);
    assertTrue(explain.contains("predicates=[LESS_THAN(e.w,a.k)]"), explain);
    List<List<Object>> expected = new ArrayList<>();
    for (Edge edge : EDGES) {
      Long k = k(edge.dst());
      if (edge.dst() < 1200 && edge.w() != null && k != null && edge.w() < k) {
        expected.add(Arrays.asList(edge.dst(), edge.src(), edge.w()));
      }
    }
    for (CodegenBackend backend : List.of(INTERPRETED, EAGER, ADAPTIVE)) {
      Outcome outcome = executeIn(plan, backend);
      assertNull(outcome.error(), backend.options().mode().name());
      assertEquals(sorted(expected), outcome.rows(), backend.options().mode().name());
    }
  }

  @Test
  void conjunctsThatMayRaiseAreOwnedAndRaiseOnlyWhereTheReferenceEvaluatesThem() {
    for (Case c : RAISING) {
      assertModesAgree(c);
    }
  }

  private static void assertModesAgree(Case c) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), c.query());
    ScanRelTable extend = extendOf(plan);
    assertFalse(extend.scanPredicates().isEmpty(), plan.explain());
    for (PhysicalOperator operator : plan.pipelines().getFirst().operators()) {
      assertTrue(operator.type() != PhysicalOperatorType.FILTER, "owned: " + plan.explain());
    }
    Outcome interpreted = executeIn(plan, INTERPRETED);
    if (c.error() == null) {
      assertNull(interpreted.error(), c.where());
      assertEquals(c.expected(), interpreted.rows(), c.where());
    } else {
      assertNotNull(interpreted.error(), c.where());
      assertTrue(
          interpreted.error().getMessage().contains(c.error()),
          c.where() + ": " + interpreted.error().getMessage());
    }
    for (CodegenBackend backend : List.of(EAGER, ADAPTIVE)) {
      Outcome generated = executeIn(plan, backend);
      assertEquals(interpreted.rows(), generated.rows(), c.where());
      if (c.error() == null) {
        assertNull(generated.error(), c.where());
      } else {
        assertNotNull(generated.error(), c.where());
        assertEquals(interpreted.error().getMessage(), generated.error().getMessage(), c.where());
        assertEquals(
            interpreted.error().source().renderedText(),
            generated.error().source().renderedText(),
            c.where());
        assertEquals(interpreted.error().row(), generated.error().row(), c.where());
      }
    }
  }

  /**
   * A guard the extend cannot take (it reads the bound node) keeps the conjunct that may raise
   * after it in its filter; the error-free conjunct after both still moves into the extend, and the
   * rows equal the reference's. The selective {@code a.id} filter makes the plan extend from {@code
   * a}, so the guard applies directly above the extend.
   */
  @Test
  void aConjunctThatMayRaiseStaysAFilterBehindAGuardTheExtendCannotTake() {
    String query =
        "MATCH (a:N)-[e:R]->(b:N) WHERE a.id < 50"
            + " AND CASE WHEN id(e) <> id(a) THEN e.w ELSE 0 END > 0 AND 1000 / e.w > 1"
            + " AND e.x > 10.0 RETURN a.id, b.id, e.w;";
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    String explain = plan.explain();
    assertTrue(explain.contains("FILTER predicate=GREATER_THAN(/(1000,e.w),1)"), explain);
    assertTrue(explain.contains("FILTER predicate=GREATER_THAN(CASE"), explain);
    assertTrue(explain.contains("predicates=[GREATER_THAN(e.x,10.000000)]"), explain);
    List<List<Object>> expected = new ArrayList<>();
    for (Edge edge : EDGES) {
      if (edge.src() < 50
          && edge.w() != null
          && edge.w() > 0
          && 1000 / edge.w() > 1
          && edge.x() != null
          && edge.x() > 10.0) {
        expected.add(Arrays.asList(edge.src(), edge.dst(), edge.w()));
      }
    }
    for (CodegenBackend backend : List.of(INTERPRETED, EAGER, ADAPTIVE)) {
      Outcome outcome = executeIn(plan, backend);
      assertNull(outcome.error(), backend.options().mode().name());
      assertEquals(sorted(expected), outcome.rows(), backend.options().mode().name());
    }
  }

  /**
   * A guard over the bound node is a bound-side value: the extend owns it and the division behind
   * it, and the division runs only at the rows it kept, so no {@code w = 0} row (which never
   * exceeds a node ID) raises.
   */
  @Test
  void aBoundSideGuardIsOwnedWithTheDivisionItGuards() {
    String query =
        "MATCH (a:N)-[e:R]->(b:N) WHERE a.id < 50 AND e.w > a.id AND 1000 / e.w > 1"
            + " RETURN a.id, b.id, e.w;";
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    String explain = plan.explain();
    assertTrue(
        explain.contains("predicates=[GREATER_THAN(e.w,a.id), GREATER_THAN(/(1000,e.w),1)]"),
        explain);
    assertFalse(explain.contains("FILTER predicate=GREATER_THAN(/(1000,e.w),1)"), explain);
    List<List<Object>> expected = new ArrayList<>();
    for (Edge edge : EDGES) {
      if (edge.src() < 50 && edge.w() != null && edge.w() > edge.src() && 1000 / edge.w() > 1) {
        expected.add(Arrays.asList(edge.src(), edge.dst(), edge.w()));
      }
    }
    for (CodegenBackend backend : List.of(INTERPRETED, EAGER, ADAPTIVE)) {
      Outcome outcome = executeIn(plan, backend);
      assertNull(outcome.error(), backend.options().mode().name());
      assertEquals(sorted(expected), outcome.rows(), backend.options().mode().name());
    }
  }

  /**
   * The window diagnostics: with the JFR event enabled, the extend reports per stage how many
   * windows it evaluated and their sizes. The first stage sees every relationship of the graph, in
   * windows of at most the batch capacity; the second only the first's survivors.
   */
  @Test
  void theScanPredicateWindowsEventCountsTheDecodedWindows(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
    PhysicalPlan plan =
        InMemoryQueries.map(
            storage,
            InMemoryStatistics.of(storage),
            "MATCH (a:N)-[e:R]->(b:N) WHERE e.x > 0.0 AND 1000 / e.w > 1 RETURN count(*);");
    int extend = extendOf(plan).id();
    for (CodegenBackend backend : List.of(INTERPRETED, EAGER)) {
      List<jdk.jfr.consumer.RecordedEvent> events;
      try (jdk.jfr.Recording recording = new jdk.jfr.Recording()) {
        recording.enable("ladybug4j.ScanPredicateWindows");
        recording.start();
        assertNull(executeIn(plan, backend).error());
        recording.stop();
        java.nio.file.Path output = directory.resolve(backend.options().mode() + ".jfr");
        recording.dump(output);
        events =
            jdk.jfr.consumer.RecordingFile.readAllEvents(output).stream()
                .filter(
                    event ->
                        event.getEventType().getName().equals("ladybug4j.ScanPredicateWindows"))
                .sorted(Comparator.comparingInt(event -> event.getInt("stage")))
                .toList();
      }
      assertEquals(2, events.size(), backend.options().mode().name());
      boolean generated = backend == EAGER;
      long previousKept = EDGES.size();
      for (jdk.jfr.consumer.RecordedEvent event : events) {
        assertEquals(extend, event.getInt("operatorId"));
        assertTrue(event.getBoolean("owned"));
        assertEquals(generated, event.getBoolean("generated"));
        assertEquals(previousKept, event.getLong("rowsIn"), "a stage sees the earlier survivors");
        assertTrue(
            event.getInt("maxWindow") <= ExecutionOptions.DEFAULT_VECTOR_CAPACITY,
            event.toString());
        assertTrue(event.getInt("minWindow") >= 1, event.toString());
        long calls = 0;
        for (String bucket : event.getString("histogram").split(" ")) {
          calls += Long.parseLong(bucket.substring(bucket.indexOf(':') + 1));
        }
        assertEquals(event.getLong("calls"), calls, event.toString());
        previousKept = event.getLong("rowsKept");
      }
    }
  }

  @Test
  void eagerModeBindsAGeneratedKernelPerOwnedStage() {
    for (Case c :
        List.of(
            ERROR_FREE.get(1),
            ERROR_FREE.get(4),
            RAISING.get(0),
            RAISING.get(3),
            BOUND_SIDE.get(2),
            BOUND_SIDE.get(3),
            BOUND_SIDE.get(6))) {
      PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), c.query());
      int extend = extendOf(plan).id();
      int stages = extendOf(plan).scanPredicates().ordered().size();
      StatementStages eager = EAGER.prepare(plan);
      StageBindings bindings = eager.bindingsForExecution();
      assertEquals(
          "GENERATED", bindings.reports().get(extend).status(), c.where() + eager.explain());
      assertEquals(stages, bindings.predicateKernelsAt(extend).size(), c.where());
      assertTrue(eager.explain().contains("SCAN PREDICATE #" + extend), eager.explain());
      StageBindings interpreted = INTERPRETED.prepare(plan).bindingsForExecution();
      assertTrue(interpreted.predicateKernelsAt(extend).isEmpty());
      assertNull(interpreted.reports().get(extend));
    }
  }

  /**
   * A warm eager execution of an extend with a generated predicate kernel, and one with an owned
   * conjunct that may raise in both modes, allocates at most the batch shell budget per plan
   * operator per extra served bound node on the worker: the kernel reuses its frame and scratch and
   * the guarded evaluation its selections, so nothing is allocated per window or row. Measured as
   * the growth between a small and a three-times larger graph of the same shape.
   */
  @Tag(AllocationBudget.TAG)
  @Test
  void ownedPredicatesAllocateNoHeapPerServedBoundNode() {
    InMemoryStorage small = graph(1000, 7, false);
    InMemoryStorage large = graph(3000, 7, false);
    List<String> queries =
        List.of(
            "MATCH (a:N)-[e:R]->(b:N) WHERE e.x * 2.0 + 1.0 > 150.0 RETURN count(*);",
            "MATCH (a:N)-[e:R]->(b:N) WHERE e.x > 0.0 AND 1000 / e.w > 1 RETURN count(*);",
            "MATCH (a:N)-[e:R]->(b:N) WHERE CASE WHEN e.x > 0.0 THEN e.w * 1000000000000000"
                + " ELSE 0 END > 5 RETURN count(*);",
            // Bound-side stages, evaluated per served parent.
            "MATCH (a:N)-[e:R]->(b:N) WHERE e.ts - a.c < INTERVAL('7 days') RETURN count(*);",
            "MATCH (a:N)-[e:R]->(b:N) WHERE e.w > a.k AND 1000 / (e.w - a.k) > 1"
                + " RETURN count(*);");
    for (String query : queries) {
      for (CodegenBackend backend : List.of(EAGER, INTERPRETED)) {
        assertBudget(query, backend, small, large);
      }
    }
  }

  private static void assertBudget(
      String query, CodegenBackend backend, InMemoryStorage small, InMemoryStorage large) {
    PhysicalPlan smallPlan = InMemoryQueries.map(small, InMemoryStatistics.of(small), query);
    PhysicalPlan largePlan = InMemoryQueries.map(large, InMemoryStatistics.of(large), query);
    StatementStages smallStages = backend.prepare(smallPlan);
    StatementStages largeStages = backend.prepare(largePlan);
    long budget = (long) largePlan.operatorCount() * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          query + " in " + backend.options().mode(),
          budget,
          20,
          () -> {
            long before = scheduler.workerAllocatedBytes();
            QueryProfile smallRun = run(small, smallPlan, smallStages, governor, scheduler);
            long middle = scheduler.workerAllocatedBytes();
            QueryProfile largeRun = run(large, largePlan, largeStages, governor, scheduler);
            long after = scheduler.workerAllocatedBytes();
            long extraNodes = served(largeRun, largePlan) - served(smallRun, smallPlan);
            assertTrue(extraNodes > 1000, "extra bound nodes served " + extraNodes);
            return Math.max(0, (after - middle) - (middle - before)) / extraNodes;
          });
    } finally {
      governor.close();
    }
  }

  private static long served(QueryProfile profile, PhysicalPlan plan) {
    long served = 0;
    for (int id = 0; id < plan.operatorCount(); id++) {
      served += profile.get(QueryProfile.Metric.FLATTENED_ROWS, id);
    }
    return served;
  }

  private static QueryProfile run(
      InMemoryStorage source,
      PhysicalPlan plan,
      StatementStages stages,
      MemoryGovernor governor,
      TaskScheduler scheduler) {
    try (Transaction transaction = source.transaction()) {
      MemoryScope scope = MemoryScope.create("extend kernel budget", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              ExecutionOptions.withThreads(1),
              stages.bindingsForExecution());
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      table.close();
      return context.profile();
    }
  }

  private static ScanRelTable extendOf(PhysicalPlan plan) {
    ScanRelTable found = null;
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id) instanceof ScanRelTable scan) {
        found = scan;
      }
    }
    assertNotNull(found, plan.explain());
    return found;
  }

  /** The rows of a successful execution, or the evaluation error of a failed one. */
  private record Outcome(List<List<Object>> rows, ExpressionEvaluationException error) {}

  private static Outcome executeIn(PhysicalPlan plan, CodegenBackend backend) {
    StatementStages stages = backend.prepare(plan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = storage.transaction()) {
      MemoryScope scope = MemoryScope.create("extend kernels", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              ExecutionOptions.withThreads(1),
              stages.bindingsForExecution());
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } catch (RuntimeException failure) {
        return new Outcome(List.of(), evaluationError(failure));
      } finally {
        scope.close();
      }
      try (table) {
        return new Outcome(sorted(PipelineFixture.rows(table)), null);
      }
    } finally {
      governor.close();
    }
  }

  private static ExpressionEvaluationException evaluationError(RuntimeException failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation;
      }
    }
    throw failure;
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }
}
