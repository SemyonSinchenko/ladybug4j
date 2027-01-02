package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The optimizer rules of one database configuration: the built-in rules on by default unless
 * switched off by name, the other built-in rules switched on by name, and user rule objects in
 * registration order. Discovery of plugin rules is the database options' job ({@code
 * main.Plugins}); this class only validates and places what it is given. {@link #sequence()}
 * validates the configuration and builds the configured pass sequence: the default sequence with
 * the running built-in rules first, in registry order, then the user rules, each at its anchor.
 *
 * <p>Lifetime: immutable configuration ({@code IMMUTABLE_PLAN}).
 */
public final class OptimizerRules {

  /** The built-in rules, in the order they run at one anchor. */
  private static final List<OptimizerRule> BUILT_IN =
      List.of(
          new TimeRespectingOrderedSteps(),
          new GeneratedTopK(),
          new AggregateKeysByNodeId(),
          new AggregateOptionalMatches(),
          new CountExtendTrees(),
          new AdaptiveConjunctOrder(),
          new BatchFlatMatches(),
          new DistinctRecursiveWalks(),
          new WeightedRecursiveWalks(),
          new DegreeCounts(),
          new TopKBoundaryFlatten(),
          new SpreadFanOut(),
          new BatchAndByteJoinCost(),
          new SemiMaskedJoinCost(),
          new NotNullAndInequalityShares(),
          new SeedDegreeEstimates(),
          new DegreeMomentEstimates(),
          new ClosureSampleEstimates(),
          new NegatedEdgeDensity(),
          new EmptyListCosts(),
          new CanonicalJoinOrderTies(),
          new GreedyJoinOrderBound(),
          new UncappedCorrelatedDomains(),
          new MaskedCorrelatedDomains(),
          new MaskedClosingBuilds(),
          new ToOneExtensions(),
          new ToOneExtensionCosts(),
          new MergePassThroughMatches(),
          new UnrollShortWalks(),
          new CorrelatedKeyMasks(),
          new MultiTableRelCounts());

  /** The built-in rules that run unless switched off by name. */
  private static final Set<String> ON_BY_DEFAULT =
      Set.of(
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
          "MultiTableRelCounts");

  private static final OptimizerRules DEFAULTS =
      new OptimizerRules(List.of(), List.of(), List.of());

  private final List<String> optIn;
  private final List<String> optOut;
  private final List<OptimizerRule> user;

  private OptimizerRules(List<String> optIn, List<String> optOut, List<OptimizerRule> user) {
    this.optIn = List.copyOf(optIn);
    this.optOut = List.copyOf(optOut);
    this.user = List.copyOf(user);
  }

  /** No configured rules: the default sequence with the built-in rules on by default. */
  public static OptimizerRules none() {
    return DEFAULTS;
  }

  /** Every built-in rule off and no user rule: the default sequence alone. */
  public static OptimizerRules defaultSequenceOnly() {
    return new OptimizerRules(List.of(), builtInOnByDefaultNames(), List.of());
  }

  /** Exactly the built-in rules {@code names}, every other built-in rule off, and no user rule. */
  public static OptimizerRules only(List<String> names) {
    List<String> off = new ArrayList<>(builtInOnByDefaultNames());
    off.removeAll(names);
    return new OptimizerRules(names, off, List.of());
  }

  /**
   * The built-in rules {@code optInNames} switched on and the user rules {@code userRules}
   * registered in their order; the rules on by default stay on. Names and anchors are validated by
   * {@link #sequence()}.
   */
  public static OptimizerRules of(List<String> optInNames, List<OptimizerRule> userRules) {
    return new OptimizerRules(optInNames, List.of(), userRules);
  }

  /**
   * The built-in rules {@code optInNames} switched on, {@code optOutNames} switched off, and the
   * user rules {@code userRules} registered in their order. Names and anchors are validated by
   * {@link #sequence()}.
   */
  public static OptimizerRules of(
      List<String> optInNames, List<String> optOutNames, List<OptimizerRule> userRules) {
    return new OptimizerRules(optInNames, optOutNames, userRules);
  }

  /** The built-in rules, on by default or off by default, in registry order. */
  public static List<OptimizerRule> builtInOptIn() {
    return BUILT_IN;
  }

  /** The names of {@link #builtInOptIn()}. */
  public static List<String> builtInOptInNames() {
    List<String> names = new ArrayList<>();
    for (OptimizerRule rule : BUILT_IN) {
      names.add(rule.name());
    }
    return List.copyOf(names);
  }

  /** The names of the built-in rules that run unless switched off, in registry order. */
  public static List<String> builtInOnByDefaultNames() {
    List<String> names = new ArrayList<>();
    for (OptimizerRule rule : BUILT_IN) {
      if (ON_BY_DEFAULT.contains(rule.name())) {
        names.add(rule.name());
      }
    }
    return List.copyOf(names);
  }

  /** These rules with the built-in rule {@code name} switched on as well. */
  public OptimizerRules withOptIn(String name) {
    List<String> names = new ArrayList<>(optIn);
    names.add(name);
    return new OptimizerRules(names, optOut, user);
  }

  /** These rules with the built-in rule {@code name} switched off. */
  public OptimizerRules withOptOut(String name) {
    List<String> names = new ArrayList<>(optOut);
    names.add(name);
    return new OptimizerRules(optIn, names, user);
  }

  /** These rules with {@code rule} registered after the user rules already registered. */
  public OptimizerRules withUserRule(OptimizerRule rule) {
    List<OptimizerRule> rules = new ArrayList<>(user);
    rules.add(rule);
    return new OptimizerRules(optIn, optOut, rules);
  }

  /** The switched-on built-in rule names, as given. */
  public List<String> optInNames() {
    return optIn;
  }

  /** The switched-off built-in rule names, as given. */
  public List<String> optOutNames() {
    return optOut;
  }

  /** The user rules in registration order. */
  public List<OptimizerRule> userRules() {
    return user;
  }

  /** Whether statistics collection must add degree moments: {@code DegreeMomentEstimates} runs. */
  public boolean readsDegreeMoments() {
    return runs("DegreeMomentEstimates");
  }

  /**
   * Whether statistics collection must sample the cycles of query graphs: {@code
   * ClosureSampleEstimates} runs.
   */
  public boolean readsCycleCounts() {
    return runs("ClosureSampleEstimates");
  }

  /** Whether the built-in rule {@code name} runs: on by default and not switched off, or on. */
  private boolean runs(String name) {
    return optIn.contains(name) || (ON_BY_DEFAULT.contains(name) && !optOut.contains(name));
  }

  /**
   * The default sequence with these rules at their anchors.
   *
   * @throws IllegalArgumentException naming the rule and the name when an opt-in name is unknown, a
   *     name is used twice or equals a pass of the default sequence, or an anchor is not a pass of
   *     the default sequence
   */
  public PassSequence sequence() {
    PassSequence base = PassSequence.nativeOrder();
    Set<String> passNames = new HashSet<>();
    for (PassSequence.Step step : base.steps()) {
      passNames.add(step.name());
    }
    Set<String> used = new HashSet<>();
    List<OptimizerRule> configured = new ArrayList<>();
    List<OptimizerTrace.RuleOrigin> origins = new ArrayList<>();
    checkBuiltInNames(optIn, "enabled");
    Set<String> disabled = checkBuiltInNames(optOut, "disabled");
    for (String name : optIn) {
      if (disabled.contains(name)) {
        throw new IllegalArgumentException(
            "optimizer rule '" + name + "' is both enabled and disabled");
      }
    }
    for (OptimizerRule rule : BUILT_IN) {
      if (runs(rule.name())) {
        used.add(rule.name());
        configured.add(rule);
        origins.add(
            optIn.contains(rule.name())
                ? OptimizerTrace.RuleOrigin.BUILT_IN_OPT_IN
                : OptimizerTrace.RuleOrigin.BUILT_IN_DEFAULT);
      }
    }
    for (OptimizerRule rule : user) {
      Objects.requireNonNull(rule, "user rule");
      String name = Objects.requireNonNull(rule.name(), "user rule name");
      if (name.isBlank()) {
        throw new IllegalArgumentException("an optimizer rule has a blank name");
      }
      if (passNames.contains(name)) {
        throw new IllegalArgumentException(
            "optimizer rule '" + name + "' clashes with the optimizer pass of that name");
      }
      if (!used.add(name)) {
        throw new IllegalArgumentException(
            "optimizer rule name '" + name + "' clashes with another rule of that name");
      }
      configured.add(rule);
      origins.add(OptimizerTrace.RuleOrigin.USER);
    }
    PassSequence sequence = base;
    for (int i = 0; i < configured.size(); i++) {
      OptimizerRule rule = configured.get(i);
      OptimizerRule.Placement placement =
          rule.placement()
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "optimizer rule '" + rule.name() + "' has no placement"));
      if (!passNames.contains(placement.anchor())) {
        throw new IllegalArgumentException(
            "optimizer rule '"
                + rule.name()
                + "' is placed "
                + placement.render()
                + ", which is not a pass of the optimizer");
      }
      sequence = sequence.withRule(rule, origins.get(i));
    }
    if (used.contains("AggregateKeysByNodeId")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      // The rule's keys are withheld from join order, so it is chosen for the IDs it groups by.
      sequence = sequence.replace("JoinOrder", step.withheldAggregateKeys());
    }
    if (used.contains("BatchAndByteJoinCost")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withBatchesAndBytes());
    }
    if (used.contains("SemiMaskedJoinCost")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withSemiMaskedShares());
    }
    if (used.contains("NotNullAndInequalityShares")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withPredicateShares());
    }
    if (used.contains("SeedDegreeEstimates")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withSeedDegrees());
    }
    if (used.contains("DegreeMomentEstimates")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withDegreeMoments());
    }
    if (used.contains("ClosureSampleEstimates")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withCycleCounts());
    }
    if (used.contains("NegatedEdgeDensity")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withNegatedEdges());
    }
    if (used.contains("EmptyListCosts")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withEmptyLists());
    }
    if (used.contains("CanonicalJoinOrderTies")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withCanonicalTies());
    }
    if (used.contains("GreedyJoinOrderBound")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withGreedyBound());
    }
    if (used.contains("MaskedCorrelatedDomains")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence =
          sequence.replace(
              "JoinOrder",
              step.withCorrelatedDomains(JoinOrderStep.CorrelatedDomains.CAPPED_WHERE_MASKED));
    }
    // UncappedCorrelatedDomains is switched on explicitly, so it overrides the default.
    if (used.contains("UncappedCorrelatedDomains")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence =
          sequence.replace(
              "JoinOrder", step.withCorrelatedDomains(JoinOrderStep.CorrelatedDomains.UNCAPPED));
    }
    if (used.contains("MaskedClosingBuilds")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withMaskedClosingBuilds());
    }
    if (used.contains("ToOneExtensionCosts")
        && sequence.named("JoinOrder") instanceof JoinOrderStep step) {
      sequence = sequence.replace("JoinOrder", step.withToOneExtensions());
    }
    return sequence;
  }

  /** The given built-in names as a set, each known and given once. */
  private static Set<String> checkBuiltInNames(List<String> names, String verb) {
    Set<String> seen = new HashSet<>();
    for (String name : names) {
      if (!builtInOptInNames().contains(name)) {
        throw new IllegalArgumentException(
            "unknown built-in optimizer rule '"
                + name
                + "'; the built-in rules are "
                + String.join(", ", builtInOptInNames()));
      }
      if (!seen.add(name)) {
        throw new IllegalArgumentException("optimizer rule '" + name + "' is " + verb + " twice");
      }
    }
    return seen;
  }

  /**
   * The identity of the configured rule set: the running built-in rules in registry order, then
   * each user rule's name and {@link OptimizerRule#version()}, in registration order; empty for
   * {@link #defaultSequenceOnly()}.
   */
  public String identity() {
    StringBuilder out = new StringBuilder();
    for (OptimizerRule rule : BUILT_IN) {
      if (runs(rule.name())) {
        out.append(out.isEmpty() ? "" : ";").append(rule.name());
      }
    }
    for (OptimizerRule rule : user) {
      out.append(out.isEmpty() ? "" : ";")
          .append("user:")
          .append(rule.name())
          .append('@')
          .append(rule.version());
    }
    return out.toString();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof OptimizerRules that
        && optIn.equals(that.optIn)
        && optOut.equals(that.optOut)
        && user.equals(that.user);
  }

  @Override
  public int hashCode() {
    return 31 * (31 * optIn.hashCode() + optOut.hashCode()) + user.hashCode();
  }

  @Override
  public String toString() {
    return identity().isEmpty() ? "no optimizer rules" : identity();
  }
}
