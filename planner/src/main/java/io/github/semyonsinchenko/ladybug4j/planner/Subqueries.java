package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.parser.model.SubqueryType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Native {@code Planner::planSubqueryIfNecessary} and {@code planSubquery} of {@code v0.22.1}
 * without join hints. A subquery is planned over the plan that evaluates it, before a filter or
 * projection reads it, and is then a column of that plan: the mark of a {@code MARK} join for
 * {@code EXISTS}, the {@code COUNT_STAR} of a {@code COUNT} join for {@code COUNT}, or the keyless
 * aggregate of an uncorrelated subquery joined by a cross product.
 */
final class Subqueries {

  private Subqueries() {}

  /** How a subquery joins its outer plan. */
  enum Strategy {
    /** No correlated expression: a keyless aggregate joined by a cross product. */
    UNCORRELATED,
    /** Its correlated predicates are equalities: planned standalone and keyed on them. */
    UNNESTED,
    /** An expressions scan of the correlated expressions starts the subquery's plan. */
    CORRELATED
  }

  /**
   * Native {@code planSubqueryIfNecessary}: plans every subquery {@code expression} contains that
   * {@code plan} does not have in scope, in visit order. Subqueries nested in a subquery's
   * predicate are planned inside it.
   */
  static LogicalOperator planIfNecessary(LogicalOperator plan, BoundExpression expression) {
    List<SubqueryExpression> subqueries = new ArrayList<>();
    collect(plan.schema(), expression, subqueries);
    LogicalOperator result = plan;
    for (SubqueryExpression subquery : subqueries) {
      if (!result.schema().inScope(subquery)) {
        result = plan(subquery, result);
      }
    }
    return result;
  }

  /**
   * Native {@code SubqueryExprCollector}: top-level subqueries, children first. Unlike native, the
   * walk stops at an expression {@code schema} already has in scope: its value is a column of the
   * plan, so a subquery inside it (for example under a {@code WITH} alias) is never planned again,
   * neither twice into one mark slot nor uncorrelated once its correlated node left the scope.
   */
  private static void collect(
      Schema schema, BoundExpression expression, List<SubqueryExpression> out) {
    if (expression instanceof SubqueryExpression subquery) {
      out.add(subquery);
      return;
    }
    if (schema.inScope(expression)) {
      return;
    }
    for (BoundExpression child : expression.children()) {
      collect(schema, child, out);
    }
  }

  /**
   * Native {@code getDependentExprs} of a subquery: the expressions of {@code outer}'s scope it
   * reads, its nodes' internal IDs first, then its predicate's, each once.
   */
  static List<BoundExpression> correlatedExpressions(SubqueryExpression subquery, Schema outer) {
    return GroupDependencyAnalyzer.dependentExpressions(outer, subquery);
  }

  /** The strategy native {@code planSubquery} chooses for {@code subquery} over {@code outer}. */
  static Strategy strategy(SubqueryExpression subquery, Schema outer) {
    if (correlatedExpressions(subquery, outer).isEmpty()) {
      return Strategy.UNCORRELATED;
    }
    return OptionalLegs.pullUp(predicates(subquery), graphs(subquery), outer) != null
        ? Strategy.UNNESTED
        : Strategy.CORRELATED;
  }

  /** Native {@code planSubquery}. */
  static LogicalOperator plan(SubqueryExpression subquery, LogicalOperator outer) {
    List<BoundExpression> correlated = correlatedExpressions(subquery, outer.schema());
    List<BoundExpression> predicates = predicates(subquery);
    List<QueryGraph> graphs = graphs(subquery);
    Map<String, List<PropertyExpression>> properties = PropertyCollector.collect(subquery);
    Set<String> valueNodes = PropertyCollector.valueNodes(subquery);
    if (correlated.isEmpty()) {
      LogicalOperator inner =
          Planner.planSubqueryGraphs(graphs, Set.of(), predicates, properties, valueNodes, null);
      if (subquery.subqueryType() == SubqueryType.EXISTS) {
        inner = aggregate(List.of(), subquery.countStar(), inner);
        inner = FlattenRules.flattenChildren(new Projection(List.of(subquery.projection()), inner));
      } else {
        inner = aggregate(List.of(), (AggregateFunctionExpression) subquery.projection(), inner);
      }
      return FlattenRules.flattenChildren(new CrossProduct(outer, inner));
    }
    OptionalLegs.PullUp pullUp = OptionalLegs.pullUp(predicates, graphs, outer.schema());
    LogicalOperator probe;
    LogicalOperator build;
    List<JoinCondition> conditions;
    if (pullUp != null) {
      // Unnested: correlated nodes are ID-only scans keyed on the analysis's conditions.
      probe = outer;
      build =
          Planner.planSubqueryGraphs(
              graphs,
              idNames(OptionalLegs.correlatedNodeIds(graphs, outer.schema())),
              pullUp.nonCorrelated(),
              properties,
              valueNodes,
              null);
      conditions = pullUp.joinConditions();
    } else {
      // Correlated: an expressions scan of the correlated expressions binds the correlated nodes.
      build =
          Planner.planSubqueryGraphs(
              graphs,
              idNames(OptionalLegs.correlatedNodeIds(graphs, outer.schema())),
              predicates,
              properties,
              valueNodes,
              correlated);
      conditions = new ArrayList<>();
      for (BoundExpression expression : correlated) {
        conditions.add(new JoinCondition(expression, expression));
      }
      // Native appendAccumulate(correlatedExprs): their groups are flattened first.
      probe =
          FlattenRules.flattenChildren(new Accumulate(AccumulateType.REGULAR, correlated, outer));
    }
    List<PropertyExpression> nodeIds = new ArrayList<>();
    List<JoinCondition> valueConditions = new ArrayList<>();
    for (JoinCondition condition : conditions) {
      if (condition.isNodeId()) {
        nodeIds.add((PropertyExpression) condition.probeKey());
      } else {
        valueConditions.add(condition);
      }
    }
    if (subquery.subqueryType() == SubqueryType.EXISTS) {
      return FlattenRules.flattenChildren(
          new HashJoin(
              nodeIds,
              valueConditions,
              JoinType.MARK,
              subquery,
              SipInfo.NONE,
              probe,
              build,
              List.of(),
              null));
    }
    List<BoundExpression> buildKeys = new ArrayList<>();
    for (JoinCondition condition : conditions) {
      buildKeys.add(condition.buildKey());
    }
    build = aggregate(buildKeys, (AggregateFunctionExpression) subquery.projection(), build);
    return FlattenRules.flattenChildren(
        new HashJoin(
            nodeIds,
            valueConditions,
            JoinType.COUNT,
            null,
            SipInfo.NONE,
            probe,
            build,
            List.of(),
            null));
  }

  /**
   * Whether {@code operator} joins a subquery to its outer plan: a {@code MARK} or {@code COUNT}
   * hash join, or a cross product whose build side, below flattens, is the keyless aggregate (or
   * its {@code EXISTS} projection) of an uncorrelated subquery, or the relationship or chain count
   * native {@code CountRelTableOptimizer} turns it into. No other cross product builds an
   * aggregate: later clauses and optional legs build graph plans. Its build side plans the
   * subquery's own graphs, which belong to no clause of the statement.
   */
  static boolean isSubqueryJoin(LogicalOperator operator) {
    if (operator instanceof HashJoin join) {
      return join.joinType() == JoinType.MARK || join.joinType() == JoinType.COUNT;
    }
    if (!(operator instanceof CrossProduct crossProduct)
        || crossProduct.accumulateType() != AccumulateType.REGULAR) {
      return false;
    }
    // Filter push-down may copy a predicate over the subquery's column into the build side.
    LogicalOperator build = crossProduct.build();
    while (build instanceof Flatten || build instanceof LogicalOperator.Filter) {
      build = build.children().getFirst();
    }
    if (build instanceof Projection projection) {
      build = SemiMaskTargets.belowFlattens(projection.child());
    }
    return build instanceof Aggregate aggregate && aggregate.keys().isEmpty()
        || build instanceof LogicalOperator.CountRelTable
        || build instanceof LogicalOperator.CountExtendChain
        || build instanceof LogicalOperator.CountAntiEdgeChain;
  }

  /**
   * The predicates of the filters filter push-down moved into the build side of an uncorrelated
   * subquery's cross product, above the subquery's own plan: they read the subquery's column and
   * apply a conjunct of the statement. Empty for every other operator.
   */
  static List<BoundExpression> statementBuildFilters(LogicalOperator operator) {
    if (!(operator instanceof CrossProduct crossProduct) || !isSubqueryJoin(operator)) {
      return List.of();
    }
    List<BoundExpression> result = new ArrayList<>();
    LogicalOperator build = crossProduct.build();
    while (build instanceof Flatten || build instanceof LogicalOperator.Filter) {
      if (build instanceof LogicalOperator.Filter filter) {
        result.add(filter.predicate());
      }
      build = build.children().getFirst();
    }
    return result;
  }

  /**
   * The children of {@code operator} that belong to the statement's own clauses: the probe side
   * alone for a subquery join, every child otherwise.
   */
  static List<LogicalOperator> statementChildren(LogicalOperator operator) {
    return isSubqueryJoin(operator) ? List.of(operator.children().getFirst()) : operator.children();
  }

  /** Native {@code appendAggregate(keys, {aggregate})}. */
  private static LogicalOperator aggregate(
      List<BoundExpression> keys, AggregateFunctionExpression aggregate, LogicalOperator input) {
    return FlattenRules.flattenChildren(new Aggregate(keys, List.of(aggregate), input, List.of()));
  }

  private static List<BoundExpression> predicates(SubqueryExpression subquery) {
    return subquery.where().map(PropertyCollector::splitOnAnd).orElse(List.of());
  }

  private static List<QueryGraph> graphs(SubqueryExpression subquery) {
    return subquery.collection().graphs();
  }

  private static Set<String> idNames(List<PropertyExpression> ids) {
    Set<String> result = new HashSet<>();
    for (PropertyExpression id : ids) {
      result.add(id.uniqueName());
    }
    return result;
  }
}
