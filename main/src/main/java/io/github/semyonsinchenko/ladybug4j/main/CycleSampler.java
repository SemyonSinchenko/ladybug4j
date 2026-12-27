package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.optimizer.CycleShape;
import io.github.semyonsinchenko.ladybug4j.optimizer.CycleShape.Step;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.RelTable;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableScanState;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.SplittableRandom;
import java.util.concurrent.CancellationException;

/**
 * Estimates the number of matches of a {@link CycleShape} over whole tables from a bounded sample
 * of start nodes: from each sampled start node, every path along the cycle but its last
 * relationship is expanded through the CSR, and a path closes when its end is a neighbour of its
 * start through the last relationship, read once per start node from the start's side. The count is
 * the start table's offset range times the closed paths per sampled start. Start nodes are drawn
 * uniformly with replacement by a seeded generator, so a database gives the same count every time;
 * when the sample would cover the start table, every start node is expanded once and the count is
 * exact.
 *
 * <p>The cycle is walked from the rotation and direction whose expected paths per start node, from
 * average degrees, are fewest. Work is bounded by {@link #START_NODES} start nodes and {@link
 * #PATH_BUDGET} expanded paths; a sample that passes {@link #FRONTIER_LIMIT} paths at one level
 * gives no count. Relationship distinctness is not checked: a path may use one relationship twice
 * where the pattern names it twice, which only a cycle with a repeated group and a self-loop
 * allows.
 *
 * <p>Ownership: scan states, chunks and heap scratch are owned by one {@link #count} call and
 * released before it returns, on failure too; nothing is retained.
 */
final class CycleSampler {

  /** The number of start nodes a sample draws. */
  static final int START_NODES = 4096;

  /** The paths a sample expands before it stops drawing start nodes. */
  static final long PATH_BUDGET = 1L << 22;

  /** The paths one level of one block may hold; a sample past it gives no count. */
  static final int FRONTIER_LIMIT = 1 << 24;

  private CycleSampler() {}

  /** One hop of the walk: the inner tables and stored direction leading to the next node. */
  private record Hop(List<RelTable> tables, RelDirection direction, double rate) {}

  /** A walk: its hops from the start node, and the closing hop read from the start's side. */
  private record Walk(List<Hop> hops, Hop closing, double expectedPaths) {}

  /**
   * The estimated matches of {@code shape}, or empty when a hop has no stored direction or no
   * statistics, or the sample passed the frontier limit.
   *
   * @throws CancellationException when {@code scope} is closed or the thread is interrupted;
   *     checked once per block of start nodes
   */
  static OptionalDouble count(
      CycleShape shape,
      Map<Long, RelGroup> groups,
      Map<Long, NodeTableStatistics> nodes,
      Map<Long, RelGroupStatistics> relationships,
      long seed,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope) {
    return count(
        shape,
        groups,
        nodes,
        relationships,
        seed,
        START_NODES,
        PATH_BUDGET,
        ExecutionOptions.DEFAULT_VECTOR_CAPACITY,
        snapshot,
        governor,
        scope);
  }

  /**
   * {@link #count} drawing at most {@code startNodes} start nodes within {@code pathBudget}, at
   * most {@code maxBlock} start nodes expanded together.
   */
  static OptionalDouble count(
      CycleShape shape,
      Map<Long, RelGroup> groups,
      Map<Long, NodeTableStatistics> nodes,
      Map<Long, RelGroupStatistics> relationships,
      long seed,
      int startNodes,
      long pathBudget,
      int maxBlock,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope) {
    Walk walk = cheapestWalk(shape.steps(), groups, nodes, relationships);
    if (walk == null) {
      return OptionalDouble.empty();
    }
    RelTable first = walk.hops().getFirst().tables().getFirst();
    long population = first.boundRowCount(walk.hops().getFirst().direction());
    if (population == 0) {
      return OptionalDouble.of(0);
    }
    // The sample's chunks and scan states live in a scope of their own, so their bytes return
    // to the governor when it ends rather than when the caller's scope does.
    checkCancelled(scope);
    try (MemoryScope sampleScope = MemoryScope.create("cycle-sample", ScopeRole.WORKER);
        Expansion expansion = new Expansion(walk, snapshot, governor, sampleScope)) {
      return expansion.run(population, seed, startNodes, pathBudget, maxBlock, scope);
    }
  }

  /** The walk with the fewest expected paths per start node, or null when one cannot be read. */
  private static Walk cheapestWalk(
      List<Step> steps,
      Map<Long, RelGroup> groups,
      Map<Long, NodeTableStatistics> nodes,
      Map<Long, RelGroupStatistics> relationships) {
    int length = steps.size();
    Walk best = null;
    for (boolean reversed : new boolean[] {false, true}) {
      for (int start = 0; start < length; start++) {
        List<Hop> hops = new ArrayList<>(length - 1);
        Hop closing = null;
        double paths = 1;
        double expected = 1;
        for (int i = 0; i < length; i++) {
          // Position i of the walk leaves node `from` for node `to` by `step`'s relationship.
          int from = reversed ? Math.floorMod(start - i, length) : (start + i) % length;
          int to = reversed ? Math.floorMod(from - 1, length) : (from + 1) % length;
          Step step = steps.get(reversed ? to : from);
          boolean forward = reversed != step.forward();
          long fromTable = steps.get(from).nodeTableId();
          long toTable = steps.get(to).nodeTableId();
          if (i < length - 1) {
            Hop hop =
                hop(step.groupId(), forward, fromTable, toTable, groups, nodes, relationships);
            if (hop == null) {
              return null;
            }
            hops.add(hop);
            paths *= hop.rate();
            expected += paths;
          } else {
            // The closing hop is read backwards, from the start node.
            closing =
                hop(step.groupId(), !forward, toTable, fromTable, groups, nodes, relationships);
            if (closing == null) {
              return null;
            }
            expected += closing.rate();
          }
        }
        if (best == null || expected < best.expectedPaths()) {
          best = new Walk(hops, closing, expected);
        }
      }
    }
    return best;
  }

  /**
   * The hop from node table {@code from} to {@code to} over {@code groupId}, from its source when
   * {@code forward}, with its average degree; null without a stored direction or statistics.
   */
  private static Hop hop(
      long groupId,
      boolean forward,
      long from,
      long to,
      Map<Long, RelGroup> groups,
      Map<Long, NodeTableStatistics> nodes,
      Map<Long, RelGroupStatistics> relationships) {
    RelGroup group = groups.get(groupId);
    RelGroupStatistics statistics = relationships.get(groupId);
    NodeTableStatistics fromNodes = nodes.get(from);
    if (group == null || statistics == null || fromNodes == null) {
      return null;
    }
    RelDirection direction = forward ? RelDirection.FWD : RelDirection.BWD;
    List<RelTable> tables = new ArrayList<>();
    for (RelTable table : group.tables()) {
      long source = forward ? from : to;
      long target = forward ? to : from;
      if (table.srcTableId() == source && table.dstTableId() == target) {
        if (!table.stores(direction)) {
          return null;
        }
        tables.add(table);
      }
    }
    DirectionStatistics rows =
        (forward ? statistics.forward() : statistics.backward()).orElse(null);
    if (tables.isEmpty() || rows == null) {
      return null;
    }
    return new Hop(
        tables, direction, (double) rows.numRows() / Math.max(1, fromNodes.cardinality()));
  }

  private static void checkCancelled(MemoryScope scope) {
    if (scope.isClosed()) {
      throw new CancellationException("cycle sample: statistics scope closed");
    }
    if (Thread.currentThread().isInterrupted()) {
      throw new CancellationException("cycle sample: statistics interrupted");
    }
  }

  /** The scan states and scratch of one sample. */
  private static final class Expansion implements AutoCloseable {
    private final Walk walk;
    private final List<List<RelTableScanState>> states = new ArrayList<>();
    private final List<RelTableScanState> closingStates = new ArrayList<>();
    private final DataChunk bound;
    private final DataChunk out;
    private final ValueVector boundIds;
    private long[] offsets = new long[ExecutionOptions.DEFAULT_VECTOR_CAPACITY];
    private int[] origins = new int[ExecutionOptions.DEFAULT_VECTOR_CAPACITY];
    private long[] nextOffsets = new long[ExecutionOptions.DEFAULT_VECTOR_CAPACITY];
    private int[] nextOrigins = new int[ExecutionOptions.DEFAULT_VECTOR_CAPACITY];
    private long[] closingKeys = new long[2 * ExecutionOptions.DEFAULT_VECTOR_CAPACITY];
    private int closingMask;
    private long expanded;

    Expansion(Walk walk, ReadSnapshot snapshot, MemoryGovernor governor, MemoryScope scope) {
      this.walk = walk;
      DataChunk boundChunk = null;
      DataChunk outChunk = null;
      try {
        for (Hop hop : walk.hops()) {
          List<RelTableScanState> hopStates = new ArrayList<>();
          states.add(hopStates);
          for (RelTable table : hop.tables()) {
            hopStates.add(table.scan(snapshot, hop.direction(), List.of(0), governor, scope));
          }
        }
        for (RelTable table : walk.closing().tables()) {
          closingStates.add(
              table.scan(snapshot, walk.closing().direction(), List.of(0), governor, scope));
        }
        boundChunk = DataChunk.create(ExecutionOptions.DEFAULT_VECTOR_CAPACITY, governor, scope);
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(),
                boundChunk.capacity(),
                boundChunk.state(),
                governor,
                scope);
        boundChunk.setVector(0, ids);
        outChunk = DataChunk.create(ExecutionOptions.DEFAULT_VECTOR_CAPACITY, governor, scope);
        outChunk.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(), outChunk.capacity(), outChunk.state(), governor, scope));
        this.bound = boundChunk;
        this.out = outChunk;
        this.boundIds = ids;
      } catch (RuntimeException | Error failure) {
        if (outChunk != null) {
          outChunk.close();
        }
        if (boundChunk != null) {
          boundChunk.close();
        }
        closeStates();
        throw failure;
      }
    }

    OptionalDouble run(
        long population,
        long seed,
        int startNodes,
        long pathBudget,
        int maxBlock,
        MemoryScope scope) {
      boolean exact = population <= startNodes;
      long starts = exact ? population : startNodes;
      int block =
          (int)
              Math.max(
                  1,
                  Math.min(
                      Math.min(maxBlock, ExecutionOptions.DEFAULT_VECTOR_CAPACITY),
                      (pathBudget / 64) / Math.max(1.0, walk.expectedPaths())));
      SplittableRandom random = new SplittableRandom(seed);
      long[] startOffsets = new long[block];
      long sampled = 0;
      long closed = 0;
      while (sampled < starts && expanded < pathBudget) {
        checkCancelled(scope);
        int size = (int) Math.min(block, starts - sampled);
        for (int i = 0; i < size; i++) {
          startOffsets[i] = exact ? sampled + i : random.nextLong(population);
        }
        long blockClosed = closeBlock(startOffsets, size);
        if (blockClosed < 0) {
          return OptionalDouble.empty();
        }
        closed += blockClosed;
        sampled += size;
      }
      return OptionalDouble.of((double) population * closed / sampled);
    }

    /** The closed paths from {@code size} start nodes, or -1 past the frontier limit. */
    private long closeBlock(long[] startOffsets, int size) {
      // The closing neighbours of every start first, read backwards from the start.
      ensure(size);
      for (int i = 0; i < size; i++) {
        offsets[i] = startOffsets[i];
        origins[i] = i;
      }
      int closing = expand(closingStates, walk.closing(), size);
      if (closing < 0) {
        return -1;
      }
      fillClosingKeys(closing);
      int count = size;
      for (int h = 0; h < walk.hops().size(); h++) {
        count = expand(states.get(h), walk.hops().get(h), count);
        if (count < 0) {
          return -1;
        }
        long[] swapOffsets = offsets;
        int[] swapOrigins = origins;
        offsets = nextOffsets;
        origins = nextOrigins;
        nextOffsets = swapOffsets;
        nextOrigins = swapOrigins;
      }
      long matches = 0;
      for (int i = 0; i < count; i++) {
        if (containsClosingKey(key(origins[i], offsets[i]))) {
          matches++;
        }
      }
      return matches;
    }

    /**
     * Expands the {@code count} paths in {@code offsets} and {@code origins} over {@code hop} into
     * the next arrays, returning their number, or -1 past the frontier limit.
     */
    private int expand(List<RelTableScanState> hopStates, Hop hop, int count) {
      int written = 0;
      for (int t = 0; t < hopStates.size(); t++) {
        RelTableScanState state = hopStates.get(t);
        long boundTable =
            hop.direction() == RelDirection.FWD
                ? hop.tables().get(t).srcTableId()
                : hop.tables().get(t).dstTableId();
        for (int from = 0; from < count; from += bound.capacity()) {
          int batch = Math.min(bound.capacity(), count - from);
          bound.reset(batch);
          for (int i = 0; i < batch; i++) {
            boundIds.setId(i, boundTable, offsets[from + i]);
          }
          state.init(boundIds);
          while (state.next(out) >= 0) {
            ValueVector neighbours = out.vector(0);
            for (int p = 0; p < state.servedParentCount(); p++) {
              int origin = origins[from + state.servedParentAt(p)];
              int end = (int) state.prefixOffsetAt(p + 1);
              for (int c = (int) state.prefixOffsetAt(p); c < end; c++) {
                if (written >= FRONTIER_LIMIT) {
                  return -1;
                }
                ensureNext(written + 1);
                nextOffsets[written] = neighbours.offsetAt(c);
                nextOrigins[written] = origin;
                written++;
              }
            }
          }
        }
      }
      expanded += written;
      return written;
    }

    private void ensure(int size) {
      if (offsets.length < size) {
        offsets = Arrays.copyOf(offsets, size);
        origins = Arrays.copyOf(origins, size);
      }
    }

    private void ensureNext(int size) {
      if (nextOffsets.length < size) {
        int grown = (int) Math.min(FRONTIER_LIMIT, Math.max(size, 2L * nextOffsets.length));
        nextOffsets = Arrays.copyOf(nextOffsets, grown);
        nextOrigins = Arrays.copyOf(nextOrigins, grown);
      }
    }

    private static long key(int origin, long offset) {
      return ((long) origin << 40) | offset;
    }

    /** An open-addressing set of the closing (origin, neighbour) keys in the next arrays. */
    private void fillClosingKeys(int count) {
      int capacity = Integer.highestOneBit(Math.max(4, count * 2 - 1)) << 1;
      if (closingKeys.length < capacity) {
        closingKeys = new long[capacity];
      }
      Arrays.fill(closingKeys, 0, capacity, -1L);
      closingMask = capacity - 1;
      for (int i = 0; i < count; i++) {
        long key = key(nextOrigins[i], nextOffsets[i]);
        int slot = slot(key);
        while (closingKeys[slot] != -1L && closingKeys[slot] != key) {
          slot = (slot + 1) & closingMask;
        }
        closingKeys[slot] = key;
      }
    }

    private boolean containsClosingKey(long key) {
      int slot = slot(key);
      while (closingKeys[slot] != -1L) {
        if (closingKeys[slot] == key) {
          return true;
        }
        slot = (slot + 1) & closingMask;
      }
      return false;
    }

    private int slot(long key) {
      long mixed = key * 0x9E3779B97F4A7C15L;
      return (int) (mixed ^ (mixed >>> 32)) & closingMask;
    }

    private void closeStates() {
      for (List<RelTableScanState> hopStates : states) {
        for (RelTableScanState state : hopStates) {
          state.close();
        }
      }
      for (RelTableScanState state : closingStates) {
        state.close();
      }
    }

    @Override
    public void close() {
      out.close();
      bound.close();
      closeStates();
    }
  }
}
