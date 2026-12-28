package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

  /**
   * Positions and trivial-node facts of one query graph, shared by its subgraphs. Name lookups and
   * relationship endpoints are indexed once, because join-order enumeration asks for them per
   * candidate.
   */
  static final class QueryGraphContext {
    private final QueryGraph graph;
    private final long trivialNodes;
    private final Map<String, Integer> nodePositions;
    private final Map<String, Integer> relPositions;
    private final int[] relSrcPositions;
    private final int[] relDstPositions;

    QueryGraphContext(QueryGraph graph, long trivialNodes) {
      if (graph.nodes().size() + graph.rels().size() > Long.SIZE) {
        throw new PlannerInvariantException("more than 64 query variables");
      }
      this.graph = graph;
      this.trivialNodes = trivialNodes;
      this.nodePositions = new HashMap<>();
      for (int i = graph.nodes().size() - 1; i >= 0; i--) {
        nodePositions.put(graph.nodes().get(i).uniqueName(), i);
      }
      this.relPositions = new HashMap<>();
      for (int i = graph.rels().size() - 1; i >= 0; i--) {
        relPositions.put(graph.rels().get(i).uniqueName(), i);
      }
      this.relSrcPositions = new int[graph.rels().size()];
      this.relDstPositions = new int[graph.rels().size()];
      for (int i = 0; i < graph.rels().size(); i++) {
        relSrcPositions[i] = nodePos(graph.rels().get(i).srcNodeName());
        relDstPositions[i] = nodePos(graph.rels().get(i).dstNodeName());
      }
    }

    QueryGraph graph() {
      return graph;
    }

    long trivialNodes() {
      return trivialNodes;
    }

    /** The first node position with {@code uniqueName}, or -1. */
    int nodePos(String uniqueName) {
      Integer pos = nodePositions.get(uniqueName);
      return pos == null ? -1 : pos;
    }

    /** The first relationship position with {@code uniqueName}, or -1. */
    int relPos(String uniqueName) {
      Integer pos = relPositions.get(uniqueName);
      return pos == null ? -1 : pos;
    }

    /** The endpoint node bits of the relationships in {@code rels}. */
    long endpointNodes(long rels) {
      long result = 0;
      long remaining = rels;
      while (remaining != 0) {
        int i = Long.numberOfTrailingZeros(remaining);
        remaining &= remaining - 1;
        result |= (1L << relSrcPositions[i]) | (1L << relDstPositions[i]);
      }
      return result;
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
    return nodes | context.endpointNodes(rels);
  }

  /** The covered nodes: selected, or trivial and implied by a selected relationship. */
  long coveredNodes() {
    return nodes | (context.trivialNodes() & allNodes());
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
    long nodeMask = 0;
    long relMask = 0;
    for (String variable : variables) {
      int nodePos = context.nodePos(variable);
      if (nodePos >= 0) {
        nodeMask |= 1L << nodePos;
      }
      int relPos = context.relPos(variable);
      if (relPos >= 0) {
        relMask |= 1L << relPos;
      }
    }
    return containsAll(nodeMask, relMask);
  }

  /** {@link #containsAllVariables} over precomputed node and relationship position masks. */
  boolean containsAll(long nodeMask, long relMask) {
    if ((relMask & ~rels) != 0) {
      return false;
    }
    return (nodeMask & ~nodes) == 0 || (nodeMask & ~coveredNodes()) == 0;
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
