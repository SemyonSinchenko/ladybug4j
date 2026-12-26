package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * A simple cycle of a query graph as a pattern shape: per position the node table, the relationship
 * group to the next position's node, and whether that relationship points from this node to the
 * next. The key is the same for every rotation and reflection of a cycle, so equal cycles of
 * different statements share one sampled count ({@link PlannerStatistics#cycleCounts}). A cycle has
 * a shape only when each node has one table and each relationship is directed, not recursive, and
 * of one group.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 *
 * @param steps the cycle in the orientation of its key
 */
public record CycleShape(String key, List<Step> steps) {

  /** The longest cycle, in relationships, that statistics collection samples. */
  public static final int MAX_RELS = 6;

  /**
   * One position: the node's table, and the group of the relationship to the next position's node,
   * {@code forward} when this node is its source.
   */
  public record Step(long nodeTableId, long groupId, boolean forward) {}

  public CycleShape {
    steps = List.copyOf(steps);
  }

  /** One simple cycle of a query graph: {@code rels.get(i)} joins node {@code i} and the next. */
  public record Cycle(List<NodeExpression> nodes, List<RelExpression> rels) {
    public Cycle {
      nodes = List.copyOf(nodes);
      rels = List.copyOf(rels);
    }
  }

  /** The shape of {@code cycle}, or empty when a node or relationship has no single table. */
  public static Optional<CycleShape> of(Cycle cycle) {
    int length = cycle.rels().size();
    List<Step> steps = new ArrayList<>(length);
    for (int i = 0; i < length; i++) {
      NodeExpression node = cycle.nodes().get(i);
      RelExpression rel = cycle.rels().get(i);
      if (node.internalId().infos().size() != 1
          || rel.internalId().infos().size() != 1
          || rel.undirected()
          || rel.isRecursive()) {
        return Optional.empty();
      }
      steps.add(
          new Step(
              node.internalId().infos().getFirst().tableId(),
              rel.internalId().infos().getFirst().tableId(),
              rel.srcNodeName().equals(node.uniqueName())));
    }
    List<Step> best = null;
    String bestKey = null;
    for (List<Step> candidate : orientations(steps)) {
      String key = key(candidate);
      if (bestKey == null || key.compareTo(bestKey) < 0) {
        bestKey = key;
        best = candidate;
      }
    }
    return Optional.of(new CycleShape(bestKey, best));
  }

  /** Every rotation of {@code steps} in both directions around the cycle. */
  private static List<List<Step>> orientations(List<Step> steps) {
    int length = steps.size();
    List<Step> reversed = new ArrayList<>(length);
    for (int i = 0; i < length; i++) {
      // Walking backwards, position i leaves node -i by the relationship that enters it.
      Step node = steps.get(Math.floorMod(-i, length));
      Step rel = steps.get(Math.floorMod(-i - 1, length));
      reversed.add(new Step(node.nodeTableId(), rel.groupId(), !rel.forward()));
    }
    List<List<Step>> result = new ArrayList<>(2 * length);
    for (List<Step> direction : List.of(steps, reversed)) {
      for (int start = 0; start < length; start++) {
        List<Step> rotation = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
          rotation.add(direction.get((start + i) % length));
        }
        result.add(rotation);
      }
    }
    return result;
  }

  private static String key(List<Step> steps) {
    StringBuilder key = new StringBuilder();
    for (Step step : steps) {
      key.append(step.nodeTableId())
          .append(step.forward() ? "-" : "<")
          .append(step.groupId())
          .append(step.forward() ? ">" : "-");
    }
    return key.toString();
  }

  /**
   * The simple cycles of {@code graph} with at most {@link #MAX_RELS} relationships, each once
   * (whatever its rotation or direction), in a deterministic order.
   */
  public static List<Cycle> cyclesOf(QueryGraph graph) {
    Map<String, NodeExpression> nodes = new HashMap<>();
    for (NodeExpression node : graph.nodes()) {
      nodes.put(node.uniqueName(), node);
    }
    List<Cycle> cycles = new ArrayList<>();
    Set<Set<String>> seen = new HashSet<>();
    for (int start = 0; start < graph.nodes().size(); start++) {
      List<NodeExpression> path = new ArrayList<>(List.of(graph.nodes().get(start)));
      walk(graph, nodes, start, path, new ArrayList<>(), cycles, seen);
    }
    return cycles;
  }

  /**
   * Extends {@code path} by every relationship not on it to a node of a higher index than the
   * start, closing a cycle when a relationship returns to the start.
   */
  private static void walk(
      QueryGraph graph,
      Map<String, NodeExpression> nodes,
      int start,
      List<NodeExpression> path,
      List<RelExpression> rels,
      List<Cycle> cycles,
      Set<Set<String>> seen) {
    NodeExpression last = path.getLast();
    String first = path.getFirst().uniqueName();
    for (RelExpression rel : graph.rels()) {
      if (rels.contains(rel)) {
        continue;
      }
      String next = other(rel, last.uniqueName());
      if (next == null || !nodes.containsKey(next)) {
        continue;
      }
      if (next.equals(first)) {
        if (rels.isEmpty()) {
          // A self-loop is not sampled.
          continue;
        }
        rels.add(rel);
        Set<String> names = new TreeSet<>();
        for (RelExpression member : rels) {
          names.add(member.uniqueName());
        }
        if (seen.add(names)) {
          cycles.add(new Cycle(path, rels));
        }
        rels.removeLast();
        continue;
      }
      NodeExpression node = nodes.get(next);
      if (rels.size() + 1 >= MAX_RELS
          || path.contains(node)
          || graph.nodes().indexOf(node) <= start) {
        continue;
      }
      path.add(node);
      rels.add(rel);
      walk(graph, nodes, start, path, rels, cycles, seen);
      rels.removeLast();
      path.removeLast();
    }
  }

  /** The node at the other end of {@code rel} from {@code node}, or null when not incident. */
  static String other(RelExpression rel, String node) {
    if (rel.srcNodeName().equals(node)) {
      return rel.dstNodeName();
    }
    if (rel.dstNodeName().equals(node)) {
      return rel.srcNodeName();
    }
    return null;
  }
}
