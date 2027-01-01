package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The scan predicates of one node or relationship scan: conjuncts of the filters directly above the
 * scan, in planned order, which is the order a scan starts in and {@code EXPLAIN} lists; at run
 * time the scan follows the statement's measured order of them ({@link ScanPredicateOrder}). In
 * planned order, predicates over fixed-width slots only run first. Within that class they run in
 * ascending estimated pass fraction, with the members of one range group adjacent at the group's
 * position; ties, and candidates without an estimate, keep application order. A conjunct that may
 * raise is taken only when every candidate before it in application order is taken, and runs after
 * all of them (requirement "Scan predicates keep conjuncts that may raise behind their guards"), so
 * every order gives the rows and errors of the filters alone. A predicate that reads a slot of a
 * nested or ID layout is not taken, as the storage scan decodes read slots twice when some rows
 * fail.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); {@link #newFilter} creates the
 * worker-local filter.
 */
public final class ScanPredicates {

  /**
   * One candidate: the conjunct over the scan's chunk, the output slots it reads, its estimated
   * pass fraction (NaN without one), its range group (-1 for none), the positions of the bound-side
   * values it reads outside the scan's chunk (an extend's: flat groups of its input, one value per
   * served parent), and whether the statistics gave the estimate rather than a default selectivity.
   */
  public record Candidate(
      ExpressionDescription expression,
      List<Integer> slots,
      double passFraction,
      int rangeGroup,
      List<DataPos> boundInputs,
      boolean estimateFromStatistics) {

    public Candidate {
      slots = List.copyOf(slots);
      boundInputs = List.copyOf(boundInputs);
    }

    /** A candidate that reads only the scan's own slots. */
    public Candidate(
        ExpressionDescription expression,
        List<Integer> slots,
        double passFraction,
        int rangeGroup) {
      this(expression, slots, passFraction, rangeGroup, List.of(), false);
    }

    /** A candidate without an estimate, which keeps application order. */
    public Candidate(ExpressionDescription expression, List<Integer> slots) {
      this(expression, slots, Double.NaN, -1, List.of(), false);
    }
  }

  static final ScanPredicates NONE = new ScanPredicates(List.of(), new boolean[0], new int[0]);

  private final List<Candidate> ordered;
  private final boolean[] readSlots;
  // Per predicate in planned order, its rank in application order (0 is applied first).
  private final int[] application;

  private ScanPredicates(List<Candidate> ordered, boolean[] readSlots, int[] application) {
    this.ordered = List.copyOf(ordered);
    this.readSlots = readSlots;
    this.application = application;
  }

  /** The candidates the scan with output {@code layouts} takes, ordered for evaluation. */
  static ScanPredicates of(List<Candidate> candidates, List<VectorLayout> layouts) {
    if (candidates.isEmpty()) {
      return NONE;
    }
    List<Candidate> taken = new ArrayList<>();
    Map<Candidate, Integer> application = new IdentityHashMap<>();
    Map<Integer, Integer> groupPosition = new HashMap<>();
    boolean allTaken = true;
    for (Candidate candidate : candidates) {
      application.put(candidate, application.size());
      if (candidate.rangeGroup() >= 0) {
        groupPosition.putIfAbsent(candidate.rangeGroup(), application.get(candidate));
      }
      // A null test reads only validity, which every layout has.
      boolean scalar = true;
      boolean nullTest = ScanPredicateFilter.isNullTest(candidate.expression());
      for (int slot : candidate.slots()) {
        scalar &= layouts.get(slot) != null && (nullTest || scalar(layouts.get(slot)));
      }
      boolean guarded = allTaken || !ExpressionDescription.mayRaise(candidate.expression());
      if (scalar && guarded) {
        taken.add(candidate);
      } else {
        allTaken = false;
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
    taken = behindGuards(taken, application);
    boolean[] reads = new boolean[layouts.size()];
    for (Candidate candidate : taken) {
      for (int slot : candidate.slots()) {
        reads[slot] = true;
      }
    }
    if (taken.isEmpty()) {
      return NONE;
    }
    int[] ranks = new int[taken.size()];
    for (int stage = 0; stage < ranks.length; stage++) {
      ranks[stage] = application.get(taken.get(stage));
    }
    return new ScanPredicates(taken, reads, ranks);
  }

  /**
   * {@code preferred} with every conjunct that may raise moved behind the candidates before it in
   * application order: the next predicate is always the first preferred one that is error-free or
   * whose application-order predecessors all run already.
   */
  private static List<Candidate> behindGuards(
      List<Candidate> preferred, Map<Candidate, Integer> application) {
    List<Candidate> pending = new ArrayList<>(preferred);
    List<Candidate> ordered = new ArrayList<>(preferred.size());
    while (!pending.isEmpty()) {
      int next = 0;
      while (!mayRunNext(pending.get(next), pending, application)) {
        next++;
      }
      ordered.add(pending.remove(next));
    }
    return ordered;
  }

  private static boolean mayRunNext(
      Candidate candidate, List<Candidate> pending, Map<Candidate, Integer> application) {
    if (!ExpressionDescription.mayRaise(candidate.expression())) {
      return true;
    }
    for (Candidate other : pending) {
      if (application.get(other) < application.get(candidate)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The product of the predicates' estimated pass fractions when the statistics gave every one of
   * them, or NaN when one is a default selectivity or missing.
   */
  double statisticsPassFraction() {
    double fraction = 1.0;
    for (Candidate candidate : ordered) {
      fraction *= candidate.estimateFromStatistics() ? candidate.passFraction() : Double.NaN;
    }
    return fraction;
  }

  public boolean isEmpty() {
    return ordered.isEmpty();
  }

  /**
   * A new measured order of these predicates in planned order; a predicate that may raise stays
   * behind the predicates applied before it.
   */
  ScanPredicateOrder newOrder() {
    boolean[] mayRaise = new boolean[ordered.size()];
    for (int stage = 0; stage < mayRaise.length; stage++) {
      mayRaise[stage] = ExpressionDescription.mayRaise(ordered.get(stage).expression());
    }
    boolean[][] stageSlots = new boolean[ordered.size()][readSlots.length];
    for (int stage = 0; stage < mayRaise.length; stage++) {
      for (int slot : ordered.get(stage).slots()) {
        stageSlots[stage][slot] = true;
      }
    }
    return new ScanPredicateOrder(application, mayRaise, stageSlots);
  }

  /** Whether the predicates read every slot from {@code first} on of a scan with {@code slots}. */
  boolean readsEverySlotFrom(int first, int slots) {
    for (int slot = first; slot < slots; slot++) {
      if (slot >= readSlots.length || !readSlots[slot]) {
        return false;
      }
    }
    return true;
  }

  /** The predicates in evaluation order, for tests. */
  public List<Candidate> ordered() {
    return ordered;
  }

  /**
   * The EXPLAIN suffix: empty without predicates; {@code label} names them ({@code scanPredicates}
   * on node scans whose filters still apply them, {@code predicates} on scans that own them).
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
   * applies its predicates to every batch: no filter above applies them again. {@code parentChunk}
   * is the chunk an extend flattens in place, one served parent at a time, or -1: a stage that
   * reads it evaluates per served parent.
   */
  ScanPredicateFilter newFilter(boolean owned, int parentChunk) {
    return newFilter(owned, parentChunk, Set.of());
  }

  /**
   * {@link #newFilter(boolean, int)} whose owned filter does not emit {@code predicateOnlySlots}
   * ({@code ScanRowFilter.emits}).
   */
  ScanPredicateFilter newFilter(boolean owned, int parentChunk, Set<Integer> predicateOnlySlots) {
    if (ordered.isEmpty()) {
      return null;
    }
    List<ExpressionDescription> expressions = new ArrayList<>(ordered.size());
    boolean[][] stageSlots = new boolean[ordered.size()][readSlots.length];
    boolean[] readsParents = new boolean[ordered.size()];
    for (int stage = 0; stage < ordered.size(); stage++) {
      Candidate candidate = ordered.get(stage);
      expressions.add(candidate.expression());
      for (int slot : candidate.slots()) {
        stageSlots[stage][slot] = true;
      }
      for (DataPos input : candidate.boundInputs()) {
        readsParents[stage] |= input.chunkPosition() == parentChunk;
      }
    }
    boolean[] unemitted = new boolean[readSlots.length];
    for (int slot : predicateOnlySlots) {
      if (slot < unemitted.length) {
        unemitted[slot] = owned;
      }
    }
    return new ScanPredicateFilter(
        this, readSlots, stageSlots, expressions, owned, readsParents, parentChunk, unemitted);
  }

  /** Whether {@code candidate} reads only fixed-width values or only a validity (a null test). */
  private static boolean fixedWidth(Candidate candidate, List<VectorLayout> layouts) {
    if (ScanPredicateFilter.isNullTest(candidate.expression())) {
      return true;
    }
    for (int slot : candidate.slots()) {
      if (layouts.get(slot).form() == VectorLayout.Form.UTF8) {
        return false;
      }
    }
    return true;
  }

  /** Whether a slot or value of {@code layout} may be read by a scan predicate. */
  public static boolean scalar(VectorLayout layout) {
    return switch (layout.form()) {
      case BOOLEAN, FIXED_WIDTH, UTF8 -> true;
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED -> false;
    };
  }
}
