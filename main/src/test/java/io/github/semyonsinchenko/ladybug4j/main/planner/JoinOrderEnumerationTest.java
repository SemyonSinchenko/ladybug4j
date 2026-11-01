package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.SubgraphPlanRetention;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Join-order alternatives of every benchmark query graph (task 4.2). */
class JoinOrderEnumerationTest {

  /** Pinned complete-plan counts and per-level truncation counts under canonical retention. */
  private static final Map<Integer, Pinned> PINNED =
      Map.ofEntries(
          entry(1, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(2, 4, "0, 0, 0, 0, 0"),
          entry(3, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(4, 4, "0, 0, 0, 0, 0"),
          entry(5, 4, "0, 0, 0, 0, 0"),
          entry(6, 4, "0, 0, 0, 0, 0"),
          entry(7, 68, "0, 0, 0, 0, 112, 1858, 4823, 5336, 527, 85, 0"),
          entry(8, 4, "0, 0, 0, 0, 0"),
          entry(9, 68, "0, 0, 0, 0, 14, 342, 424, 195, 0"),
          entry(10, 66, "0, 0, 0, 0, 14, 343, 424, 195, 0"),
          entry(11, 3, "0, 0, 0, 0, 0"),
          entry(12, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(13, 25, "0, 0, 0, 0, 0, 0, 0"),
          entry(14, 25, "0, 0, 0, 0, 0, 0, 0"),
          entry(15, 25, "0, 0, 0, 0, 0, 0, 0"),
          entry(16, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(17, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(18, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(19, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(20, 1, "0, 0, 0"),
          entry(21, 4, "0, 0, 0, 0, 0"),
          entry(22, 122, "0, 0, 0, 0, 7, 151, 151, 23, 0"),
          entry(23, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(24, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(25, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(26, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(27, 66, "0, 0, 0, 0, 14, 343, 424, 195, 0"),
          entry(28, 66, "0, 0, 0, 0, 14, 343, 424, 195, 0"),
          entry(29, 4, "0, 0, 0, 0, 0"),
          entry(30, 106, "0, 0, 0, 31, 44, 57, 7, 0"));

  /**
   * SHA-256 of each query's canonical plan list (explain texts in order, NUL-separated), computed
   * with the stage-13 enumerator at commit ae12f60. Change 88 recomputed the queries that count a
   * primary key, q11-q16, q18-q20, and q22-q30: {@code COUNT(n.pk)} counts {@code n._ID}, so the
   * node scans no key column, and a node left without properties also changes the plan counts. q30
   * also gains three plans from the rel-endpoint WCOJ connectivity rule.
   */
  private static final Map<Integer, String> STAGE_13_PLAN_LISTS =
      Map.ofEntries(
          Map.entry(1, "291463c4e8969a14fba2166d02e11a0091cf0ba8e6d8fbae860c32ace958f9a3"),
          Map.entry(2, "ba64b48798a30876bdb1b63f2c66adcc72ac104b3a60491fa425297b0e97810e"),
          Map.entry(3, "5860fc020a5ab642fef539f4673b9cd2a9da2623484a65a0dc70351d8895365c"),
          Map.entry(4, "afd81079802c6acdf8f2fefcea9f889d085166209f9ae017fe87a7049a628f01"),
          Map.entry(5, "2b18731f8371fbb64f09dcbe2cc82671f30d6e106369c43e4e60e7586425a5c5"),
          Map.entry(6, "06479d289c619a683bb526e191dfd377db32402b7993541b6d55e891ee9222f8"),
          Map.entry(7, "d6d02d95938d499fe23d92c31b2cf86c553e2f84bb8dc9d8766cd854c477a4b4"),
          Map.entry(8, "6ac51ae4d80533ef94cc224613105dd2e76cb4279a8aef5d9fe88f600353f0b8"),
          Map.entry(9, "be8f707f872665f47ea0989f0dedd6a6987de848e15ab816760dc232af7055dd"),
          Map.entry(10, "d102f35766398199754af79325d17b5a47fd313d33c95c171b73c52f86e1c3a0"),
          Map.entry(11, "5bbc1e6c5ac81de00de46468514267ffebfad1bedcd59638c3e8d77668093a3c"),
          Map.entry(12, "47ee3377f0f7c709e3f856f090ecf58d9ea0dbe365a6ffcb9b23cc395c4a1b6a"),
          Map.entry(13, "4457b39274d18a25b6239eba2577f8c6aac3a4319dc7c1369c9fe9c1d6e01a21"),
          Map.entry(14, "cdb4eb1c915a13f8a454507a9c4e1c80feb8601faafc184592bb787962802206"),
          Map.entry(15, "9be36e15786214573058e463140460dd8fa0d48f4e18d36f80e12e3413682b8e"),
          Map.entry(16, "bd7ea11718fb6758e7ddfa9262264df4d127657df64da6c9d4737c461c9e14e1"),
          Map.entry(17, "06b0bf4896c175371310cd611e5cb1e2f58617ef31099e01286ea60355434f0b"),
          Map.entry(18, "f638442198608c86b1da8ef029ec748260174e54dd8d01d6a1f5cd4ef6fe5e25"),
          Map.entry(19, "7698b761cf18779b684603a079593a35f1e0e6540fe25db8d5af02e73ea219b9"),
          Map.entry(20, "0ea887a8119c59c766df919eab1e4b84c190099f6c01c85580f799418ff18585"),
          Map.entry(21, "6a8d9c492060ad85172d201383d384de1e5b83c9907c5064c0ae88ea17bc28e1"),
          Map.entry(22, "7b1fa775ef9237f35f6e539c07af15dc19e244a318992c826109e9f50278cd1f"),
          Map.entry(23, "3522cadc6d7759d880eb62f1201eab5a4f709c3a7c714b45d81147d9479fc8ba"),
          Map.entry(24, "ea890c5296bb17208c26a2696d99cb7c644b3a1a6f2a660bd660aaeb48dcd990"),
          Map.entry(25, "209d32326852616f4975c5862bdbc4b68d63870ee5f3d1be81d59a3c3b15169a"),
          Map.entry(26, "eed5de860f94a9599e3a6caf4f91c5958751b023aaed4fcbf0fca8b3e61c07fc"),
          Map.entry(27, "5efdac6f11309cb46a44e57486dd38bc8ed2f0efff273192b509acb47b32e74d"),
          Map.entry(28, "de7db0b4f6685c67c0d48af62c6fc1dcd92fb3af2b344e061516b2e58af03ed2"),
          Map.entry(29, "c0c71d596ec014d2bb2d1c72d813ef8ec9694c932f177002420f13f465dd6324"),
          Map.entry(30, "4ba7ec284ccebe5e649dce8aae5bf38dcfa1ed2b41267d043e11da09e8105ae8"));

  private static final BoundStatementResult EMPTY = new BoundStatementResult(List.of());

  private static String planListDigest(EnumeratedPlans plans) throws NoSuchAlgorithmException {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    for (LogicalOperator plan : plans.plans()) {
      digest.update(new LogicalPlan(plan, EMPTY).explain().getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private record Pinned(int plans, String truncatedPerLevel) {}

  private static Map.Entry<Integer, Pinned> entry(int query, int plans, String truncated) {
    return Map.entry(query, new Pinned(plans, truncated));
  }

  static EnumeratedPlans enumerate(int query) {
    BoundStatement bound = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(query));
    List<EnumeratedPlans> all = JoinOrderEnumerator.enumerate(bound, new CanonicalRetention());
    assertEquals(1, all.size(), "every benchmark pattern is one connected query graph");
    return all.getFirst();
  }

  static List<String> encodings(EnumeratedPlans plans) {
    List<String> result = new ArrayList<>();
    for (LogicalOperator plan : plans.plans()) {
      result.add(encode(plan));
    }
    return result;
  }

  private static String encode(LogicalOperator graphPlan) {
    return new LogicalPlan(graphPlan, EMPTY).encodeJoin();
  }

  @TestFactory
  Stream<DynamicTest> everyQueryEnumeratesItsReferenceJoinOrder() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      EnumeratedPlans plans = enumerate(query);
                      String reference = PlannerFixtures.benchmark(query).encodeJoin();
                      assertTrue(
                          encodings(plans).stream().anyMatch(reference::endsWith),
                          "reference " + reference);
                      Pinned pinned = PINNED.get(query);
                      assertEquals(pinned.plans(), plans.plans().size(), "complete plans");
                      assertEquals(
                          STAGE_13_PLAN_LISTS.get(query), planListDigest(plans), "plan list");
                      assertEquals(
                          pinned.truncatedPerLevel(),
                          plans.truncatedPerLevel().toString().replaceAll("[\\[\\]]", ""),
                          "truncation per level");
                    }));
  }

  @Test
  void bothStartNodesOfQueryTwoArePresent() {
    List<String> encodings = encodings(enumerate(2));
    assertTrue(
        encodings.stream().anyMatch(e -> e.endsWith("S(p)}{Filter()S(post)}")),
        encodings.toString());
    assertTrue(
        encodings.stream().anyMatch(e -> e.contains("E(p)Filter()S(post)")), encodings.toString());
  }

  @Test
  void queryThirtyClosesItsCycleByHashJoinAndByIntersection() {
    EnumeratedPlans plans = enumerate(30);
    boolean twoKeyJoin = false;
    boolean intersect = false;
    for (LogicalOperator plan : plans.plans()) {
      for (LogicalOperator operator : new LogicalPlan(plan, EMPTY).operators()) {
        twoKeyJoin |=
            operator instanceof LogicalOperator.HashJoin join && join.joinNodeIds().size() == 2;
        intersect |= operator.type() == LogicalOperatorType.INTERSECT;
      }
    }
    assertTrue(twoKeyJoin);
    assertTrue(intersect);
  }

  /**
   * Every subgraph already holds more than 16 factorization keys, so cost-based retention rejects
   * each offered plan and the enumerator counts each rejection as truncation of its level.
   */
  @Test
  void costBasedKeyCapIsCountedAsTruncation() {
    int[] rejected = new int[1];
    CostBasedRetention costBased = new CostBasedRetention(plan -> 0);
    SubgraphPlanRetention capped =
        (retained, candidate) -> {
          if (retained.size() == 0) {
            for (long key = 0; key <= CanonicalRetention.MAX_NUM_PLANS; key++) {
              retained.add(
                  new SubgraphPlanRetention.Candidate(
                      candidate.plan(), candidate.fingerprint(), 1000 + key),
                  0);
            }
          }
          boolean kept = costBased.offer(retained, candidate);
          if (!kept) {
            rejected[0]++;
          }
          return kept;
        };
    // Query 2 has no truncation under canonical retention, so every count here is a rejection.
    BoundStatement bound = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(2));
    EnumeratedPlans plans = JoinOrderEnumerator.enumerate(bound, capped).getFirst();
    int truncated = 0;
    for (int count : plans.truncatedPerLevel()) {
      truncated += count;
    }
    assertTrue(rejected[0] > 0);
    assertEquals(rejected[0], truncated);
    assertTrue(plans.truncatedPerLevel().get(1) > 0, plans.truncatedPerLevel().toString());
  }

  @Test
  void enumerationIsDeterministic() {
    assertEquals(encodings(enumerate(7)), encodings(enumerate(7)));
    assertEquals(enumerate(30), enumerate(30));
  }

  @Test
  void referencePlanEncodingIsItsGraphPlan() {
    // The statement plan wraps the graph plan in projection-body operators that encodeJoin hides.
    assertEquals(
        Planner.plan(PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(2))).encodeJoin(),
        "HJ(post._ID){E(post)Filter()Filter()S(p)}{Filter()S(post)}");
  }
}
