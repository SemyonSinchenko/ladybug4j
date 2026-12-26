package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The closure ratios of the cycles a join closes, for {@link ClosureSampleEstimates}: a hash join
 * on several node keys, or an intersect of several builds, closes one cycle per key or build after
 * the first. The ratio of a cycle is its sampled match count ({@link
 * PlannerStatistics#cycleCounts}) over its independence estimate, the product of its relationship
 * counts over the product of its node counts; native's formulas assume a ratio of one (hash join)
 * or keep a tenth of the probe (intersect). A closed cycle is the shortest path between the two
 * keys through the extensions of each side. Not native.
 */
public final class ClosureCycles {

  private ClosureCycles() {}

  /** An extension of a plan: its relationship and its two nodes. */
  private record Edge(RelExpression rel, NodeExpression bound, NodeExpression neighbour) {}

  /** A path: nodes from the first to the last key, and the relationships between them. */
  private record Path(List<NodeExpression> nodes, List<RelExpression> rels) {}

  /**
   * The product of the ratios of the cycles that a hash join of {@code probe} and {@code build} on
   * {@code keys} closes, a cycle without a sampled count counting one.
   */
  public static double hashJoinRatio(
      PlannerStatistics statistics,
      LogicalOperator probe,
      LogicalOperator build,
      List<PropertyExpression> keys) {
    List<Edge> probeEdges = edges(probe);
    List<Edge> buildEdges = edges(build);
    double product = 1;
    String first = keys.getFirst().variableUniqueName();
    for (int j = 1; j < keys.size(); j++) {
      String key = keys.get(j).variableUniqueName();
      Path there = shortestPath(probeEdges, first, key);
      Path back = shortestPath(buildEdges, key, first);
      if (there == null || back == null) {
        continue;
      }
      List<NodeExpression> nodes = new ArrayList<>(there.nodes());
      nodes.addAll(back.nodes().subList(1, back.nodes().size() - 1));
      List<RelExpression> rels = new ArrayList<>(there.rels());
      rels.addAll(back.rels());
      Optional<Double> ratio = ratio(statistics, nodes, rels);
      if (ratio.isPresent()) {
        product *= ratio.get();
      }
    }
    return product;
  }

  /**
   * The product of the ratios of the cycles an intersect of {@code builds} on {@code keys} closes
   * at {@code intersectNode}, or empty when one has no sampled count.
   */
  public static Optional<Double> intersectRatio(
      PlannerStatistics statistics,
      LogicalOperator probe,
      List<LogicalOperator> builds,
      List<PropertyExpression> keys,
      PropertyExpression intersectNode) {
    String target = intersectNode.variableUniqueName();
    List<Edge> probeEdges = edges(probe);
    String first = keys.getFirst().variableUniqueName();
    Path firstLeg = shortestPath(edges(builds.getFirst()), target, first);
    if (firstLeg == null || firstLeg.rels().size() != 1) {
      return Optional.empty();
    }
    double product = 1;
    for (int j = 1; j < keys.size(); j++) {
      String key = keys.get(j).variableUniqueName();
      Path between = shortestPath(probeEdges, first, key);
      Path leg = shortestPath(edges(builds.get(j)), key, target);
      if (between == null || leg == null || leg.rels().size() != 1) {
        return Optional.empty();
      }
      List<NodeExpression> nodes = new ArrayList<>(firstLeg.nodes().subList(0, 1));
      nodes.addAll(between.nodes());
      List<RelExpression> rels = new ArrayList<>(firstLeg.rels());
      rels.addAll(between.rels());
      rels.addAll(leg.rels());
      Optional<Double> ratio = ratio(statistics, nodes, rels);
      if (ratio.isEmpty()) {
        return Optional.empty();
      }
      product *= ratio.get();
    }
    return Optional.of(product);
  }

  /**
   * The sampled count of the cycle over {@code nodes} and {@code rels} ({@code rels.get(i)} joins
   * node {@code i} and the next) over its independence estimate, or empty without a count or
   * statistics.
   */
  private static Optional<Double> ratio(
      PlannerStatistics statistics, List<NodeExpression> nodes, List<RelExpression> rels) {
    if (new HashSet<>(nodes).size() != nodes.size()) {
      return Optional.empty();
    }
    Optional<CycleShape> shape = CycleShape.of(new CycleShape.Cycle(nodes, rels));
    if (shape.isEmpty()) {
      return Optional.empty();
    }
    Double count = statistics.cycleCounts().get(shape.get().key());
    if (count == null) {
      return Optional.empty();
    }
    double independent = 1;
    for (CycleShape.Step step : shape.get().steps()) {
      NodeTableStatistics node = statistics.nodeTables().get(step.nodeTableId());
      RelGroupStatistics group = statistics.relGroups().get(step.groupId());
      if (node == null || group == null || node.cardinality() == 0) {
        return Optional.empty();
      }
      Optional<DirectionStatistics> direction =
          group.forward().isPresent() ? group.forward() : group.backward();
      if (direction.isEmpty()) {
        return Optional.empty();
      }
      independent *= (double) direction.get().numRows() / node.cardinality();
    }
    return independent > 0 ? Optional.of(count / independent) : Optional.empty();
  }

  /** The extensions of {@code plan}, recursive ones excluded. */
  private static List<Edge> edges(LogicalOperator plan) {
    List<Edge> edges = new ArrayList<>();
    ArrayDeque<LogicalOperator> pending = new ArrayDeque<>();
    pending.push(plan);
    while (!pending.isEmpty()) {
      LogicalOperator operator = pending.pop();
      if (operator instanceof Extend extend) {
        edges.add(new Edge(extend.rel(), extend.boundNode(), extend.nbrNode()));
      }
      for (LogicalOperator child : operator.children()) {
        pending.push(child);
      }
    }
    return edges;
  }

  /** A shortest path from node {@code from} to node {@code to} over {@code edges}, or null. */
  private static Path shortestPath(List<Edge> edges, String from, String to) {
    Map<String, Edge> reachedBy = new HashMap<>();
    Map<String, NodeExpression> nodes = new HashMap<>();
    Set<String> seen = new HashSet<>(List.of(from));
    ArrayDeque<String> queue = new ArrayDeque<>(List.of(from));
    while (!queue.isEmpty() && !seen.contains(to)) {
      String node = queue.poll();
      for (Edge edge : edges) {
        NodeExpression next =
            edge.bound().uniqueName().equals(node)
                ? edge.neighbour()
                : edge.neighbour().uniqueName().equals(node) ? edge.bound() : null;
        if (next != null && seen.add(next.uniqueName())) {
          reachedBy.put(next.uniqueName(), edge);
          nodes.put(next.uniqueName(), next);
          queue.add(next.uniqueName());
        }
      }
    }
    if (from.equals(to) || !seen.contains(to)) {
      return null;
    }
    List<NodeExpression> path = new ArrayList<>();
    List<RelExpression> rels = new ArrayList<>();
    String node = to;
    while (!node.equals(from)) {
      Edge edge = reachedBy.get(node);
      path.addFirst(nodes.get(node));
      rels.addFirst(edge.rel());
      NodeExpression previous =
          edge.bound().uniqueName().equals(node) ? edge.neighbour() : edge.bound();
      nodes.put(previous.uniqueName(), previous);
      node = previous.uniqueName();
    }
    path.addFirst(nodes.get(from));
    return new Path(path, rels);
  }
}
