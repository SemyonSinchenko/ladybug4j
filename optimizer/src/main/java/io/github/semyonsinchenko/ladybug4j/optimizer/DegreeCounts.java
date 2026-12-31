package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.VariableExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.DegreeColumnCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.DegreeCountCandidate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The built-in opt-in rule that lets an extension below an aggregate read each bound node's degree
 * from list lengths instead of decoding its neighbours, when nothing reads the neighbour or the
 * relationship: the aggregate's keys, payloads and arguments, and every projection and filter
 * between it and the extension, read bound-side values only, and the extension carries no property
 * or pushed predicate. Such a query, a neighbour count grouped by the bound node or its properties
 * such as {@code RETURN p.id, count(*)}, needs only how many neighbours each bound node has; the
 * marked extension emits one batch per bound node with that many as its multiplicity, which the
 * aggregate applies to every aggregate as it applies any batch multiplicity. Between the aggregate
 * and the extension only projections and filters are looked through.
 *
 * <p>When the aggregate has keys and every aggregate is a non-distinct {@code count(*)}, the
 * extension instead writes each bound node's degree into an {@code INT64} column of the bound
 * group, which it keeps unflat, and drops the bound nodes without neighbours; the aggregate sums
 * that column as a 128-bit integer and a projection above casts each sum back to {@code INT64}
 * under the count's name. A group's degree sum is its row count, so the cast cannot overflow. Full
 * batches of bound nodes then reach the projections and the aggregate instead of one batch per
 * bound node. When every aggregate is distinct, with or without keys, the extension takes the same
 * form and the aggregates stay: such as {@code count(DISTINCT v.name)} over {@code (u)-[:F]->(v)}
 * planned from {@code v}, it reads each bound node that has a neighbour once.
 */
final class DegreeCounts implements OptimizerRule {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  @Override
  public String name() {
    return "DegreeCounts";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("FactorizationRewriter"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, context);
  }

  private static LogicalOperator mark(LogicalOperator operator, RuleContext context) {
    if (operator instanceof Aggregate aggregate) {
      LogicalOperator column = degreeColumn(aggregate, context);
      if (column != null) {
        return column;
      }
      Set<String> read = new HashSet<>();
      collect(aggregate.keys(), read);
      collect(aggregate.payloads(), read);
      collect(aggregate.aggregates(), read);
      return aggregate.withChildren(List.of(below(aggregate.child(), read, context)));
    }
    return withChildren(operator, context);
  }

  /**
   * {@code operator}, a descendant of an aggregate reached through projections and filters whose
   * expressions read the variables {@code read}, with its extension marked when it reads neither of
   * the extension's neighbour and relationship.
   */
  private static LogicalOperator below(
      LogicalOperator operator, Set<String> read, RuleContext context) {
    if (operator instanceof LogicalOperator.Projection projection) {
      Set<String> more = new HashSet<>(read);
      collect(projection.expressions(), more);
      return projection.withChildren(List.of(below(projection.child(), more, context)));
    }
    if (operator instanceof LogicalOperator.Filter filter) {
      Set<String> more = new HashSet<>(read);
      collect(filter.predicate(), more);
      return filter.withChildren(List.of(below(filter.child(), more, context)));
    }
    if (operator instanceof Extend extend && countsDegrees(extend, read)) {
      context.reason(Describe.operator(extend) + ": degree count");
      List<PhysicalAlternative> alternatives = new ArrayList<>(extend.alternatives());
      alternatives.add(new DegreeCountCandidate());
      return new Extend(
          extend.boundNode(),
          extend.nbrNode(),
          extend.rel(),
          extend.direction(),
          extend.extendFromSource(),
          extend.properties(),
          extend.pushedPredicates(),
          mark(extend.child(), context),
          alternatives,
          null);
    }
    return mark(operator, context);
  }

  /**
   * The degree-column form of {@code aggregate} when every aggregate is a non-distinct {@code
   * count(*)}, or every aggregate is distinct, and an extension below qualifies, else {@code null}.
   */
  private static LogicalOperator degreeColumn(Aggregate aggregate, RuleContext context) {
    if (aggregate.aggregates().isEmpty()) {
      return null;
    }
    if (allDistinct(aggregate)) {
      return distinctOverBoundNodes(aggregate, context);
    }
    // Without keys an empty input still makes one row, whose sum would be null where the count is
    // zero; with keys every group holds a bound node of positive degree.
    if (aggregate.keys().isEmpty()) {
      return null;
    }
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      if (function.distinct()
          || AggregateKind.of(function.overload()) != AggregateKind.COUNT_STAR) {
        return null;
      }
    }
    Set<String> read = new HashSet<>();
    collect(aggregate.keys(), read);
    collect(aggregate.payloads(), read);
    Extend extend = qualifyingExtend(aggregate.child(), read);
    if (extend == null) {
      return null;
    }
    VariableExpression degree =
        VariableExpression.derived(
            extend.rel().uniqueName() + "#degree",
            "degree(" + extend.rel().variableName() + ")",
            LogicalType.of(LogicalTypeId.INT64),
            extend.rel());
    LogicalOperator input = withDegreeColumn(aggregate.child(), extend, degree, context);
    FunctionOverload sum = sumOverload();
    List<AggregateFunctionExpression> sums = new ArrayList<>();
    List<BoundExpression> outputs = new ArrayList<>(aggregate.keys());
    outputs.addAll(aggregate.payloads());
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      AggregateFunctionExpression summed =
          function.rebound(function.uniqueName() + "#degrees", sum, List.of(degree));
      sums.add(summed);
      outputs.add(
          ScalarFunctionExpression.castOf(
              summed,
              REGISTRY.integerCast(summed.type().id(), LogicalTypeId.INT64).orElseThrow(),
              LogicalType.of(LogicalTypeId.INT64),
              function.uniqueName()));
    }
    context.reason(Describe.operator(extend) + ": degree column");
    Aggregate summedAggregate =
        new Aggregate(
            aggregate.keys(), aggregate.payloads(), sums, input, aggregate.alternatives(), null);
    return new LogicalOperator.Projection(outputs, summedAggregate);
  }

  private static boolean allDistinct(Aggregate aggregate) {
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      if (!function.distinct()) {
        return false;
      }
    }
    return true;
  }

  /**
   * The degree-column form of {@code aggregate}, whose every aggregate is distinct, when an
   * extension below qualifies, else {@code null}. A distinct aggregate reads each value once
   * however many neighbours repeat it, so the extension only has to keep the bound nodes that have
   * one: the aggregates stay as they are and nothing reads the degree.
   */
  private static LogicalOperator distinctOverBoundNodes(Aggregate aggregate, RuleContext context) {
    Set<String> read = new HashSet<>();
    collect(aggregate.keys(), read);
    collect(aggregate.payloads(), read);
    collect(aggregate.aggregates(), read);
    Extend extend = qualifyingExtend(aggregate.child(), read);
    if (extend == null) {
      return null;
    }
    VariableExpression degree =
        VariableExpression.derived(
            extend.rel().uniqueName() + "#degree",
            "degree(" + extend.rel().variableName() + ")",
            LogicalType.of(LogicalTypeId.INT64),
            extend.rel());
    LogicalOperator input = withDegreeColumn(aggregate.child(), extend, degree, context);
    context.reason(Describe.operator(extend) + ": degree column for distinct aggregates");
    return aggregate.withChildren(List.of(input));
  }

  /** The non-distinct {@code SUM} over {@code INT64}. */
  private static FunctionOverload sumOverload() {
    for (FunctionOverload overload : REGISTRY.lookup("SUM").orElseThrow().overloads()) {
      if (!overload.distinct() && overload.parameterTypes().equals(List.of(LogicalTypeId.INT64))) {
        return overload;
      }
    }
    throw new IllegalStateException("no SUM over INT64");
  }

  /**
   * The extension reached from {@code operator} through projections and filters whose expressions,
   * with {@code read}, read neither its neighbour nor its relationship, or {@code null}.
   */
  private static Extend qualifyingExtend(LogicalOperator operator, Set<String> read) {
    if (operator instanceof LogicalOperator.Projection projection) {
      Set<String> more = new HashSet<>(read);
      collect(projection.expressions(), more);
      return qualifyingExtend(projection.child(), more);
    }
    if (operator instanceof LogicalOperator.Filter filter) {
      Set<String> more = new HashSet<>(read);
      collect(filter.predicate(), more);
      return qualifyingExtend(filter.child(), more);
    }
    return operator instanceof Extend extend && countsDegrees(extend, read) ? extend : null;
  }

  /**
   * {@code operator} with {@code extend} writing {@code degree} and every projection on the way
   * passing it on.
   */
  private static LogicalOperator withDegreeColumn(
      LogicalOperator operator, Extend extend, BoundExpression degree, RuleContext context) {
    if (operator instanceof LogicalOperator.Projection projection) {
      List<BoundExpression> expressions = new ArrayList<>(projection.expressions());
      expressions.add(degree);
      return new LogicalOperator.Projection(
          expressions, withDegreeColumn(projection.child(), extend, degree, context));
    }
    if (operator instanceof LogicalOperator.Filter filter) {
      return filter.withChildren(
          List.of(withDegreeColumn(filter.child(), extend, degree, context)));
    }
    if (operator != extend) {
      throw new IllegalStateException("degree column path lost its extension");
    }
    List<PhysicalAlternative> alternatives = new ArrayList<>(extend.alternatives());
    alternatives.add(new DegreeColumnCandidate(degree));
    return new Extend(
        extend.boundNode(),
        extend.nbrNode(),
        extend.rel(),
        extend.direction(),
        extend.extendFromSource(),
        extend.properties(),
        extend.pushedPredicates(),
        mark(extend.child(), context),
        alternatives,
        null);
  }

  /**
   * Whether {@code extend} reads nothing of its neighbour or relationship and nothing above does.
   */
  private static boolean countsDegrees(Extend extend, Set<String> read) {
    return extend.properties().isEmpty()
        && extend.pushedPredicates().isEmpty()
        && !read.contains(extend.nbrNode().uniqueName())
        && !read.contains(extend.rel().uniqueName())
        && extend.alternatives().stream()
            .noneMatch(
                alternative ->
                    alternative instanceof DegreeCountCandidate
                        || alternative instanceof DegreeColumnCandidate);
  }

  private static LogicalOperator withChildren(LogicalOperator operator, RuleContext context) {
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(mark(child, context));
    }
    return operator.withChildren(children);
  }

  private static void collect(List<? extends BoundExpression> expressions, Set<String> out) {
    for (BoundExpression expression : expressions) {
      collect(expression, out);
    }
  }

  /** The node, relationship and path variables {@code expression} reads, into {@code out}. */
  private static void collect(BoundExpression expression, Set<String> out) {
    if (expression instanceof PropertyExpression property) {
      out.add(property.variableUniqueName());
    } else if (expression instanceof NodeExpression node) {
      out.add(node.uniqueName());
    } else if (expression instanceof RelExpression rel) {
      out.add(rel.uniqueName());
    } else if (expression instanceof PathExpression path) {
      out.add(path.uniqueName());
    } else {
      for (BoundExpression child : expression.children()) {
        collect(child, out);
      }
    }
  }
}
