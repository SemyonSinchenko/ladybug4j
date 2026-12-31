package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.CaseExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule that aggregates an optional match before its left join: an aggregate
 * grouped by values of the outer rows, whose aggregates read only the optional pattern, first
 * aggregates the optional side by the join keys, then left-joins the outer rows with one row per
 * key and merges the partial results by the original keys. Nothing per optional row is built or
 * probed: {@code MATCH (p) OPTIONAL MATCH (p)-[:knows]-()<-[:hasCreator]-(m) WITH p, count(m)}
 * builds one count per person instead of every message of every friend.
 *
 * <p>The partial results merge like {@link AggregateKeysByNodeId}'s: counts and integer sums are
 * summed, minima and maxima merged; counts are summed as 128-bit integers and cast back to {@code
 * INT64}. An outer row without a match carries null partials: a count then counts zero rows, a
 * {@code COUNT(*)} counts the outer row once, and a sum, minimum or maximum contributes nothing, as
 * the null-extended row does without the rule. So an aggregated argument must be null exactly on
 * null-extended rows: it is a property (or internal ID) of a variable that only the optional side
 * binds. Outer rows may repeat a key; each repeat joins the same partial row, as it joined the same
 * optional rows before.
 *
 * <p>An aggregate whose aggregates are all {@code COUNT(*)} is left alone: the join then emits the
 * build's factorized lists and the count reads their sizes without enumerating them, so the partial
 * aggregate only adds work (LSQB q7 at SF1 on AWS: 1.08x at one worker).
 */
final class AggregateOptionalMatches implements OptimizerRule {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  @Override
  public String name() {
    return "AggregateOptionalMatches";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("ProjectionPushDownOptimizer"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator ->
            operator instanceof Aggregate aggregate ? rewrite(aggregate, context) : operator);
  }

  private static LogicalOperator rewrite(Aggregate aggregate, RuleContext context) {
    if (aggregate.aggregates().isEmpty()
        || !(aggregate.child() instanceof Projection projection)
        || !(projection.child() instanceof HashJoin join)
        || join.joinType() != JoinType.LEFT
        || !join.valueConditions().isEmpty()
        || join.weightedBuild()
        || alreadyAggregated(join)) {
      return aggregate;
    }
    Schema outer = join.probe().schema();
    Schema optional = join.build().schema();
    for (BoundExpression key : aggregate.keys()) {
      if (!outer.evaluable(key)) {
        return aggregate;
      }
    }
    for (BoundExpression payload : aggregate.payloads()) {
      if (!outer.evaluable(payload)) {
        return aggregate;
      }
    }
    boolean countsRowsOnly = true;
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      if (!mergeable(function) || !readsOptionalSideOnly(function, outer, optional)) {
        return aggregate;
      }
      countsRowsOnly &= AggregateKind.of(function.overload()) == AggregateKind.COUNT_STAR;
    }
    if (countsRowsOnly) {
      // COUNT(*) over the join already counts the build's factorized lists by their size; the
      // partial aggregate only adds work (LSQB q7).
      return aggregate;
    }

    // The optional side, one row per join key: the partial aggregates.
    List<BoundExpression> joinKeys = new ArrayList<>(join.joinNodeIds());
    List<BoundExpression> partialInputs = new ArrayList<>(joinKeys);
    List<AggregateFunctionExpression> partials = new ArrayList<>();
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      AggregateFunctionExpression partial = partial(function, join.build());
      for (BoundExpression argument : partial.children()) {
        if (!containsName(partialInputs, argument)) {
          partialInputs.add(argument);
        }
      }
      partials.add(partial);
    }
    Aggregate partialAggregate =
        new Aggregate(
            joinKeys,
            List.of(),
            partials,
            new Projection(partialInputs, join.build()),
            List.of(),
            null);
    HashJoin joined = join.withSides(join.sipInfo(), join.probe(), partialAggregate);

    // The outer rows with their partials, a missing partial replaced by what the
    // null-extended row contributed.
    List<BoundExpression> mergeInputs = new ArrayList<>();
    for (BoundExpression key : aggregate.keys()) {
      if (!containsName(mergeInputs, key)) {
        mergeInputs.add(key);
      }
    }
    for (BoundExpression payload : aggregate.payloads()) {
      if (!containsName(mergeInputs, payload)) {
        mergeInputs.add(payload);
      }
    }
    List<AggregateFunctionExpression> merges = new ArrayList<>();
    List<BoundExpression> outputs = new ArrayList<>(aggregate.keys());
    outputs.addAll(aggregate.payloads());
    for (int i = 0; i < aggregate.aggregates().size(); i++) {
      AggregateFunctionExpression function = aggregate.aggregates().get(i);
      AggregateFunctionExpression partialResult = partials.get(i);
      AggregateKind kind = AggregateKind.of(function.overload());
      BoundExpression mergeInput =
          switch (kind) {
            case COUNT_STAR -> orElse(partialResult, 1);
            case COUNT -> orElse(partialResult, 0);
            case SUM, MIN, MAX, AVG, PLUGIN, COLLECT -> partialResult;
          };
      mergeInputs.add(mergeInput);
      boolean count = kind == AggregateKind.COUNT_STAR || kind == AggregateKind.COUNT;
      AggregateFunctionExpression merge =
          function.rebound(
              count ? function.uniqueName() + "#merge" : function.uniqueName(),
              mergeOverload(kind, mergeInput.type().id()),
              List.of(mergeInput));
      merges.add(merge);
      outputs.add(
          count
              ? ScalarFunctionExpression.castOf(
                  merge,
                  REGISTRY.integerCast(merge.type().id(), LogicalTypeId.INT64).orElseThrow(),
                  LogicalType.of(LogicalTypeId.INT64),
                  function.uniqueName())
              : merge);
    }
    Aggregate merged =
        new Aggregate(
            aggregate.keys(),
            aggregate.payloads(),
            merges,
            new Projection(mergeInputs, joined),
            List.of(),
            null);
    context.reason(
        Describe.operator(aggregate)
            + ": aggregated the optional side by "
            + BoundExpression.uniqueNames(joinKeys)
            + " before its left join");
    return new Projection(outputs, merged);
  }

  /**
   * The partial of {@code function} on the optional side. A count of a node's internal ID is a row
   * count there when the side binds the node by a scan or an extension and null-extends nothing, so
   * the aggregate counts a factorized group by its size instead of testing every ID.
   */
  private static AggregateFunctionExpression partial(
      AggregateFunctionExpression function, LogicalOperator optionalSide) {
    String name = function.uniqueName() + "#partial";
    if (AggregateKind.of(function.overload()) == AggregateKind.COUNT
        && function.children().getFirst() instanceof PropertyExpression property
        && property.isInternalId()
        && bindsNode(optionalSide, property.variableUniqueName())
        && !nullExtends(optionalSide)) {
      return new AggregateFunctionExpression(name, countStar(), List.of(), null, function.span());
    }
    return function.rebound(name, function.overload(), function.children());
  }

  private static FunctionOverload countStar() {
    for (FunctionOverload overload : REGISTRY.lookup("COUNT_STAR").orElseThrow().overloads()) {
      if (!overload.distinct()) {
        return overload;
      }
    }
    throw new IllegalStateException("no non-distinct COUNT_STAR");
  }

  /** Whether a node scan or an extension of {@code plan} binds the node {@code uniqueName}. */
  private static boolean bindsNode(LogicalOperator plan, String uniqueName) {
    if (plan instanceof ScanNodeTable scan && scan.node().uniqueName().equals(uniqueName)) {
      return true;
    }
    if (plan instanceof Extend extend && extend.nbrNode().uniqueName().equals(uniqueName)) {
      return true;
    }
    for (LogicalOperator child : plan.children()) {
      if (bindsNode(child, uniqueName)) {
        return true;
      }
    }
    return false;
  }

  /** Whether an operator of {@code plan} may add a null-extended row. */
  private static boolean nullExtends(LogicalOperator plan) {
    if ((plan instanceof HashJoin join && join.joinType() == JoinType.LEFT)
        || (plan instanceof CrossProduct crossProduct
            && crossProduct.accumulateType() != AccumulateType.REGULAR)
        || (plan instanceof Accumulate accumulate
            && accumulate.accumulateType() != AccumulateType.REGULAR)) {
      return true;
    }
    for (LogicalOperator child : plan.children()) {
      if (nullExtends(child)) {
        return true;
      }
    }
    return false;
  }

  /** Whether the join's build side already holds one aggregated row per join key. */
  private static boolean alreadyAggregated(HashJoin join) {
    return join.build() instanceof Aggregate build
        && build.payloads().isEmpty()
        && build.keys().size() == join.joinNodeIds().size()
        && containsAllNames(build.keys(), List.copyOf(join.joinNodeIds()));
  }

  /** The aggregates whose partial results merge without changing the result. */
  private static boolean mergeable(AggregateFunctionExpression function) {
    FunctionOverload overload = function.overload();
    if (overload.distinct()) {
      return false;
    }
    return switch (AggregateKind.of(overload)) {
      case COUNT_STAR, COUNT -> true;
      case MIN, MAX -> hasMerge(AggregateKind.of(overload), function.type().id());
      case SUM ->
          function.type().id() == LogicalTypeId.INT128
              || function.type().id() == LogicalTypeId.UINT128;
      case AVG, PLUGIN, COLLECT -> false;
    };
  }

  /**
   * Whether every argument of {@code function} is a property of a variable that only the optional
   * side binds, so that it is null exactly on the null-extended rows.
   */
  private static boolean readsOptionalSideOnly(
      AggregateFunctionExpression function, Schema outer, Schema optional) {
    for (BoundExpression argument : function.children()) {
      if (!(argument instanceof PropertyExpression property)
          || !optional.inScope(property)
          || outer.inScope(property)
          || variableInScope(outer, property.variableUniqueName())) {
        return false;
      }
    }
    return true;
  }

  private static boolean variableInScope(Schema schema, String variableUniqueName) {
    return schema.groupPos(variableUniqueName + "." + PropertyExpression.INTERNAL_ID) >= 0;
  }

  /** {@code partial}, or {@code value} where it is null: {@code CASE WHEN partial IS NOT NULL}. */
  private static BoundExpression orElse(AggregateFunctionExpression partial, long value) {
    ScalarFunctionExpression present =
        new ScalarFunctionExpression(
            ExpressionType.IS_NOT_NULL,
            REGISTRY.lookup("IS_NOT_NULL").orElseThrow().overloads().getFirst(),
            List.of(partial),
            LogicalType.of(LogicalTypeId.BOOL),
            false,
            null,
            partial.span());
    LiteralExpression otherwise =
        new LiteralExpression(
            partial.uniqueName() + "#absent",
            new BoundValue.IntegerValue(LogicalTypeId.INT64, value),
            LogicalType.of(LogicalTypeId.INT64),
            null,
            partial.span());
    return new CaseExpression(
        partial.uniqueName() + "#value",
        List.of(new CaseExpression.Alternative(present, partial)),
        otherwise,
        LogicalType.of(LogicalTypeId.INT64),
        null,
        partial.span());
  }

  private static boolean hasMerge(AggregateKind kind, LogicalTypeId type) {
    try {
      mergeOverload(kind, type);
      return true;
    } catch (IllegalArgumentException noOverload) {
      return false;
    }
  }

  /**
   * The non-distinct merge aggregate of {@code kind} over a partial result of type {@code type}.
   */
  private static FunctionOverload mergeOverload(AggregateKind kind, LogicalTypeId type) {
    String name =
        switch (kind) {
          case COUNT_STAR, COUNT, SUM -> "SUM";
          case MIN -> "MIN";
          case MAX -> "MAX";
          case AVG, PLUGIN, COLLECT -> throw new IllegalArgumentException(kind + " has no merge");
        };
    for (FunctionOverload overload : REGISTRY.lookup(name).orElseThrow().overloads()) {
      if (!overload.distinct() && overload.parameterTypes().equals(List.of(type))) {
        return overload;
      }
    }
    throw new IllegalArgumentException("no " + name + " overload over " + type);
  }

  private static boolean containsAllNames(
      List<BoundExpression> expressions, List<BoundExpression> candidates) {
    for (BoundExpression candidate : candidates) {
      if (!containsName(expressions, candidate)) {
        return false;
      }
    }
    return true;
  }

  private static boolean containsName(
      List<BoundExpression> expressions, BoundExpression candidate) {
    for (BoundExpression expression : expressions) {
      if (expression.uniqueName().equals(candidate.uniqueName())) {
        return true;
      }
    }
    return false;
  }
}
