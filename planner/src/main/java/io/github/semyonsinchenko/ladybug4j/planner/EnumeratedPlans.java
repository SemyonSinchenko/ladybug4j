package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.QueryGraph;
import java.util.List;
import java.util.Objects;

/**
 * The legal complete plans of one query graph in canonical enumeration order, plus how many
 * candidates each level rejected at the native limits ({@code truncatedPerLevel.get(l)} for level
 * {@code l}, index 0 unused). Truncation is reported, never silent.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record EnumeratedPlans(
    QueryGraph graph, List<LogicalOperator> plans, List<Integer> truncatedPerLevel) {

  public EnumeratedPlans {
    Objects.requireNonNull(graph, "graph");
    plans = List.copyOf(plans);
    truncatedPerLevel = List.copyOf(truncatedPerLevel);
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
