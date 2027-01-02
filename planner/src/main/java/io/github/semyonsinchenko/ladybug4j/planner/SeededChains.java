package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.Planner.KeySeed;
import io.github.semyonsinchenko.ladybug4j.planner.SubqueryGraph.QueryGraphContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Native {@code tryPlanScalarSeededChain}: a plain {@code MATCH} after other clauses whose single
 * query graph has exactly one conjunct {@code n.pk = key}, with {@code key} an expression the plan
 * before binds, is planned from the distinct keys instead of from scans. The build side is an
 * expressions scan of the key over the accumulated plan before, a distinct, a primary-key lookup of
 * {@code n} and one extend per relationship along a spanning tree from {@code n}; it joins the
 * accumulated plan before on the correlated node IDs and the key. Properties of the graph's nodes
 * that neither side binds come from a node scan joined on the node's ID.
 */
final class SeededChains {

  private SeededChains() {}

  /** One extend of the chain: from {@code bound}, already in the chain, to {@code nbr}. */
  record Step(RelExpression rel, NodeExpression bound, NodeExpression nbr) {}

  /**
   * A clause planned as a seeded chain: the lookup {@code seed}, the extends in order, and the
   * internal IDs of the graph's nodes the plan before binds, which the chain joins back on.
   */
  record Chain(KeySeed seed, List<Step> steps, List<PropertyExpression> correlatedIds) {
    Chain {
      steps = List.copyOf(steps);
      correlatedIds = List.copyOf(correlatedIds);
    }
  }

  /**
   * The chain of plain {@code clause} over the plan before it with schema {@code previous}, or
   * {@code null} when native's conditions do not hold: one query graph with at least one
   * relationship, none recursive and none a self-loop; no conjunct is a list membership or holds a
   * subquery or lambda; exactly one conjunct seeds a key lookup (as {@link Planner#keySeeds}
   * defines it) and its key is itself an expression of {@code previous}; every other conjunct reads
   * only the graph's variables and expressions of {@code previous}; every relationship is reached
   * by a spanning-tree walk from the seed in a stored direction without closing a cycle; and the
   * plan before binds at least one of the graph's nodes.
   */
  static Chain analyze(
      BoundMatchClause clause,
      List<BoundExpression> conjuncts,
      Schema previous,
      Map<String, List<PropertyExpression>> collected) {
    if (clause.collection().graphs().size() != 1) {
      return null;
    }
    QueryGraph graph = clause.collection().graphs().getFirst();
    if (graph.rels().isEmpty()) {
      return null;
    }
    for (RelExpression rel : graph.rels()) {
      if (rel.isRecursive() || rel.srcNodeName().equals(rel.dstNodeName())) {
        return null;
      }
    }
    for (BoundExpression conjunct : conjuncts) {
      if (isListMembership(conjunct) || containsSubqueryOrLambda(conjunct)) {
        return null;
      }
    }
    List<KeySeed> seeds = Planner.keySeeds(clause, previous, collected);
    // Native converts exactly one equality; a second candidate, even on another node, bails.
    if (seeds.size() != 1 || Planner.seedCandidates(clause, previous, collected) != 1) {
      return null;
    }
    KeySeed seed = seeds.getFirst();
    if (!previous.inScope(seed.key())) {
      return null;
    }
    Set<String> legVariables = new HashSet<>();
    for (NodeExpression node : graph.nodes()) {
      legVariables.add(node.uniqueName());
    }
    for (RelExpression rel : graph.rels()) {
      legVariables.add(rel.uniqueName());
    }
    Set<String> outerNames = new HashSet<>();
    for (BoundExpression expression : previous.expressionsInScope()) {
      outerNames.add(expression.uniqueName());
    }
    for (BoundExpression conjunct : conjuncts) {
      if (conjunct == seed.conjunct()) {
        continue;
      }
      for (String variable : PlanBuilder.variables(conjunct)) {
        if (!legVariables.contains(variable) && !outerNames.contains(variable)) {
          return null;
        }
      }
    }
    List<Step> steps = walk(graph, seed.node(), previous);
    if (steps == null) {
      return null;
    }
    List<PropertyExpression> correlatedIds = new ArrayList<>();
    for (NodeExpression node : graph.nodes()) {
      if (previous.inScope(node.internalId())) {
        correlatedIds.add(node.internalId());
      }
    }
    if (correlatedIds.isEmpty()) {
      return null;
    }
    return new Chain(seed, steps, correlatedIds);
  }

  /**
   * Native's spanning-tree walk from {@code seed}: each step takes the first unused relationship
   * with exactly one bound endpoint, preferring one whose other endpoint the plan before binds (it
   * correlates the chain early). {@code null} for a relationship closing a cycle, one that cannot
   * be reached, or one whose storage does not hold the walked direction.
   */
  private static List<Step> walk(QueryGraph graph, NodeExpression seed, Schema previous) {
    Map<String, NodeExpression> nodes = new HashMap<>();
    for (NodeExpression node : graph.nodes()) {
      nodes.put(node.uniqueName(), node);
    }
    Set<String> bound = new HashSet<>(Set.of(seed.uniqueName()));
    Set<String> used = new HashSet<>();
    List<Step> steps = new ArrayList<>();
    while (used.size() < graph.rels().size()) {
      Step outerStep = null;
      Step plainStep = null;
      for (RelExpression rel : graph.rels()) {
        if (used.contains(rel.uniqueName())) {
          continue;
        }
        boolean srcBound = bound.contains(rel.srcNodeName());
        boolean dstBound = bound.contains(rel.dstNodeName());
        if (srcBound && dstBound) {
          return null;
        }
        if (srcBound == dstBound) {
          continue;
        }
        NodeExpression from = nodes.get(srcBound ? rel.srcNodeName() : rel.dstNodeName());
        NodeExpression to = nodes.get(srcBound ? rel.dstNodeName() : rel.srcNodeName());
        boolean outer = previous.inScope(to.internalId());
        if (outer && outerStep == null) {
          outerStep = new Step(rel, from, to);
        } else if (!outer && plainStep == null) {
          plainStep = new Step(rel, from, to);
        }
      }
      Step chosen = outerStep != null ? outerStep : plainStep;
      if (chosen == null || !PlanBuilder.canExtendFrom(chosen.rel(), chosen.bound())) {
        return null;
      }
      bound.add(chosen.nbr().uniqueName());
      used.add(chosen.rel().uniqueName());
      steps.add(chosen);
    }
    return steps;
  }

  /**
   * The chain's plan: the accumulated {@code previous} joined with the chain built from its
   * distinct keys, then joins adding the graph's nodes' missing properties, then the conjuncts the
   * chain could not evaluate.
   */
  static LogicalOperator plan(
      Chain chain,
      QueryGraph graph,
      List<BoundExpression> conjuncts,
      LogicalOperator previous,
      Map<String, List<PropertyExpression>> properties,
      Set<String> valueNodes) {
    KeySeed seed = chain.seed();
    BoundExpression key = seed.key();
    LogicalOperator build =
        FlattenRules.flattenChildren(
            new Distinct(List.of(key), List.of(), new ExpressionsScan(List.of(key))));
    build =
        FlattenRules.flattens(
            build, OperatorSchemas.queryPrimaryKeyLookupFlattens(build.schema(), key));
    build =
        new QueryPrimaryKeyLookup(
            seed.node(),
            seed.tableId(),
            Planner.seedProperties(seed.node(), seed.tableId(), properties),
            key,
            build);
    PlanBuilder extender =
        new PlanBuilder(
            new QueryGraphContext(graph, 0L), List.of(), properties, valueNodes, Set.of());
    for (Step step : chain.steps()) {
      build = extender.extend(build, step.rel(), step.bound(), step.nbr());
    }
    List<BoundExpression> deferred = new ArrayList<>();
    List<BoundExpression> applied = new ArrayList<>();
    for (BoundExpression conjunct : conjuncts) {
      if (conjunct == seed.conjunct()) {
        continue;
      }
      if (build.schema().evaluable(conjunct)) {
        applied.add(conjunct);
      } else {
        deferred.add(conjunct);
      }
    }
    build = PlanBuilder.filters(build, applied);
    LogicalOperator probe =
        FlattenRules.flattenChildren(
            new Accumulate(AccumulateType.REGULAR, List.of(key), previous));
    LogicalOperator plan =
        FlattenRules.flattenChildren(
            new HashJoin(
                chain.correlatedIds(),
                List.of(new JoinCondition(key, key)),
                JoinType.INNER,
                SipInfo.NONE,
                probe,
                build,
                List.of(),
                null));
    // The probe carries the whole outer row: a probe-to-build mask would materialize wide rows to
    // prune a small dimension scan, so native prohibits it; build-to-probe masks still apply.
    SipInfo noProbeToBuild =
        new SipInfo(
            SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD, SipDependency.NONE, SipDirection.NONE);
    for (NodeExpression node : graph.nodes()) {
      List<PropertyExpression> missing = new ArrayList<>();
      for (PropertyExpression property : PlanBuilder.scannedProperties(node, properties)) {
        if (!plan.schema().inScope(property)) {
          missing.add(property);
        }
      }
      if (missing.isEmpty()) {
        continue;
      }
      ScanNodeTable scan =
          new ScanNodeTable(node, PlanBuilder.tableIds(node.entries()), missing, List.of());
      plan =
          FlattenRules.flattenChildren(
              new HashJoin(
                  List.of(node.internalId()),
                  JoinType.INNER,
                  noProbeToBuild,
                  plan,
                  scan,
                  List.of(),
                  null));
    }
    return PlanBuilder.filters(plan, deferred);
  }

  /** Native {@code isListContainsFunc}: a {@code list_contains} or {@code list_has} call. */
  private static boolean isListMembership(BoundExpression expression) {
    if (!(expression instanceof ScalarFunctionExpression function)
        || expression.expressionType() != ExpressionType.FUNCTION) {
      return false;
    }
    String name = function.overload().name();
    return name.equals("LIST_CONTAINS") || name.equals("LIST_HAS");
  }

  private static boolean containsSubqueryOrLambda(BoundExpression expression) {
    if (expression.expressionType() == ExpressionType.SUBQUERY
        || expression.expressionType() == ExpressionType.LAMBDA) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (containsSubqueryOrLambda(child)) {
        return true;
      }
    }
    return false;
  }
}
