package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.planner.BenchmarkFragmentEquivalenceTest;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph;
import io.github.semyonsinchenko.ladybug4j.main.planner.LogicalPlanInterpreter;
import io.github.semyonsinchenko.ladybug4j.main.planner.StorageGraphLoader;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * ID-keyed hash joins and semi masks through the mapper and the runtime on the in-memory {@link
 * BenchmarkData} (tasks 3.2, 4.3, and 4.4): the build sink as a dependency pipeline of the probe
 * for the neighbour-property, multi-key, and stacked shapes; mask edges for build-to-probe and
 * probe-to-build SIP; explain goldens; equal results and counters with one and four workers; and,
 * for every benchmark fragment with a semi masker, equal results with and without its masks and
 * strictly less work on its targets wherever a masker leaves part of its key domain unset. The page
 * reads of masked scans are in {@link HashJoinMaskedPagesTest}.
 */
class HashJoinPipelineTest {

  static final Path GOLDEN = Path.of("src/test/resources/golden/pipeline/hash-join-explain.txt");

  /**
   * The always-true {@code p.ID > 0} filters keep each joined node's plan from being a bare node
   * scan, so native {@code tryPlanLookupJoin} (a small outer side probing a bare scan) does not
   * replace these hash joins by primary-key lookups; native {@code v0.22.1} plans them as hash
   * joins too.
   */
  static final String NEIGHBOUR =
      "MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place) WHERE pl.name = 'Place_7' AND p.ID > 0 "
          + "RETURN p.ID, p.firstName, pl.name";

  static final String MULTI_KEY =
      "MATCH (a:Person)-[:knows]->(b:Person), (a)-[:workAt]->(o:Organisation)<-[:workAt]-(b) "
          + "RETURN a.ID, b.ID, o.ID";
  static final String SELECTIVE_PROBE =
      "MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place) "
          + "WHERE pl.name = 'Place_7' AND p.firstName = 'First001' RETURN p.ID, pl.name";
  static final String STACKED =
      "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)-[:personIsLocatedIn]->(pl:Place) "
          + "WHERE pl.name = 'Place_7' AND c.ID > 0 AND p.ID > 0 RETURN c.ID, p.ID";

  private static PipelineFixture fixture;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.inMemory(BenchmarkData.standard());
    InMemoryGraph graph = StorageGraphLoader.load(fixture.memory, fixture.governor);
    placeSevenPersons =
        LogicalPlanInterpreter.rows(fixture.optimize(NEIGHBOUR).root(), graph).size();
    assertTrue(placeSevenPersons > 1, "Place_7 has persons: " + placeSevenPersons);
  }

  /** The persons located in Place_7, by the row reference interpreter over the same data. */
  private static int placeSevenPersons;

  @AfterAll
  static void close() {
    fixture.close();
  }

  private static List<PhysicalOperator> operators(PhysicalPlan plan, PhysicalOperatorType type) {
    List<PhysicalOperator> found = new ArrayList<>();
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id).type() == type) {
        found.add(plan.operator(id));
      }
    }
    return found;
  }

  private static Pipeline pipelineOf(PhysicalPlan plan, PhysicalOperator operator) {
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.operators().contains(operator)) {
        return pipeline;
      }
    }
    throw new AssertionError("operator #" + operator.id() + " is in no pipeline");
  }

  /**
   * Every probe's build pipeline ends in its build sink, is its dependency, and runs before it:
   * pipelines execute serially in list order.
   */
  private static void assertBuildBeforeProbe(PhysicalPlan plan) {
    List<PhysicalOperator> probes = operators(plan, PhysicalOperatorType.HASH_JOIN_PROBE);
    assertFalse(probes.isEmpty(), plan.explain());
    for (PhysicalOperator probe : probes) {
      PhysicalOperator build = probe.children().get(1);
      assertSame(PhysicalOperatorType.HASH_JOIN_BUILD, build.type());
      assertTrue(build.describe().endsWith("probe=#" + probe.id()), build.describe());
      Pipeline buildPipeline = pipelineOf(plan, build);
      Pipeline probePipeline = pipelineOf(plan, probe);
      assertSame(build, buildPipeline.sink(), plan.explain());
      assertTrue(probePipeline.dependencies().contains(buildPipeline), plan.explain());
      assertTrue(buildPipeline.id() < probePipeline.id(), plan.explain());
      assertTrue(
          plan.pipelines().indexOf(buildPipeline) < plan.pipelines().indexOf(probePipeline),
          plan.explain());
    }
  }

  /**
   * Every masker's pipeline is a dependency of each target's pipeline and runs before it in list
   * order.
   */
  private static void assertMasksBeforeTargets(PhysicalPlan plan) {
    for (PhysicalOperator operator : operators(plan, PhysicalOperatorType.SEMI_MASKER)) {
      SemiMasker masker = (SemiMasker) operator;
      Pipeline producer = pipelineOf(plan, masker);
      for (int target : masker.targetIds()) {
        Pipeline consumer = pipelineOf(plan, plan.operator(target));
        assertTrue(consumer.dependencies().contains(producer), plan.explain());
        assertTrue(producer.id() < consumer.id(), plan.explain());
        assertTrue(
            plan.pipelines().indexOf(producer) < plan.pipelines().indexOf(consumer),
            plan.explain());
        assertTrue(plan.explain().contains("maskedBy=[" + masker.id()), plan.explain());
      }
    }
  }

  private static List<String> sorted(PipelineFixture.Run run) {
    List<String> rows = new ArrayList<>();
    for (List<Object> row : run.rows()) {
      rows.add(row.toString());
    }
    rows.sort(null);
    return rows;
  }

  @Test
  void theNeighbourPropertyMultiKeyAndStackedShapesMapDeterministically() throws IOException {
    StringBuilder golden = new StringBuilder();
    for (String query : List.of(NEIGHBOUR, MULTI_KEY, STACKED)) {
      PhysicalPlan plan = fixture.map(query);
      assertEquals(plan.explain(), fixture.map(query).explain(), "deterministic mapping");
      assertBuildBeforeProbe(plan);
      assertMasksBeforeTargets(plan);
      golden.append("== ").append(query).append('\n').append(plan.explain());
    }
    PhysicalPlan multiKey = fixture.map(MULTI_KEY);
    boolean twoKeys = false;
    for (PhysicalOperator probe : operators(multiKey, PhysicalOperatorType.HASH_JOIN_PROBE)) {
      String probeText = probe.describe();
      String buildText = probe.children().get(1).describe();
      String keys = probeText.substring(0, probeText.indexOf(']') + 1);
      if (keys.contains(", ")) {
        // The cycle closes on two of a, b, and o, whichever the join order leaves last.
        twoKeys = true;
        assertTrue(probeText.contains("key=flat"), probeText);
        assertTrue(buildText.startsWith(keys), buildText);
      }
    }
    // Or an intersection on one of a and b over builds keyed by the other and o (native v0.22.1
    // intersects on b), each finished in its own pipeline before the intersection's.
    for (PhysicalOperator intersect : operators(multiKey, PhysicalOperatorType.INTERSECT)) {
      twoKeys = true;
      Pipeline probePipeline = pipelineOf(multiKey, intersect);
      List<PhysicalOperator> builds = intersect.children().subList(1, intersect.children().size());
      assertEquals(2, builds.size(), multiKey.explain());
      for (PhysicalOperator build : builds) {
        assertSame(PhysicalOperatorType.INTERSECT_BUILD, build.type());
        assertTrue(build.describe().endsWith("intersect=#" + intersect.id()), build.describe());
        Pipeline buildPipeline = pipelineOf(multiKey, build);
        assertSame(build, buildPipeline.sink(), multiKey.explain());
        assertTrue(probePipeline.dependencies().contains(buildPipeline), multiKey.explain());
      }
    }
    assertTrue(twoKeys, multiKey.explain());
    assertEquals(2, operators(fixture.map(STACKED), PhysicalOperatorType.HASH_JOIN_BUILD).size());
    PhysicalPlan probeToBuild = fixture.mapFragment(probeToBuild());
    golden.append("== probe-to-build\n").append(probeToBuild.explain());
    if (Boolean.getBoolean("ladybug4j.updateGoldens")) {
      Files.writeString(GOLDEN, golden.toString());
    }
    assertEquals(Files.readString(GOLDEN), golden.toString());
  }

  /**
   * The native neighbour-property shape: the probe extends to the neighbour {@code pl}, and the
   * build side is the node-table scan of {@code pl}, joined on {@code pl._ID}.
   */
  @Test
  void aJoinKeyedOnTheNeighbourWithItsNodeScanAsTheBuildSideMaps() {
    PhysicalPlan plan = fixture.map(SELECTIVE_PROBE);
    PhysicalOperator probe = null;
    for (PhysicalOperator candidate : operators(plan, PhysicalOperatorType.HASH_JOIN_PROBE)) {
      if (candidate.describe().startsWith("keys=[pl._ID]")) {
        probe = candidate;
      }
    }
    assertNotNull(probe, plan.explain());
    PhysicalOperator build = probe.children().get(1);
    assertTrue(build.describe().startsWith("keys=[pl._ID]"), plan.explain());
    assertTrue(build.describe().contains("probe=#" + probe.id()), plan.explain());
    Pipeline buildPipeline = pipelineOf(plan, build);
    assertSame(PhysicalOperatorType.SCAN_NODE_TABLE, buildPipeline.source().type(), plan.explain());
    assertTrue(buildPipeline.source().describe().contains("alias=pl"), plan.explain());
    Pipeline probePipeline = pipelineOf(plan, probe);
    boolean extendsToPlace = false;
    for (PhysicalOperator operator : probePipeline.operators()) {
      extendsToPlace |= operator.type() == PhysicalOperatorType.SCAN_REL_TABLE;
    }
    assertTrue(extendsToPlace, "the probe side extends to the neighbour\n" + plan.explain());
    assertBuildBeforeProbe(plan);
    assertMasksBeforeTargets(plan);
    List<String> expected =
        sorted(
            fixture.executeInAllModes(
                fixture.mapFragment(strip(fixture.optimize(SELECTIVE_PROBE).root())), 1));
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          expected, sorted(fixture.executeInAllModes(plan, threads)), threads + " workers");
    }
  }

  /**
   * Two stacked joins with SIP: with one and four workers, each build pipeline finalizes before its
   * probe's pipeline starts (a probe started early fails), and the result equals the plan without
   * semi maskers.
   */
  @Test
  void stackedJoinsRunEachBuildBeforeItsProbeWithOneAndFourWorkers() {
    PhysicalPlan plan = fixture.map(STACKED);
    assertBuildBeforeProbe(plan);
    assertMasksBeforeTargets(plan);
    List<String> expected =
        sorted(
            fixture.executeInAllModes(
                fixture.mapFragment(strip(fixture.optimize(STACKED).root())), 1));
    assertFalse(expected.isEmpty());
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          expected, sorted(fixture.executeInAllModes(plan, threads)), threads + " workers");
    }
  }

  @Test
  void theExplanationOfABuildToProbeJoinNamesKeysSidesMaskerTargetsAndDirection() {
    PhysicalPlan plan = fixture.map(NEIGHBOUR);
    String explain = plan.explain();
    PhysicalOperator probe = operators(plan, PhysicalOperatorType.HASH_JOIN_PROBE).getFirst();
    SemiMasker masker = (SemiMasker) operators(plan, PhysicalOperatorType.SEMI_MASKER).getFirst();
    assertTrue(probe.describe().contains("keys=[p._ID]"), explain);
    assertTrue(probe.describe().contains("build=#" + probe.children().get(1).id()), explain);
    assertTrue(probe.describe().contains("sip=BUILD_TO_PROBE"), explain);
    assertTrue(masker.describe().contains("key=p._ID"), explain);
    assertTrue(masker.describe().contains("targets=" + masker.targetIds()), explain);
    assertTrue(masker.describe().contains("sip=BUILD_TO_PROBE"), explain);
    assertSame(
        PhysicalOperatorType.SCAN_NODE_TABLE,
        plan.operator(masker.targetIds().getFirst()).type(),
        explain);
    assertSame(pipelineOf(plan, masker), pipelineOf(plan, probe.children().get(1)));
  }

  @Test
  void countersMatchTheWorkAndAreEqualWithOneAndFourWorkers() {
    PhysicalPlan plan = fixture.map(NEIGHBOUR);
    PhysicalOperator probe = operators(plan, PhysicalOperatorType.HASH_JOIN_PROBE).getFirst();
    PhysicalOperator build = probe.children().get(1);
    PhysicalOperator masker = operators(plan, PhysicalOperatorType.SEMI_MASKER).getFirst();
    long[] reference = null;
    for (int threads : new int[] {1, 4}) {
      PipelineFixture.Run run = fixture.executeInAllModes(plan, threads);
      QueryProfile profile = run.profile();
      assertEquals(placeSevenPersons, run.rows().size());
      long[] counters = {
        profile.get(QueryProfile.Metric.BUILD_ROWS, build.id()),
        profile.get(QueryProfile.Metric.PROBE_ROWS, probe.id()),
        profile.get(QueryProfile.Metric.MATCHES, probe.id()),
        profile.get(QueryProfile.Metric.FLATTENED_ROWS, probe.id()),
        profile.get(QueryProfile.Metric.MASK_SET_OFFSETS, masker.id()),
        profile.get(QueryProfile.Metric.MASK_DOMAIN, masker.id())
      };
      assertEquals(
          profile.get(QueryProfile.Metric.OUTPUT_ROWS, build.children().getFirst().id()),
          counters[0],
          "the build rows equal the build side's output rows");
      assertEquals(run.rows().size(), counters[2], "every match is a result row");
      assertEquals(
          0, counters[3], "a key unique by multiplicity stays unflat and flattens no probe row");
      assertEquals(placeSevenPersons, counters[4], "the persons of Place_7 are masked");
      assertTrue(profile.maskDensity(masker.id()) > 0 && profile.maskDensity(masker.id()) < 1);
      assertNotNull(profile.joinVariant(build.id()));
      if (reference == null) {
        reference = counters;
      }
      assertEquals(
          java.util.Arrays.toString(reference),
          java.util.Arrays.toString(counters),
          threads + " workers");
    }
  }

  /**
   * The selective neighbour-property join, keyed on {@code pl._ID} with the extension on the probe
   * side, rewritten as native {@code tryProbeToBuildHJSIP} would: the probe side, flattened so the
   * accumulate holds flat columns only, is accumulated under a masker of {@code pl._ID} targeting
   * the build side's place scan, with probe-to-build SIP.
   */
  static LogicalOperator probeToBuild() {
    LogicalOperator root = fixture.optimize(SELECTIVE_PROBE).root();
    LogicalOperator.HashJoin join =
        (LogicalOperator.HashJoin)
            PhysicalMappingTest.find(
                root, operator -> operator instanceof LogicalOperator.HashJoin);
    LogicalOperator build = ((LogicalOperator.SemiMasker) join.build()).child();
    LogicalOperator.ScanNodeTable target =
        (LogicalOperator.ScanNodeTable)
            PhysicalMappingTest.find(
                build, operator -> operator instanceof LogicalOperator.ScanNodeTable);
    var key = join.joinNodeIds().getFirst();
    LogicalOperator flattened =
        new LogicalOperator.Flatten(join.probe().schema().groupPos(key), join.probe());
    LogicalOperator.SemiMasker masker =
        new LogicalOperator.SemiMasker(
            SemiMaskKeyType.NODE,
            io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType.SCAN_NODE,
            key,
            target.tableIds(),
            flattened);
    LogicalOperator.Accumulate accumulate =
        new LogicalOperator.Accumulate(AccumulateType.REGULAR, masker);
    LogicalOperator probe =
        new LogicalOperator.Flatten(accumulate.schema().groupPos(key), accumulate);
    return new LogicalOperator.HashJoin(
        join.joinNodeIds(),
        JoinType.INNER,
        SipInfo.PROBE_TO_BUILD,
        probe,
        build,
        join.alternatives(),
        null);
  }

  @Test
  void aProbeToBuildPlanRunsTheAccumulateThenTheMaskedBuildThenTheProbe() {
    LogicalOperator join = probeToBuild();
    PhysicalPlan plan = fixture.mapFragment(join);
    assertEquals(3, plan.pipelines().size(), plan.explain());
    Pipeline accumulate = plan.pipelines().get(0);
    Pipeline build = plan.pipelines().get(1);
    Pipeline probe = plan.pipelines().get(2);
    assertSame(PhysicalOperatorType.RESULT_COLLECTOR, accumulate.sink().type(), plan.explain());
    assertSame(PhysicalOperatorType.HASH_JOIN_BUILD, build.sink().type(), plan.explain());
    assertSame(PhysicalOperatorType.TABLE_FUNCTION_CALL, probe.source().type(), plan.explain());
    assertTrue(build.dependencies().contains(accumulate), "the masked build waits for the mask");
    assertTrue(probe.dependencies().containsAll(List.of(build, accumulate)), plan.explain());
    assertMasksBeforeTargets(plan);
    SemiMasker masker = (SemiMasker) operators(plan, PhysicalOperatorType.SEMI_MASKER).getFirst();
    assertTrue(masker.describe().contains("sip=PROBE_TO_BUILD"), plan.explain());
    assertSame(
        PhysicalOperatorType.SCAN_NODE_TABLE,
        plan.operator(masker.targetIds().getFirst()).type(),
        plan.explain());
    List<String> expected = sorted(fixture.executeInAllModes(fixture.mapFragment(strip(join)), 1));
    assertEquals(1, expected.size());
    for (int threads : new int[] {1, 4}) {
      PipelineFixture.Run run = fixture.executeInAllModes(plan, threads);
      assertEquals(expected, sorted(run), threads + " workers");
      int scan = masker.targetIds().getFirst();
      long set = run.profile().get(QueryProfile.Metric.MASK_SET_OFFSETS, masker.id());
      long places = run.profile().get(QueryProfile.Metric.MASK_DOMAIN, masker.id());
      assertTrue(set >= 1 && set < places, set + " of " + places + " places masked");
      assertTrue(
          run.profile().get(QueryProfile.Metric.OUTPUT_ROWS, scan) <= set,
          "the build-side scan emits only masked places");
      assertTrue(
          run.profile().get(QueryProfile.Metric.MASK_ROWS_FILTERED, scan) > 0,
          "the probe-side mask filtered build-side rows");
    }
  }

  @Test
  void aPlanWithoutSemiMaskersHasNoProducerAndNoConsumer() {
    PhysicalPlan plan = fixture.mapFragment(strip(fixture.optimize(NEIGHBOUR).root()));
    assertTrue(operators(plan, PhysicalOperatorType.SEMI_MASKER).isEmpty(), plan.explain());
    assertFalse(plan.explain().contains("maskedBy"), plan.explain());
    assertFalse(plan.explain().contains("sip=BUILD_TO_PROBE"), plan.explain());
    assertBuildBeforeProbe(plan);
  }

  /** {@code operator} without semi maskers, accumulates of probe-to-build SIP, or SIP fields. */
  static LogicalOperator strip(LogicalOperator operator) {
    return switch (operator) {
      case LogicalOperator.SemiMasker masker -> strip(masker.child());
      case LogicalOperator.HashJoin join -> {
        LogicalOperator probe = strip(join.probe());
        if (join.sipInfo().equals(SipInfo.PROBE_TO_BUILD)) {
          probe = unaccumulate(probe);
        }
        LogicalOperator.HashJoin stripped =
            new LogicalOperator.HashJoin(
                join.joinNodeIds(),
                join.joinType(),
                SipInfo.NONE,
                probe,
                strip(join.build()),
                join.alternatives(),
                null);
        yield join.uniqueByMultiplicity() ? stripped.withUniqueByMultiplicity() : stripped;
      }
      default -> {
        List<LogicalOperator> children = new ArrayList<>();
        for (LogicalOperator child : operator.children()) {
          children.add(strip(child));
        }
        yield operator.withChildren(children);
      }
    };
  }

  /** The probe side of a probe-to-build join without its accumulate and the flattens above it. */
  private static LogicalOperator unaccumulate(LogicalOperator probe) {
    LogicalOperator current = probe;
    while (current instanceof LogicalOperator.Flatten flatten) {
      current = flatten.child();
    }
    return current instanceof LogicalOperator.Accumulate accumulate ? accumulate.child() : probe;
  }

  /** The rows a targeted scan emits or the edges a targeted extension expands. */
  private static long targetWork(PhysicalOperator target, QueryProfile profile) {
    return switch (target.type()) {
      // A scan's work includes the rows its scan predicates evaluated and dropped.
      case SCAN_NODE_TABLE ->
          profile.get(QueryProfile.Metric.OUTPUT_ROWS, target.id())
              + profile.get(QueryProfile.Metric.PREDICATE_ROWS_DROPPED, target.id());
      case SCAN_REL_TABLE ->
          profile.get(QueryProfile.Metric.EXPANSIONS, target.id())
              + profile.get(QueryProfile.Metric.PREDICATE_ROWS_DROPPED, target.id());
      default -> throw new AssertionError("not a mask target: " + target.type());
    };
  }

  /**
   * The operator of the mask-free plan that corresponds to {@code target}: removing maskers and the
   * probe-to-build accumulate leaves each target's own description unchanged.
   */
  private static PhysicalOperator counterpart(PhysicalPlan unmasked, PhysicalOperator target) {
    PhysicalOperator found = null;
    for (PhysicalOperator candidate : operators(unmasked, target.type())) {
      if (candidate.describe().equals(target.describe())) {
        assertTrue(found == null, "ambiguous counterpart of " + target.describe());
        found = candidate;
      }
    }
    assertNotNull(found, "no counterpart of " + target.describe() + "\n" + unmasked.explain());
    return found;
  }

  /**
   * Benchmark queries with an always-true {@code ID > 0} filter on each node whose hash join and
   * semi masker native {@code v0.22.1} drops: a primary-key lookup join replaces the join of a bare
   * node scan under a small outer side, and {@code COUNT(n.pk)} counts {@code n._ID}, so the scan
   * that only read the key goes away. The filter keeps the scan and its join, so the SIP coverage
   * of these shapes stays.
   */
  static final Map<Integer, String> SIP_VARIANTS =
      Map.ofEntries(
          Map.entry(1, "p.ID > 0"),
          Map.entry(3, "person.ID > 0 AND org.ID > 0"),
          Map.entry(7, "place.ID > 0"),
          Map.entry(11, "p.ID > 0"),
          Map.entry(13, "p2.ID > 0"),
          Map.entry(14, "f.ID > 0"),
          Map.entry(15, "f.ID > 0"),
          Map.entry(17, "t.ID > 0"),
          Map.entry(18, "p.ID > 0"),
          Map.entry(19, "c.ID > 0 AND l.ID > 0"),
          Map.entry(22, "c.ID > 0"),
          Map.entry(24, "p.ID > 0"),
          Map.entry(25, "p2.ID > 0"),
          Map.entry(26, "f.ID > 0"),
          Map.entry(27, "c.ID > 0"),
          Map.entry(28, "p.ID > 0"));

  /** Benchmark query {@code query} with {@code predicate} conjoined to its WHERE clause. */
  static String withPredicate(int query, String predicate) {
    String text = PipelineFixture.benchmarkQuery(query);
    int returnAt = text.indexOf("RETURN");
    String head = text.substring(0, returnAt);
    String join = head.contains("WHERE") ? "AND " : "WHERE ";
    return head + join + predicate + " " + text.substring(returnAt);
  }

  /** The benchmark fragments, then the fragments of each {@link #SIP_VARIANTS} query. */
  static List<BenchmarkFragmentEquivalenceTest.Fragment> sipFragments() {
    List<BenchmarkFragmentEquivalenceTest.Fragment> fragments =
        new ArrayList<>(BenchmarkFragmentEquivalenceTest.fragments(fixture));
    for (Map.Entry<Integer, String> variant : new TreeMap<>(SIP_VARIANTS).entrySet()) {
      int query = variant.getKey();
      fragments.addAll(
          BenchmarkFragmentEquivalenceTest.fragments(
              fixture,
              query,
              "q%02d+[%s]".formatted(query, variant.getValue()),
              withPredicate(query, variant.getValue())));
    }
    return fragments;
  }

  @Test
  void everyBenchmarkSipFragmentReturnsTheSameRowsWithLessTargetedWork() {
    int fragmentsWithMasks = 0;
    int filteringMaskers = 0;
    for (BenchmarkFragmentEquivalenceTest.Fragment fragment : sipFragments()) {
      PhysicalPlan masked = fixture.mapFragment(fragment.root());
      List<PhysicalOperator> maskers = operators(masked, PhysicalOperatorType.SEMI_MASKER);
      if (maskers.isEmpty()) {
        continue;
      }
      fragmentsWithMasks++;
      PhysicalPlan unmasked = fixture.mapFragment(strip(fragment.root()));
      for (int threads : new int[] {1, 4}) {
        String label = fragment.label() + " with " + threads + " workers";
        PipelineFixture.Run with =
            fixture.executeInAllModes(masked, ExecutionOptions.withThreads(threads));
        PipelineFixture.Run without =
            fixture.executeInAllModes(unmasked, ExecutionOptions.withThreads(threads));
        assertEquals(sorted(without), sorted(with), label);
        for (PhysicalOperator operator : maskers) {
          SemiMasker masker = (SemiMasker) operator;
          long set = with.profile().get(QueryProfile.Metric.MASK_SET_OFFSETS, masker.id());
          long domain = with.profile().get(QueryProfile.Metric.MASK_DOMAIN, masker.id());
          assertTrue(set <= domain && domain > 0, label + " masker #" + masker.id());
          long withWork = 0;
          long withoutWork = 0;
          for (int target : masker.targetIds()) {
            PhysicalOperator physical = masked.operator(target);
            long maskedWork = targetWork(physical, with.profile());
            long unmaskedWork = targetWork(counterpart(unmasked, physical), without.profile());
            assertTrue(
                maskedWork <= unmaskedWork,
                label + " target #" + target + ": " + maskedWork + " > " + unmaskedWork);
            withWork += maskedWork;
            withoutWork += unmaskedWork;
          }
          // A target the mask-free plan never reaches (its input is empty) cannot do less.
          if (set < domain && withoutWork > 0) {
            assertTrue(
                withWork < withoutWork,
                label
                    + " masker #"
                    + masker.id()
                    + " sets "
                    + set
                    + " of "
                    + domain
                    + " offsets, so its targets must do strictly less: "
                    + withWork
                    + " vs "
                    + withoutWork);
            if (threads == 1) {
              filteringMaskers++;
            }
          }
        }
      }
    }
    assertTrue(fragmentsWithMasks >= 25, "SIP fragments: " + fragmentsWithMasks);
    assertTrue(filteringMaskers >= 25, "maskers that did strictly less: " + filteringMaskers);
  }
}
