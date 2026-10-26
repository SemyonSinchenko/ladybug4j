package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Whole-plan invariants that no single operator can check (design D4): every relationship of the
 * query graphs is extended exactly once, every node is bound, every conjunct is filtered exactly
 * once, and the root produces every result column. Per-operator scope and flatness checks run when
 * each operator is constructed.
 */
final class PlanValidator {

  private PlanValidator() {}

  static void validate(LogicalPlan plan, NormalizedQueryPart part) {
    List<BoundExpression> expectedConjuncts = new ArrayList<>();
    List<QueryGraph> graphs = new ArrayList<>();
    for (BoundMatchClause clause : part.readingClauses()) {
      clause.predicate().ifPresent(p -> expectedConjuncts.addAll(PropertyCollector.splitOnAnd(p)));
      graphs.addAll(clause.collection().graphs());
    }
    if (!containsEmptyResult(plan.root())) {
      requireCoverage(plan.root(), graphs);
      requireSameConjuncts(plan.root(), expectedConjuncts);
    }
    requireResultColumns(plan.root(), plan.result());
  }

  /** The coverage and conjunct checks of one query graph's plan, used for enumerated plans. */
  static void validateGraphPlan(
      LogicalOperator plan, QueryGraph graph, List<BoundExpression> conjuncts) {
    requireCoverage(plan, List.of(graph));
    requireSameConjuncts(plan, conjuncts);
  }

  private static void requireCoverage(LogicalOperator root, List<QueryGraph> graphs) {
    Map<String, Integer> extendedRels = new HashMap<>();
    Map<String, Integer> boundNodes = new HashMap<>();
    walk(root, extendedRels, boundNodes, new ArrayList<>());
    for (QueryGraph graph : graphs) {
      for (RelExpression rel : graph.rels()) {
        int count = extendedRels.getOrDefault(rel.uniqueName(), 0);
        if (count != 1) {
          throw new PlannerInvariantException(
              "relationship " + rel.uniqueName() + " is extended " + count + " times");
        }
      }
      for (NodeExpression node : graph.nodes()) {
        if (!boundNodes.containsKey(node.uniqueName())) {
          throw new PlannerInvariantException("node " + node.uniqueName() + " is never bound");
        }
      }
    }
  }

  private static void requireSameConjuncts(LogicalOperator root, List<BoundExpression> expected) {
    List<BoundExpression> applied = new ArrayList<>();
    walk(root, new HashMap<>(), new HashMap<>(), applied);
    List<String> appliedNames = uniqueNames(applied);
    List<String> expectedNames = uniqueNames(expected);
    appliedNames.sort(null);
    expectedNames.sort(null);
    if (!appliedNames.equals(expectedNames)) {
      throw new PlannerInvariantException(
          "filters " + appliedNames + " differ from the conjuncts " + expectedNames);
    }
  }

  private static void requireResultColumns(LogicalOperator root, BoundStatementResult result) {
    for (BoundStatementResult.Column column : result.columns()) {
      if (!root.schema().inScope(column.expression())) {
        throw new PlannerInvariantException(
            "result column " + column.name() + " is not produced by the plan root");
      }
    }
  }

  private static void walk(
      LogicalOperator operator,
      Map<String, Integer> extendedRels,
      Map<String, Integer> boundNodes,
      List<BoundExpression> filters) {
    switch (operator) {
      case Extend extend -> {
        extendedRels.merge(extend.rel().uniqueName(), 1, Integer::sum);
        boundNodes.merge(extend.nbrNode().uniqueName(), 1, Integer::sum);
      }
      case ScanNodeTable scan -> boundNodes.merge(scan.node().uniqueName(), 1, Integer::sum);
      case Filter filter -> filters.add(filter.predicate());
      default -> {}
    }
    for (LogicalOperator child : operator.children()) {
      walk(child, extendedRels, boundNodes, filters);
    }
  }

  private static boolean containsEmptyResult(LogicalOperator operator) {
    if (operator instanceof EmptyResult) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (containsEmptyResult(child)) {
        return true;
      }
    }
    return false;
  }

  private static List<String> uniqueNames(List<BoundExpression> expressions) {
    List<String> result = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      result.add(expression.uniqueName());
    }
    return result;
  }
}
