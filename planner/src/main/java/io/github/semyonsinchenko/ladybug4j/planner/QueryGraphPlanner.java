package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * The statistics-free reference plan of one connected query graph:
 *
 * <ol>
 *   <li>scan the first node with its properties;
 *   <li>extend the first relationship with exactly one bound endpoint whose storage direction
 *       allows it, repeatedly, so every extension precedes every join;
 *   <li>join each remaining relationship as its native single-rel scan on its bound endpoints, two
 *       keys closing a cycle;
 *   <li>join each other non-trivial node's properties through its node scan;
 * </ol>
 *
 * with every conjunct filtered where it is first covered. An extension from a node bound by an
 * unfiltered extension chain is not a native transition (native {@code isNodeSequentialOnPlan}), so
 * only statistics-free enumeration, which seeds these steps, has the reference plan among its
 * plans.
 */
final class QueryGraphPlanner {

  private QueryGraphPlanner() {}

  static LogicalOperator plan(PlanBuilder builder) {
    return plan(builder, (subgraph, step) -> {});
  }

  /**
   * The reference plan, reporting each intermediate plan with the subgraph it covers to {@code
   * steps}, which lets a statistics-free enumerator seed its table.
   */
  static LogicalOperator plan(
      PlanBuilder builder, BiConsumer<SubqueryGraph, LogicalOperator> steps) {
    SubqueryGraph.QueryGraphContext context = builder.context();
    QueryGraph graph = context.graph();
    SubqueryGraph covered;
    LogicalOperator plan;
    List<NodeExpression> boundOrder = new ArrayList<>();
    if (builder.hasCorrelatedBase()) {
      // A correlated optional leg starts from its expressions scan. Its nodes are not sequential
      // there, so no relationship extends from them (native tryPlanINLJoin): each joins its scan.
      covered = builder.correlatedSubgraph();
      plan = builder.correlatedBase();
      for (NodeExpression node : graph.nodes()) {
        if (builder.boundByExpressionsScan(node)) {
          boundOrder.add(node);
        }
      }
    } else {
      covered = SubqueryGraph.empty(context).withNode(0);
      plan = builder.nodeScan(0);
      boundOrder.add(graph.nodes().getFirst());
    }
    steps.accept(covered, plan);

    boolean progress = !builder.hasCorrelatedBase();
    while (progress) {
      progress = false;
      for (int relPos = 0; relPos < graph.rels().size(); relPos++) {
        RelExpression rel = graph.rels().get(relPos);
        if (covered.hasRel(relPos)) {
          continue;
        }
        NodeExpression src = builder.node(rel.srcNodeName());
        NodeExpression dst = builder.node(rel.dstNodeName());
        boolean srcBound = boundOrder.contains(src);
        boolean dstBound = boundOrder.contains(dst);
        if (srcBound == dstBound) {
          continue;
        }
        NodeExpression bound = srcBound ? src : dst;
        NodeExpression nbr = srcBound ? dst : src;
        if (!PlanBuilder.canExtendFrom(rel, bound)) {
          continue;
        }
        SubqueryGraph next = covered.withRel(relPos);
        plan = builder.extend(plan, rel, bound, nbr);
        plan = PlanBuilder.filters(plan, builder.newlyMatched(List.of(covered), next));
        covered = next;
        steps.accept(covered, plan);
        boundOrder.add(nbr);
        progress = true;
        break;
      }
    }

    // Relationships not reached by extension: cycle closures, and rels whose storage direction
    // forbids extending from the bound side. Each joins its native single-rel scan.
    boolean added = true;
    while (added) {
      added = false;
      for (int relPos = 0; relPos < graph.rels().size(); relPos++) {
        if (covered.hasRel(relPos)) {
          continue;
        }
        RelExpression rel = graph.rels().get(relPos);
        NodeExpression src = builder.node(rel.srcNodeName());
        NodeExpression dst = builder.node(rel.dstNodeName());
        if (!boundOrder.contains(src) && !boundOrder.contains(dst)) {
          continue;
        }
        ExtendDirection storage = builder.relScanDirections(rel).getFirst();
        SubqueryGraph relGraph = SubqueryGraph.empty(context).withRel(relPos);
        LogicalOperator build = builder.relScan(relPos, storage);
        List<PropertyExpression> keys = new ArrayList<>();
        for (int pos : covered.connectedNodePositions(relGraph)) {
          keys.add(graph.nodes().get(pos).internalId());
        }
        if (keys.size() == 2 && !rel.isRecursive()) {
          NodeExpression lastBound = boundOrder.indexOf(src) > boundOrder.indexOf(dst) ? src : dst;
          plan = PlanBuilder.closingJoin(plan, build, keys, lastBound.internalId());
        } else {
          plan = PlanBuilder.hashJoin(plan, build, keys, List.of());
          boundOrder.add(boundOrder.contains(src) ? dst : src);
        }
        SubqueryGraph next = covered.union(relGraph);
        plan = PlanBuilder.filters(plan, builder.newlyMatched(List.of(covered, relGraph), next));
        covered = next;
        steps.accept(covered, plan);
        added = true;
        break;
      }
    }

    for (int nodePos = 0; nodePos < graph.nodes().size(); nodePos++) {
      if (covered.coversNode(nodePos)) {
        continue;
      }
      NodeExpression node = graph.nodes().get(nodePos);
      SubqueryGraph nodeGraph = SubqueryGraph.empty(context).withNode(nodePos);
      LogicalOperator build = builder.nodeScan(nodePos);
      plan = PlanBuilder.hashJoin(plan, build, List.of(node.internalId()), List.of());
      SubqueryGraph next = covered.union(nodeGraph);
      plan = PlanBuilder.filters(plan, builder.newlyMatched(List.of(covered, nodeGraph), next));
      covered = next;
      steps.accept(covered, plan);
    }

    if (!context.complete(covered)) {
      throw new PlannerInvariantException("reference plan does not cover its query graph");
    }
    return isEmpty(graph) ? new EmptyResult(plan.schema()) : plan;
  }

  /** Native {@code QueryGraph::isEmpty}: some node or relationship binds no table. */
  static boolean isEmpty(QueryGraph graph) {
    for (NodeExpression node : graph.nodes()) {
      if (node.entries().isEmpty()) {
        return true;
      }
    }
    for (RelExpression rel : graph.rels()) {
      if (rel.entries().isEmpty()) {
        return true;
      }
    }
    return false;
  }
}
