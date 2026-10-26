package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Whole-plan invariants that no single operator can check (design D4): every relationship of the
 * query graphs is extended exactly once, every node is bound exactly once, every conjunct is
 * filtered exactly once, and the final projection produces the result columns in order. A node
 * scanned again on the build side of a join keyed on its internal ID is the same binding, not a
 * second one. Per-operator scope and flatness checks run when each operator is constructed.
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
    walk(root, extendedRels, new ArrayList<>());
    Set<String> boundNodes = boundNodes(root);
    for (QueryGraph graph : graphs) {
      for (RelExpression rel : graph.rels()) {
        int count = extendedRels.getOrDefault(rel.uniqueName(), 0);
        if (count != 1) {
          throw new PlannerInvariantException(
              "relationship " + rel.uniqueName() + " is extended " + count + " times");
        }
      }
      for (NodeExpression node : graph.nodes()) {
        if (!boundNodes.contains(node.uniqueName())) {
          throw new PlannerInvariantException("node " + node.uniqueName() + " is never bound");
        }
      }
    }
  }

  /**
   * The nodes {@code operator} binds, each exactly once. Join build sides contribute only the nodes
   * that are not join keys, since a key node is re-bound to the probe side's binding.
   */
  private static Set<String> boundNodes(LogicalOperator operator) {
    return switch (operator) {
      case ScanNodeTable scan -> new LinkedHashSet<>(List.of(scan.node().uniqueName()));
      case Extend extend -> {
        Set<String> result = boundNodes(extend.child());
        addOnce(result, List.of(extend.nbrNode().uniqueName()));
        yield result;
      }
      case HashJoin join -> {
        Set<String> result = boundNodes(join.probe());
        Set<String> build = boundNodes(join.build());
        for (PropertyExpression key : join.joinNodeIds()) {
          requireKeyBound(build, key, "HASH_JOIN build");
          requireKeyBound(result, key, "HASH_JOIN probe");
          build.remove(key.variableUniqueName());
        }
        addOnce(result, build);
        yield result;
      }
      case Intersect intersect -> {
        Set<String> result = boundNodes(intersect.probe());
        String intersectNode = intersect.intersectNodeId().variableUniqueName();
        for (int i = 0; i < intersect.builds().size(); i++) {
          PropertyExpression key = intersect.keyNodeIds().get(i);
          Set<String> build = boundNodes(intersect.builds().get(i));
          requireKeyBound(build, key, "INTERSECT build");
          requireKeyBound(result, key, "INTERSECT probe");
          requireKeyBound(build, intersect.intersectNodeId(), "INTERSECT build");
          build.remove(key.variableUniqueName());
          build.remove(intersectNode);
          addOnce(result, build);
        }
        addOnce(result, List.of(intersectNode));
        yield result;
      }
      default -> {
        Set<String> result = new LinkedHashSet<>();
        for (LogicalOperator child : operator.children()) {
          addOnce(result, boundNodes(child));
        }
        yield result;
      }
    };
  }

  private static void addOnce(Set<String> bound, Iterable<String> nodes) {
    for (String node : nodes) {
      if (!bound.add(node)) {
        throw new PlannerInvariantException("node " + node + " is bound more than once");
      }
    }
  }

  private static void requireKeyBound(Set<String> bound, PropertyExpression key, String side) {
    if (!bound.contains(key.variableUniqueName())) {
      throw new PlannerInvariantException(
          side + " does not bind its key node " + key.variableUniqueName());
    }
  }

  private static void requireSameConjuncts(LogicalOperator root, List<BoundExpression> expected) {
    List<BoundExpression> applied = new ArrayList<>();
    walk(root, new HashMap<>(), applied);
    List<String> appliedNames = uniqueNames(applied);
    List<String> expectedNames = uniqueNames(expected);
    appliedNames.sort(null);
    expectedNames.sort(null);
    if (!appliedNames.equals(expectedNames)) {
      throw new PlannerInvariantException(
          "filters " + appliedNames + " differ from the conjuncts " + expectedNames);
    }
  }

  /**
   * The final projection (or the distinct ending an unordered {@code DISTINCT} body), below only
   * the row-count operators, lists exactly the result columns' expressions in result order.
   */
  static void requireResultColumns(LogicalOperator root, BoundStatementResult result) {
    LogicalOperator current = root;
    while (current instanceof Limit
        || current instanceof MultiplicityReducer
        || current instanceof Flatten) {
      current = current.children().getFirst();
    }
    List<BoundExpression> output =
        switch (current) {
          case Projection projection -> projection.expressions();
          case Distinct distinct -> distinct.keys();
          default ->
              throw new PlannerInvariantException(
                  "the plan root is not a final projection or distinct");
        };
    List<String> expected = new ArrayList<>();
    for (BoundStatementResult.Column column : result.columns()) {
      expected.add(column.expression().uniqueName());
    }
    List<String> produced = uniqueNames(output);
    if (!produced.equals(expected)) {
      throw new PlannerInvariantException(
          "final output " + produced + " differs from the result columns " + expected);
    }
  }

  private static void walk(
      LogicalOperator operator, Map<String, Integer> extendedRels, List<BoundExpression> filters) {
    switch (operator) {
      case Extend extend -> extendedRels.merge(extend.rel().uniqueName(), 1, Integer::sum);
      case Filter filter -> filters.add(filter.predicate());
      default -> {}
    }
    for (LogicalOperator child : operator.children()) {
      walk(child, extendedRels, filters);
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
