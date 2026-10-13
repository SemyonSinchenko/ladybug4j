package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code graph} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class GraphContracts {

  /** Graph entry contract. */
  public static final SupportEntry GRAPH_ENTRY =
      placeholder(
          "graph", "GraphEntry", "LBJ-graph-graph-entry", Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Graph path contract. */
  public static final SupportEntry GRAPH_PATH =
      placeholder("graph", "GraphPath", "LBJ-graph-path", Set.of(StateOwnership.BATCH_LOCAL));

  private GraphContracts() {}

  /** Every {@code graph} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(GRAPH_ENTRY, GRAPH_PATH);
  }
}
