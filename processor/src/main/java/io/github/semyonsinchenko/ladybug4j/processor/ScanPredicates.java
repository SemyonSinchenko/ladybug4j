package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The scan predicates of one node or relationship scan (change 126): error-free conjuncts of the
 * filters directly above the scan, in evaluation order. Predicates over fixed-width slots only run
 * first. Within that class they run in ascending estimated pass fraction (change 135.8), with the
 * members of one range group adjacent at the group's position; ties, and candidates without an
 * estimate, keep application order. Every order gives the same rows and errors, since the conjuncts
 * are error-free. A predicate that reads a slot of a nested or ID layout is not taken, as the
 * storage scan decodes read slots twice when some rows fail.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); {@link #newFilter} creates the
 * worker-local filter.
 */
final class ScanPredicates {

  /**
   * One candidate: the conjunct over the scan's chunk, the output slots it reads, its estimated
   * pass fraction (NaN without one) and its range group (-1 for none).
   */
  record Candidate(
      ExpressionDescription expression, List<Integer> slots, double passFraction, int rangeGroup) {

    Candidate {
      slots = List.copyOf(slots);
    }

    /** A candidate without an estimate, which keeps application order. */
    Candidate(ExpressionDescription expression, List<Integer> slots) {
      this(expression, slots, Double.NaN, -1);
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
    Map<Candidate, Integer> application = new IdentityHashMap<>();
    Map<Integer, Integer> groupPosition = new HashMap<>();
    for (Candidate candidate : candidates) {
      application.put(candidate, application.size());
      if (candidate.rangeGroup() >= 0) {
        groupPosition.putIfAbsent(candidate.rangeGroup(), application.get(candidate));
      }
      boolean scalar = true;
      for (int slot : candidate.slots()) {
        scalar &= layouts.get(slot) != null && scalar(layouts.get(slot));
      }
      if (scalar) {
        taken.add(candidate);
      }
    }
    taken.sort(
        Comparator.<Candidate, Boolean>comparing(candidate -> !fixedWidth(candidate, layouts))
            .thenComparingDouble(
                candidate ->
                    Double.isNaN(candidate.passFraction()) ? 1.0 : candidate.passFraction())
            .thenComparingInt(
                candidate ->
                    candidate.rangeGroup() >= 0
                        ? groupPosition.get(candidate.rangeGroup())
                        : application.get(candidate))
            .thenComparingInt(application::get));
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
