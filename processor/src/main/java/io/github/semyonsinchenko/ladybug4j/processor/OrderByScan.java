package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.List;

/**
 * The order-by result source: native {@code OrderByScan} or {@code TopKScan} with native {@code
 * OrderByMerge} folded in ({@code src/processor/operator/order_by}; change 45 design D4, D6). It
 * merges the sorted runs its {@link OrderBySink} published with a loser tree over primitive cursor
 * arrays, ties going to the lower worker index, releases each run through the sink's shared state,
 * which owns them, once its cursor is exhausted, and applies the window: a skip and a limit counted
 * in result rows, after factorization and multiplicity are expanded.
 *
 * <ul>
 *   <li>Without unflat payload groups, rows are written densely into batches of up to the chunk
 *       capacity; a row of weight {@code w} is written {@code w} times, the result-boundary copy
 *       native makes too.
 *   <li>With them, each row is its own batch: the flat group holds the row, each unflat group its
 *       range, and the result-set multiplicity is the row's weight. A row the window cuts is
 *       emitted as the batches that cover exactly its tuples inside the window: in odometer order,
 *       full copies as multiplicity where they fit, otherwise one batch per run of the innermost
 *       group's tuples with every outer group at a single tuple.
 * </ul>
 *
 * Native's scan is not parallel, and neither is this one ({@link #maxParallelism} 1), so the parent
 * pipeline keeps the order with one worker.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the merge state is worker-local.
 */
final class OrderByScan implements PhysicalOperator {

  private final int id;
  private final PhysicalOperatorType type;
  private final OrderBySink child;
  private final int flatChunk;
  private final int[] listChunks;
  private final long skip;
  private final long limit;
  private final int[] outputScope;
  private final int hash;

  /**
   * @param type {@code TOP_K_SCAN} or {@code ORDER_BY_SCAN}
   * @param flatChunk the output chunk of the flat-part payloads, in store column order
   * @param listChunks each unflat payload group's output chunk, in store column order
   * @param skip result rows to pass over
   * @param limit result rows to emit at most, {@link Long#MAX_VALUE} for no limit
   */
  OrderByScan(
      int id,
      PhysicalOperatorType type,
      OrderBySink child,
      int flatChunk,
      int[] listChunks,
      long skip,
      long limit,
      int[] outputScope) {
    if (type != PhysicalOperatorType.TOP_K_SCAN && type != PhysicalOperatorType.ORDER_BY_SCAN) {
      throw new IllegalArgumentException(
          "an order-by scan is ORDER_BY_SCAN or TOP_K_SCAN: " + type);
    }
    if (skip < 0 || limit < 0) {
      throw new IllegalArgumentException("window skip " + skip + " limit " + limit);
    }
    if (listChunks.length != child.columns().lists().size()) {
      throw new IllegalArgumentException("one output chunk per unflat payload group");
    }
    this.id = id;
    this.type = type;
    this.child = child;
    this.flatChunk = flatChunk;
    this.listChunks = listChunks.clone();
    this.skip = skip;
    this.limit = limit;
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + type.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public int[] sharedStateReads() {
    return new int[] {child.id()};
  }

  @Override
  public PhysicalOperatorType type() {
    return type;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public boolean isSource() {
    return true;
  }

  @Override
  public int maxParallelism(ExecutionOptions options) {
    return 1;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    OrderBySink.Columns columns = child.columns();
    DataChunk flat = worker.chunk(flatChunk);
    ValueVector[] flatVectors =
        VectorLayouts.install(flat, columns.payloadLayouts(), worker.governor(), worker.scope());
    DataChunk[] lists = new DataChunk[listChunks.length];
    ValueVector[][] listVectors = new ValueVector[listChunks.length][];
    for (int g = 0; g < lists.length; g++) {
      lists[g] = worker.chunk(listChunks[g]);
      listVectors[g] =
          VectorLayouts.install(
              lists[g], columns.listLayouts().get(g), worker.governor(), worker.scope());
    }
    OrderBySink.Runs runs = (OrderBySink.Runs) worker.execution().sharedState(child.id());
    return new LocalState(worker, runs, flat, flatVectors, lists, listVectors);
  }

  @Override
  public String describe() {
    String description = "scan of #" + child.id() + " Order By: " + child.keyText();
    if (skip == 0 && limit == Long.MAX_VALUE) {
      return description;
    }
    return description
        + ", Skip: "
        + skip
        + ", Limit: "
        + (limit == Long.MAX_VALUE ? "none" : Long.toString(limit));
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class LocalState extends StreamingState {

    private final OrderBySink.Runs shared;
    private final OrderKeys keys;
    private final DataChunk flat;
    private final ValueVector[] flatVectors;
    private final DataChunk[] lists;
    private final ValueVector[][] listVectors;
    private final DataChunk[] chunks;
    private final int capacity;
    private final long[] gatherRows;
    private final int[] gatherRuns;
    private final long[] oneRow = new long[1];
    private final int[] counts;
    private final long[] starts;
    private final long[] fixedDigits;

    private SortRun[] runs;
    private int[] workerIndexes;
    private long[] cursors;
    private long[] ends;
    private boolean[] exhausted;
    private int[] losers;
    private int[] pendingClose;
    private int pendingCount;

    private long skipRemaining = skip;
    private long limitRemaining = limit;
    private int currentRun = -1;
    private long currentRow;
    private long repeat;
    private long tupleCursor;
    private long tupleEnd;
    private long tuplesPerCopy;
    private boolean finished;

    LocalState(
        WorkerContext worker,
        OrderBySink.Runs shared,
        DataChunk flat,
        ValueVector[] flatVectors,
        DataChunk[] lists,
        ValueVector[][] listVectors) {
      super(id, worker);
      this.shared = shared;
      this.keys = child.keys();
      this.flat = flat;
      this.flatVectors = flatVectors;
      this.lists = lists;
      this.listVectors = listVectors;
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      this.capacity = flat.capacity();
      this.gatherRows = new long[capacity];
      this.gatherRuns = new int[capacity];
      this.counts = new int[lists.length];
      this.starts = new long[lists.length];
      this.fixedDigits = new long[lists.length];
    }

    @Override
    boolean next() {
      if (finished) {
        return false;
      }
      if (runs == null) {
        if (completedEarly()) {
          return false;
        }
        open();
      }
      closePending();
      boolean produced = lists.length == 0 ? nextFlat() : nextFactorized();
      if (!produced) {
        finish();
      }
      return produced;
    }

    private void open() {
      workerIndexes = shared.nonEmpty();
      int count = workerIndexes.length;
      runs = new SortRun[count];
      for (int r = 0; r < count; r++) {
        runs[r] = shared.run(workerIndexes[r]);
      }
      cursors = new long[count];
      ends = new long[count];
      exhausted = new boolean[count];
      pendingClose = new int[count];
      long total = 0;
      for (int r = 0; r < count; r++) {
        ends[r] = runs[r].rows();
        total += ends[r];
      }
      worker.morsels().morselClaimed(operatorId, 0, total, null);
      profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
      buildTree();
    }

    private void finish() {
      finished = true;
      pendingCount = 0;
      for (int r = 0; r < runs.length; r++) {
        shared.release(workerIndexes[r]);
      }
      worker.morsels().sourceExhausted();
    }

    // -------------------------------------------------------------------------------------------
    // The loser tree: leaves are runs; node n in [1, k) holds the loser of its subtree's match,
    // losers[0] the overall winner. An exhausted run loses to every other.

    private void buildTree() {
      int k = runs.length;
      losers = new int[Math.max(1, k)];
      if (k == 0) {
        losers[0] = -1;
        return;
      }
      int[] winners = new int[2 * k];
      for (int r = 0; r < k; r++) {
        winners[k + r] = r;
      }
      for (int n = k - 1; n >= 1; n--) {
        int a = winners[2 * n];
        int b = winners[2 * n + 1];
        if (precedes(b, a)) {
          winners[n] = b;
          losers[n] = a;
        } else {
          winners[n] = a;
          losers[n] = b;
        }
      }
      losers[0] = k == 1 ? 0 : winners[1];
    }

    /** Whether run {@code a}'s head orders before run {@code b}'s; ties go to the lower run. */
    private boolean precedes(int a, int b) {
      if (exhausted[a]) {
        return false;
      }
      if (exhausted[b]) {
        return true;
      }
      SortRun left = runs[a];
      SortRun right = runs[b];
      int order =
          keys.compare(
              left.records(),
              cursors[a],
              left.payloads,
              right.records(),
              cursors[b],
              right.payloads);
      return order < 0 || (order == 0 && a < b);
    }

    private void replay(int run) {
      int k = runs.length;
      int winner = run;
      for (int n = (run + k) >> 1; n >= 1; n >>= 1) {
        if (precedes(losers[n], winner)) {
          int swap = losers[n];
          losers[n] = winner;
          winner = swap;
        }
      }
      losers[0] = winner;
    }

    /** Takes the next row of the merge into {@link #currentRun} and {@link #currentRow}. */
    private boolean advance() {
      if (runs.length == 0) {
        return false;
      }
      int winner = losers[0];
      if (exhausted[winner]) {
        return false;
      }
      SortRun run = runs[winner];
      currentRun = winner;
      currentRow = keys.rowNumber(run.records(), cursors[winner]);
      cursors[winner]++;
      if (cursors[winner] == ends[winner]) {
        exhausted[winner] = true;
        pendingClose[pendingCount++] = winner;
      }
      replay(winner);
      return true;
    }

    /**
     * Closes the runs exhausted before the current batch, except the run of a row still being
     * emitted.
     */
    private void closePending() {
      int kept = 0;
      for (int i = 0; i < pendingCount; i++) {
        int r = pendingClose[i];
        if (r == currentRun && (repeat > 0 || tupleCursor < tupleEnd)) {
          pendingClose[kept++] = r;
          continue;
        }
        shared.release(workerIndexes[r]);
      }
      pendingCount = kept;
    }

    // -------------------------------------------------------------------------------------------
    // Without unflat groups: dense batches.

    private boolean nextFlat() {
      int n = 0;
      while (n < capacity && limitRemaining > 0) {
        if (repeat == 0) {
          if (!advance()) {
            break;
          }
          long weight = runs[currentRun].weight(currentRow);
          if (skipRemaining >= weight) {
            skipRemaining -= weight;
            continue;
          }
          repeat = weight - skipRemaining;
          skipRemaining = 0;
        }
        int take = (int) Math.min(Math.min(repeat, capacity - n), limitRemaining);
        for (int i = 0; i < take; i++) {
          gatherRuns[n] = currentRun;
          gatherRows[n++] = currentRow;
        }
        repeat -= take;
        limitRemaining -= take;
      }
      if (n == 0) {
        return false;
      }
      flat.reset(n);
      long copied = 0;
      for (int from = 0; from < n; ) {
        int run = gatherRuns[from];
        int to = from + 1;
        while (to < n && gatherRuns[to] == run) {
          to++;
        }
        copied += runs[run].payloads.copyRows(gatherRows, from, to - from, flatVectors, from);
        from = to;
      }
      worker.resultSet().setMultiplicity(1);
      record(n, copied);
      return true;
    }

    // -------------------------------------------------------------------------------------------
    // With unflat groups: one row, or one piece of a cut row, per batch.

    private boolean nextFactorized() {
      while (tupleCursor >= tupleEnd) {
        if (limitRemaining == 0 || !advance()) {
          return false;
        }
        SortRun run = runs[currentRun];
        long perCopy = 1;
        for (int g = 0; g < lists.length; g++) {
          counts[g] = run.listCount(g, currentRow);
          starts[g] = run.listStart(g, currentRow);
          perCopy = saturatingMultiply(perCopy, counts[g]);
        }
        long weight = run.weight(currentRow);
        long total = saturatingMultiply(perCopy, weight);
        if (skipRemaining >= total) {
          skipRemaining -= total;
          continue;
        }
        tuplesPerCopy = perCopy;
        tupleCursor = skipRemaining;
        skipRemaining = 0;
        tupleEnd = total - tupleCursor > limitRemaining ? tupleCursor + limitRemaining : total;
        limitRemaining -= tupleEnd - tupleCursor;
        if (tupleCursor == 0 && tupleEnd == total) {
          emit(weight, -1, 0);
          tupleCursor = tupleEnd;
          return true;
        }
      }
      emitPiece();
      return true;
    }

    /** Emits the next batch of the cut row's tuples {@code [tupleCursor, tupleEnd)}. */
    private void emitPiece() {
      long inner = tupleCursor % tuplesPerCopy;
      if (inner == 0 && tupleEnd - tupleCursor >= tuplesPerCopy) {
        long copies = (tupleEnd - tupleCursor) / tuplesPerCopy;
        emit(copies, -1, 0);
        tupleCursor += copies * tuplesPerCopy;
        return;
      }
      // Odometer digits of `inner`, the innermost group last; outer groups are fixed at their
      // digit.
      int innermost = lists.length - 1;
      long rest = inner;
      long innerDigit = rest % counts[innermost];
      rest /= counts[innermost];
      int take = (int) Math.min(counts[innermost] - innerDigit, tupleEnd - tupleCursor);
      for (int g = innermost - 1; g >= 0; g--) {
        fixedDigits[g] = rest % counts[g];
        rest /= counts[g];
      }
      emit(1, innerDigit, take);
      tupleCursor += take;
    }

    /**
     * Writes the current row with result-set multiplicity {@code multiplicity}: every list group
     * whole when {@code innerDigit} is -1, else the outer groups at their {@link #fixedDigits} and
     * the innermost group's {@code take} tuples from {@code innerDigit}.
     */
    private void emit(long multiplicity, long innerDigit, int take) {
      SortRun run = runs[currentRun];
      for (ValueVector vector : flatVectors) {
        vector.resetForReuse();
        vector.setBaseAndCount(0, 1);
      }
      oneRow[0] = currentRow;
      long copied = run.payloads.copyRows(oneRow, 0, 1, flatVectors, 0);
      int innermost = lists.length - 1;
      for (int g = 0; g < lists.length; g++) {
        long start = starts[g];
        int count = counts[g];
        if (innerDigit >= 0) {
          if (g == innermost) {
            start += innerDigit;
            count = take;
          } else {
            start += fixedDigits[g];
            count = 1;
          }
        }
        lists[g].reset(count);
        copied += run.lists[g].copyRows(start, count, listVectors[g]);
      }
      worker.resultSet().setMultiplicity(multiplicity);
      record(1, copied);
    }

    private void record(int selected, long copied) {
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, selected);
      profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }

    private static long saturatingMultiply(long a, long b) {
      long product = a * b;
      return Math.multiplyHigh(a, b) != 0 || product < 0 ? Long.MAX_VALUE : product;
    }

    @Override
    public void close() {
      // The sink's shared state owns the runs and closes any not yet released.
    }
  }
}
