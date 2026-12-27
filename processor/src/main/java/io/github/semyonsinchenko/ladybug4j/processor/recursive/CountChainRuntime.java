package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The path-count arithmetic both count-chain operators share.
 *
 * <p>{@link #suffixCounts} propagates backward over a chain of hops: {@code B_N[w] = 1} over the
 * last hop's to-table, and {@code B_k[v]} is the sum of {@code B_{k+1}[w]} over the visible rows
 * {@code (v, w)} of hop {@code k}, read keyed by the from-node {@code v} as native reads it. Each
 * hop is one {@link LevelRunner} level whose morsels are the execution's vector capacity of
 * from-table offsets taken from a per-hop cursor, so a worker writes only the offsets of its own
 * morsels: no per-edge atomic and no private vector per worker. A one-morsel level runs inline on
 * the coordinator; larger levels are dispatched, and the run join orders the hops. Stop checks run
 * before each level, once per morsel, and once per neighbour batch.
 *
 * <p>Counts are non-negative, so a sum that overflows wraps negative: every add ORs its result into
 * a worker-local sign word, checked after each batch. Neighbour offsets are checked against the
 * target table before they index a vector, since native bytes are hostile input.
 *
 * <p>Lifetime: one execution of one operator ({@code EXECUTION_GLOBAL}); count vectors are leased
 * from the execution's governor and released by the caller, or here as soon as the next hop has
 * consumed them. Scans and batch chunks belong to the level slots and close with the runner.
 */
public final class CountChainRuntime {

  // The offsets of one morsel and the rows of every batch: the execution's vector capacity.
  private final int capacity;

  /** One physical hop: native {@code CountExtendChain::Hop} with one relationship table. */
  public record Hop(
      RelTableSource table, RelDirection direction, NodeTableSource from, NodeTableSource to) {}

  private final LevelRunner runner;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final ReadSnapshot snapshot;

  /** Per slot: the scans this runtime opened, keyed by hop identity through {@link #slotScan}. */
  private final SlotScans[] slots;

  public CountChainRuntime(LevelRunner runner) {
    this.runner = runner;
    WorkerContext coordinator = runner.worker(0);
    this.governor = coordinator.governor();
    this.scope = runner.execution().queryScope();
    this.snapshot = coordinator.snapshot();
    this.slots = new SlotScans[runner.slots()];
    this.capacity = runner.execution().vectorCapacity();
  }

  /** The from-table offsets of one morsel. */
  int morselRows() {
    return capacity;
  }

  /**
   * {@code B_0}, the number of paths along {@code hops} that start at each offset of the first
   * hop's from-table, leased under the execution; the caller releases it.
   */
  ScratchBuffers.Allocation suffixCounts(List<Hop> hops) {
    return (ScratchBuffers.Allocation) propagate(hops, false);
  }

  /** The number of paths along {@code hops}: the sum of {@code B_0} without materializing it. */
  long pathCount(List<Hop> hops) {
    return (Long) propagate(hops, true);
  }

  /**
   * The number of embeddings of a tree of hops: hop {@code k} goes from node {@code fromNodes[k]}
   * to node {@code k + 1}, node 0 is the root, and {@code fromNodes[k] <= k}. Hops run from the
   * last to the first, so every hop leaving node {@code k + 1} has run when hop {@code k} reads
   * that node's product {@code P_{k+1}}: {@code P_j[v]} is the product over the hops leaving {@code
   * j} of their per-offset sums, all ones for a leaf. A hop into a leaf needs only degrees, which
   * it reads from list lengths without decoding neighbours, multiplied straight into its
   * from-node's product. An {@code optional} hop ends at a leaf and contributes {@code max(degree,
   * 1)}, as an {@code OPTIONAL MATCH} keeps a row without a match. The count is the sum of {@code
   * P_0}.
   */
  long treeCount(List<Hop> hops, int[] fromNodes, boolean[] optional) {
    int nodes = hops.size() + 1;
    boolean[] inner = new boolean[nodes];
    for (int from : fromNodes) {
      inner[from] = true;
    }
    ScratchBuffers.Allocation[] products = new ScratchBuffers.Allocation[nodes];
    try {
      for (int k = hops.size() - 1; k >= 0; k--) {
        Hop hop = hops.get(k);
        int from = fromNodes[k];
        long fromSize = hop.from().cardinality();
        boolean first = products[from] == null;
        if (first) {
          products[from] =
              ScratchBuffers.allocate(Math.multiplyExact(fromSize, 8L), governor, scope);
        }
        MemorySegment product = products[from].segment();
        if (!inner[k + 1]) {
          degreeLevel(hop, product, !first, optional[k], fromSize);
          continue;
        }
        ScratchBuffers.Allocation sums = first ? products[from] : null;
        try {
          if (!first) {
            sums = ScratchBuffers.allocate(Math.multiplyExact(fromSize, 8L), governor, scope);
          }
          level(hop, products[k + 1].segment(), sums, fromSize);
          release(products[k + 1]);
          products[k + 1] = null;
          if (!first) {
            checkStop();
            MemorySegment factors = sums.segment();
            for (long v = 0; v < fromSize; v++) {
              product.setAtIndex(
                  LE_LONG,
                  v,
                  multiply(product.getAtIndex(LE_LONG, v), factors.getAtIndex(LE_LONG, v)));
            }
          }
        } finally {
          if (!first) {
            release(sums);
          }
        }
      }
      checkStop();
      MemorySegment root = products[0].segment();
      long rootSize = hops.getFirst().from().cardinality();
      long total = 0;
      for (long v = 0; v < rootSize; v++) {
        total = add(total, root.getAtIndex(LE_LONG, v));
      }
      return total;
    } finally {
      for (ScratchBuffers.Allocation product : products) {
        release(product);
      }
    }
  }

  /**
   * The number of visible rows of every hop: the visible rows over each hop's from-table offsets,
   * counted by morsels of from-table offsets from list lengths without decoding neighbours (only
   * lengths where nothing is hidden). Each worker sums its own morsels; the coordinator adds the
   * worker sums.
   */
  long degreeSum(List<Hop> hops) {
    long total = 0;
    for (Hop hop : hops) {
      long fromSize = hop.from().cardinality();
      long morsels = (fromSize + capacity - 1) / capacity;
      if (morsels == 0) {
        continue;
      }
      int jobs = (int) Math.min(runner.slots(), morsels);
      AtomicLong cursor = new AtomicLong();
      long[] totals = new long[jobs];
      run(
          morsels,
          jobs,
          slot -> totals[slot] = degreeSumMorsels(slot, hop, cursor, morsels, fromSize));
      checkStop();
      for (long partial : totals) {
        total = add(total, partial);
      }
    }
    return total;
  }

  private long degreeSumMorsels(int slot, Hop hop, AtomicLong cursor, long morsels, long fromSize) {
    SlotScan scan = slotScan(slot, hop);
    long total = 0;
    long morsel;
    while ((morsel = cursor.getAndIncrement()) < morsels) {
      if (runner.control(slot).stopRequested()) {
        return total;
      }
      long start = morsel * capacity;
      long end = Math.min(start + capacity, fromSize);
      total = add(total, scan.scan.count(start, end));
    }
    return total;
  }

  /**
   * A hop into a leaf: {@code product[v]} becomes the visible degree of {@code v}, or is multiplied
   * by it when {@code multiply}, read from list lengths by morsels of from-table offsets.
   */
  private void degreeLevel(
      Hop hop, MemorySegment product, boolean multiply, boolean atLeastOne, long fromSize) {
    long morsels = (fromSize + capacity - 1) / capacity;
    if (morsels == 0) {
      return;
    }
    int jobs = (int) Math.min(runner.slots(), morsels);
    AtomicLong cursor = new AtomicLong();
    run(
        morsels,
        jobs,
        slot -> degreeMorsels(slot, hop, cursor, morsels, fromSize, product, multiply, atLeastOne));
  }

  private void degreeMorsels(
      int slot,
      Hop hop,
      AtomicLong cursor,
      long morsels,
      long fromSize,
      MemorySegment product,
      boolean multiply,
      boolean atLeastOne) {
    SlotScan scan = slotScan(slot, hop);
    // A degree read binds no batch, so the bound offsets buffer holds the morsel's degrees.
    final MemorySegment degrees = scan.boundOffsets;
    long morsel;
    while ((morsel = cursor.getAndIncrement()) < morsels) {
      if (runner.control(slot).stopRequested()) {
        return;
      }
      long start = morsel * capacity;
      int count = (int) Math.min(capacity, fromSize - start);
      scan.scan.degrees(start, count, degrees);
      if (atLeastOne) {
        for (int i = 0; i < count; i++) {
          if (degrees.getAtIndex(LE_LONG, i) == 0) {
            degrees.setAtIndex(LE_LONG, i, 1L);
          }
        }
      }
      if (multiply) {
        for (int i = 0; i < count; i++) {
          long v = start + i;
          product.setAtIndex(
              LE_LONG, v, multiply(product.getAtIndex(LE_LONG, v), degrees.getAtIndex(LE_LONG, i)));
        }
      } else {
        MemorySegment.copy(degrees, 0, product, start * 8, (long) count * 8);
      }
    }
  }

  private Object propagate(List<Hop> hops, boolean sumFirstHop) {
    ScratchBuffers.Allocation next = null;
    try {
      for (int k = hops.size() - 1; k >= 0; k--) {
        Hop hop = hops.get(k);
        boolean sum = sumFirstHop && k == 0;
        long fromSize = hop.from().cardinality();
        ScratchBuffers.Allocation out =
            sum ? null : ScratchBuffers.allocate(Math.multiplyExact(fromSize, 8L), governor, scope);
        try {
          long total = level(hop, next == null ? null : next.segment(), out, fromSize);
          release(next);
          next = out;
          out = null;
          if (sum) {
            return total;
          }
        } finally {
          release(out);
        }
      }
      ScratchBuffers.Allocation result = next;
      next = null;
      return result;
    } finally {
      release(next);
    }
  }

  /**
   * One hop: {@code out[v] = Σ in[w]} over the hop's rows, with {@code in == null} standing for all
   * ones; with {@code out == null}, the total over all rows instead.
   */
  private long level(Hop hop, MemorySegment in, ScratchBuffers.Allocation out, long fromSize) {
    long morsels = (fromSize + capacity - 1) / capacity;
    if (morsels == 0) {
      return 0;
    }
    int jobs = (int) Math.min(runner.slots(), morsels);
    AtomicLong cursor = new AtomicLong();
    long[] totals = new long[jobs];
    MemorySegment target = out == null ? null : out.segment();
    long toSize = hop.to().cardinality();
    run(
        morsels,
        jobs,
        slot ->
            totals[slot] = scanMorsels(slot, hop, cursor, morsels, fromSize, in, target, toSize));
    long total = 0;
    for (long partial : totals) {
      total = add(total, partial);
    }
    return total;
  }

  /**
   * Runs one level: inline on the coordinator as slot 0 when it is one morsel, otherwise as {@code
   * jobs} scheduler jobs the coordinator awaits. The stop check runs before either.
   */
  void run(long morsels, int jobs, io.github.semyonsinchenko.ladybug4j.graph.LevelJob job) {
    checkStop();
    if (morsels <= 1) {
      job.run(0);
      checkStop();
    } else {
      runner.run(jobs, job);
    }
  }

  private long scanMorsels(
      int slot,
      Hop hop,
      AtomicLong cursor,
      long morsels,
      long fromSize,
      MemorySegment in,
      MemorySegment out,
      long toSize) {
    SlotScan scan = slotScan(slot, hop);
    final MemorySegment boundOffsets = scan.boundOffsets;
    long total = 0;
    long sign = 0;
    long morsel;
    while ((morsel = cursor.getAndIncrement()) < morsels) {
      if (runner.control(slot).stopRequested()) {
        return 0;
      }
      long start = morsel * capacity;
      int count = (int) Math.min(capacity, fromSize - start);
      for (int i = 0; i < count; i++) {
        boundOffsets.setAtIndex(LE_LONG, i, start + i);
      }
      scan.bound.selectAll(count);
      scan.bound.vector(0).setBaseAndCount(0, count);
      scan.scan.init(scan.bound.vector(0));
      while (scan.scan.next(scan.neighbours) >= 0) {
        if (runner.control(slot).stopRequested()) {
          return 0;
        }
        PackedChildSlices slices = scan.neighbours.state().packedSlices();
        final MemorySegment targets = scan.neighbours.vector(0).idOffsetData();
        int parents = slices.parentCount();
        for (int p = 0; p < parents; p++) {
          long begin = slices.parentChildStart(p);
          long end = begin + slices.parentChildCount(p);
          long sum;
          if (in == null) {
            sum = end - begin;
          } else {
            sum = 0;
            for (long r = begin; r < end; r++) {
              long w = targets.getAtIndex(LE_LONG, r);
              if (Long.compareUnsigned(w, toSize) >= 0) {
                throw outOfRange(hop, w, toSize);
              }
              sum += in.getAtIndex(LE_LONG, w);
              sign |= sum;
            }
          }
          if (out == null) {
            total += sum;
            sign |= total;
          } else {
            long v = start + slices.parentPosition(p);
            long value = out.getAtIndex(LE_LONG, v) + sum;
            out.setAtIndex(LE_LONG, v, value);
            sign |= value;
          }
        }
        if (sign < 0) {
          throw new AggregateOverflowException(
              "count overflow: the paths of " + hop.table().tableName() + " exceed INT64");
        }
      }
    }
    return total;
  }

  /**
   * The paths along {@code hops} whose node 0 and node {@code span} (two or three) are the same row
   * of one node table: the term a chain count subtracts for an inequality of those two nodes. With
   * {@code W[w]} the paths of the hops after {@code span} from {@code w} (1 without such hops),
   * every middle row {@code (n1, n_{span-1})} (for a span of two, {@code n1} itself) contributes
   * {@code Σ_w m_first(n1, w) * m_last(n_{span-1}, w) * W[w]}, where {@code m} counts visible rows,
   * parallel ones included. The first hop's rows are copied grouped by {@code n1} (a transpose of
   * its copy), the last closing hop's by {@code n2} for a span of three; the middle hop is scanned
   * by morsels of {@code n1} offsets, each job marking {@code n1}'s rows in its own stamp array
   * over the end table: a version and {@code m_first(n1, w) * W[w]} per row {@code w}.
   */
  long equalEndsCount(List<Hop> hops, int span) {
    if (span != 2 && span != 3) {
      throw new IllegalArgumentException("an equal-ends count closes two or three hops");
    }
    Hop middle = hops.get(1);
    long middleSize = middle.from().cardinality();
    long endSize = hops.getFirst().from().cardinality();
    long morsels = (middleSize + capacity - 1) / capacity;
    if (morsels == 0 || endSize == 0) {
      return 0;
    }
    ScratchBuffers.Allocation weights =
        span < hops.size() ? suffixCounts(hops.subList(span, hops.size())) : null;
    Adjacency firstByMiddle = null;
    Adjacency closing = null;
    try {
      firstByMiddle = transposed(hops.getFirst());
      // The closing hop often reads the first hop's rows the other way round (both ends on one
      // table, as LSQB q5's two hasTag hops): its copy is the transposed one, so it is shared.
      if (span == 3 && !reversed(hops.getFirst()).equals(hops.get(2))) {
        closing = adjacency(hops.get(2));
      }
      Adjacency lastRows = span == 3 ? (closing != null ? closing : firstByMiddle) : null;
      Adjacency byMiddle = firstByMiddle;
      MemorySegment w = weights == null ? null : weights.segment();
      int jobs = (int) Math.min(runner.slots(), morsels);
      AtomicLong cursor = new AtomicLong();
      long[] totals = new long[jobs];
      run(
          morsels,
          jobs,
          slot ->
              totals[slot] =
                  equalEndsJob(
                      slot, middle, cursor, morsels, middleSize, byMiddle, lastRows, w, endSize));
      long total = 0;
      for (long partial : totals) {
        total = add(total, partial);
      }
      return total;
    } finally {
      if (closing != null) {
        closing.close();
      }
      if (firstByMiddle != null) {
        firstByMiddle.close();
      }
      release(weights);
    }
  }

  /** {@code hop} read from its to-node: the same rows through the opposite stored direction. */
  static Hop reversed(Hop hop) {
    return new Hop(hop.table(), hop.direction().opposite(), hop.to(), hop.from());
  }

  private long equalEndsJob(
      int slot,
      Hop middle,
      AtomicLong cursor,
      long morsels,
      long middleSize,
      Adjacency firstByMiddle,
      Adjacency lastRows,
      MemorySegment weights,
      long endSize) {
    WorkerContext worker = runner.worker(slot);
    ScratchBuffers.Allocation stamps =
        ScratchBuffers.allocate(
            Math.multiplyExact(endSize, 16L), worker.governor(), runner.execution().queryScope());
    try {
      return equalEndsMorsels(
          slot,
          middle,
          cursor,
          morsels,
          middleSize,
          firstByMiddle,
          lastRows,
          weights,
          stamps.segment());
    } finally {
      release(stamps);
    }
  }

  private long equalEndsMorsels(
      int slot,
      Hop middle,
      AtomicLong cursor,
      long morsels,
      long middleSize,
      Adjacency firstByMiddle,
      Adjacency lastRows,
      MemorySegment weights,
      MemorySegment stamps) {
    SlotScan scan = slotScan(slot, middle);
    final MemorySegment boundOffsets = scan.boundOffsets;
    final long toSize = middle.to().cardinality();
    long total = 0;
    long stamped = -1;
    long morsel;
    while ((morsel = cursor.getAndIncrement()) < morsels) {
      if (runner.control(slot).stopRequested()) {
        return 0;
      }
      long start = morsel * capacity;
      int count = (int) Math.min(capacity, middleSize - start);
      for (int i = 0; i < count; i++) {
        boundOffsets.setAtIndex(LE_LONG, i, start + i);
      }
      scan.bound.selectAll(count);
      scan.bound.vector(0).setBaseAndCount(0, count);
      scan.scan.init(scan.bound.vector(0));
      while (scan.scan.next(scan.neighbours) >= 0) {
        if (runner.control(slot).stopRequested()) {
          return 0;
        }
        PackedChildSlices slices = scan.neighbours.state().packedSlices();
        final MemorySegment targets = scan.neighbours.vector(0).idOffsetData();
        int parents = slices.parentCount();
        for (int p = 0; p < parents; p++) {
          long n1 = start + slices.parentPosition(p);
          // A parent's rows may continue in the next batch; parents come in offset order.
          if (n1 != stamped) {
            stampEnds(firstByMiddle, n1, weights, stamps);
            stamped = n1;
          }
          long begin = slices.parentChildStart(p);
          long end = begin + slices.parentChildCount(p);
          for (long r = begin; r < end; r++) {
            long w = targets.getAtIndex(LE_LONG, r);
            if (Long.compareUnsigned(w, toSize) >= 0) {
              throw outOfRange(middle, w, toSize);
            }
            total =
                lastRows == null
                    ? add(total, stampedPaths(stamps, w, n1 + 1))
                    : add(total, sharedEnds(lastRows, w, stamps, n1 + 1));
          }
        }
      }
    }
    return total;
  }

  /**
   * Marks the end rows {@code w} of {@code n1} with version {@code n1 + 1} and the sum of {@code
   * W[w]} over {@code n1}'s rows to {@code w} (1 each without weights).
   */
  private static void stampEnds(
      Adjacency byMiddle, long n1, MemorySegment weights, MemorySegment stamps) {
    final MemorySegment targets = byMiddle.targets();
    final long version = n1 + 1;
    long end = byMiddle.starts().getAtIndex(LE_LONG, n1 + 1);
    long sign = 0;
    for (long i = byMiddle.starts().getAtIndex(LE_LONG, n1); i < end; i++) {
      long w = targets.getAtIndex(LE_LONG, i);
      long weight = weights == null ? 1L : weights.getAtIndex(LE_LONG, w);
      long paths =
          stamps.getAtIndex(LE_LONG, 2 * w) == version
              ? stamps.getAtIndex(LE_LONG, 2 * w + 1) + weight
              : weight;
      sign |= paths;
      stamps.setAtIndex(LE_LONG, 2 * w, version);
      stamps.setAtIndex(LE_LONG, 2 * w + 1, paths);
    }
    if (sign < 0) {
      throw new AggregateOverflowException("count overflow: equal-end paths exceed INT64");
    }
  }

  private static long stampedPaths(MemorySegment stamps, long w, long version) {
    return stamps.getAtIndex(LE_LONG, 2 * w) == version ? stamps.getAtIndex(LE_LONG, 2 * w + 1) : 0;
  }

  /** The stamped paths summed over the closing hop's rows {@code (n2, x)}. */
  private static long sharedEnds(Adjacency lastRows, long n2, MemorySegment stamps, long version) {
    final MemorySegment targets = lastRows.targets();
    long end = lastRows.starts().getAtIndex(LE_LONG, n2 + 1);
    long sum = 0;
    long sign = 0;
    for (long i = lastRows.starts().getAtIndex(LE_LONG, n2); i < end; i++) {
      long x = targets.getAtIndex(LE_LONG, i);
      if (stamps.getAtIndex(LE_LONG, 2 * x) == version) {
        sum += stamps.getAtIndex(LE_LONG, 2 * x + 1);
        sign |= sum;
      }
    }
    if (sign < 0) {
      throw new AggregateOverflowException("count overflow: equal-end paths exceed INT64");
    }
    return sum;
  }

  /**
   * The rows of {@code hop} grouped by their to-node: a CSR over the to-table whose lists hold
   * from-table offsets. Where the table stores the opposite direction, that is {@link #adjacency}
   * of the {@link #reversed} hop, copied in parallel; otherwise a counting transpose of the hop's
   * own copy, which it releases.
   */
  public Adjacency transposed(Hop hop) {
    if (hop.table().stores(hop.direction().opposite())) {
      return adjacency(reversed(hop));
    }
    long size = hop.to().cardinality();
    try (Adjacency rows = adjacency(hop)) {
      long fromSize = hop.from().cardinality();
      long edges = rows.starts().getAtIndex(LE_LONG, fromSize);
      ScratchBuffers.Allocation offsets = null;
      ScratchBuffers.Allocation neighbours = null;
      try {
        offsets = ScratchBuffers.allocate(Math.multiplyExact(size + 1, 8L), governor, scope);
        neighbours =
            ScratchBuffers.allocate(Math.multiplyExact(Math.max(edges, 1), 8L), governor, scope);
        transpose(rows, fromSize, size, edges, offsets.segment(), neighbours.segment());
        Adjacency transposed = new Adjacency(offsets, neighbours);
        offsets = null;
        neighbours = null;
        return transposed;
      } finally {
        release(neighbours);
        release(offsets);
      }
    }
  }

  private void transpose(
      Adjacency rows,
      long fromSize,
      long size,
      long edges,
      MemorySegment starts,
      MemorySegment targets) {
    final MemorySegment sourceStarts = rows.starts();
    final MemorySegment sourceTargets = rows.targets();
    checkStop();
    for (long i = 0; i < edges; i++) {
      long w = sourceTargets.getAtIndex(LE_LONG, i);
      starts.setAtIndex(LE_LONG, w + 1, starts.getAtIndex(LE_LONG, w + 1) + 1);
    }
    for (long w = 0; w < size; w++) {
      starts.setAtIndex(
          LE_LONG, w + 1, starts.getAtIndex(LE_LONG, w + 1) + starts.getAtIndex(LE_LONG, w));
    }
    checkStop();
    // Fill through starts[w] as a cursor, then shift the advanced cursors back by one list.
    for (long v = 0; v < fromSize; v++) {
      long end = sourceStarts.getAtIndex(LE_LONG, v + 1);
      for (long i = sourceStarts.getAtIndex(LE_LONG, v); i < end; i++) {
        long w = sourceTargets.getAtIndex(LE_LONG, i);
        long position = starts.getAtIndex(LE_LONG, w);
        targets.setAtIndex(LE_LONG, position, v);
        starts.setAtIndex(LE_LONG, w, position + 1);
      }
    }
    for (long w = size; w > 0; w--) {
      starts.setAtIndex(LE_LONG, w, starts.getAtIndex(LE_LONG, w - 1));
    }
    starts.setAtIndex(LE_LONG, 0, 0L);
  }

  /**
   * A copy of the rows of {@code hop} as a CSR over its from-table: {@code offsets} holds {@code n
   * + 1} prefix offsets and {@code neighbours} the target offsets of each from-node in scan order,
   * without deduplication. Built in two levels over morsels of from-table offsets: the list lengths
   * into {@code offsets}, a prefix sum on the coordinator, then each morsel's lists into their
   * final places, so workers write disjoint ranges. Every list must be served exactly as long as
   * its length said; anything else fails. Called by the coordinator; the caller closes it.
   */
  public Adjacency adjacency(Hop hop) {
    long size = hop.from().cardinality();
    long morsels = (size + capacity - 1) / capacity;
    ScratchBuffers.Allocation offsets = null;
    ScratchBuffers.Allocation neighbours = null;
    try {
      // Neither buffer is zeroed: the length level writes every length and the fill level every
      // list position (checked per morsel), and nothing is read when a level stops early.
      offsets = ScratchBuffers.allocateUnzeroed(Math.multiplyExact(size + 1, 8L), governor, scope);
      final MemorySegment starts = offsets.segment();
      starts.setAtIndex(LE_LONG, 0, 0L);
      int jobs = (int) Math.max(1, Math.min(runner.slots(), morsels));
      if (morsels > 0) {
        AtomicLong lengthCursor = new AtomicLong();
        run(morsels, jobs, slot -> listLengths(slot, hop, lengthCursor, morsels, size, starts));
        checkStop();
      }
      for (long v = 0; v < size; v++) {
        starts.setAtIndex(
            LE_LONG, v + 1, add(starts.getAtIndex(LE_LONG, v + 1), starts.getAtIndex(LE_LONG, v)));
      }
      long edges = starts.getAtIndex(LE_LONG, size);
      neighbours =
          ScratchBuffers.allocateUnzeroed(
              Math.multiplyExact(Math.max(edges, 1), 8L), governor, scope);
      final MemorySegment targets = neighbours.segment();
      if (morsels > 0) {
        AtomicLong fillCursor = new AtomicLong();
        run(
            morsels,
            jobs,
            slot -> fillLists(slot, hop, fillCursor, morsels, size, starts, targets));
        checkStop();
      }
      Adjacency adjacency = new Adjacency(offsets, neighbours);
      offsets = null;
      neighbours = null;
      return adjacency;
    } finally {
      release(neighbours);
      release(offsets);
    }
  }

  /**
   * Writes the visible list length of each from-node {@code v} of the claimed morsels at {@code v +
   * 1}.
   */
  private void listLengths(
      int slot, Hop hop, AtomicLong cursor, long morsels, long size, MemorySegment starts) {
    SlotScan scan = slotScan(slot, hop);
    // A length read binds no batch, so the bound offsets buffer holds the morsel's lengths.
    final MemorySegment lengths = scan.boundOffsets;
    long morsel;
    while ((morsel = cursor.getAndIncrement()) < morsels) {
      if (runner.control(slot).stopRequested()) {
        return;
      }
      long start = morsel * capacity;
      int count = (int) Math.min(capacity, size - start);
      scan.scan.degrees(start, count, lengths);
      MemorySegment.copy(lengths, 0, starts, (start + 1) * 8, (long) count * 8);
    }
  }

  /**
   * Copies the lists of the claimed morsels to {@code targets} at their prefix offsets. Parents
   * come in offset order, and a parent's rows may continue in the next batch.
   */
  private void fillLists(
      int slot,
      Hop hop,
      AtomicLong cursor,
      long morsels,
      long size,
      MemorySegment starts,
      MemorySegment targets) {
    SlotScan scan = slotScan(slot, hop);
    final MemorySegment boundOffsets = scan.boundOffsets;
    final long toSize = hop.to().cardinality();
    long morsel;
    while ((morsel = cursor.getAndIncrement()) < morsels) {
      if (runner.control(slot).stopRequested()) {
        return;
      }
      long start = morsel * capacity;
      int count = (int) Math.min(capacity, size - start);
      for (int i = 0; i < count; i++) {
        boundOffsets.setAtIndex(LE_LONG, i, start + i);
      }
      scan.bound.selectAll(count);
      scan.bound.vector(0).setBaseAndCount(0, count);
      scan.scan.init(scan.bound.vector(0));
      long current = -1;
      long written = 0;
      long listEnd = 0;
      long served = 0;
      while (scan.scan.next(scan.neighbours) >= 0) {
        if (runner.control(slot).stopRequested()) {
          return;
        }
        PackedChildSlices slices = scan.neighbours.state().packedSlices();
        final MemorySegment batch = scan.neighbours.vector(0).idOffsetData();
        int parents = slices.parentCount();
        for (int p = 0; p < parents; p++) {
          long v = start + slices.parentPosition(p);
          if (v != current) {
            if (v < current) {
              throw new IllegalStateException(
                  hop.table().tableName() + " served node " + v + " after node " + current);
            }
            current = v;
            written = starts.getAtIndex(LE_LONG, v);
            listEnd = starts.getAtIndex(LE_LONG, v + 1);
          }
          long begin = slices.parentChildStart(p);
          long children = slices.parentChildCount(p);
          if (children > listEnd - written) {
            throw new IllegalStateException(
                hop.table().tableName() + " served more rows of node " + v + " than its length");
          }
          for (long r = begin; r < begin + children; r++) {
            long w = batch.getAtIndex(LE_LONG, r);
            if (Long.compareUnsigned(w, toSize) >= 0) {
              throw outOfRange(hop, w, toSize);
            }
            targets.setAtIndex(LE_LONG, written++, w);
          }
          served += children;
        }
      }
      // No list overflowed, so equal totals mean every list of the morsel is full.
      long expected = starts.getAtIndex(LE_LONG, start + count) - starts.getAtIndex(LE_LONG, start);
      if (served != expected) {
        throw new IllegalStateException(
            hop.table().tableName()
                + " served "
                + served
                + " rows of nodes "
                + start
                + " to "
                + (start + count)
                + ", not their visible "
                + expected);
      }
    }
  }

  /**
   * Fails the coordinator's inline work when the execution stops: the stop check itself throws on
   * cancellation and on the deadline; any other stop leaves the execution's first error.
   */
  void checkStop() {
    if (runner.control().stopRequested()) {
      QueryExecutionException failure = runner.execution().firstError();
      throw failure != null
          ? failure
          : QueryExecutionException.cancelled(
              QueryExecutionException.NO_OPERATOR, QueryExecutionException.NO_OPERATOR);
    }
  }

  /** A leased CSR copy: prefix {@code offsets} and {@code neighbours}; see {@link #adjacency}. */
  /**
   * A CSR copy: list starts and list targets. The two segments are taken from their leases once, at
   * construction, because {@code segment()} synchronizes on the lease owner and every worker reads
   * the lists per row; they stay valid until {@link #close} releases the leases.
   */
  public static final class Adjacency implements AutoCloseable {
    private final ScratchBuffers.Allocation offsets;
    private final ScratchBuffers.Allocation neighbours;
    private final MemorySegment starts;
    private final MemorySegment targets;

    Adjacency(ScratchBuffers.Allocation offsets, ScratchBuffers.Allocation neighbours) {
      this.offsets = offsets;
      this.neighbours = neighbours;
      this.starts = offsets.segment();
      this.targets = neighbours.segment();
    }

    public MemorySegment starts() {
      return starts;
    }

    public MemorySegment targets() {
      return targets;
    }

    @Override
    public void close() {
      release(neighbours);
      release(offsets);
    }
  }

  private static IllegalStateException outOfRange(Hop hop, long offset, long size) {
    return new IllegalStateException(
        hop.table().tableName()
            + " holds neighbour offset "
            + offset
            + " outside its target table of "
            + size
            + " rows");
  }

  /** {@code a + b} for non-negative counts, failing on overflow. */
  static long add(long a, long b) {
    long sum = a + b;
    if (sum < 0) {
      throw new AggregateOverflowException("count overflow: " + a + " plus " + b);
    }
    return sum;
  }

  /** {@code a * b} for non-negative counts, failing on overflow. */
  static long multiply(long a, long b) {
    long product = a * b;
    if (Math.multiplyHigh(a, b) != 0 || product < 0) {
      throw new AggregateOverflowException("count overflow: " + a + " times " + b);
    }
    return product;
  }

  static void release(ScratchBuffers.Allocation allocation) {
    if (allocation != null) {
      allocation.lease().close();
      allocation.owner().close();
    }
  }

  /** {@code slot}'s scan of {@code hop}, opened once per slot and hop and owned by the runner. */
  private SlotScan slotScan(int slot, Hop hop) {
    SlotScans scans = slots[slot];
    if (scans == null) {
      scans = new SlotScans();
      slots[slot] = scans;
    }
    for (SlotScan open : scans.open) {
      if (open.hop == hop) {
        return open;
      }
    }
    WorkerContext worker = runner.worker(slot);
    SlotScan opened = new SlotScan(hop, snapshot, worker.governor(), worker.scope(), capacity);
    runner.own(slot, opened);
    scans.open.add(opened);
    return opened;
  }

  private static final class SlotScans {
    final java.util.ArrayList<SlotScan> open = new java.util.ArrayList<>();
  }

  /** One slot's reusable scan of one hop: the bound batch, the scan, and its neighbour chunk. */
  private static final class SlotScan implements AutoCloseable {
    final Hop hop;
    DataChunk bound;
    DataChunk neighbours;
    RelTableScan scan;
    final MemorySegment boundOffsets;

    SlotScan(
        Hop hop, ReadSnapshot snapshot, MemoryGovernor governor, MemoryScope scope, int capacity) {
      this.hop = hop;
      try {
        bound = DataChunk.create(capacity, governor, scope);
        bound.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(false), capacity, bound.state(), governor, scope));
        scan =
            hop.table()
                .scan(
                    snapshot,
                    hop.direction(),
                    List.of(0),
                    null,
                    null,
                    new GovernedMemory(governor, scope));
        neighbours = DataChunk.create(capacity, governor, scope);
        neighbours.setVector(
            0,
            ValueVector.allocate(
                scan.vectorLayouts().getFirst(), capacity, neighbours.state(), governor, scope));
        neighbours.packedSliceWriter().begin(capacity, capacity);
        neighbours.reset(0);
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
      boundOffsets = bound.vector(0).idOffsetData();
      MemorySegment boundTables = bound.vector(0).tableIdData();
      long tableId = hop.from().tableId();
      for (int i = 0; i < capacity; i++) {
        boundTables.setAtIndex(LE_LONG, i, tableId);
      }
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      failure = Cleanup.close(neighbours, failure);
      failure = Cleanup.close(scan, failure);
      failure = Cleanup.close(bound, failure);
      neighbours = null;
      scan = null;
      bound = null;
      if (failure != null) {
        throw failure;
      }
    }
  }
}
