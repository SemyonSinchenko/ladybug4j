package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The planning decision for one {@code OPTIONAL MATCH} clause, ported from native {@code
 * Planner::planOptionalMatch} of {@code v0.22.1} without a mark or join hint. {@link #analyze}
 * reads only the clause and the schema of the plan before it.
 */
final class OptionalLegs {

  private OptionalLegs() {}

  /** Native {@code CorrelatedOptionalLegDecision::Strategy}, plus the two uncorrelated cases. */
  enum Strategy {
    /** The clause opens the query: its plan feeds an {@code OPTIONAL_} accumulate. */
    FIRST_CLAUSE,
    /** No correlated expression: an {@code OPTIONAL_} cross product. */
    UNCORRELATED,
    /** A single node matched by primary key against outer values; not supported (P1). */
    PRIMARY_KEY_LOOKUP,
    /** The leg is re-planned standalone and left-joined on the analysis's join conditions. */
    UNNEST_LEFT_JOIN,
    /** An expressions scan of the correlated expressions starts the leg's build side. */
    CORRELATED
  }

  /**
   * One analysed optional leg.
   *
   * @param predicates the clause's conjuncts in order
   * @param correlatedExpressions native {@code getCorrelatedExprs}
   * @param legPredicates the conjuncts planned inside the leg
   * @param joinConditions the left join's conditions in native order
   * @param correlatedNodeIds internal IDs of the leg's nodes the plan before already binds
   */
  record OptionalLeg(
      Strategy strategy,
      List<BoundExpression> predicates,
      List<BoundExpression> correlatedExpressions,
      List<BoundExpression> legPredicates,
      List<JoinCondition> joinConditions,
      List<PropertyExpression> correlatedNodeIds) {

    OptionalLeg {
      predicates = List.copyOf(predicates);
      correlatedExpressions = List.copyOf(correlatedExpressions);
      legPredicates = List.copyOf(legPredicates);
      joinConditions = List.copyOf(joinConditions);
      correlatedNodeIds = List.copyOf(correlatedNodeIds);
    }

    /** Unique names of {@link #correlatedNodeIds}. */
    Set<String> correlatedIdNames() {
      Set<String> result = new HashSet<>();
      for (PropertyExpression id : correlatedNodeIds) {
        result.add(id.uniqueName());
      }
      return result;
    }

    /** The join's node-ID conditions as internal IDs, in condition order. */
    List<PropertyExpression> joinNodeIds() {
      List<PropertyExpression> result = new ArrayList<>();
      for (JoinCondition condition : joinConditions) {
        if (condition.isNodeId()) {
          result.add((PropertyExpression) condition.probeKey());
        }
      }
      return result;
    }

    /** The join's other conditions, in condition order. */
    List<JoinCondition> valueConditions() {
      List<JoinCondition> result = new ArrayList<>();
      for (JoinCondition condition : joinConditions) {
        if (!condition.isNodeId()) {
          result.add(condition);
        }
      }
      return result;
    }
  }

  /**
   * Analyses {@code clause} over the plan before it, whose schema is {@code outer}, or {@code null}
   * when the clause opens the query.
   */
  static OptionalLeg analyze(BoundMatchClause clause, Schema outer) {
    List<BoundExpression> predicates =
        clause.predicate().map(PropertyCollector::splitOnAnd).orElse(List.of());
    if (outer == null) {
      return new OptionalLeg(
          Strategy.FIRST_CLAUSE, predicates, List.of(), predicates, List.of(), List.of());
    }
    List<QueryGraph> graphs = clause.collection().graphs();
    List<PropertyExpression> correlatedNodeIds = correlatedNodeIds(graphs, outer);
    List<BoundExpression> correlated = correlatedExpressions(predicates, correlatedNodeIds, outer);
    if (correlated.isEmpty()) {
      return new OptionalLeg(
          Strategy.UNCORRELATED, predicates, List.of(), predicates, List.of(), List.of());
    }

    PullUp pullUp = pullUp(predicates, graphs, outer);
    boolean canUnnest = pullUp != null;
    List<BoundExpression> nonCorrelated = canUnnest ? pullUp.nonCorrelated() : List.of();
    List<JoinCondition> unnestConditions = canUnnest ? pullUp.joinConditions() : List.of();

    boolean innerSelective = true;
    if (canUnnest) {
      Set<String> constantFiltered = new HashSet<>();
      for (BoundExpression predicate : predicates) {
        if (isRoutableConstantEquality(predicate, graphs)) {
          constantFiltered.addAll(PlanBuilder.variables(predicate));
        }
      }
      for (PropertyExpression id : correlatedNodeIds) {
        if (!constantFiltered.contains(id.variableUniqueName())) {
          innerSelective = false;
          break;
        }
      }
    }
    boolean hasRecursiveRel = false;
    for (QueryGraph graph : graphs) {
      for (RelExpression rel : graph.rels()) {
        hasRecursiveRel |= rel.isRecursive();
      }
    }
    boolean crossVariableJoin = false;
    if (canUnnest) {
      for (JoinCondition condition : unnestConditions) {
        crossVariableJoin |=
            !condition.probeKey().uniqueName().equals(condition.buildKey().uniqueName());
      }
    }
    boolean primaryKeyLookup = primaryKeyLookupEligible(graphs, predicates, correlated, outer);

    // Native CorrelatedOptionalLegDecision::decide without the legacy path.
    if (!hasRecursiveRel && primaryKeyLookup) {
      return new OptionalLeg(
          Strategy.PRIMARY_KEY_LOOKUP,
          predicates,
          correlated,
          predicates,
          selfConditions(correlated),
          correlatedNodeIds);
    }
    if (canUnnest && (innerSelective || crossVariableJoin) && !hasRecursiveRel) {
      return new OptionalLeg(
          Strategy.UNNEST_LEFT_JOIN,
          predicates,
          correlated,
          nonCorrelated,
          unnestConditions,
          correlatedNodeIds);
    }
    return new OptionalLeg(
        Strategy.CORRELATED,
        predicates,
        correlated,
        predicates,
        selfConditions(correlated),
        correlatedNodeIds);
  }

  /**
   * The outcome of native {@code SubqueryPredicatePullUpAnalyzer::analyze} with routed constant
   * equalities, shared by optional legs and subqueries.
   *
   * @param nonCorrelated the predicates that read no outer expression, or are routable constant
   *     equalities, in order
   * @param joinConditions one condition per correlated predicate, outer side first, then one per
   *     query node whose internal ID the outer plan binds
   */
  record PullUp(List<BoundExpression> nonCorrelated, List<JoinCondition> joinConditions) {

    PullUp {
      nonCorrelated = List.copyOf(nonCorrelated);
      joinConditions = List.copyOf(joinConditions);
    }

    /** The node-ID conditions as internal IDs, in condition order. */
    List<PropertyExpression> joinNodeIds() {
      List<PropertyExpression> result = new ArrayList<>();
      for (JoinCondition condition : joinConditions) {
        if (condition.isNodeId()) {
          result.add((PropertyExpression) condition.probeKey());
        }
      }
      return result;
    }

    /** The other conditions, in condition order. */
    List<JoinCondition> valueConditions() {
      List<JoinCondition> result = new ArrayList<>();
      for (JoinCondition condition : joinConditions) {
        if (!condition.isNodeId()) {
          result.add(condition);
        }
      }
      return result;
    }
  }

  /**
   * Native {@code SubqueryPredicatePullUpAnalyzer::analyze} over the query graphs {@code graphs}
   * and the outer plan's schema: {@code null} when a correlated predicate is not an unnestable
   * equality.
   */
  static PullUp pullUp(List<BoundExpression> predicates, List<QueryGraph> graphs, Schema outer) {
    List<BoundExpression> nonCorrelated = new ArrayList<>();
    List<BoundExpression> correlatedPredicates = new ArrayList<>();
    for (BoundExpression predicate : predicates) {
      if (GroupDependencyAnalyzer.dependentExpressions(outer, predicate).isEmpty()
          || isRoutableConstantEquality(predicate, graphs)) {
        nonCorrelated.add(predicate);
      } else {
        correlatedPredicates.add(predicate);
      }
    }
    List<JoinCondition> conditions = new ArrayList<>();
    for (BoundExpression predicate : correlatedPredicates) {
      JoinCondition condition = unnestableCondition(predicate, outer);
      if (condition == null) {
        return null;
      }
      conditions.add(condition);
    }
    for (PropertyExpression id : correlatedNodeIds(graphs, outer)) {
      conditions.add(new JoinCondition(id, id));
    }
    return new PullUp(nonCorrelated, conditions);
  }

  /** The internal IDs of the query nodes of {@code graphs} that {@code outer} binds, each once. */
  static List<PropertyExpression> correlatedNodeIds(List<QueryGraph> graphs, Schema outer) {
    List<PropertyExpression> result = new ArrayList<>();
    for (NodeExpression node : nodes(graphs)) {
      if (outer.inScope(node.internalId()) && !result.contains(node.internalId())) {
        result.add(node.internalId());
      }
    }
    return result;
  }

  /**
   * Native {@code getCorrelatedExprs}: the in-scope expressions every predicate reads, then the
   * leg's node IDs the plan before binds, each once.
   */
  private static List<BoundExpression> correlatedExpressions(
      List<BoundExpression> predicates, List<PropertyExpression> correlatedNodeIds, Schema outer) {
    List<BoundExpression> result = new ArrayList<>();
    for (BoundExpression predicate : predicates) {
      for (BoundExpression expression :
          GroupDependencyAnalyzer.dependentExpressions(outer, predicate)) {
        addOnce(result, expression);
      }
    }
    for (PropertyExpression id : correlatedNodeIds) {
      addOnce(result, id);
    }
    return result;
  }

  private static void addOnce(List<BoundExpression> expressions, BoundExpression expression) {
    for (BoundExpression existing : expressions) {
      if (existing.uniqueName().equals(expression.uniqueName())) {
        return;
      }
    }
    expressions.add(expression);
  }

  private static List<JoinCondition> selfConditions(List<BoundExpression> correlated) {
    List<JoinCondition> result = new ArrayList<>();
    for (BoundExpression expression : correlated) {
      result.add(new JoinCondition(expression, expression));
    }
    return result;
  }

  /**
   * Native {@code isRoutableConstantEquality}: an equality with one side that reads no variable,
   * whose other side reads only the leg's own nodes and relationships. A side reading an {@code
   * UNWIND} variable or a {@code WITH} alias (a variable expression) is not constant: the leg's own
   * plan does not bind it.
   */
  static boolean isRoutableConstantEquality(BoundExpression predicate, List<QueryGraph> graphs) {
    if (predicate.expressionType() != ExpressionType.EQUALS) {
      return false;
    }
    Set<String> inner = new HashSet<>();
    for (QueryGraph graph : graphs) {
      for (NodeExpression node : graph.nodes()) {
        inner.add(node.uniqueName());
      }
      for (RelExpression rel : graph.rels()) {
        inner.add(rel.uniqueName());
      }
    }
    boolean constantSide = false;
    for (BoundExpression side : predicate.children()) {
      Set<String> variables = PlanBuilder.variables(side);
      if (variables.isEmpty() && !readsVariable(side)) {
        constantSide = true;
      } else if (!inner.containsAll(variables)) {
        return false;
      }
    }
    return constantSide;
  }

  private static boolean readsVariable(BoundExpression expression) {
    if (expression instanceof BoundExpression.VariableExpression) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (readsVariable(child)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Native {@code SubqueryPredicatePullUpAnalyzer::analyze} of one correlated predicate: an
   * equality between an in-scope expression and a property the plan before does not bind, outer
   * side first; {@code null} when the predicate cannot be unnested.
   */
  private static JoinCondition unnestableCondition(BoundExpression predicate, Schema outer) {
    if (!PredicateForms.isKeyEquality(predicate)) {
      return null;
    }
    BoundExpression left = predicate.children().get(0);
    BoundExpression right = predicate.children().get(1);
    if (isUnnestable(left, right, outer)) {
      return new JoinCondition(left, right);
    }
    if (isUnnestable(right, left, outer)) {
      return new JoinCondition(right, left);
    }
    return null;
  }

  private static boolean isUnnestable(BoundExpression left, BoundExpression right, Schema outer) {
    return right.expressionType() == ExpressionType.PROPERTY
        && outer.inScope(left)
        && !outer.inScope(right);
  }

  /**
   * Native {@code findCorrelatedPrimaryKeyLookupKey}: a single-table node alone in the leg, equated
   * by its primary key with an expression that reads only correlated expressions. Every v0.22.1
   * node table has a primary-key index.
   */
  private static boolean primaryKeyLookupEligible(
      List<QueryGraph> graphs,
      List<BoundExpression> predicates,
      List<BoundExpression> correlated,
      Schema outer) {
    if (graphs.size() != 1) {
      return false;
    }
    QueryGraph graph = graphs.getFirst();
    if (graph.nodes().size() != 1 || !graph.rels().isEmpty()) {
      return false;
    }
    NodeExpression node = graph.nodes().getFirst();
    if (node.entries().size() != 1) {
      return false;
    }
    long tableId = node.entries().getFirst().oid().value();
    Set<String> correlatedNames = new HashSet<>();
    for (BoundExpression expression : correlated) {
      correlatedNames.add(expression.uniqueName());
    }
    for (BoundExpression predicate : predicates) {
      if (!PredicateForms.isKeyEquality(predicate)) {
        continue;
      }
      BoundExpression lhs = predicate.children().get(0);
      BoundExpression rhs = predicate.children().get(1);
      if (isNodePrimaryKey(rhs, node, tableId)) {
        BoundExpression swapped = lhs;
        lhs = rhs;
        rhs = swapped;
      }
      if (!isNodePrimaryKey(lhs, node, tableId)) {
        continue;
      }
      List<BoundExpression> dependents = GroupDependencyAnalyzer.dependentExpressions(outer, rhs);
      if (dependents.isEmpty()) {
        continue;
      }
      boolean usable = true;
      for (BoundExpression dependent : dependents) {
        usable &= correlatedNames.contains(dependent.uniqueName());
      }
      if (usable) {
        return true;
      }
    }
    return false;
  }

  private static boolean isNodePrimaryKey(
      BoundExpression expression, NodeExpression node, long tableId) {
    if (!(expression instanceof PropertyExpression property)
        || !property.variableUniqueName().equals(node.uniqueName())) {
      return false;
    }
    for (PropertyInfo info : property.infos()) {
      if (info.tableId() == tableId) {
        return info.exists() && info.primaryKey();
      }
    }
    return false;
  }

  private static List<NodeExpression> nodes(List<QueryGraph> graphs) {
    List<NodeExpression> result = new ArrayList<>();
    for (QueryGraph graph : graphs) {
      result.addAll(graph.nodes());
    }
    return result;
  }
}
