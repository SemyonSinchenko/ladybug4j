package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG;

import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.IterativeSink;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBufferSource;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native {@code CountAntiEdgeChain} ({@code
 * src/processor/operator/scan/count_anti_edge_chain.cpp}): the LSQB q9 shape {@code n0 - n1 - n2 -
 * suffix} with the negated edge {@code n0 - n2} and {@code id(n0) <> id(n2)}, counted as {@code T -
 * S - A}.
 *
 * <ul>
 *   <li>{@code D[v]}: the suffix paths starting at {@code v}, from {@link
 *       CountChainRuntime#suffixCounts}.
 *   <li>{@code T}: every prefix tuple {@code (n0, n1, n2)} weighted by {@code D[n2]}.
 *   <li>{@code S}: the tuples with {@code n0 = n2}.
 *   <li>{@code A}: the tuples with {@code n0 != n2} whose negated edge exists. The mark is a
 *       boolean per pair, so each distinct partner counts once. Native also counts {@code n0 = n2}
 *       here when the relationship has a self-loop, subtracting those tuples twice; Ladybug4j skips
 *       them.
 * </ul>
 *
 * <p>Directions are relative to a named node: the prefix hops from {@code n1}, the negated edge
 * from {@code n0}. A {@code BOTH} direction enumerates the forward rows, then the backward rows,
 * without deduplication, as an extension does. The CSR copies of the relationship in both
 * directions are built through slot 0, then the arithmetic runs over morsels of middle nodes in
 * {@code min(slots, morsels)} jobs, each with its own leased stamp arrays and partial sums, which
 * the coordinator adds.
 *
 * <p>Lifetime: immutable plan prototype ({@code IMMUTABLE_PLAN}); the count row is per execution.
 */
public final class CountAntiEdgeChain implements IterativeSink, RowBufferSource {

  private final int id;
  private final List<CountChainRuntime.Hop> suffix;
  private final CountChainRuntime.Hop forward;
  private final CountChainRuntime.Hop backward;
  private final ExtendDirection n0Direction;
  private final ExtendDirection n2Direction;
  private final ExtendDirection antiDirection;
  private final List<VectorLayout> layouts;
  private final List<String> names;
  private final String description;
  private final int hash;

  /**
   * @param antiTable the negated relationship's only table, from and to {@code middle}
   * @param middle the table of {@code n0}, {@code n1} and {@code n2}
   * @param suffix the hops from {@code n2}'s table outward
   */
  public CountAntiEdgeChain(
      int id,
      RelTableSource antiTable,
      NodeTableSource middle,
      ExtendDirection n0Direction,
      ExtendDirection n2Direction,
      ExtendDirection antiDirection,
      List<CountChainRuntime.Hop> suffix,
      VectorLayout countLayout,
      String countName,
      String description) {
    this.id = id;
    this.suffix = List.copyOf(suffix);
    this.forward = new CountChainRuntime.Hop(antiTable, RelDirection.FWD, middle, middle);
    this.backward = new CountChainRuntime.Hop(antiTable, RelDirection.BWD, middle, middle);
    this.n0Direction = n0Direction;
    this.n2Direction = n2Direction;
    this.antiDirection = antiDirection;
    this.layouts = List.of(countLayout);
    this.names = List.of(countName);
    this.description = description;
    this.hash = 31 * id + PhysicalOperatorType.COUNT_ANTI_EDGE_CHAIN.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.COUNT_ANTI_EDGE_CHAIN;
  }

  @Override
  public String describe() {
    return description;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new CountRow(this, layouts, names, context);
  }

  @Override
  public void iterate(LevelRunner runner) {
    CountRow row = (CountRow) runner.execution().sharedState(id);
    CountChainRuntime runtime = new CountChainRuntime(runner);
    long size = forward.from().cardinality();
    long morsels = (size + runtime.morselRows() - 1) / runtime.morselRows();
    ScratchBuffers.Allocation suffixCounts = runtime.suffixCounts(suffix);
    CountChainRuntime.Adjacency[] copies = new CountChainRuntime.Adjacency[2];
    try {
      // Each copy is built by its own levels of jobs; their run joins publish the copies to the
      // counting jobs.
      copies[0] = runtime.adjacency(forward);
      copies[1] = runtime.adjacency(backward);
      long count = antiEdgeCount(runner, runtime, size, morsels, suffixCounts.segment(), copies);
      WorkerContext coordinator = runner.worker(0);
      row.write(count, coordinator.governor(), coordinator.scope());
    } finally {
      for (CountChainRuntime.Adjacency copy : copies) {
        if (copy != null) {
          copy.close();
        }
      }
      CountChainRuntime.release(suffixCounts);
    }
    runner.execution().profile().add(QueryProfile.Metric.OUTPUT_ROWS, id, 1);
  }

  /**
   * {@code T - S - A} in {@code min(slots, morsels)} jobs over morsels of middle nodes: a morsel
   * adds T and S at its nodes as {@code v} and A at its nodes as {@code n2}, so every term is a sum
   * over disjoint node ranges. Each job owns its stamp arrays and partial sums; the CSR copies and
   * the suffix counts are shared and read-only.
   */
  private long antiEdgeCount(
      LevelRunner runner,
      CountChainRuntime runtime,
      long size,
      long morsels,
      MemorySegment suffixCounts,
      CountChainRuntime.Adjacency[] copies) {
    if (morsels == 0) {
      return 0;
    }
    int jobs = (int) Math.min(runner.slots(), morsels);
    AtomicLong cursor = new AtomicLong();
    long[] partials = new long[3 * jobs];
    runtime.run(
        morsels,
        jobs,
        slot ->
            countMorsels(
                runner, runtime, slot, cursor, morsels, size, suffixCounts, copies, partials));
    runtime.checkStop();
    long t = 0;
    long s = 0;
    long a = 0;
    for (int job = 0; job < jobs; job++) {
      t = CountChainRuntime.add(t, partials[3 * job]);
      s = CountChainRuntime.add(s, partials[3 * job + 1]);
      a = CountChainRuntime.add(a, partials[3 * job + 2]);
    }
    long count = t - s - a;
    if (count < 0) {
      throw new IllegalStateException(
          "COUNT_ANTI_EDGE_CHAIN subtracted more tuples than it counted: "
              + t
              + " - "
              + s
              + " - "
              + a);
    }
    return count;
  }

  /** One job: its stamp arrays, then morsels from {@code cursor} until none is left. */
  private void countMorsels(
      LevelRunner runner,
      CountChainRuntime runtime,
      int slot,
      AtomicLong cursor,
      long morsels,
      long size,
      MemorySegment d,
      CountChainRuntime.Adjacency[] copies,
      long[] partials) {
    // Three stamp arrays of `size` longs: pass, count, partner pass. Passes only grow within the
    // job, so its morsels share them without clearing.
    ScratchBuffers.Allocation stamps =
        ScratchBuffers.allocate(
            Math.multiplyExact(size, 3L * 8L),
            runner.worker(slot).governor(),
            runner.execution().queryScope());
    try {
      CountChainRuntime.Adjacency out = copies[0];
      CountChainRuntime.Adjacency in = copies[1];
      JobCounts state =
          new JobCounts(
              d,
              stamps.segment(),
              size,
              lists(n0Direction, out, in),
              lists(n2Direction, out, in),
              lists(reverse(n0Direction), out, in),
              lists(reverse(n2Direction), out, in),
              // Anti-edge rows (n0, n2) read from n0; grouped by n2 the partners are the reverse
              // lists.
              lists(reverse(antiDirection), out, in));
      long rows = runtime.morselRows();
      long morsel;
      while ((morsel = cursor.getAndIncrement()) < morsels) {
        if (runner.control(slot).stopRequested()) {
          return;
        }
        long start = morsel * rows;
        state.prefixAndSelf(start, Math.min(start + rows, size));
        state.anti(start, Math.min(start + rows, size));
      }
      partials[3 * slot] = state.t;
      partials[3 * slot + 1] = state.s;
      partials[3 * slot + 2] = state.a;
    } finally {
      CountChainRuntime.release(stamps);
    }
  }

  /** One job's view of the shared copies, its stamps, its pass counter and its partial sums. */
  private static final class JobCounts {
    final MemorySegment d;
    final MemorySegment stamps;
    final long countBase;
    final long partnerBase;
    final CountChainRuntime.Adjacency[] n0Lists;
    final CountChainRuntime.Adjacency[] n2Lists;
    final CountChainRuntime.Adjacency[] n0Reverse;
    final CountChainRuntime.Adjacency[] n2Reverse;
    final CountChainRuntime.Adjacency[] partners;
    long pass;
    long t;
    long s;
    long a;

    JobCounts(
        MemorySegment d,
        MemorySegment stamps,
        long size,
        CountChainRuntime.Adjacency[] n0Lists,
        CountChainRuntime.Adjacency[] n2Lists,
        CountChainRuntime.Adjacency[] n0Reverse,
        CountChainRuntime.Adjacency[] n2Reverse,
        CountChainRuntime.Adjacency[] partners) {
      this.d = d;
      this.stamps = stamps;
      this.countBase = size;
      this.partnerBase = 2 * size;
      this.n0Lists = n0Lists;
      this.n2Lists = n2Lists;
      this.n0Reverse = n0Reverse;
      this.n2Reverse = n2Reverse;
      this.partners = partners;
    }

    /** T and S at the middle nodes {@code [start, end)}. */
    void prefixAndSelf(long start, long end) {
      long tLocal = t;
      long sLocal = s;
      for (long v = start; v < end; v++) {
        tLocal = addPrefixTuples(tLocal, v, d, n0Lists, n2Lists);
        pass++;
        sLocal = addSelfTuples(sLocal, v, d, n0Lists, n2Lists, stamps, pass, countBase);
      }
      t = tLocal;
      s = sLocal;
    }

    /**
     * A at the nodes {@code [start, end)} as {@code n2}: the distinct partners n0 != n2 of a
     * negated edge, times the middle nodes joining them, times D[n2].
     */
    void anti(long start, long end) {
      long aLocal = a;
      for (long n2 = start; n2 < end; n2++) {
        long suffixPaths = d.getAtIndex(LE_LONG, n2);
        if (suffixPaths == 0) {
          continue;
        }
        pass++;
        for (CountChainRuntime.Adjacency list : n2Reverse) {
          stamp(list, n2, stamps, pass, countBase);
        }
        aLocal =
            addAntiTuples(
                aLocal, n2, suffixPaths, partners, n0Reverse, stamps, pass, countBase, partnerBase);
      }
      a = aLocal;
    }
  }

  /** {@code t} plus T at {@code v}: deg_{n0}(v) times the suffix paths of every n2 row of v. */
  private static long addPrefixTuples(
      long t,
      long v,
      MemorySegment d,
      CountChainRuntime.Adjacency[] n0Lists,
      CountChainRuntime.Adjacency[] n2Lists) {
    long n0Degree = 0;
    for (CountChainRuntime.Adjacency list : n0Lists) {
      n0Degree += degree(list, v);
    }
    if (n0Degree == 0) {
      return t;
    }
    long n2Paths = 0;
    long sign = 0;
    for (CountChainRuntime.Adjacency list : n2Lists) {
      MemorySegment targets = list.targets();
      long end = list.starts().getAtIndex(LE_LONG, v + 1);
      for (long i = list.starts().getAtIndex(LE_LONG, v); i < end; i++) {
        n2Paths += d.getAtIndex(LE_LONG, targets.getAtIndex(LE_LONG, i));
        sign |= n2Paths;
      }
    }
    if (sign < 0) {
      throw new AggregateOverflowException("count overflow: the suffix paths exceed INT64");
    }
    return CountChainRuntime.add(t, CountChainRuntime.multiply(n0Degree, n2Paths));
  }

  /** {@code s} plus S at {@code v}: the n0 rows and n2 rows of v that end at the same node p. */
  private static long addSelfTuples(
      long s,
      long v,
      MemorySegment d,
      CountChainRuntime.Adjacency[] n0Lists,
      CountChainRuntime.Adjacency[] n2Lists,
      MemorySegment stamps,
      long pass,
      long countBase) {
    for (CountChainRuntime.Adjacency list : n2Lists) {
      stamp(list, v, stamps, pass, countBase);
    }
    for (CountChainRuntime.Adjacency list : n0Lists) {
      MemorySegment targets = list.targets();
      long end = list.starts().getAtIndex(LE_LONG, v + 1);
      for (long i = list.starts().getAtIndex(LE_LONG, v); i < end; i++) {
        long p = targets.getAtIndex(LE_LONG, i);
        if (stamps.getAtIndex(LE_LONG, p) == pass) {
          long pairs = stamps.getAtIndex(LE_LONG, countBase + p);
          s = CountChainRuntime.add(s, CountChainRuntime.multiply(pairs, d.getAtIndex(LE_LONG, p)));
        }
      }
    }
    return s;
  }

  /**
   * {@code a} plus A at {@code n2}, whose reverse rows this pass stamped: each distinct partner
   * {@code n0 != n2} once, times the middle nodes joining them, times {@code suffixPaths}.
   */
  private static long addAntiTuples(
      long a,
      long n2,
      long suffixPaths,
      CountChainRuntime.Adjacency[] partners,
      CountChainRuntime.Adjacency[] n0Reverse,
      MemorySegment stamps,
      long pass,
      long countBase,
      long partnerBase) {
    for (CountChainRuntime.Adjacency list : partners) {
      MemorySegment targets = list.targets();
      long end = list.starts().getAtIndex(LE_LONG, n2 + 1);
      for (long i = list.starts().getAtIndex(LE_LONG, n2); i < end; i++) {
        long n0 = targets.getAtIndex(LE_LONG, i);
        if (n0 == n2 || stamps.getAtIndex(LE_LONG, partnerBase + n0) == pass) {
          continue;
        }
        stamps.setAtIndex(LE_LONG, partnerBase + n0, pass);
        long paths = middlePaths(n0, n0Reverse, stamps, pass, countBase);
        a = CountChainRuntime.add(a, CountChainRuntime.multiply(paths, suffixPaths));
      }
    }
    return a;
  }

  /**
   * The stamped middle nodes of this pass that {@code n0}'s reverse rows reach, with multiplicity.
   */
  private static long middlePaths(
      long n0,
      CountChainRuntime.Adjacency[] n0Reverse,
      MemorySegment stamps,
      long pass,
      long countBase) {
    long paths = 0;
    for (CountChainRuntime.Adjacency middle : n0Reverse) {
      MemorySegment xs = middle.targets();
      long xEnd = middle.starts().getAtIndex(LE_LONG, n0 + 1);
      for (long j = middle.starts().getAtIndex(LE_LONG, n0); j < xEnd; j++) {
        long x = xs.getAtIndex(LE_LONG, j);
        if (stamps.getAtIndex(LE_LONG, x) == pass) {
          paths = CountChainRuntime.add(paths, stamps.getAtIndex(LE_LONG, countBase + x));
        }
      }
    }
    return paths;
  }

  /** Counts, per target of {@code v}'s rows in {@code list}, how often it occurs this pass. */
  private static void stamp(
      CountChainRuntime.Adjacency list, long v, MemorySegment stamps, long pass, long countBase) {
    MemorySegment targets = list.targets();
    long end = list.starts().getAtIndex(LE_LONG, v + 1);
    for (long i = list.starts().getAtIndex(LE_LONG, v); i < end; i++) {
      long p = targets.getAtIndex(LE_LONG, i);
      if (stamps.getAtIndex(LE_LONG, p) != pass) {
        stamps.setAtIndex(LE_LONG, p, pass);
        stamps.setAtIndex(LE_LONG, countBase + p, 0);
      }
      stamps.setAtIndex(LE_LONG, countBase + p, stamps.getAtIndex(LE_LONG, countBase + p) + 1);
    }
  }

  private static long degree(CountChainRuntime.Adjacency list, long v) {
    return list.starts().getAtIndex(LE_LONG, v + 1) - list.starts().getAtIndex(LE_LONG, v);
  }

  /** The CSR copies a direction enumerates: forward rows, backward rows, or both in that order. */
  private static CountChainRuntime.Adjacency[] lists(
      ExtendDirection direction, CountChainRuntime.Adjacency out, CountChainRuntime.Adjacency in) {
    return switch (direction) {
      case FWD -> new CountChainRuntime.Adjacency[] {out};
      case BWD -> new CountChainRuntime.Adjacency[] {in};
      case BOTH -> new CountChainRuntime.Adjacency[] {out, in};
    };
  }

  private static ExtendDirection reverse(ExtendDirection direction) {
    return switch (direction) {
      case FWD -> ExtendDirection.BWD;
      case BWD -> ExtendDirection.FWD;
      case BOTH -> ExtendDirection.BOTH;
    };
  }

  @Override
  public PhysicalOperator producer() {
    return this;
  }

  @Override
  public List<VectorLayout> layouts() {
    return layouts;
  }

  @Override
  public List<String> names() {
    return names;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
