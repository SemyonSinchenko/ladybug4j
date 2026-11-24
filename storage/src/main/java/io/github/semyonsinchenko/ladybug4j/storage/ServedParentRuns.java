package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * The rows {@code [0, count)} of one scan predicate stage grouped by the served parent they belong
 * to (change 145.1): run {@code i} covers rows {@code [start(i), end(i))}, all children of the
 * parent at bound-domain position {@link #position(int)}. Runs ascend, are not empty, and cover
 * every row. A stage that reads values of the extend's bound side evaluates one run at a time with
 * its parent's values.
 *
 * <p>Lifetime: worker-local scratch of one relationship scan, refilled per stage; it grows only
 * with the batch capacity.
 */
public final class ServedParentRuns {

  private int[] ends = new int[0];
  private int[] positions = new int[0];
  private int count;

  /** The number of runs. */
  public int count() {
    return count;
  }

  /** The first row of run {@code run}. */
  public int start(int run) {
    return run == 0 ? 0 : ends[run - 1];
  }

  /** The row after the last row of run {@code run}. */
  public int end(int run) {
    return ends[run];
  }

  /** The bound-domain position of run {@code run}'s parent. */
  public int position(int run) {
    return positions[run];
  }

  /**
   * Fills the runs of {@code rows} stage rows whose batch rows are {@code origins[0, rows)}
   * (ascending), or rows {@code [0, rows)} themselves when {@code origins} is null, against the
   * batch's {@code served} parents: parent {@code p} at position {@code parents[p]} owns batch rows
   * {@code [prefixOffsets[p], prefixOffsets[p + 1])}.
   */
  void fill(int rows, int[] origins, int served, int[] parents, long[] prefixOffsets) {
    if (ends.length < rows) {
      ends = new int[rows];
      positions = new int[rows];
    }
    int runs = 0;
    int parent = 0;
    int last = -1;
    for (int row = 0; row < rows; row++) {
      long origin = origins == null ? row : origins[row];
      while (origin >= prefixOffsets[parent + 1]) {
        if (++parent >= served) {
          throw new IllegalStateException("stage row " + row + " belongs to no served parent");
        }
      }
      if (parent != last) {
        positions[runs] = parents[parent];
        runs++;
        last = parent;
      }
      ends[runs - 1] = row + 1;
    }
    count = runs;
  }
}
