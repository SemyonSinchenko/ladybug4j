package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerContracts;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The optimizer rule interface, the built-in opt-in registry, configured sequences, their
 * validation, the trace of configured rules, and rule failures, over the benchmark schema.
 */
class OptimizerRulesTest {

  /** A class C form over {@code knows.creationDate}: increasing values along the path. */
  private static final String CLASS_C =
      "MATCH p = (a:Person)-[:knows*2..3]->(b:Person) WHERE all(i IN range(1, length(p) - 1)"
          + " WHERE properties(rels(p), 'creationDate')[i + 1] >"
          + " properties(rels(p), 'creationDate')[i]) RETURN count(DISTINCT a)";

  private static final String TOP_K =
      "MATCH (a:Person) RETURN a.firstName ORDER BY a.firstName LIMIT 3";

  private static final OptimizerRules ORDERED_STEPS =
      OptimizerRules.only(List.of("TimeRespectingOrderedSteps"));

  /** What a test rule does with the plan. */
  private enum Behaviour {
    /** Returns its input with one reason line. */
    REASON,
    /** Throws for a plan with a recursive extend, otherwise returns its input. */
    THROW_ON_RECURSIVE,
    /** Strips every flatten, which the after-factorization checkpoint rejects. */
    STRIP_FLATTENS
  }

  private record TestRule(String name, OptimizerRule.Placement at, Behaviour behaviour)
      implements OptimizerRule {

    @Override
    public Optional<OptimizerRule.Placement> placement() {
      return Optional.of(at);
    }

    @Override
    public LogicalOperator apply(LogicalOperator root, RuleContext context) {
      return switch (behaviour) {
        case REASON -> {
          context.reason(name + " saw " + root.type());
          yield root;
        }
        case THROW_ON_RECURSIVE -> {
          if (contains(root, RecursiveExtend.class)) {
            throw new IllegalStateException("no recursive extends, please");
          }
          yield root;
        }
        case STRIP_FLATTENS -> Factorization.strip(root);
      };
    }
  }

  private static boolean contains(LogicalOperator operator, Class<?> type) {
    if (type.isInstance(operator)) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (contains(child, type)) {
        return true;
      }
    }
    return false;
  }

  private static OptimizedPlan optimize(String query, PassSequence sequence) {
    return Optimizer.optimize(PlannerFixtures.bind(query), Optional.empty(), 0, sequence);
  }

  private static List<String> names(List<PassSequence.Step> passes) {
    List<String> names = new ArrayList<>();
    for (PassSequence.Step pass : passes) {
      names.add(pass.name());
    }
    return names;
  }

  private static List<String> traceNames(OptimizedPlan optimized) {
    List<String> names = new ArrayList<>();
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      names.add(entry.name());
    }
    return names;
  }

  private static OptimizerTrace.Entry entry(OptimizedPlan optimized, String name) {
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.name().equals(name)) {
        return entry;
      }
    }
    throw new AssertionError(name + " not in the trace:\n" + optimized.trace().render());
  }

  private static RecursiveExtend recursive(OptimizedPlan optimized) {
    List<RecursiveExtend> found = new ArrayList<>();
    collect(optimized.plan().root(), found);
    assertEquals(1, found.size(), optimized.plan().explain());
    return found.getFirst();
  }

  private static void collect(LogicalOperator operator, List<RecursiveExtend> out) {
    if (operator instanceof RecursiveExtend extend) {
      out.add(extend);
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, out);
    }
  }

  @Test
  void optInRulesAreListed() {
    assertEquals(
        List.of(
            "TimeRespectingOrderedSteps",
            "GeneratedTopK",
            "AggregateKeysByNodeId",
            "AggregateOptionalMatches",
            "CountExtendTrees",
            "AdaptiveConjunctOrder",
            "BatchFlatMatches",
            "DistinctRecursiveWalks",
            "WeightedRecursiveWalks",
            "DegreeCounts",
            "TopKBoundaryFlatten",
            "SpreadFanOut",
            "BatchAndByteJoinCost",
            "SemiMaskedJoinCost",
            "NotNullAndInequalityShares",
            "SeedDegreeEstimates",
            "DegreeMomentEstimates",
            "ClosureSampleEstimates",
            "NegatedEdgeDensity",
            "EmptyListCosts",
            "CanonicalJoinOrderTies",
            "GreedyJoinOrderBound",
            "UncappedCorrelatedDomains",
            "MaskedCorrelatedDomains",
            "MaskedClosingBuilds",
            "ToOneExtensions",
            "ToOneExtensionCosts",
            "MergePassThroughMatches",
            "UnrollShortWalks",
            "CorrelatedKeyMasks",
            "MultiTableRelCounts"),
        OptimizerRules.builtInOptInNames());
    List<OptimizerRule.Placement> placements = new ArrayList<>();
    for (OptimizerRule rule : OptimizerRules.builtInOptIn()) {
      placements.add(rule.placement().orElseThrow());
    }
    assertEquals(
        List.of(
            OptimizerRule.Placement.after("TimeRespectingResultForm"),
            OptimizerRule.Placement.after("TimeRespectingResultForm"),
            OptimizerRule.Placement.before("RemoveUnnecessaryJoinOptimizer"),
            OptimizerRule.Placement.before("ProjectionPushDownOptimizer"),
            OptimizerRule.Placement.before("ForeignJoinPushDownOptimizer"),
            OptimizerRule.Placement.after("TimeRespectingResultForm"),
            OptimizerRule.Placement.before("FactorizationRewriter"),
            OptimizerRule.Placement.before("FactorizationRewriter"),
            OptimizerRule.Placement.before("FactorizationRewriter"),
            OptimizerRule.Placement.before("FactorizationRewriter"),
            OptimizerRule.Placement.after("TimeRespectingResultForm"),
            OptimizerRule.Placement.before("FactorizationRewriter"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("FactorizationRewriter"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.before("JoinOrder"),
            OptimizerRule.Placement.after("HashJoinSIPOptimizer"),
            OptimizerRule.Placement.before("ForeignJoinPushDownOptimizer")),
        placements);
    List<String> passes = names(PassSequence.nativeOrder().steps());
    for (String name : OptimizerRules.builtInOptInNames()) {
      assertFalse(passes.contains(name), name);
    }
    assertEquals(
        List.of(
            "AggregateOptionalMatches",
            "WeightedRecursiveWalks",
            "TopKBoundaryFlatten",
            "DegreeMomentEstimates",
            "ClosureSampleEstimates",
            "NegatedEdgeDensity",
            "MaskedCorrelatedDomains",
            "MaskedClosingBuilds",
            "MergePassThroughMatches",
            "UnrollShortWalks",
            "CorrelatedKeyMasks",
            "MultiTableRelCounts"),
        OptimizerRules.builtInOnByDefaultNames());
    List<String> supported = new ArrayList<>();
    for (SupportEntry entry : OptimizerContracts.optInRules()) {
      supported.add(entry.contract());
      String state =
          OptimizerRules.builtInOnByDefaultNames().contains(entry.contract())
              ? "on by default"
              : "off by default";
      assertTrue(entry.supportedScope().contains(state), entry.supportedScope());
    }
    assertEquals(OptimizerRules.builtInOptInNames(), supported);
    assertTrue(OptimizerContracts.all().containsAll(OptimizerContracts.optInRules()));
  }

  @Test
  void aConfiguredSequenceKeepsTheDefaultOrderAndItsCheckpoints() {
    TestRule user =
        new TestRule(
            "x", OptimizerRule.Placement.after("UniqueKeysByMultiplicity"), Behaviour.REASON);
    PassSequence configured = ORDERED_STEPS.withUserRule(user).sequence();
    PassSequence base = PassSequence.nativeOrder();
    List<String> withoutRules = names(configured.steps());
    assertEquals(base.steps().size() + 2, withoutRules.size());
    assertTrue(withoutRules.remove("x"));
    assertTrue(withoutRules.remove("TimeRespectingOrderedSteps"));
    assertEquals(names(base.steps()), withoutRules);
    assertEquals(base.nativePassNames(), configured.nativePassNames());

    List<String> configuredNames = names(configured.steps());
    int distinct = configuredNames.indexOf("UniqueKeysByMultiplicity");
    int factorization = configuredNames.indexOf("FactorizationRewriter");
    // The rule after the pass a checkpoint follows runs before that checkpoint.
    assertEquals(distinct + 1, configuredNames.indexOf("x"));
    assertEquals(Optional.empty(), configured.checkpointAfter(distinct));
    assertEquals(
        Optional.of(PlanValidator.Checkpoint.FLATTEN_FREE),
        configured.checkpointAfter(distinct + 1));
    assertEquals(
        Optional.of(PlanValidator.Checkpoint.FACTORIZED),
        configured.checkpointAfter(factorization));
    assertEquals(
        configuredNames.indexOf("TimeRespectingResultForm") + 1,
        configuredNames.indexOf("TimeRespectingOrderedSteps"));
    int checkpoints = 0;
    for (int i = 0; i < configured.steps().size(); i++) {
      checkpoints += configured.checkpointAfter(i).isPresent() ? 1 : 0;
    }
    assertEquals(2, checkpoints);
    assertEquals(base.steps(), OptimizerRules.defaultSequenceOnly().sequence().steps());
    // The rules on by default run at their anchors unless switched off.
    List<String> defaults = names(OptimizerRules.none().sequence().steps());
    assertTrue(defaults.remove("AggregateOptionalMatches"));
    assertTrue(defaults.remove("WeightedRecursiveWalks"));
    assertTrue(defaults.remove("TopKBoundaryFlatten"));
    assertTrue(defaults.remove("DegreeMomentEstimates"));
    assertTrue(defaults.remove("ClosureSampleEstimates"));
    assertTrue(defaults.remove("NegatedEdgeDensity"));
    assertTrue(defaults.remove("MaskedCorrelatedDomains"));
    assertTrue(defaults.remove("MaskedClosingBuilds"));
    assertTrue(defaults.remove("MergePassThroughMatches"));
    assertTrue(defaults.remove("UnrollShortWalks"));
    assertTrue(defaults.remove("CorrelatedKeyMasks"));
    assertTrue(defaults.remove("MultiTableRelCounts"));
    assertEquals(names(base.steps()), defaults);
    List<String> oneOff =
        names(OptimizerRules.none().withOptOut("TopKBoundaryFlatten").sequence().steps());
    assertTrue(oneOff.remove("AggregateOptionalMatches"));
    assertTrue(oneOff.remove("WeightedRecursiveWalks"));
    assertTrue(oneOff.remove("DegreeMomentEstimates"));
    assertTrue(oneOff.remove("ClosureSampleEstimates"));
    assertTrue(oneOff.remove("NegatedEdgeDensity"));
    assertTrue(oneOff.remove("MaskedCorrelatedDomains"));
    assertTrue(oneOff.remove("MaskedClosingBuilds"));
    assertTrue(oneOff.remove("MergePassThroughMatches"));
    assertTrue(oneOff.remove("UnrollShortWalks"));
    assertTrue(oneOff.remove("CorrelatedKeyMasks"));
    assertTrue(oneOff.remove("MultiTableRelCounts"));
    assertEquals(names(base.steps()), oneOff);
  }

  @Test
  void twoRulesAtOneAnchorRunInRegistrationOrder() {
    OptimizerRule.Placement afterTopK = OptimizerRule.Placement.after("TopKOptimizer");
    OptimizerRules rules =
        OptimizerRules.none()
            .withUserRule(new TestRule("x", afterTopK, Behaviour.REASON))
            .withUserRule(new TestRule("y", afterTopK, Behaviour.REASON))
            .withUserRule(
                new TestRule(
                    "w", OptimizerRule.Placement.before("ExistenceRewriter"), Behaviour.REASON));
    OptimizedPlan optimized = optimize(TOP_K, rules.sequence());
    List<String> trace = traceNames(optimized);
    int topK = trace.indexOf("TopKOptimizer");
    assertEquals(
        List.of("TopKOptimizer", "x", "y", "w", "ExistenceRewriter"),
        trace.subList(topK, topK + 5),
        optimized.trace().render());
  }

  @Test
  void aUserRuleIsInTheTraceAtItsPlacementWithItsReasons() {
    OptimizerRules rules =
        OptimizerRules.none()
            .withUserRule(
                new TestRule(
                    "x", OptimizerRule.Placement.after("TopKOptimizer"), Behaviour.REASON));
    OptimizedPlan optimized = optimize(TOP_K, rules.sequence());
    OptimizerTrace.Entry entry = entry(optimized, "x");
    assertEquals(
        Optional.of(
            new OptimizerTrace.Rule(
                OptimizerTrace.RuleOrigin.USER, OptimizerRule.Placement.after("TopKOptimizer"))),
        entry.rule());
    assertFalse(entry.changed());
    assertFalse(entry.nativePass());
    assertEquals(1, entry.reasons().size(), optimized.trace().render());
    assertTrue(entry.reasons().getFirst().startsWith("x saw "), entry.reasons().toString());
    int position = entry.position();
    assertTrue(
        optimized
            .trace()
            .render()
            .contains(
                position
                    + " x user rule after TopKOptimizer unchanged\n    "
                    + entry.reasons().getFirst()
                    + "\n"),
        optimized.trace().render());
    // The passes of the default sequence render as before.
    assertTrue(
        optimized.trace().render().contains(" TopKOptimizer IMPLEMENTED "),
        optimized.trace().render());
  }

  @Test
  void theOptInRuleMarksTheClassCExtendAndIsTracedAsChanged() {
    OptimizedPlan plain = optimize(CLASS_C, PassSequence.nativeOrder());
    assertTrue(recursive(plain).timeRespectingApplied(), plain.plan().explain());
    assertFalse(recursive(plain).timeRespecting().get().orderedSteps());
    assertFalse(traceNames(plain).contains("TimeRespectingOrderedSteps"));

    OptimizedPlan ordered = optimize(CLASS_C, ORDERED_STEPS.sequence());
    assertTrue(recursive(ordered).timeRespecting().get().orderedSteps());
    OptimizerTrace.Entry entry = entry(ordered, "TimeRespectingOrderedSteps");
    assertTrue(entry.changed(), ordered.trace().render());
    assertEquals(OptimizerTrace.RuleOrigin.BUILT_IN_OPT_IN, entry.rule().get().origin());
    assertTrue(
        ordered
            .trace()
            .render()
            .contains(
                " TimeRespectingOrderedSteps opt-in rule after TimeRespectingResultForm changed\n"),
        ordered.trace().render());
    assertTrue(entry.reasons().getFirst().endsWith(": ordered steps"), entry.reasons().toString());
    // The mark is the only difference.
    assertEquals(
        recursive(plain).timeRespecting().get().withOrderedSteps(),
        recursive(ordered).timeRespecting().get());
    // A plan without a time-respecting extend is left unchanged.
    assertFalse(
        entry(optimize(TOP_K, ORDERED_STEPS.sequence()), "TimeRespectingOrderedSteps").changed());
  }

  /**
   * Rule-plugins "Top-k marked": {@code GeneratedTopK} marks the top-k order-by and nothing else,
   * and is traced as changed with a reason line; without a top-k it changes nothing.
   */
  @Test
  void theGeneratedTopKRuleMarksTheTopKOrderBy() {
    OptimizerRules rules = OptimizerRules.of(List.of("GeneratedTopK"), List.of());
    OptimizedPlan plain = optimize(TOP_K, PassSequence.nativeOrder());
    OptimizedPlan marked = optimize(TOP_K, rules.sequence());
    LogicalOperator.OrderBy before = orderBy(plain.plan().root());
    LogicalOperator.OrderBy after = orderBy(marked.plan().root());
    assertFalse(before.generatedStage());
    assertTrue(after.generatedStage());
    // The mark is the only difference.
    assertEquals(before.withGeneratedStage(), after);
    OptimizerTrace.Entry entry = entry(marked, "GeneratedTopK");
    assertTrue(entry.changed(), marked.trace().render());
    assertEquals(OptimizerTrace.RuleOrigin.BUILT_IN_OPT_IN, entry.rule().get().origin());
    assertTrue(
        entry.reasons().getFirst().endsWith(": generated top-k stage"), entry.reasons().toString());
    assertFalse(entry(optimize(CLASS_C, rules.sequence()), "GeneratedTopK").changed());
  }

  private static LogicalOperator.OrderBy orderBy(LogicalOperator operator) {
    if (operator instanceof LogicalOperator.OrderBy orderBy) {
      return orderBy;
    }
    for (LogicalOperator child : operator.children()) {
      LogicalOperator.OrderBy found = orderBy(child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  @Test
  void aThrowingUserRuleFailsOnlyTheQueryItThrowsFor() {
    PassSequence sequence =
        OptimizerRules.none()
            .withUserRule(
                new TestRule(
                    "picky",
                    OptimizerRule.Placement.before("FilterPushDownOptimizer"),
                    Behaviour.THROW_ON_RECURSIVE))
            .sequence();
    PlannerInvariantException failure =
        assertThrows(PlannerInvariantException.class, () -> optimize(CLASS_C, sequence));
    assertTrue(
        failure.getMessage().startsWith("optimizer rule picky (user rule) failed: "),
        failure.getMessage());
    assertInstanceOf(IllegalStateException.class, failure.getCause());
    assertEquals("no recursive extends, please", failure.getCause().getMessage());
    assertFalse(entry(optimize(TOP_K, sequence), "picky").changed());
  }

  @Test
  void aUserRuleWhosePlanFailsACheckpointFailsNamingTheRule() {
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) RETURN a.firstName,"
            + " c.firstName";
    assertTrue(
        contains(optimize(query, PassSequence.nativeOrder()).plan().root(), Flatten.class),
        "the plan needs a flatten");
    PassSequence sequence =
        OptimizerRules.none()
            .withUserRule(
                new TestRule(
                    "unflattener",
                    OptimizerRule.Placement.after("FactorizationRewriter"),
                    Behaviour.STRIP_FLATTENS))
            .sequence();
    PlannerInvariantException failure =
        assertThrows(PlannerInvariantException.class, () -> optimize(query, sequence));
    assertTrue(
        failure.getMessage().startsWith("optimizer rule unflattener (user rule): "),
        failure.getMessage());
  }

  @Test
  void invalidConfigurationsFailNamingTheCause() {
    TestRule good =
        new TestRule("x", OptimizerRule.Placement.after("TopKOptimizer"), Behaviour.REASON);
    assertEquals(
        "unknown built-in optimizer rule 'NoSuchRule'; the built-in rules are"
            + " TimeRespectingOrderedSteps, GeneratedTopK, AggregateKeysByNodeId,"
            + " AggregateOptionalMatches, CountExtendTrees, AdaptiveConjunctOrder,"
            + " BatchFlatMatches, DistinctRecursiveWalks, WeightedRecursiveWalks, DegreeCounts,"
            + " TopKBoundaryFlatten, SpreadFanOut, BatchAndByteJoinCost, SemiMaskedJoinCost,"
            + " NotNullAndInequalityShares, SeedDegreeEstimates, DegreeMomentEstimates,"
            + " ClosureSampleEstimates, NegatedEdgeDensity, EmptyListCosts, CanonicalJoinOrderTies,"
            + " GreedyJoinOrderBound,"
            + " UncappedCorrelatedDomains,"
            + " MaskedCorrelatedDomains, MaskedClosingBuilds, ToOneExtensions, ToOneExtensionCosts,"
            + " MergePassThroughMatches, UnrollShortWalks, CorrelatedKeyMasks, MultiTableRelCounts",
        invalid(OptimizerRules.of(List.of("NoSuchRule"), List.of())));
    assertEquals(
        "optimizer rule 'TimeRespectingOrderedSteps' is enabled twice",
        invalid(
            OptimizerRules.of(
                List.of("TimeRespectingOrderedSteps", "TimeRespectingOrderedSteps"), List.of())));
    assertEquals(
        "optimizer rule 'TopKBoundaryFlatten' is disabled twice",
        invalid(
            OptimizerRules.of(
                List.of(), List.of("TopKBoundaryFlatten", "TopKBoundaryFlatten"), List.of())));
    assertEquals(
        "optimizer rule 'TopKBoundaryFlatten' is both enabled and disabled",
        invalid(
            OptimizerRules.none()
                .withOptIn("TopKBoundaryFlatten")
                .withOptOut("TopKBoundaryFlatten")));
    assertTrue(
        invalid(OptimizerRules.none().withOptOut("NoSuchRule"))
            .startsWith("unknown built-in optimizer rule 'NoSuchRule'"));
    assertEquals(
        "optimizer rule 'FilterPushDownOptimizer' clashes with the optimizer pass of that name",
        invalid(
            OptimizerRules.none()
                .withUserRule(
                    new TestRule(
                        "FilterPushDownOptimizer",
                        OptimizerRule.Placement.after("TopKOptimizer"),
                        Behaviour.REASON))));
    assertEquals(
        "optimizer rule name 'x' clashes with another rule of that name",
        invalid(OptimizerRules.none().withUserRule(good).withUserRule(good)));
    assertEquals(
        "optimizer rule name 'TimeRespectingOrderedSteps' clashes with another rule of that name",
        invalid(
            ORDERED_STEPS.withUserRule(
                new TestRule(
                    "TimeRespectingOrderedSteps",
                    OptimizerRule.Placement.after("TopKOptimizer"),
                    Behaviour.REASON))));
    assertEquals(
        "optimizer rule 'x' is placed after NoSuchPass, which is not a pass of the optimizer",
        invalid(
            OptimizerRules.none()
                .withUserRule(
                    new TestRule(
                        "x", OptimizerRule.Placement.after("NoSuchPass"), Behaviour.REASON))));
    // Another configured rule is not an anchor.
    assertEquals(
        "optimizer rule 'y' is placed after x, which is not a pass of the optimizer",
        invalid(
            OptimizerRules.none()
                .withUserRule(good)
                .withUserRule(
                    new TestRule("y", OptimizerRule.Placement.after("x"), Behaviour.REASON))));
  }

  private static String invalid(OptimizerRules rules) {
    return assertThrows(IllegalArgumentException.class, rules::sequence).getMessage();
  }

  @Test
  void theIdentityNamesTheConfiguredRuleSet() {
    TestRule user =
        new TestRule("x", OptimizerRule.Placement.after("TopKOptimizer"), Behaviour.REASON);
    assertEquals(
        "AggregateOptionalMatches;WeightedRecursiveWalks;TopKBoundaryFlatten;DegreeMomentEstimates;"
            + "ClosureSampleEstimates;NegatedEdgeDensity;MaskedCorrelatedDomains;MaskedClosingBuilds;"
            + "MergePassThroughMatches;UnrollShortWalks;CorrelatedKeyMasks;MultiTableRelCounts",
        OptimizerRules.none().identity());
    assertEquals("", OptimizerRules.defaultSequenceOnly().identity());
    assertEquals(
        "AggregateOptionalMatches;WeightedRecursiveWalks;DegreeMomentEstimates;"
            + "ClosureSampleEstimates;NegatedEdgeDensity;MaskedCorrelatedDomains;MaskedClosingBuilds;"
            + "MergePassThroughMatches;UnrollShortWalks;CorrelatedKeyMasks;MultiTableRelCounts",
        OptimizerRules.none().withOptOut("TopKBoundaryFlatten").identity());
    // Switching a rule on that is on by default changes nothing but the trace origin.
    assertEquals(
        OptimizerRules.none().identity(),
        OptimizerRules.none().withOptIn("TopKBoundaryFlatten").identity());
    assertEquals("TimeRespectingOrderedSteps", ORDERED_STEPS.identity());
    assertEquals("TimeRespectingOrderedSteps;user:x@", ORDERED_STEPS.withUserRule(user).identity());
    OptimizerRule versioned =
        new OptimizerRule() {
          @Override
          public String name() {
            return "x";
          }

          @Override
          public Optional<Placement> placement() {
            return user.placement();
          }

          @Override
          public LogicalOperator apply(LogicalOperator root, RuleContext context) {
            return root;
          }

          @Override
          public String version() {
            return "2";
          }
        };
    assertNotEquals(
        OptimizerRules.none().withUserRule(user).identity(),
        OptimizerRules.none().withUserRule(versioned).identity());
  }
}
