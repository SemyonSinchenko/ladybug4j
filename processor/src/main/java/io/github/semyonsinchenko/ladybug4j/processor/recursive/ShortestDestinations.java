package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import io.github.semyonsinchenko.ladybug4j.graph.FrontierRuntime;
import io.github.semyonsinchenko.ladybug4j.processor.join.MaskBindings;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;

/**
 * The few destinations an unweighted shortest-path search may report, taken from its output-node
 * masks, so a first-visit run can end after the level that reaches the last of them.
 *
 * <p>Under first-visit activation a node is reached once, at its fewest hops, and the level that
 * reaches it records every parent edge it will ever get; later levels never reach it again. Once
 * every destination is reached, no later level can add a path to the result of a single or an
 * every-tied shortest search, under any lower bound or path consumer. Destinations the search never
 * reaches keep the run going to its last level, as before.
 *
 * <p>Built once per execution, it holds at most {@link #MAX_DESTINATIONS} entries; each run
 * reorders the pending prefix in place and allocates nothing.
 */
final class ShortestDestinations {

  /**
   * The most masked destinations checked per level. Each level reads one visited stamp per pending
   * destination, which is negligible against a level's list reads at this size; a larger output
   * mask runs every level as before.
   */
  static final int MAX_DESTINATIONS = 1024;

  private final int[] tableIndexes;
  private final long[] offsets;
  private int pending;

  private ShortestDestinations(int[] tableIndexes, long[] offsets) {
    this.tableIndexes = tableIndexes;
    this.offsets = offsets;
  }

  /**
   * The masked destinations of {@code outputTables}, or null when a destination table has no mask
   * (every node of it is a destination) or the masks hold more than {@link #MAX_DESTINATIONS}.
   */
  static ShortestDestinations of(MaskBindings outputMasks, boolean[] outputTables) {
    if (outputMasks == null) return null;
    long total = 0;
    for (int t = 0; t < outputTables.length; t++) {
      if (!outputTables[t]) continue;
      SemiMask mask = t < outputMasks.maskCount() ? outputMasks.mask(t) : null;
      if (mask == null) return null;
      total += mask.getNumMaskedNodes();
      if (total > MAX_DESTINATIONS) return null;
    }
    int[] tables = new int[(int) total];
    long[] offsets = new long[(int) total];
    int count = 0;
    for (int t = 0; t < outputTables.length; t++) {
      if (!outputTables[t]) continue;
      SemiMask mask = outputMasks.mask(t);
      long end = mask.getMaxOffset() + 1;
      for (long at = mask.nextMasked(0, end); at >= 0; at = mask.nextMasked(at + 1, end)) {
        tables[count] = t;
        offsets[count++] = at;
      }
    }
    return new ShortestDestinations(tables, offsets);
  }

  /** Starts a run: every destination is pending again. */
  void begin() {
    pending = offsets.length;
  }

  /**
   * Drops the pending destinations the run has reached so far and returns whether none remains;
   * called from a level sink, after the level is complete.
   */
  boolean allReached(FrontierRuntime runtime) {
    int i = 0;
    while (i < pending) {
      if (runtime.reached(tableIndexes[i], offsets[i])) {
        pending--;
        int table = tableIndexes[i];
        long offset = offsets[i];
        tableIndexes[i] = tableIndexes[pending];
        offsets[i] = offsets[pending];
        tableIndexes[pending] = table;
        offsets[pending] = offset;
      } else {
        i++;
      }
    }
    return pending == 0;
  }

  int size() {
    return offsets.length;
  }

  /** The graph node-table index of destination {@code i}, in mask order until a run reorders. */
  int table(int i) {
    return tableIndexes[i];
  }

  /** The node offset of destination {@code i}, in mask order until a run reorders. */
  long offset(int i) {
    return offsets[i];
  }
}
