package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Native {@code binder::SubqueryGraph}: the selected nodes and relationships of one query graph as
 * two bitsets over native positions ({@code MAX_NUM_QUERY_VARIABLES} is 64, the width of a {@code
 * long}). A relationship implies its endpoints for join-node discovery, as at the tag.
 *
 * <p>Ladybug4j divergence (design Context corrections): a <em>trivial</em> node, one with no
 * collected non-ID property, also counts as covered for predicate placement and completeness when a
 * selected relationship implies it, so no plan joins the empty scan native DP would join and the
 * optimizer would later remove.
 */
record SubqueryGraph(QueryGraphContext context, long nodes, long rels)
    implements Comparable<SubqueryGraph> {

  /** Positions and trivial-node facts of one query graph, shared by its subgraphs. */
  record QueryGraphContext(QueryGraph graph, long trivialNodes) {

    QueryGraphContext {
      if (graph.nodes().size() + graph.rels().size() > Long.SIZE) {
        throw new PlannerInvariantException("more than 64 query variables");
      }
    }

    int nodePos(String uniqueName) {
      List<NodeExpression> nodes = graph.nodes();
      for (int i = 0; i < nodes.size(); i++) {
        if (nodes.get(i).uniqueName().equals(uniqueName)) {
          return i;
        }
      }
      return -1;
    }

    int relPos(String uniqueName) {
      List<RelExpression> rels = graph.rels();
      for (int i = 0; i < rels.size(); i++) {
        if (rels.get(i).uniqueName().equals(uniqueName)) {
          return i;
        }
      }
      return -1;
    }

    boolean trivial(int nodePos) {
      return (trivialNodes & (1L << nodePos)) != 0;
    }

    /** The subgraph covering the whole query graph's relationships and non-trivial nodes. */
    boolean complete(SubqueryGraph subgraph) {
      long allRels = graph.rels().isEmpty() ? 0 : -1L >>> (Long.SIZE - graph.rels().size());
      if (subgraph.rels() != allRels) {
        return false;
      }
      for (int i = 0; i < graph.nodes().size(); i++) {
        if (!subgraph.coversNode(i)) {
          return false;
        }
      }
      return true;
    }
  }

  static SubqueryGraph empty(QueryGraphContext context) {
    return new SubqueryGraph(context, 0, 0);
  }

  /** The subgraph of every node and relationship of the context's query graph. */
  static SubqueryGraph full(QueryGraphContext context) {
    int nodes = context.graph().nodes().size();
    int rels = context.graph().rels().size();
    return new SubqueryGraph(
        context,
        nodes == 0 ? 0 : -1L >>> (Long.SIZE - nodes),
        rels == 0 ? 0 : -1L >>> (Long.SIZE - rels));
  }

  SubqueryGraph withNode(int pos) {
    return new SubqueryGraph(context, nodes | (1L << pos), rels);
  }

  SubqueryGraph withRel(int pos) {
    return new SubqueryGraph(context, nodes, rels | (1L << pos));
  }

  SubqueryGraph union(SubqueryGraph other) {
    return new SubqueryGraph(context, nodes | other.nodes, rels | other.rels);
  }

  boolean hasNode(int pos) {
    return (nodes & (1L << pos)) != 0;
  }

  boolean hasRel(int pos) {
    return (rels & (1L << pos)) != 0;
  }

  /** Native level: selected nodes plus selected relationships. */
  int level() {
    return Long.bitCount(nodes) + Long.bitCount(rels);
  }

  boolean isSingleRel() {
    return nodes == 0 && Long.bitCount(rels) == 1;
  }

  boolean isSingleNode() {
    return rels == 0 && Long.bitCount(nodes) == 1;
  }

  /** Native {@code getNodePositionsIgnoringNodeSelector}: selected plus rel-implied nodes. */
  long allNodes() {
    long result = nodes;
    List<RelExpression> graphRels = context.graph().rels();
    for (int i = 0; i < graphRels.size(); i++) {
      if (hasRel(i)) {
        result |= 1L << context.nodePos(graphRels.get(i).srcNodeName());
        result |= 1L << context.nodePos(graphRels.get(i).dstNodeName());
      }
    }
    return result;
  }

  /** A node is covered when selected, or trivial and implied by a selected relationship. */
  boolean coversNode(int pos) {
    return hasNode(pos) || (context.trivial(pos) && (allNodes() & (1L << pos)) != 0);
  }

  /**
   * Native {@code containAllVariables} with the trivial-node coverage: every node or relationship
   * variable of the query graph among {@code variables} is covered.
   */
  boolean containsAllVariables(Set<String> variables) {
    for (String variable : variables) {
      int nodePos = context.nodePos(variable);
      if (nodePos >= 0 && !coversNode(nodePos)) {
        return false;
      }
      int relPos = context.relPos(variable);
      if (relPos >= 0 && !hasRel(relPos)) {
        return false;
      }
    }
    return true;
  }

  /** Native {@code getConnectedNodePos}: shared nodes, ascending (native iterates a hash set). */
  List<Integer> connectedNodePositions(SubqueryGraph other) {
    long shared = allNodes() & other.allNodes();
    List<Integer> result = new ArrayList<>();
    for (int i = 0; i < Long.SIZE; i++) {
      if ((shared & (1L << i)) != 0) {
        result.add(i);
      }
    }
    return result;
  }

  /** Canonical order: relationship bits, then node bits, as unsigned values. */
  @Override
  public int compareTo(SubqueryGraph other) {
    int byRels = Long.compareUnsigned(rels, other.rels);
    return byRels != 0 ? byRels : Long.compareUnsigned(nodes, other.nodes);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof SubqueryGraph that && nodes == that.nodes && rels == that.rels;
  }

  @Override
  public int hashCode() {
    return Long.hashCode(nodes) * 31 + Long.hashCode(rels);
  }

  @Override
  public String toString() {
    return "SubqueryGraph[nodes="
        + Long.toBinaryString(nodes)
        + ", rels="
        + Long.toBinaryString(rels)
        + "]";
  }
}
