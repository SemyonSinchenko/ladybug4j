package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The scan predicates of one node or relationship scan (change 126): error-free conjuncts of the
 * filters directly above the scan, in evaluation order. Predicates over fixed-width slots only run
 * first; the sort is stable, so ties keep application order. A predicate that reads a slot of a
 * nested or ID layout is not taken, as the storage scan decodes read slots twice when some rows
 * fail.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); {@link #newFilter} creates the
 * worker-local filter.
 */
final class ScanPredicates {

  /** One candidate: the conjunct over the scan's chunk and the output slots it reads. */
  record Candidate(ExpressionDescription expression, List<Integer> slots) {

    Candidate {
      slots = List.copyOf(slots);
    }
  }

  static final ScanPredicates NONE = new ScanPredicates(List.of(), new boolean[0]);

  private final List<Candidate> ordered;
  private final boolean[] readSlots;

  private ScanPredicates(List<Candidate> ordered, boolean[] readSlots) {
    this.ordered = List.copyOf(ordered);
    this.readSlots = readSlots;
  }

  /** The candidates the scan with output {@code layouts} takes, ordered for evaluation. */
  static ScanPredicates of(List<Candidate> candidates, List<VectorLayout> layouts) {
    if (candidates.isEmpty()) {
      return NONE;
    }
    List<Candidate> taken = new ArrayList<>();
    for (Candidate candidate : candidates) {
      boolean scalar = true;
      for (int slot : candidate.slots()) {
        scalar &= layouts.get(slot) != null && scalar(layouts.get(slot));
      }
      if (scalar) {
        taken.add(candidate);
      }
    }
    taken.sort(Comparator.comparing(candidate -> !fixedWidth(candidate, layouts)));
    boolean[] reads = new boolean[layouts.size()];
    for (Candidate candidate : taken) {
      for (int slot : candidate.slots()) {
        reads[slot] = true;
      }
    }
    return taken.isEmpty() ? NONE : new ScanPredicates(taken, reads);
  }

  boolean isEmpty() {
    return ordered.isEmpty();
  }

  /** The predicates in evaluation order, for tests. */
  List<Candidate> ordered() {
    return ordered;
  }

  /**
   * The EXPLAIN suffix: empty without predicates; {@code label} names them ({@code scanPredicates}
   * on node scans, whose filters still apply them, {@code predicates} on extends, which own them).
   */
  String describe(String label) {
    if (ordered.isEmpty()) {
      return "";
    }
    List<String> rendered = new ArrayList<>(ordered.size());
    for (Candidate candidate : ordered) {
      rendered.add(candidate.expression().source().renderedText());
    }
    return " " + label + "=" + rendered;
  }

  /**
   * The worker's filter, or {@code null} without predicates; {@link ScanPredicateFilter#open} binds
   * its evaluators once the worker's scan chunk carries its vectors. An {@code owned} filter
   * applies its predicates to every batch: no filter above applies them again.
   */
  ScanPredicateFilter newFilter(boolean owned) {
    if (ordered.isEmpty()) {
      return null;
    }
    List<ExpressionDescription> expressions = new ArrayList<>(ordered.size());
    boolean[][] stageSlots = new boolean[ordered.size()][readSlots.length];
    for (int stage = 0; stage < ordered.size(); stage++) {
      expressions.add(ordered.get(stage).expression());
      for (int slot : ordered.get(stage).slots()) {
        stageSlots[stage][slot] = true;
      }
    }
    return new ScanPredicateFilter(readSlots, stageSlots, expressions, owned);
  }

  private static boolean fixedWidth(Candidate candidate, List<VectorLayout> layouts) {
    for (int slot : candidate.slots()) {
      if (layouts.get(slot).form() == VectorLayout.Form.UTF8) {
        return false;
      }
    }
    return true;
  }

  private static boolean scalar(VectorLayout layout) {
    return switch (layout.form()) {
      case BOOLEAN, FIXED_WIDTH, UTF8 -> true;
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED -> false;
    };
  }
}
