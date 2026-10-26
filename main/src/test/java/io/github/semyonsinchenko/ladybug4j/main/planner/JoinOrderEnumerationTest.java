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
          entry(11, 4, "0, 0, 0, 0, 0"),
          entry(12, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(13, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(14, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(15, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(16, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(17, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(18, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(19, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(20, 1, "0, 0, 0"),
          entry(21, 4, "0, 0, 0, 0, 0"),
          entry(22, 68, "0, 0, 0, 0, 35, 529, 522, 213, 0"),
          entry(23, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(24, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(25, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(26, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(27, 34, "0, 0, 0, 0, 81, 763, 756, 333, 0"),
          entry(28, 34, "0, 0, 0, 0, 81, 763, 756, 333, 0"),
          entry(29, 4, "0, 0, 0, 0, 0"),
          entry(30, 72, "0, 0, 0, 31, 174, 417, 257, 0"));

  /**
   * SHA-256 of each query's canonical plan list (explain texts in order, NUL-separated), computed
   * with the stage-13 enumerator at commit ae12f60.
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
          Map.entry(11, "6d65832a6685b0e5c5f168788724b4da9ea3243af1126b5df3d44a299c23bfc8"),
          Map.entry(12, "cd534ebd505761db4b0bb812486b810a81b3d76ca5f068be29292a09d4fd6c8a"),
          Map.entry(13, "abc4edcfe2f9d417a4774d8e732cbaaf8e503f436b191a668edab3777cd22200"),
          Map.entry(14, "ab1592a4536311ee3f56daac911f449243f277928604900c075fb54486f875fa"),
          Map.entry(15, "95e652d64179ff1b7c029fd1efc290081dac89137a9ade79bf374d849ceb51ee"),
          Map.entry(16, "2ad87ef930792cb5ff44d4c2700c6a00be9db369d971be99a243db397edaeda4"),
          Map.entry(17, "06b0bf4896c175371310cd611e5cb1e2f58617ef31099e01286ea60355434f0b"),
          Map.entry(18, "fce325c92145208990a173a2fc681d259b0cbf02babe9401a52c0bd0e8cfed25"),
          Map.entry(19, "8416a9485935c93225b67e4f2ad7aba0821484e0af9f1915a3d402d6e219ada5"),
          Map.entry(20, "6c76287be7b64e2ab8311782eb9c3c8e3eda12a4c1e8880407eddea0a3965895"),
          Map.entry(21, "6a8d9c492060ad85172d201383d384de1e5b83c9907c5064c0ae88ea17bc28e1"),
          Map.entry(22, "5124a4970ebff087b80096aa6e64b63e20039769205b8085d4ff576b23faa57a"),
          Map.entry(23, "64fc1874aaa171f19959ee933076a1954b3a43f3a530c563765ac74b68968b74"),
          Map.entry(24, "2d451176e334c64ef327317a3a85fd2f0a85b2c0544daa103ad5b404fb4006fb"),
          Map.entry(25, "e4b2bb8c58d3e92ddd9a8ef06ee1ee420907d175410aaf1f8ab2a931ded58e33"),
          Map.entry(26, "8b657c13e2d8fc753dad36110671b84ca38a9f845694c597c2cbf7b2e6b8d845"),
          Map.entry(27, "53d734fc7cd078494e5a060e13fb9f428738e652790b62f5d5280984d42dc22b"),
          Map.entry(28, "1e6ad4b45c815de8b1f16792a7660ca957d2fa22f792d37b703050938c0ae1e2"),
          Map.entry(29, "bff922860ea36992e5cc2b8002f0dca028a8dfd66a20249b015f5908c640027d"),
          Map.entry(30, "d9c1a851bfd2ff1ec3bd07aa9c94ccf4a49273897d9dd069f0e6e87d8d4723f7"));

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
