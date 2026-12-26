package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraphCollection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Native {@code QueryGraph} and {@code QueryGraphCollection} merging over mutable pattern states:
 * nodes and rels keep insertion order and are added once by unique name; a newly bound pattern part
 * absorbs every existing graph it shares a node with, and {@code finalize} merges transitively.
 */
final class QueryGraphState {

  final List<NodeState> nodes = new ArrayList<>();
  final List<RelState> rels = new ArrayList<>();
  private final Set<String> nodeNames = new HashSet<>();
  private final Set<String> relNames = new HashSet<>();

  void addNode(NodeState node) {
    if (nodeNames.add(node.uniqueName)) {
      nodes.add(node);
    }
  }

  void addRel(RelState rel) {
    if (relNames.add(rel.uniqueName)) {
      rels.add(rel);
    }
  }

  void merge(QueryGraphState other) {
    for (NodeState node : other.nodes) {
      addNode(node);
    }
    for (RelState rel : other.rels) {
      addRel(rel);
    }
  }

  boolean isConnected(QueryGraphState other) {
    for (NodeState node : nodes) {
      if (other.nodeNames.contains(node.uniqueName)) {
        return true;
      }
    }
    return false;
  }

  QueryGraph snapshot() {
    return new QueryGraph(
        nodes.stream().map(NodeState::snapshot).toList(),
        rels.stream().map(RelState::snapshot).toList());
  }

  /** Native {@code QueryGraphCollection}. */
  static final class Collection {

    List<QueryGraphState> graphs = new ArrayList<>();

    /** Native {@code addAndMergeQueryGraphIfConnected}: the new part comes first in the merge. */
    void addAndMergeIfConnected(QueryGraphState toAdd) {
      List<QueryGraphState> next = new ArrayList<>();
      for (QueryGraphState graph : graphs) {
        if (graph.isConnected(toAdd)) {
          toAdd.merge(graph);
        } else {
          next.add(graph);
        }
      }
      next.add(toAdd);
      graphs = next;
    }

    /** Native {@code QueryGraphCollection::merge}. */
    void merge(Collection other) {
      for (QueryGraphState graph : other.graphs) {
        addAndMergeIfConnected(graph);
      }
      finish();
    }

    /** Native {@code QueryGraphCollection::finalize}. */
    void finish() {
      int baseGraphIdx = 0;
      while (true) {
        int previous = graphs.size();
        graphs = mergeGraphs(baseGraphIdx++);
        if (graphs.size() == previous || baseGraphIdx == graphs.size()) {
          return;
        }
      }
    }

    private List<QueryGraphState> mergeGraphs(int baseGraphIdx) {
      QueryGraphState base = graphs.get(baseGraphIdx);
      Set<Integer> merged = new HashSet<>(Set.of(baseGraphIdx));
      while (true) {
        int toMerge = -1;
        for (int i = 0; i < graphs.size(); i++) {
          if (!merged.contains(i) && base.isConnected(graphs.get(i))) {
            toMerge = i;
            break;
          }
        }
        if (toMerge < 0) {
          break;
        }
        base.merge(graphs.get(toMerge));
        merged.add(toMerge);
      }
      List<QueryGraphState> result = new ArrayList<>();
      for (int i = 0; i < graphs.size(); i++) {
        if (i == baseGraphIdx || !merged.contains(i)) {
          result.add(graphs.get(i));
        }
      }
      return result;
    }

    QueryGraphCollection snapshot() {
      return new QueryGraphCollection(graphs.stream().map(QueryGraphState::snapshot).toList());
    }
  }
}
