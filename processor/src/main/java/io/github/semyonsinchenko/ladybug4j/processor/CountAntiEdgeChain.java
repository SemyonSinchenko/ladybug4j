package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG;

import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.planner.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableSource;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * Native {@code CountAntiEdgeChain} ({@code
 * src/processor/operator/scan/count_anti_edge_chain.cpp}): the LSQB q9 shape {@code n0 - n1 - n2 -
 * suffix} with the negated edge {@code n0 - n2} and {@code id(n0) <> id(n2)}, counted as {@code T -
 * S - A} (change 124.6, design D6).
 *
 * <ul>
 *   <li>{@code D[v]}: the suffix paths starting at {@code v}, from {@link
 *       CountChainRuntime#suffixCounts}.
 *   <li>{@code T}: every prefix tuple {@code (n0, n1, n2)} weighted by {@code D[n2]}.
 *   <li>{@code S}: the tuples with {@code n0 = n2}.
 *   <li>{@code A}: the tuples with {@code n0 != n2} whose negated edge exists. The mark is a
 *       boolean per pair, so each distinct partner counts once. Native also counts {@code n0 = n2}
 *       here when the relationship has a self-loop, subtracting those tuples twice; Ladybug4j skips
 *       them (design D1).
 * </ul>
 *
 * <p>Directions are relative to a named node: the prefix hops from {@code n1}, the negated edge
 * from {@code n0}. A {@code BOTH} direction enumerates the forward rows, then the backward rows,
 * without deduplication, as an extension does. The arithmetic runs on the coordinator over leased
 * CSR copies of the relationship in both directions and leased stamp arrays.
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
  CountAntiEdgeChain(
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
    ScratchBuffers.Allocation suffixCounts = runtime.suffixCounts(suffix);
    try {
      // The copies and the arithmetic are one level: inline for one morsel of middle nodes,
      // otherwise one job the coordinator awaits.
      long[] count = new long[1];
      runtime.run(
          (size + runtime.morselRows() - 1) / runtime.morselRows(),
          1,
          slot -> count[0] = antiEdgeCount(runner, runtime, size, suffixCounts.segment()));
      WorkerContext coordinator = runner.worker(0);
      row.write(count[0], coordinator.governor(), coordinator.scope());
    } finally {
      CountChainRuntime.release(suffixCounts);
    }
    runner.execution().profile().add(QueryProfile.Metric.OUTPUT_ROWS, id, 1);
  }

  private long antiEdgeCount(
      LevelRunner runner, CountChainRuntime runtime, long size, MemorySegment suffixCounts) {
    WorkerContext worker = runner.worker(0);
    try (CountChainRuntime.Adjacency out = runtime.adjacency(forward);
        CountChainRuntime.Adjacency in = runtime.adjacency(backward)) {
      ScratchBuffers.Allocation stamps =
          ScratchBuffers.allocate(
              Math.multiplyExact(size, 3L * 8L),
              worker.governor(),
              runner.execution().queryScope());
      try {
        return count(runtime, size, suffixCounts, out, in, stamps.segment());
      } finally {
        CountChainRuntime.release(stamps);
      }
    }
  }

  /** {@code T - S - A} over {@code d}, the suffix counts, and the two CSR copies. */
  private long count(
      CountChainRuntime runtime,
      long size,
      MemorySegment d,
      CountChainRuntime.Adjacency out,
      CountChainRuntime.Adjacency in,
      MemorySegment stamps) {
    CountChainRuntime.Adjacency[] n0Lists = lists(n0Direction, out, in);
    CountChainRuntime.Adjacency[] n2Lists = lists(n2Direction, out, in);
    CountChainRuntime.Adjacency[] n0Reverse = lists(reverse(n0Direction), out, in);
    CountChainRuntime.Adjacency[] n2Reverse = lists(reverse(n2Direction), out, in);
    // Anti-edge rows (n0, n2) read from n0; grouped by n2 the partners are the reverse lists.
    CountChainRuntime.Adjacency[] partners = lists(reverse(antiDirection), out, in);
    // Three stamp arrays of `size` longs: pass, count, partner pass. Passes only grow, so S and A
    // share the first two without clearing.
    final long countBase = size;
    final long partnerBase = 2 * size;
    long pass = 0;
    long t = 0;
    long s = 0;
    long a = 0;
    for (long v = 0; v < size; v++) {
      if ((v & 2047) == 0) {
        runtime.checkStop();
      }
      t = addPrefixTuples(t, v, d, n0Lists, n2Lists);
      pass++;
      s = addSelfTuples(s, v, d, n0Lists, n2Lists, stamps, pass, countBase);
    }
    // A: for each n2, the distinct partners n0 != n2 of a negated edge, times the middle nodes
    // joining them, times D[n2].
    for (long n2 = 0; n2 < size; n2++) {
      if ((n2 & 2047) == 0) {
        runtime.checkStop();
      }
      long suffixPaths = d.getAtIndex(LE_LONG, n2);
      if (suffixPaths == 0) {
        continue;
      }
      pass++;
      for (CountChainRuntime.Adjacency list : n2Reverse) {
        stamp(list, n2, stamps, pass, countBase);
      }
      a =
          addAntiTuples(
              a, n2, suffixPaths, partners, n0Reverse, stamps, pass, countBase, partnerBase);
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
