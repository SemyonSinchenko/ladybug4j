package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.SubgraphPlanRetention;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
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

/** Join-order alternatives of every benchmark query graph. */
class JoinOrderEnumerationTest {

  /** Pinned complete-plan counts and per-level truncation counts under canonical retention. */
  private static final Map<Integer, Pinned> PINNED =
      Map.ofEntries(
          entry(1, 17, "0, 0, 0, 0, 52, 101, 0"),
          entry(2, 4, "0, 0, 0, 0, 0"),
          entry(3, 17, "0, 0, 0, 0, 64, 101, 0"),
          entry(4, 4, "0, 0, 0, 0, 0"),
          entry(5, 4, "0, 0, 0, 0, 0"),
          entry(6, 4, "0, 0, 0, 0, 0"),
          entry(7, 68, "0, 0, 0, 0, 388, 2342, 4437, 4994, 527, 85, 0"),
          entry(8, 4, "0, 0, 0, 0, 0"),
          entry(9, 68, "0, 0, 0, 0, 60, 402, 416, 195, 0"),
          entry(10, 66, "0, 0, 0, 0, 92, 417, 428, 195, 0"),
          entry(11, 3, "0, 0, 0, 0, 0"),
          entry(12, 33, "0, 0, 0, 0, 5, 47, 0"),
          entry(13, 25, "0, 0, 0, 0, 0, 0, 0"),
          entry(14, 27, "0, 0, 0, 0, 0, 0, 0"),
          entry(15, 27, "0, 0, 0, 0, 0, 0, 0"),
          entry(16, 32, "0, 0, 0, 0, 5, 47, 0"),
          entry(17, 32, "0, 0, 0, 0, 11, 47, 0"),
          entry(18, 32, "0, 0, 0, 0, 5, 47, 0"),
          entry(19, 32, "0, 0, 0, 0, 11, 47, 0"),
          entry(20, 1, "0, 0, 0"),
          entry(21, 4, "0, 0, 0, 0, 0"),
          entry(22, 101, "0, 0, 0, 0, 33, 204, 197, 23, 0"),
          entry(23, 33, "0, 0, 0, 0, 5, 47, 0"),
          entry(24, 32, "0, 0, 0, 0, 5, 47, 0"),
          entry(25, 33, "0, 0, 0, 0, 5, 47, 0"),
          entry(26, 32, "0, 0, 0, 0, 5, 47, 0"),
          entry(27, 66, "0, 0, 0, 0, 60, 407, 416, 195, 0"),
          entry(28, 66, "0, 0, 0, 0, 60, 407, 416, 195, 0"),
          entry(29, 4, "0, 0, 0, 0, 0"),
          entry(30, 79, "0, 0, 0, 7, 97, 95, 7, 0"));

  /**
   * SHA-256 of each query's canonical plan list (explain texts in order, NUL-separated), computed
   * with the first join-order enumerator. Recomputed later for the queries that count a primary
   * key, q11-q16, q18-q20, and q22-q30: {@code COUNT(n.pk)} counts {@code n._ID}, so the node scans
   * no key column, and a node left without properties also changes the plan counts. q30 also gains
   * three plans from the rel-endpoint WCOJ connectivity rule. Recomputed again for q07, q09, q10,
   * q12-q19, q22-q28, and q30: native {@code isNodeSequentialOnPlan} extends from a node bound by
   * an extension only when a filter sits inside the chain, so unfiltered chains of two or more hops
   * leave the space (the seeded reference plan stays). Recomputed for q30 once each exact level
   * planned its intersections before its inner joins: the same 79 plans, intersections earlier.
   * Recomputed for q30 once intersection builds were ordered by their key's variable name: the same
   * 79 plans, builds reordered.
   */
  private static final Map<Integer, String> PLAN_LIST_DIGESTS =
      Map.ofEntries(
          Map.entry(1, "291463c4e8969a14fba2166d02e11a0091cf0ba8e6d8fbae860c32ace958f9a3"),
          Map.entry(2, "ba64b48798a30876bdb1b63f2c66adcc72ac104b3a60491fa425297b0e97810e"),
          Map.entry(3, "5860fc020a5ab642fef539f4673b9cd2a9da2623484a65a0dc70351d8895365c"),
          Map.entry(4, "afd81079802c6acdf8f2fefcea9f889d085166209f9ae017fe87a7049a628f01"),
          Map.entry(5, "2b18731f8371fbb64f09dcbe2cc82671f30d6e106369c43e4e60e7586425a5c5"),
          Map.entry(6, "06479d289c619a683bb526e191dfd377db32402b7993541b6d55e891ee9222f8"),
          Map.entry(7, "07572cdb9f9b10c2c0b603b0905562cdb3ae71406ef07610a806946ed6f5369e"),
          Map.entry(8, "6ac51ae4d80533ef94cc224613105dd2e76cb4279a8aef5d9fe88f600353f0b8"),
          Map.entry(9, "5eb968cbbcda7ab6596a888f29f43f9c74cd2347c08702e2836fe9235af51840"),
          Map.entry(10, "707f807c9c9b8e9f279d54a24f771da4a82f9957755d5d46e91135b94b11d878"),
          Map.entry(11, "5bbc1e6c5ac81de00de46468514267ffebfad1bedcd59638c3e8d77668093a3c"),
          Map.entry(12, "48e196e86d1241a81fe9c8a1b7b966633e4b3b757425e3c9d73625e8d7b1384d"),
          Map.entry(13, "dc15ade8d9cdabf4b4ab6a63aba3783e4ca4ebd1b484251d069dc7baf4cbea6e"),
          Map.entry(14, "1dcc635be94baacc89a37d8b72d683262a9af3cc78bd45bdf92fb2b26c9e83d5"),
          Map.entry(15, "76ccf285c77df370edc021b3aff1439e433e67faa49fb3683558d53d39a982d9"),
          Map.entry(16, "68f9c984120405c1426b2932ee2db38bd97830cd61a86a8628bc264ee8a005a2"),
          Map.entry(17, "0df1c3a928e08efc6afa5b01f14206eab44a73f5adfb7117b1c976bf00e751b0"),
          Map.entry(18, "a14c5ee5019cef04deab0800c6bf722e11b247835c46d0e088219d7e0711c7de"),
          Map.entry(19, "81dc1c6a5eb5cd9a9fc5d49e0ac33ed2012ec0aab7209b4a08ee0d79da4fa0e4"),
          Map.entry(20, "0ea887a8119c59c766df919eab1e4b84c190099f6c01c85580f799418ff18585"),
          Map.entry(21, "6a8d9c492060ad85172d201383d384de1e5b83c9907c5064c0ae88ea17bc28e1"),
          Map.entry(22, "62a8975dfab7d4a0dc15e0e7c6073d65541b7df022b36e8bcae0a7fb7d5c7f8c"),
          Map.entry(23, "1f534140882a8da73b30725aa86de356aa30cb5e14d192d0f216cd2db9ba0320"),
          Map.entry(24, "b382f18fbec14bda33aeaf76070dac16aec60260d6ecd78ef110313d59a36a50"),
          Map.entry(25, "ff68211e76834d274b1523fabd224149abbeb4647186f2a44484ce6662a65512"),
          Map.entry(26, "5e28a3b81d10cf5fc65d4c915fcb47a5c5734007e8ba1a7aff0825eb18d177de"),
          Map.entry(27, "13e3e6f84b26fb20ebbe3a3b225fa8fb0a99668be1583b6654bcc56462abd541"),
          Map.entry(28, "9577f7ee25afce7f2176c3ca2fbbfbf24014ced8874b858bff0741128e35e942"),
          Map.entry(29, "c0c71d596ec014d2bb2d1c72d813ef8ec9694c932f177002420f13f465dd6324"),
          Map.entry(30, "a82d6661531003be190fdd7e8a37a3b136d602627d7de401e4da9dfd8474b489"));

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
                          PLAN_LIST_DIGESTS.get(query), planListDigest(plans), "plan list");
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
