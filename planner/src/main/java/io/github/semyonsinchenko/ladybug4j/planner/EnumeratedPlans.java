package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.List;
import java.util.Objects;

/**
 * The legal complete plans of one query graph in canonical enumeration order, plus how many
 * candidates each level rejected at the native limits ({@code truncatedPerLevel.get(l)} for level
 * {@code l}, index 0 unused). Truncation is reported, never silent. {@code retained} lists every
 * subgraph of the DP table with its retained plans, level by level in canonical order, for the
 * join-order subplan trace. {@code candidates} counts the candidate plans built and offered to the
 * DP table by every pass (the enumeration-work measure regression budgets pin), and {@code pruned}
 * the candidates the greedy bound dropped, built or not.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record EnumeratedPlans(
    QueryGraph graph,
    List<LogicalOperator> plans,
    List<Integer> truncatedPerLevel,
    List<RetainedSubgraph> retained,
    int candidates,
    int pruned) {

  /**
   * One DP-table entry: the selected variables ({@code nodes} and {@code rels} by unique name, in
   * query-graph order) and the plans retained for them, in retention order.
   */
  public record RetainedSubgraph(
      int level, List<String> nodes, List<String> rels, List<LogicalOperator> plans) {

    public RetainedSubgraph {
      nodes = List.copyOf(nodes);
      rels = List.copyOf(rels);
      plans = List.copyOf(plans);
    }
  }

  public EnumeratedPlans {
    Objects.requireNonNull(graph, "graph");
    plans = List.copyOf(plans);
    truncatedPerLevel = List.copyOf(truncatedPerLevel);
    retained = List.copyOf(retained);
  }

  /** These plans with the work counts of the enumeration that produced them. */
  EnumeratedPlans withWork(int candidates, int pruned) {
    return new EnumeratedPlans(graph, plans, truncatedPerLevel, retained, candidates, pruned);
  }

  /** Whether any level rejected a candidate. */
  public boolean truncated() {
    for (int count : truncatedPerLevel) {
      if (count > 0) {
        return true;
      }
    }
    return false;
  }
}
