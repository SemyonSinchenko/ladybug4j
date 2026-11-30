package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_INT;
import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableScan;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The state-carrying walk search of a time-respecting path (change 150): one source per {@link
 * #start}, then one level per {@link #advance}. A level entry is (node, first value, last value,
 * multiplicity), where the values are the path's first and last relationship property values. A
 * step follows only the edges whose value satisfies the {@link Condition} against the entry's
 * state, so the search reaches exactly the walks whose every prefix can still pass; entries with
 * equal node and state merge by adding multiplicities, so walks are never enumerated one by one.
 *
 * <p>The condition is evaluated through the same per-value definitions as the expression it
 * replaces: signed comparison of the 64-bit values, and for {@code TIMESTAMP} values the interval
 * difference and comparison of {@link IntervalMath}. A null value never passes a pairwise
 * condition, the window or a gap, so a path whose relationship value is null passes only when no
 * conjunct reads that value: a length-1 path of a pairwise-only condition, or a middle edge of a
 * window-only condition.
 *
 * <p>Owns its level buffers, scans and edge steps; close after the last run. Coordinator only: one
 * run at a time. Level entries are off-heap struct-of-arrays scratch leased from {@code governor}
 * and grown geometrically; a steady-state level allocates no heap per entry, edge or batch beyond
 * the borrowed scans' documented shell budget.
 */
public final class TimeRespectingSearch implements AutoCloseable {

  /** A comparison of a left value with a right value. Immutable plan metadata. */
  public enum Comparison {
    LESS,
    LESS_EQUALS,
    GREATER,
    GREATER_EQUALS
  }

  /**
   * An interval bound: a difference passes when {@code difference <comparison> (word0, micros)}.
   */
  public record IntervalBound(Comparison comparison, long word0, long micros) {
    public IntervalBound {
      Objects.requireNonNull(comparison, "comparison");
    }
  }

  /**
   * The recognized conjuncts of one path. {@code order} relates each edge's value to the previous
   * edge's ({@code next <order> previous}); {@code gap} bounds {@code next - previous}; {@code
   * window} bounds {@code last - first}. Gap and window need {@code TIMESTAMP} values, whose
   * difference never fails. Any of the three may be null, but not all.
   *
   * <p>{@code reversed} says the search walks the path's relationships in reverse order, as a
   * search from the pattern's right node does: the walk's next edge is the path's previous one, so
   * every comparison and difference takes its operands the other way round.
   */
  public record Condition(
      boolean timestamps,
      boolean reversed,
      Comparison order,
      IntervalBound gap,
      IntervalBound window) {
    public Condition {
      if (order == null && gap == null && window == null)
        throw new IllegalArgumentException("condition: nothing to test");
      if ((gap != null || window != null) && !timestamps)
        throw new IllegalArgumentException("condition: gap and window need TIMESTAMP values");
    }

    boolean pairwise() {
      return order != null || gap != null;
    }

    /**
     * Whether a prefix that fails the window can never pass it again: the values increase along
     * every passing path and the window is an upper bound, so {@code last - first} only grows. A
     * reversed walk extends the path at its front, where the values decrease, so the same holds.
     */
    boolean windowPrunes() {
      return window != null
          && (order == Comparison.GREATER || order == Comparison.GREATER_EQUALS)
          && (window.comparison() == Comparison.LESS
              || window.comparison() == Comparison.LESS_EQUALS);
    }
  }

  // Entry columns, one long each.
  private static final int TABLE = 0;
  private static final int OFFSET = 1;
  private static final int FIRST = 2;
  private static final int LAST = 3;
  private static final int MULTIPLICITY = 4;
  private static final int FLAGS = 5;
  private static final int COLUMNS = 6;

  /** The last value is null; the entry never extends under a pairwise condition. */
  private static final long LAST_NULL = 1;

  /** The entry's path passes the window, or there is none; it may be emitted. */
  private static final long EMITS = 2;

  private final RecursiveGraph graph;
  private final Condition condition;
  private final boolean pairwise;
  private final boolean windowPrunes;
  private final int maxLevel;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final int vectorCapacity;
  private final long[] tableIds;
  private final Scan[] scans;
  private final DataChunk bound;
  private final MemorySegment boundOffsets;
  private final MemorySegment boundTables;
  private final ScratchBuffers.Allocation parents;
  private final MemorySegment parentRows;
  private final int[] groupStart;
  private final int[] groupEnd;
  private final SelectionCursor selection = new SelectionCursor();
  private final Level[] levelBuffers = {new Level(), new Level()};
  private int parity;
  private int level;
  private boolean closed;
  private long sourceRuns, levels, totalEntries, edgesScanned, stepCalls, rowsIn, rowsOut;
  private long merged, rejected;

  /**
   * Opens one scan per step and direction. {@code valueColumns[step]} is the neighbour-chunk vector
   * of step {@code step} holding the 64-bit property value; the factory's steps refine each
   * neighbour batch first, as the per-element relationship predicate.
   */
  public TimeRespectingSearch(
      RecursiveGraph graph,
      Condition condition,
      int[] valueColumns,
      int maxLevel,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      int vectorCapacity,
      EdgeStepFactory stepFactory) {
    this.graph = Objects.requireNonNull(graph, "graph");
    this.condition = Objects.requireNonNull(condition, "condition");
    this.governor = Objects.requireNonNull(governor, "governor");
    Objects.requireNonNull(snapshot, "snapshot");
    if (valueColumns.length != graph.steps().size())
      throw new IllegalArgumentException("valueColumns: one per step");
    if (maxLevel < 1 || maxLevel == Integer.MAX_VALUE)
      throw new IllegalArgumentException("maxLevel");
    if (vectorCapacity < 1 || Integer.bitCount(vectorCapacity) != 1)
      throw new IllegalArgumentException("vectorCapacity: not a positive power of two");
    this.pairwise = condition.pairwise();
    this.windowPrunes = condition.windowPrunes();
    this.maxLevel = maxLevel;
    this.vectorCapacity = vectorCapacity;
    this.groupStart = new int[vectorCapacity];
    this.groupEnd = new int[vectorCapacity];
    this.tableIds = new long[graph.nodes().size()];
    for (int t = 0; t < tableIds.length; t++) tableIds[t] = graph.nodes().get(t).tableId();
    this.scope = scope.createChild("time-respecting-search", ScopeRole.WORKER);
    List<Scan> opened = new ArrayList<>();
    DataChunk boundChunk = null;
    ScratchBuffers.Allocation parentAllocation = null;
    try {
      boundChunk = DataChunk.create(vectorCapacity, governor, this.scope);
      boundChunk.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(false),
              vectorCapacity,
              boundChunk.state(),
              governor,
              this.scope));
      parentAllocation =
          ScratchBuffers.allocate((long) vectorCapacity * Integer.BYTES, governor, this.scope);
      for (int step = 0; step < graph.steps().size(); step++) {
        RecursiveGraph.RelStep spec = graph.steps().get(step);
        for (RelDirection direction : spec.directions())
          opened.add(new Scan(step, spec, direction, valueColumns[step], snapshot, stepFactory));
      }
    } catch (RuntimeException | Error failure) {
      for (Scan scan : opened) scan.close();
      if (boundChunk != null) boundChunk.close();
      release(parentAllocation);
      this.scope.close();
      throw failure;
    }
    this.bound = boundChunk;
    this.boundOffsets = boundChunk.vector(0).idOffsetData();
    this.boundTables = boundChunk.vector(0).tableIdData();
    this.parents = parentAllocation;
    this.parentRows = parentAllocation.segment();
    this.scans = opened.toArray(Scan[]::new);
  }

  /** Starts a run at level 0 with the one source entry; {@code table} is a graph node index. */
  public void start(int table, long offset) {
    ensureOpen();
    if (table < 0 || table >= tableIds.length) throw new IllegalArgumentException("table");
    if (offset < 0 || offset > graph.nodes().get(table).maxOffset())
      throw new IllegalArgumentException("offset");
    sourceRuns++;
    level = 0;
    parity = 0;
    Level current = levelBuffers[0];
    current.size = 0;
    current.ensure(1);
    current.append(table, offset, 0, 0, 1, 0);
  }

  /**
   * Computes the next level from the current one. False when the maximum level was reached, the
   * next level is empty, or {@code control} requested a stop; the current level then stays readable
   * only in the first two cases.
   */
  public boolean advance(IterationControl control) {
    ensureOpen();
    if (level == maxLevel || levelBuffers[parity].size == 0) return false;
    Level current = levelBuffers[parity];
    Level next = levelBuffers[parity ^ 1];
    next.size = 0;
    int from = 0;
    while (from < current.size) {
      if (control.stopRequested()) return false;
      long table = current.get(TABLE, from);
      int count = 0;
      while (from < current.size && count < vectorCapacity && current.get(TABLE, from) == table) {
        long offset = current.get(OFFSET, from);
        int end = from + 1;
        while (end < current.size
            && current.get(TABLE, end) == table
            && current.get(OFFSET, end) == offset) end++;
        if (mayExtend(current, from, end)) {
          put(boundOffsets, count, offset);
          groupStart[count] = from;
          groupEnd[count] = end;
          count++;
        }
        from = end;
      }
      if (count > 0 && !expand(current, next, (int) table, count, control)) return false;
    }
    merge(next);
    parity ^= 1;
    level++;
    levels++;
    totalEntries += next.size;
    markEmissions(next);
    return next.size > 0;
  }

  /** Whether any entry of the group may extend: a pairwise condition never extends a null value. */
  private boolean mayExtend(Level current, int from, int end) {
    if (level == 0 || !pairwise) return true;
    for (int i = from; i < end; i++) {
      if ((current.get(FLAGS, i) & LAST_NULL) == 0) return true;
    }
    return false;
  }

  /** The current level's number; level 0 is the source. */
  public int level() {
    return level;
  }

  /** The current level's entry count. */
  public int size() {
    return levelBuffers[parity].size;
  }

  /** The graph node index of entry {@code i} of the current level. */
  public int table(int i) {
    return (int) levelBuffers[parity].get(TABLE, i);
  }

  public long offset(int i) {
    return levelBuffers[parity].get(OFFSET, i);
  }

  public long multiplicity(int i) {
    return levelBuffers[parity].get(MULTIPLICITY, i);
  }

  /** Whether the walks of entry {@code i} pass the whole condition at this level's length. */
  public boolean emits(int i) {
    return level > 0 && (levelBuffers[parity].get(FLAGS, i) & EMITS) != 0;
  }

  private boolean expand(
      Level current, Level next, int table, int count, IterationControl control) {
    bound.selectAll(count);
    bound.vector(0).setBaseAndCount(0, count);
    long boundTableId = tableIds[table];
    for (int i = 0; i < count; i++) put(boundTables, i, boundTableId);
    for (Scan scan : scans) {
      if (scan.source != table) continue;
      scan.scan.init(bound.vector(0));
      int rows;
      while ((rows = scan.scan.next(scan.neighbours)) >= 0) {
        if (control.stopRequested()) return false;
        edgesScanned += rows;
        PackedChildSlices slices = scan.neighbours.state().packedSlices();
        for (int p = 0; p < slices.parentCount(); p++) {
          int parent = slices.parentPosition(p);
          long begin = slices.parentChildStart(p);
          long end = begin + slices.parentChildCount(p);
          for (long r = begin; r < end; r++) parentRows.setAtIndex(LE_INT, r, parent);
        }
        rowsIn += rows;
        if (scan.step != null) {
          stepCalls++;
          if (!scan.step.refine(scan.neighbours)) continue;
        }
        rowsOut += scan.neighbours.state().selection().selectedCount();
        selection.reset(scan.neighbours.state().selection());
        ValueVector valueVector = scan.neighbours.vector(scan.valueColumn);
        MemorySegment values = valueVector.dataSnapshot();
        MemorySegment validity =
            valueVector.layout().nullable() ? valueVector.validityForCopy() : MemorySegment.NULL;
        appendSteps(
            current,
            next,
            scan,
            scan.neighbours.vector(0).idOffsetData(),
            scan.neighbours.vector(0).tableIdData(),
            values,
            validity);
      }
    }
    return true;
  }

  private void appendSteps(
      Level current,
      Level next,
      Scan scan,
      MemorySegment targets,
      MemorySegment targetTables,
      MemorySegment values,
      MemorySegment validity) {
    final long targetTableId = tableIds[scan.target];
    final long maxOffset = graph.nodes().get(scan.target).maxOffset();
    final boolean nullable = validity.byteSize() != 0;
    int row;
    while ((row = selection.next()) >= 0) {
      if (get(targetTables, row) != targetTableId)
        throw new IllegalArgumentException("neighbour tableId");
      long target = get(targets, row);
      if (target < 0 || target > maxOffset) throw new IllegalArgumentException("neighbour offset");
      boolean valid =
          !nullable || (validity.get(ValueLayout.JAVA_BYTE, row >>> 3) & (1 << (row & 7))) != 0;
      long value = valid ? get(values, row) : 0;
      int parent = parentRows.getAtIndex(LE_INT, row);
      for (int e = groupStart[parent]; e < groupEnd[parent]; e++) {
        step(current, next, e, scan.target, target, valid, value);
      }
    }
  }

  /** Extends entry {@code e} of the current level by one edge, or counts it rejected. */
  private void step(
      Level current, Level next, int e, int targetTable, long target, boolean valid, long value) {
    long flags = current.get(FLAGS, e);
    long first;
    if (level == 0) {
      if (!valid) {
        // Only a length-1 path of a pairwise-only condition reads no value of this edge.
        if (condition.window() != null) {
          rejected++;
          return;
        }
        next.ensure(next.size + 1);
        next.append(targetTable, target, 0, 0, current.get(MULTIPLICITY, e), LAST_NULL);
        return;
      }
      first = value;
    } else {
      first = current.get(FIRST, e);
      if (pairwise) {
        if (!valid || (flags & LAST_NULL) != 0 || !pairPasses(current.get(LAST, e), value)) {
          rejected++;
          return;
        }
      }
    }
    if (valid && windowPrunes && !windowPasses(first, value)) {
      rejected++;
      return;
    }
    next.ensure(next.size + 1);
    next.append(
        targetTable, target, first, value, current.get(MULTIPLICITY, e), valid ? 0 : LAST_NULL);
  }

  /** The pairwise test of a walk edge {@code next} after {@code previous}, in path order. */
  private boolean pairPasses(long previous, long next) {
    if (condition.reversed()) {
      long swap = previous;
      previous = next;
      next = swap;
    }
    Comparison order = condition.order();
    if (order != null && !compare(order, Long.compare(next, previous))) return false;
    IntervalBound gap = condition.gap();
    return gap == null || differencePasses(gap, next, previous);
  }

  /** The window test of a walk from {@code first} to {@code last}, in path order. */
  private boolean windowPasses(long first, long last) {
    return condition.reversed()
        ? differencePasses(condition.window(), first, last)
        : differencePasses(condition.window(), last, first);
  }

  private static boolean differencePasses(IntervalBound bound, long left, long right) {
    int sign =
        IntervalMath.compare(
            IntervalMath.timestampDifferenceWord0(left, right),
            IntervalMath.timestampDifferenceMicros(left, right),
            bound.word0(),
            bound.micros());
    return compare(bound.comparison(), sign);
  }

  private static boolean compare(Comparison comparison, int sign) {
    return switch (comparison) {
      case LESS -> sign < 0;
      case LESS_EQUALS -> sign <= 0;
      case GREATER -> sign > 0;
      case GREATER_EQUALS -> sign >= 0;
    };
  }

  /**
   * Marks the entries whose walks pass the whole condition: a non-null last value inside the
   * window, or a null last value of a pairwise-only condition at length 1.
   */
  private void markEmissions(Level entries) {
    IntervalBound window = condition.window();
    for (int i = 0; i < entries.size; i++) {
      long flags = entries.get(FLAGS, i);
      boolean emits;
      if ((flags & LAST_NULL) != 0) {
        emits = window == null && level == 1;
      } else {
        emits = window == null || windowPasses(entries.get(FIRST, i), entries.get(LAST, i));
      }
      entries.put(FLAGS, i, emits ? flags | EMITS : flags & ~EMITS);
    }
  }

  /** Sorts by (table, offset, first, last, flags) and merges equal states. */
  private void merge(Level entries) {
    int n = entries.size;
    if (n < 2) return;
    entries.sort();
    int out = 0;
    for (int i = 1; i < n; i++) {
      if (entries.sameState(out, i)) {
        entries.put(
            MULTIPLICITY, out, sum(entries.get(MULTIPLICITY, out), entries.get(MULTIPLICITY, i)));
        merged++;
      } else {
        out++;
        if (out != i) entries.copy(i, out);
      }
    }
    entries.size = out + 1;
  }

  private static long sum(long a, long b) {
    try {
      return Math.addExact(a, b);
    } catch (ArithmeticException overflow) {
      ArithmeticException failure =
          new ArithmeticException(
              "LBJ-graph-multiplicity-overflow: walk count exceeds signed 64-bit range");
      failure.initCause(overflow);
      throw failure;
    }
  }

  public long sourceRuns() {
    return sourceRuns;
  }

  public long levels() {
    return levels;
  }

  public long frontierEntries() {
    return totalEntries;
  }

  public long edgesScanned() {
    return edgesScanned;
  }

  public long edgeStepCalls() {
    return stepCalls;
  }

  public long edgeStepRowsIn() {
    return rowsIn;
  }

  public long edgeStepRowsOut() {
    return rowsOut;
  }

  /** Entries folded into an equal-state entry by adding multiplicities. */
  public long mergedEntries() {
    return merged;
  }

  /** Entry-edge pairs the condition rejected: steps that never became an entry. */
  public long rejectedSteps() {
    return rejected;
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    try {
      for (Scan scan : scans) scan.close();
      for (Level buffer : levelBuffers) buffer.close();
      bound.close();
      release(parents);
    } finally {
      scope.close();
    }
  }

  private void ensureOpen() {
    if (closed) throw new IllegalStateException("time-respecting search closed");
  }

  private static long get(MemorySegment data, long index) {
    return data.getAtIndex(LE_LONG, index);
  }

  private static void put(MemorySegment data, long index, long value) {
    data.setAtIndex(LE_LONG, index, value);
  }

  private static void release(ScratchBuffers.Allocation allocation) {
    if (allocation != null) {
      allocation.lease().close();
      allocation.owner().close();
    }
  }

  /** One level's entries: {@link #COLUMNS} column-major long arrays in one grown allocation. */
  private final class Level {
    ScratchBuffers.Allocation allocation;
    MemorySegment data;
    int size, capacity;

    void ensure(int required) {
      if (required <= capacity) return;
      int grown = capacity == 0 ? 64 : capacity;
      while (grown < required) grown = Math.multiplyExact(grown, 2);
      long bytes = Math.multiplyExact(Math.multiplyExact((long) grown, COLUMNS), Long.BYTES);
      ScratchBuffers.Allocation replacement =
          capacity == 0
              ? ScratchBuffers.allocate(bytes, governor, scope)
              : ScratchBuffers.allocateGrown(bytes, governor, scope);
      MemorySegment target = replacement.segment();
      if (size > 0)
        for (int c = 0; c < COLUMNS; c++)
          MemorySegment.copy(
              data,
              (long) c * capacity * Long.BYTES,
              target,
              (long) c * grown * Long.BYTES,
              (long) size * Long.BYTES);
      release(allocation);
      allocation = replacement;
      data = target;
      capacity = grown;
    }

    long get(int column, int i) {
      return data.getAtIndex(LE_LONG, (long) column * capacity + i);
    }

    void put(int column, int i, long value) {
      data.setAtIndex(LE_LONG, (long) column * capacity + i, value);
    }

    void append(long table, long offset, long first, long last, long multiplicity, long flags) {
      int i = size++;
      put(TABLE, i, table);
      put(OFFSET, i, offset);
      put(FIRST, i, first);
      put(LAST, i, last);
      put(MULTIPLICITY, i, multiplicity);
      put(FLAGS, i, flags);
    }

    void copy(int from, int to) {
      for (int c = 0; c < COLUMNS; c++) put(c, to, get(c, from));
    }

    boolean sameState(int a, int b) {
      return get(TABLE, a) == get(TABLE, b)
          && get(OFFSET, a) == get(OFFSET, b)
          && get(FIRST, a) == get(FIRST, b)
          && get(LAST, a) == get(LAST, b)
          && get(FLAGS, a) == get(FLAGS, b);
    }

    int compare(int a, int b) {
      int c = Long.compare(get(TABLE, a), get(TABLE, b));
      if (c != 0) return c;
      c = Long.compare(get(OFFSET, a), get(OFFSET, b));
      if (c != 0) return c;
      c = Long.compare(get(FIRST, a), get(FIRST, b));
      if (c != 0) return c;
      c = Long.compare(get(LAST, a), get(LAST, b));
      return c != 0 ? c : Long.compare(get(FLAGS, a), get(FLAGS, b));
    }

    void swap(int a, int b) {
      for (int c = 0; c < COLUMNS; c++) {
        long t = get(c, a);
        put(c, a, get(c, b));
        put(c, b, t);
      }
    }

    /** In-place heapsort: no heap allocation, O(n log n) worst case. */
    void sort() {
      for (int root = size / 2 - 1; root >= 0; root--) sift(root, size);
      for (int end = size - 1; end > 0; end--) {
        swap(0, end);
        sift(0, end);
      }
    }

    private void sift(int root, int count) {
      while (true) {
        int child = 2 * root + 1;
        if (child >= count) return;
        if (child + 1 < count && compare(child, child + 1) < 0) child++;
        if (compare(root, child) >= 0) return;
        swap(root, child);
        root = child;
      }
    }

    void close() {
      release(allocation);
      allocation = null;
      data = null;
      capacity = size = 0;
    }
  }

  /** One directional scan of a step, with its neighbour chunk and optional edge step. */
  private final class Scan {
    RelTableScan scan;
    DataChunk neighbours;
    EdgeStep step;
    final int source, target, valueColumn;

    Scan(
        int stepIndex,
        RecursiveGraph.RelStep spec,
        RelDirection direction,
        int valueColumn,
        ReadSnapshot snapshot,
        EdgeStepFactory factory) {
      source = direction == RelDirection.FWD ? spec.sourceTable() : spec.targetTable();
      target = direction == RelDirection.FWD ? spec.targetTable() : spec.sourceTable();
      this.valueColumn = valueColumn;
      try {
        scan = spec.table().scan(snapshot, direction, spec.columns(), null, null, governor, scope);
        if (valueColumn < 1
            || valueColumn >= spec.columns().size()
            || scan.vectorLayouts().get(valueColumn).form() != VectorLayout.Form.FIXED_WIDTH
            || scan.vectorLayouts().get(valueColumn).byteWidth() != 8)
          throw new IllegalArgumentException("valueColumn: expected fixed-width 64-bit property");
        neighbours = DataChunk.create(vectorCapacity, governor, scope);
        for (int c = 0; c < spec.columns().size(); c++)
          neighbours.setVector(
              c,
              ValueVector.allocate(
                  scan.vectorLayouts().get(c),
                  vectorCapacity,
                  neighbours.state(),
                  governor,
                  scope));
        neighbours.packedSliceWriter().begin(vectorCapacity, vectorCapacity);
        neighbours.reset(0);
        if (factory != null) step = factory.create(0, stepIndex, neighbours);
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
    }

    void close() {
      try {
        if (step instanceof AutoCloseable resource) resource.close();
      } catch (Exception failure) {
        throw new IllegalStateException("edge step close", failure);
      } finally {
        if (neighbours != null) neighbours.close();
        if (scan != null) scan.close();
      }
    }
  }
}
