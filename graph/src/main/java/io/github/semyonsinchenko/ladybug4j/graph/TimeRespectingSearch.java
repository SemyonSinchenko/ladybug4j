package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_INT;
import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyKey;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyWindow;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The state-carrying walk search of a time-respecting path: one batch of sources per {@link
 * #startBatch}, then one level per {@link #advance}, then {@link #finishBatch}. A level entry is
 * (source, node, first value, last value, multiplicity), where the values are the path's first and
 * last relationship property values and the source is the entry's index in its batch. A step
 * follows only the edges whose value satisfies the {@link Condition} against the entry's state, so
 * the search reaches exactly the walks whose every prefix can still pass; entries with equal
 * source, node and state merge by adding multiplicities, so walks are never enumerated one by one.
 * A level is sorted by node first, so every source of the batch shares one neighbour scan per node.
 *
 * <p>Every level at or above the lower bound records its passing entries in an emission buffer.
 * {@link #finishBatch} orders it by source with a stable counting sort, so the emissions come by
 * source, then level, then entry order (node, first, last): exactly the order of one search per
 * source. The {@link ResultForm} of the extend decides what an emission stands for.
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

  /**
   * What the extend's consumers read. {@code WALKS}: one emission per passing entry carrying its
   * walk count. {@code DISTINCT_ENDPOINTS}: multiplicities are ignored, each passing entry is
   * emitted once. {@code DISTINCT_SOURCES}: only the source is read, so a source is emitted once,
   * at its first passing entry, and its search stops there.
   */
  public enum ResultForm {
    WALKS,
    DISTINCT_ENDPOINTS,
    DISTINCT_SOURCES
  }

  /**
   * The run shape of an extend: {@code minLevel} is the lower bound, the first level that emits;
   * {@code dominance} drops dominated entries and needs a marked form; {@code maxBatch} is the most
   * sources one batch holds.
   */
  public record Mode(int minLevel, ResultForm form, boolean dominance, int maxBatch) {
    public Mode {
      Objects.requireNonNull(form, "form");
      if (minLevel < 1) throw new IllegalArgumentException("minLevel: below 1");
      if (dominance && form == ResultForm.WALKS)
        throw new IllegalArgumentException("dominance needs a distinct result form");
      if (maxBatch < 1) throw new IllegalArgumentException("maxBatch: below 1");
    }

    /** One row per walk from level 1, one source per batch: the plain walk search. */
    public static Mode walks() {
      return new Mode(1, ResultForm.WALKS, false, 1);
    }
  }

  /**
   * The temporal adjacency a search reads its steps through, and the cancellation check a build of
   * it runs. Used only with a pairwise conjunct.
   */
  public record OrderedSteps(TemporalAdjacencyStore store, Runnable cancellation) {
    public OrderedSteps {
      Objects.requireNonNull(store, "store");
      Objects.requireNonNull(cancellation, "cancellation");
    }
  }

  /**
   * The level size above which the next batch takes half as many sources: 2^20 entries, 56 MiB of
   * entry columns.
   */
  public static final int ENTRY_CAP = 1 << 20;

  /** A comparison of a left value with a right value. Immutable plan metadata. */
  public enum Comparison {
    LESS,
    LESS_EQUALS,
    GREATER,
    GREATER_EQUALS
  }

  /**
   * The value kind of a condition: signed integers ({@code INT64}, or {@code INT32} widened), which
   * only compare; {@code TIMESTAMP} microseconds, whose differences are intervals; {@code DATE}
   * days, whose differences are day counts. Neither difference ever fails.
   */
  public enum Values {
    INTEGER,
    TIMESTAMP,
    DATE
  }

  /**
   * A difference bound: a difference passes when {@code difference <comparison> bound}. For {@code
   * TIMESTAMP} values the bound is the interval {@code (word0, micros)}; for {@code DATE} values
   * {@code word0} is 0 and {@code micros} holds the bound in days.
   */
  public record IntervalBound(Comparison comparison, long word0, long micros) {
    public IntervalBound {
      Objects.requireNonNull(comparison, "comparison");
    }
  }

  /**
   * The recognized conjuncts of one path. {@code order} relates each edge's value to the previous
   * edge's ({@code next <order> previous}); {@code gap} bounds {@code next - previous}; {@code
   * window} bounds {@code last - first}. Gap and window need {@code TIMESTAMP} or {@code DATE}
   * values, whose difference never fails. Any of the three may be null, but not all.
   *
   * <p>{@code reversed} says the search walks the path's relationships in reverse order, as a
   * search from the pattern's right node does: the walk's next edge is the path's previous one, so
   * every comparison and difference takes its operands the other way round.
   */
  public record Condition(
      Values values, boolean reversed, Comparison order, IntervalBound gap, IntervalBound window) {
    public Condition {
      if (order == null && gap == null && window == null)
        throw new IllegalArgumentException("condition: nothing to test");
      Objects.requireNonNull(values, "values");
      if ((gap != null || window != null) && values == Values.INTEGER)
        throw new IllegalArgumentException(
            "condition: gap and window need TIMESTAMP or DATE values");
    }

    /** Whether an order or a gap relates every edge to the previous one. */
    public boolean pairwise() {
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
  private static final int SOURCE = 2;
  private static final int FIRST = 3;
  private static final int LAST = 4;
  private static final int MULTIPLICITY = 5;
  private static final int FLAGS = 6;
  private static final int COLUMNS = 7;

  // Emission columns.
  private static final int EMITTED_SOURCE = 0;
  private static final int EMITTED_TABLE = 1;
  private static final int EMITTED_OFFSET = 2;
  private static final int EMITTED_MULTIPLICITY = 3;
  private static final int EMITTED_LEVEL = 4;
  private static final int EMISSION_COLUMNS = 5;

  // Columns of the radix sort scratch: keys and entry indexes, read from one pair, written to the
  // other.
  private static final int SORT_KEY = 0;
  private static final int SORT_INDEX = 1;
  private static final int SORT_KEY_OUT = 2;
  private static final int SORT_INDEX_OUT = 3;
  private static final int SORT_COLUMNS = 4;

  private static final int RADIX_BITS = 11;

  /** Levels below this size keep the in-place heapsort; the radix passes cost more there. */
  static final int RADIX_MIN_ENTRIES = 256;

  /** Groups of one (table, offset, source) key up to this size are insertion-sorted. */
  private static final int INSERTION_MAX = 16;

  /** The last value is null; the entry never extends under a pairwise condition. */
  private static final long LAST_NULL = 1;

  /** The entry's path passes the window, or there is none; it may be emitted. */
  private static final long EMITS = 2;

  /** Another entry of the same level, source and node dominates this one; it is dropped. */
  private static final long DOMINATED = 4;

  /**
   * Which value of a state coordinate a walk prefers: every conjunct reading the coordinate passes
   * at least as often for a {@code LOW} (or {@code HIGH}) value; {@code EQUAL} when two conjuncts
   * prefer opposite directions; {@code FREE} when no conjunct reads it.
   */
  enum Preference {
    FREE,
    LOW,
    HIGH,
    EQUAL;

    Preference and(Preference other) {
      if (this == FREE || this == other) return other;
      if (other == FREE) return this;
      return EQUAL;
    }

    Preference flipped() {
      return switch (this) {
        case LOW -> HIGH;
        case HIGH -> LOW;
        case FREE, EQUAL -> this;
      };
    }

    static Preference lowWhen(boolean low) {
      return low ? LOW : HIGH;
    }
  }

  /**
   * The preference of the first value: only the window reads it, now and for every extension. In
   * path order the window bounds {@code last - first}; a reversed walk's first value is the path's
   * last, so the direction flips.
   */
  static Preference firstPreference(Condition condition) {
    if (condition.window() == null) return Preference.FREE;
    Preference forward = Preference.lowWhen(!upper(condition.window().comparison()));
    return condition.reversed() ? forward.flipped() : forward;
  }

  /**
   * The preference of the last value: the order and the gap read it against the next edge, the
   * window against the first value at emission.
   */
  static Preference lastPreference(Condition condition) {
    Preference forward = Preference.FREE;
    if (condition.order() != null)
      forward = forward.and(Preference.lowWhen(!upper(condition.order())));
    if (condition.gap() != null)
      forward = forward.and(Preference.lowWhen(!upper(condition.gap().comparison())));
    if (condition.window() != null)
      forward = forward.and(Preference.lowWhen(upper(condition.window().comparison())));
    return condition.reversed() ? forward.flipped() : forward;
  }

  /** Whether {@code comparison} bounds its left operand from above ({@code <} or {@code <=}). */
  private static boolean upper(Comparison comparison) {
    return comparison == Comparison.LESS || comparison == Comparison.LESS_EQUALS;
  }

  private final RecursiveGraph graph;
  private final Condition condition;
  private final boolean pairwise;
  private final boolean windowPrunes;
  private final int maxLevel;
  private final Mode mode;
  private final boolean marked;
  private final boolean dominance;
  private final Preference firstPreference;
  private final Preference lastPreference;

  /** The level sort orders by last before first, so runs of equal last are adjacent. */
  private final boolean lastBeforeFirst;

  private final int entryCap;
  private final boolean orderedSteps;
  // Per bound batch: the bound nodes and their inclusive next-value ranges, for ordered steps.
  private final long[] boundNodes;
  private final long[] rangeLows;
  private final long[] rangeHighs;
  // The gap and window bounds in value units (microseconds or days), saturated.
  private final long gapMicros;
  private final long windowMicros;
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
  private final Level[] levelBuffers = {new Level(COLUMNS), new Level(COLUMNS)};
  private final Level emissions = new Level(EMISSION_COLUMNS);
  private final Level ordered = new Level(EMISSION_COLUMNS);
  private final Level sortScratch = new Level(SORT_COLUMNS);
  private final Level sorted = new Level(COLUMNS);
  private final int[] radixCounts = new int[1 << RADIX_BITS];

  /** Widths of the packed (table, offset, source) sort key; radix sorting needs them to fit. */
  private final int offsetBits;

  private final int sourceBits;
  private final boolean radixKeys;
  private final int radixMinEntries;
  private final int[] batchTables;
  private final long[] batchOffsets;
  private final boolean[] done;
  private final int[] sourceCounts;
  private int batchSize;
  private int largestLevel;
  private int parity;
  private int level;
  private boolean closed;
  private long sourceRuns, levels, totalEntries, edgesScanned, stepCalls, rowsIn, rowsOut;
  private long merged, rejected, batches, batchSplits, completedEarly, dominated;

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
      Mode mode,
      OrderedSteps ordered,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      int vectorCapacity,
      EdgeStepFactory stepFactory) {
    this(
        graph,
        condition,
        valueColumns,
        maxLevel,
        mode,
        ordered,
        ENTRY_CAP,
        RADIX_MIN_ENTRIES,
        snapshot,
        governor,
        scope,
        vectorCapacity,
        stepFactory);
  }

  /**
   * {@code entryCap} replaces {@link #ENTRY_CAP}, so tests can split small batches, and {@code
   * radixMinEntries} replaces {@link #RADIX_MIN_ENTRIES}, so tests can compare both level sorts.
   */
  TimeRespectingSearch(
      RecursiveGraph graph,
      Condition condition,
      int[] valueColumns,
      int maxLevel,
      Mode mode,
      OrderedSteps ordered,
      int entryCap,
      int radixMinEntries,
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
    this.mode = Objects.requireNonNull(mode, "mode");
    if (mode.minLevel() > maxLevel) throw new IllegalArgumentException("minLevel above maxLevel");
    if (entryCap < 4) throw new IllegalArgumentException("entryCap: below 4");
    this.marked = mode.form() != ResultForm.WALKS;
    this.dominance = mode.dominance();
    this.firstPreference = firstPreference(condition);
    this.lastPreference = lastPreference(condition);
    this.lastBeforeFirst = dominance && lastPreference == Preference.EQUAL;
    this.entryCap = entryCap;
    this.radixMinEntries = radixMinEntries;
    this.orderedSteps = ordered != null && condition.pairwise();
    this.boundNodes = orderedSteps ? new long[vectorCapacity] : null;
    this.rangeLows = orderedSteps ? new long[vectorCapacity] : null;
    this.rangeHighs = orderedSteps ? new long[vectorCapacity] : null;
    this.gapMicros = condition.gap() == null ? 0 : boundUnits(condition.gap());
    this.windowMicros = condition.window() == null ? 0 : boundUnits(condition.window());
    this.batchTables = new int[mode.maxBatch()];
    this.batchOffsets = new long[mode.maxBatch()];
    this.done = new boolean[mode.maxBatch()];
    this.sourceCounts = new int[mode.maxBatch() + 1];
    this.vectorCapacity = vectorCapacity;
    this.groupStart = new int[vectorCapacity];
    this.groupEnd = new int[vectorCapacity];
    this.tableIds = new long[graph.nodes().size()];
    long largestOffset = 0;
    for (int t = 0; t < tableIds.length; t++) {
      tableIds[t] = graph.nodes().get(t).tableId();
      largestOffset = Math.max(largestOffset, graph.nodes().get(t).maxOffset());
    }
    this.offsetBits = 64 - Long.numberOfLeadingZeros(largestOffset);
    this.sourceBits = 32 - Integer.numberOfLeadingZeros(Math.max(0, mode.maxBatch() - 1));
    int tableBits = 32 - Integer.numberOfLeadingZeros(Math.max(0, tableIds.length - 1));
    this.radixKeys = tableBits + offsetBits + sourceBits <= 63;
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
          opened.add(
              new Scan(
                  step,
                  spec,
                  direction,
                  valueColumns[step],
                  snapshot,
                  stepFactory,
                  orderedSteps ? ordered : null));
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

  /** Starts a batch of the one source; {@code table} is a graph node index. */
  public void start(int table, long offset) {
    batchTables[0] = table;
    batchOffsets[0] = offset;
    startBatch(batchTables, batchOffsets, 1);
  }

  /**
   * Starts a batch at level 0 with one entry per source {@code (tables[i], offsets[i])}, {@code i <
   * count}; the sources must be distinct and in ascending (table, offset) order, as an extend
   * visits them. {@code tables} are graph node indexes. Copies the arrays.
   */
  public void startBatch(int[] tables, long[] offsets, int count) {
    ensureOpen();
    if (count < 1 || count > mode.maxBatch()) throw new IllegalArgumentException("count");
    for (int i = 0; i < count; i++) {
      int table = tables[i];
      long offset = offsets[i];
      if (table < 0 || table >= tableIds.length) throw new IllegalArgumentException("table");
      if (offset < 0 || offset > graph.nodes().get(table).maxOffset())
        throw new IllegalArgumentException("offset");
      if (i > 0 && (table < tables[i - 1] || (table == tables[i - 1] && offset <= offsets[i - 1])))
        throw new IllegalArgumentException("sources: not ascending and distinct");
    }
    if (tables != batchTables) System.arraycopy(tables, 0, batchTables, 0, count);
    if (offsets != batchOffsets) System.arraycopy(offsets, 0, batchOffsets, 0, count);
    java.util.Arrays.fill(done, 0, count, false);
    batchSize = count;
    largestLevel = count;
    sourceRuns += count;
    batches++;
    level = 0;
    parity = 0;
    emissions.size = 0;
    ordered.size = 0;
    Level current = levelBuffers[0];
    current.size = 0;
    current.ensure(count);
    for (int i = 0; i < count; i++) current.append(batchTables[i], batchOffsets[i], i, 0, 0, 1, 0);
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
          if (orderedSteps && level > 0) range(current, from, end, count, offset);
          groupStart[count] = from;
          groupEnd[count] = end;
          count++;
        }
        from = end;
      }
      if (count > 0 && !expand(current, next, (int) table, count, control)) return false;
    }
    merge(next);
    if (dominance) dropDominated(next);
    parity ^= 1;
    level++;
    levels++;
    totalEntries += next.size;
    markEmissions(next);
    if (level >= mode.minLevel()) recordEmissions(next);
    largestLevel = Math.max(largestLevel, next.size);
    return next.size > 0;
  }

  /**
   * Appends the passing entries of the level just computed to the emission buffer. Under {@code
   * DISTINCT_SOURCES} a source emits once and its entries leave the level, so its search ends.
   */
  private void recordEmissions(Level entries) {
    emissions.ensure(emissions.size + entries.size);
    boolean sources = mode.form() == ResultForm.DISTINCT_SOURCES;
    int out = 0;
    for (int i = 0; i < entries.size; i++) {
      int source = (int) entries.get(SOURCE, i);
      if ((entries.get(FLAGS, i) & EMITS) != 0 && !done[source]) {
        emissions.appendEmission(
            source,
            entries.get(TABLE, i),
            entries.get(OFFSET, i),
            marked ? 1 : entries.get(MULTIPLICITY, i),
            level);
        if (sources) {
          done[source] = true;
          completedEarly++;
        }
      }
    }
    if (!sources) return;
    for (int i = 0; i < entries.size; i++) {
      if (done[(int) entries.get(SOURCE, i)]) continue;
      if (out != i) entries.copy(i, out);
      out++;
    }
    entries.size = out;
  }

  /**
   * Orders the batch's emissions by source, keeping level and entry order within a source: a stable
   * counting sort over the batch's source indexes.
   */
  public void finishBatch() {
    ensureOpen();
    int n = emissions.size;
    java.util.Arrays.fill(sourceCounts, 0, batchSize + 1, 0);
    for (int i = 0; i < n; i++) sourceCounts[(int) emissions.get(EMITTED_SOURCE, i) + 1]++;
    for (int s = 0; s < batchSize; s++) sourceCounts[s + 1] += sourceCounts[s];
    ordered.ensure(n);
    for (int i = 0; i < n; i++) {
      int to = sourceCounts[(int) emissions.get(EMITTED_SOURCE, i)]++;
      for (int c = 0; c < EMISSION_COLUMNS; c++) ordered.put(c, to, emissions.get(c, i));
    }
    ordered.size = n;
  }

  /** The emissions of the finished batch, in source, level and entry order. */
  public int emissionCount() {
    return ordered.size;
  }

  /** The batch index of emission {@code i}'s source. */
  public int emittedSource(int i) {
    return (int) ordered.get(EMITTED_SOURCE, i);
  }

  /** The graph node index of emission {@code i}'s node. */
  public int emittedTable(int i) {
    return (int) ordered.get(EMITTED_TABLE, i);
  }

  public long emittedOffset(int i) {
    return ordered.get(EMITTED_OFFSET, i);
  }

  /** The walks emission {@code i} stands for: 1 under a distinct result form. */
  public long emittedMultiplicity(int i) {
    return ordered.get(EMITTED_MULTIPLICITY, i);
  }

  /** The path length of emission {@code i}. */
  public int emittedLevel(int i) {
    return (int) ordered.get(EMITTED_LEVEL, i);
  }

  /**
   * The source count of the next batch after one of {@code current} sources: half when the batch's
   * largest level passed the entry cap, twice when it stayed below a quarter of it, at most {@code
   * max}.
   */
  public int nextBatchSize(int current, int max) {
    if (largestLevel > entryCap && current > 1) {
      batchSplits++;
      return current / 2;
    }
    if (largestLevel < entryCap / 4) return Math.min(max, current * 2);
    return Math.min(max, current);
  }

  /**
   * The hull of the next values that can pass for the entries {@code [from, end)} of bound node
   * {@code node}: the order, the gap and, where it prunes, the window each bound the next value
   * from the entry's state; the node's range is the union of its entries' ranges. Every read edge
   * is still tested against every entry, so a range only has to contain the passing values.
   * Null-valued entries never extend under a pairwise condition.
   */
  private void range(Level current, int from, int end, int position, long node) {
    long low = Long.MAX_VALUE;
    long high = Long.MIN_VALUE;
    for (int i = from; i < end; i++) {
      if ((current.get(FLAGS, i) & LAST_NULL) != 0) continue;
      long last = current.get(LAST, i);
      long entryLow = Long.MIN_VALUE;
      long entryHigh = Long.MAX_VALUE;
      boolean reversed = condition.reversed();
      Comparison order = condition.order();
      if (order != null) {
        // Path order compares next <op> previous; a reversed walk's edge is the path's previous.
        boolean edgeAbove = reversed ? upper(order) : !upper(order);
        boolean strict = order == Comparison.GREATER || order == Comparison.LESS;
        if (edgeAbove) entryLow = strict ? saturatingAdd(last, 1) : last;
        else entryHigh = strict ? saturatingAdd(last, -1) : last;
      }
      IntervalBound gap = condition.gap();
      if (gap != null) {
        // Forward: edge - last <op> g; reversed: last - edge <op> g.
        long bound = reversed ? saturatingAdd(last, -gapMicros) : saturatingAdd(last, gapMicros);
        boolean edgeBelow = reversed != upper(gap.comparison());
        boolean strict =
            gap.comparison() == Comparison.LESS || gap.comparison() == Comparison.GREATER;
        if (edgeBelow) entryHigh = Math.min(entryHigh, strict ? saturatingAdd(bound, -1) : bound);
        else entryLow = Math.max(entryLow, strict ? saturatingAdd(bound, 1) : bound);
      }
      if (windowPrunes) {
        long first = current.get(FIRST, i);
        IntervalBound window = condition.window();
        boolean strict = window.comparison() == Comparison.LESS;
        // Forward: edge - first < w; reversed: first - edge < w.
        if (reversed) {
          long bound = saturatingAdd(first, -windowMicros);
          entryLow = Math.max(entryLow, strict ? saturatingAdd(bound, 1) : bound);
        } else {
          long bound = saturatingAdd(first, windowMicros);
          entryHigh = Math.min(entryHigh, strict ? saturatingAdd(bound, -1) : bound);
        }
      }
      low = Math.min(low, entryLow);
      high = Math.max(high, entryHigh);
    }
    boundNodes[position] = node;
    rangeLows[position] = low;
    rangeHighs[position] = high;
  }

  /** {@code a + b}, saturated at the {@code long} range. */
  private static long saturatingAdd(long a, long b) {
    long sum = a + b;
    if (((a ^ sum) & (b ^ sum)) < 0) return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    return sum;
  }

  /**
   * The bound in value units: days for {@code DATE} values; for {@code TIMESTAMP} values the
   * interval's normalized key in microseconds, saturated: one month is 30 days and one day 24
   * hours, as {@link IntervalMath#compare} orders intervals, so a timestamp difference passes
   * exactly when its microseconds compare so with this value.
   */
  private long boundUnits(IntervalBound bound) {
    if (condition.values() == Values.DATE) return bound.micros();
    long months = (int) bound.word0();
    long days = bound.word0() >> 32;
    java.math.BigInteger total =
        java.math.BigInteger.valueOf(months)
            .multiply(java.math.BigInteger.valueOf(IntervalMath.DAYS_PER_MONTH))
            .add(java.math.BigInteger.valueOf(days))
            .multiply(java.math.BigInteger.valueOf(IntervalMath.MICROS_PER_DAY))
            .add(java.math.BigInteger.valueOf(bound.micros()));
    if (total.bitLength() >= 64) return total.signum() < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    return total.longValue();
  }

  /** The access path of the steps' temporal adjacency, or {@code null} without ordered steps. */
  public String adjacencyAccessPath() {
    for (Scan scan : scans) {
      if (scan.window != null) return scan.window.accessPath();
    }
    return null;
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
      if (scan.window != null) {
        if (level == 0) {
          scan.window.clearNodeRanges();
        } else {
          scan.window.setNodeRanges(boundNodes, rangeLows, rangeHighs, count, vectorCapacity);
        }
      }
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
      long value = valid ? (scan.wide ? get(values, row) : values.getAtIndex(LE_INT, row)) : 0;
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
        next.append(
            targetTable,
            target,
            current.get(SOURCE, e),
            0,
            0,
            current.get(MULTIPLICITY, e),
            LAST_NULL);
        return;
      }
      // Only the window reads the first value; without one, states that differ only there merge.
      first = condition.window() == null ? 0 : value;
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
        targetTable,
        target,
        current.get(SOURCE, e),
        first,
        value,
        current.get(MULTIPLICITY, e),
        valid ? 0 : LAST_NULL);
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

  private boolean differencePasses(IntervalBound bound, long left, long right) {
    // DATE days are widened 32-bit values, so their difference fits a long.
    if (condition.values() == Values.DATE)
      return compare(bound.comparison(), Long.compare(left - right, bound.micros()));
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

  /**
   * Sorts by (table, offset, source, first, last, flags) and merges equal states. A marked extend
   * reads no multiplicity, so its entries keep multiplicity 1 and never overflow.
   */
  private void merge(Level entries) {
    int n = entries.size;
    if (n < 2) return;
    if (n < radixMinEntries || !radixKeys) {
      entries.sort();
    } else {
      radixSort(entries);
    }
    int out = 0;
    for (int i = 1; i < n; i++) {
      if (entries.sameState(out, i)) {
        if (!marked)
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

  /**
   * Sorts {@code entries} in {@link Level#compare} order: a stable LSD radix sort of the packed
   * (table, offset, source) keys with their entry indexes, then each run of equal keys ordered by
   * the state values, then every column gathered into {@link #sorted}, which takes the place of the
   * level's buffer. The packed key is injective because offsets are validated against their table's
   * largest offset and sources are batch indexes.
   */
  private void radixSort(Level entries) {
    int n = entries.size;
    sortScratch.ensure(n);
    long min = Long.MAX_VALUE;
    long max = Long.MIN_VALUE;
    for (int i = 0; i < n; i++) {
      long key = sortKey(entries, i);
      sortScratch.put(SORT_KEY, i, key);
      sortScratch.put(SORT_INDEX, i, i);
      min = Math.min(min, key);
      max = Math.max(max, key);
    }
    int keyBits = 64 - Long.numberOfLeadingZeros(max - min);
    boolean swapped = false;
    for (int shift = 0; shift < keyBits; shift += RADIX_BITS) {
      if (swapped) {
        radixPass(n, min, shift, SORT_KEY_OUT, SORT_INDEX_OUT, SORT_KEY, SORT_INDEX);
      } else {
        radixPass(n, min, shift, SORT_KEY, SORT_INDEX, SORT_KEY_OUT, SORT_INDEX_OUT);
      }
      swapped = !swapped;
    }
    int keys = swapped ? SORT_KEY_OUT : SORT_KEY;
    int indexes = swapped ? SORT_INDEX_OUT : SORT_INDEX;
    sortEqualKeyRuns(entries, n, keys, indexes);
    gatherSorted(entries, n, indexes);
  }

  private long sortKey(Level entries, int i) {
    long node = (entries.get(TABLE, i) << offsetBits) | entries.get(OFFSET, i);
    return (node << sourceBits) | entries.get(SOURCE, i);
  }

  /** One stable counting pass over the digit of {@code key - min} at {@code shift}. */
  private void radixPass(
      int n, long min, int shift, int keysIn, int indexesIn, int keysOut, int indexesOut) {
    int[] counts = radixCounts;
    int mask = counts.length - 1;
    java.util.Arrays.fill(counts, 0);
    for (int i = 0; i < n; i++)
      counts[(int) ((sortScratch.get(keysIn, i) - min) >>> shift) & mask]++;
    int sum = 0;
    for (int d = 0; d < counts.length; d++) {
      int count = counts[d];
      counts[d] = sum;
      sum += count;
    }
    for (int i = 0; i < n; i++) {
      long key = sortScratch.get(keysIn, i);
      int at = counts[(int) ((key - min) >>> shift) & mask]++;
      sortScratch.put(keysOut, at, key);
      sortScratch.put(indexesOut, at, sortScratch.get(indexesIn, i));
    }
  }

  /** Orders every run of equal packed keys by the state values, as {@link Level#compare} does. */
  private void sortEqualKeyRuns(Level entries, int n, int keys, int indexes) {
    int from = 0;
    while (from < n) {
      long key = sortScratch.get(keys, from);
      int end = from + 1;
      while (end < n && sortScratch.get(keys, end) == key) end++;
      if (end - from > INSERTION_MAX) {
        heapSortIndexes(entries, indexes, from, end);
      } else if (end - from > 1) {
        insertionSortIndexes(entries, indexes, from, end);
      }
      from = end;
    }
  }

  private void insertionSortIndexes(Level entries, int indexes, int from, int end) {
    for (int i = from + 1; i < end; i++) {
      long moving = sortScratch.get(indexes, i);
      int j = i - 1;
      while (j >= from && entries.compare((int) sortScratch.get(indexes, j), (int) moving) > 0) {
        sortScratch.put(indexes, j + 1, sortScratch.get(indexes, j));
        j--;
      }
      sortScratch.put(indexes, j + 1, moving);
    }
  }

  private void heapSortIndexes(Level entries, int indexes, int from, int end) {
    int count = end - from;
    for (int root = count / 2 - 1; root >= 0; root--)
      siftIndexes(entries, indexes, from, root, count);
    for (int last = count - 1; last > 0; last--) {
      long top = sortScratch.get(indexes, from);
      sortScratch.put(indexes, from, sortScratch.get(indexes, from + last));
      sortScratch.put(indexes, from + last, top);
      siftIndexes(entries, indexes, from, 0, last);
    }
  }

  private void siftIndexes(Level entries, int indexes, int from, int root, int count) {
    while (true) {
      int child = 2 * root + 1;
      if (child >= count) return;
      if (child + 1 < count
          && entries.compare(
                  (int) sortScratch.get(indexes, from + child),
                  (int) sortScratch.get(indexes, from + child + 1))
              < 0) child++;
      long rootIndex = sortScratch.get(indexes, from + root);
      long childIndex = sortScratch.get(indexes, from + child);
      if (entries.compare((int) rootIndex, (int) childIndex) >= 0) return;
      sortScratch.put(indexes, from + root, childIndex);
      sortScratch.put(indexes, from + child, rootIndex);
      root = child;
    }
  }

  /** Writes the entries in sorted order into {@link #sorted} and exchanges the two buffers. */
  private void gatherSorted(Level entries, int n, int indexes) {
    sorted.ensure(n);
    for (int c = 0; c < COLUMNS; c++) {
      for (int i = 0; i < n; i++)
        sorted.put(c, i, entries.get(c, (int) sortScratch.get(indexes, i)));
    }
    sorted.size = n;
    entries.exchange(sorted);
  }

  /**
   * Drops every entry another entry of its (node, source) group dominates: at least as good in both
   * state values under their preferences, and equal where the preference is {@code EQUAL}. The
   * level is sorted, and equal states merged, so within a group the entries run in ascending order
   * of the sort's leading value; the sweep visits them from the preferred end and keeps an entry
   * only when no earlier one is as good. Null-valued entries take no part. Order is kept, so the
   * emissions of the survivors keep their positions.
   */
  private void dropDominated(Level entries) {
    int n = entries.size;
    int from = 0;
    while (from < n) {
      int end = from + 1;
      while (end < n
          && entries.get(TABLE, end) == entries.get(TABLE, from)
          && entries.get(OFFSET, end) == entries.get(OFFSET, from)
          && entries.get(SOURCE, end) == entries.get(SOURCE, from)) end++;
      if (end - from > 1) markDominated(entries, from, end);
      from = end;
    }
    int out = 0;
    for (int i = 0; i < n; i++) {
      if ((entries.get(FLAGS, i) & DOMINATED) != 0) {
        dominated++;
        continue;
      }
      if (out != i) entries.copy(i, out);
      out++;
    }
    entries.size = out;
  }

  /**
   * Marks the dominated entries of one group {@code [from, end)}. The sort's leading coordinate
   * (first, or last when {@link #lastBeforeFirst}) forms runs of equal values; the trailing one is
   * ascending within a run. A run's best trailing value dominates the rest of its run; across runs,
   * an entry is dominated when an earlier visited run held a trailing value at least as good,
   * unless the leading coordinate must be equal.
   */
  private void markDominated(Level entries, int from, int end) {
    int leading = lastBeforeFirst ? LAST : FIRST;
    int trailing = lastBeforeFirst ? FIRST : LAST;
    Preference leadingPreference = lastBeforeFirst ? lastPreference : firstPreference;
    Preference trailingPreference = lastBeforeFirst ? firstPreference : lastPreference;
    if (trailingPreference == Preference.EQUAL || trailingPreference == Preference.FREE) return;
    boolean crossRuns = leadingPreference == Preference.LOW || leadingPreference == Preference.HIGH;
    boolean backwards = leadingPreference == Preference.HIGH;
    boolean lowTrailing = trailingPreference == Preference.LOW;
    boolean haveBest = false;
    long best = 0;
    int runStart = backwards ? end - 1 : from;
    while (backwards ? runStart >= from : runStart < end) {
      int runEnd = runStart;
      long value = entries.get(leading, runStart);
      // [low, high] is the run in array order.
      int low = runStart;
      int high = runStart;
      if (backwards) {
        while (low - 1 >= from && entries.get(leading, low - 1) == value) low--;
        runEnd = low - 1;
      } else {
        while (high + 1 < end && entries.get(leading, high + 1) == value) high++;
        runEnd = high + 1;
      }
      boolean first = true;
      long runBest = 0;
      for (int k = 0; k <= high - low; k++) {
        int i = lowTrailing ? low + k : high - k;
        if ((entries.get(FLAGS, i) & LAST_NULL) != 0) continue;
        long trailingValue = entries.get(trailing, i);
        boolean beaten =
            !first || (haveBest && (lowTrailing ? best <= trailingValue : best >= trailingValue));
        if (beaten) entries.put(FLAGS, i, entries.get(FLAGS, i) | DOMINATED);
        if (first) {
          runBest = trailingValue;
          first = false;
        }
      }
      if (crossRuns && !first) {
        if (!haveBest || (lowTrailing ? runBest < best : runBest > best)) best = runBest;
        haveBest = true;
      }
      runStart = runEnd;
    }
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

  /** Batches started. */
  public long sourceBatches() {
    return batches;
  }

  /** Batches after which the next one took half as many sources. */
  public long batchSplits() {
    return batchSplits;
  }

  /** Entries dropped because another entry of their level, source and node dominated them. */
  public long dominatedEntries() {
    return dominated;
  }

  /** Sources of a {@code DISTINCT_SOURCES} extend whose search stopped at their first emission. */
  public long sourcesCompletedEarly() {
    return completedEarly;
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    try {
      for (Scan scan : scans) scan.close();
      for (Level buffer : levelBuffers) buffer.close();
      emissions.close();
      ordered.close();
      sortScratch.close();
      sorted.close();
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

  /** Column-major long arrays in one grown allocation: a level's entries, or emissions. */
  private final class Level {
    final int columns;
    ScratchBuffers.Allocation allocation;
    MemorySegment data;
    int size, capacity;

    Level(int columns) {
      this.columns = columns;
    }

    void ensure(int required) {
      if (required <= capacity) return;
      int grown = capacity == 0 ? 64 : capacity;
      while (grown < required) grown = Math.multiplyExact(grown, 2);
      long bytes = Math.multiplyExact(Math.multiplyExact((long) grown, columns), Long.BYTES);
      ScratchBuffers.Allocation replacement =
          capacity == 0
              ? ScratchBuffers.allocate(bytes, governor, scope)
              : ScratchBuffers.allocateGrown(bytes, governor, scope);
      MemorySegment target = replacement.segment();
      if (size > 0)
        for (int c = 0; c < columns; c++)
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

    void append(
        long table,
        long offset,
        long source,
        long first,
        long last,
        long multiplicity,
        long flags) {
      int i = size++;
      put(TABLE, i, table);
      put(OFFSET, i, offset);
      put(SOURCE, i, source);
      put(FIRST, i, first);
      put(LAST, i, last);
      put(MULTIPLICITY, i, multiplicity);
      put(FLAGS, i, flags);
    }

    void appendEmission(long source, long table, long offset, long multiplicity, long length) {
      int i = size++;
      put(EMITTED_SOURCE, i, source);
      put(EMITTED_TABLE, i, table);
      put(EMITTED_OFFSET, i, offset);
      put(EMITTED_MULTIPLICITY, i, multiplicity);
      put(EMITTED_LEVEL, i, length);
    }

    /** Exchanges buffers and sizes with {@code other}, a level of the same columns. */
    void exchange(Level other) {
      ScratchBuffers.Allocation allocation = this.allocation;
      MemorySegment data = this.data;
      int size = this.size;
      int capacity = this.capacity;
      this.allocation = other.allocation;
      this.data = other.data;
      this.size = other.size;
      this.capacity = other.capacity;
      other.allocation = allocation;
      other.data = data;
      other.size = size;
      other.capacity = capacity;
    }

    void copy(int from, int to) {
      for (int c = 0; c < columns; c++) put(c, to, get(c, from));
    }

    boolean sameState(int a, int b) {
      return get(TABLE, a) == get(TABLE, b)
          && get(OFFSET, a) == get(OFFSET, b)
          && get(SOURCE, a) == get(SOURCE, b)
          && get(FIRST, a) == get(FIRST, b)
          && get(LAST, a) == get(LAST, b)
          && get(FLAGS, a) == get(FLAGS, b);
    }

    int compare(int a, int b) {
      int c = Long.compare(get(TABLE, a), get(TABLE, b));
      if (c != 0) return c;
      c = Long.compare(get(OFFSET, a), get(OFFSET, b));
      if (c != 0) return c;
      c = Long.compare(get(SOURCE, a), get(SOURCE, b));
      if (c != 0) return c;
      int leading = lastBeforeFirst ? LAST : FIRST;
      int trailing = lastBeforeFirst ? FIRST : LAST;
      c = Long.compare(get(leading, a), get(leading, b));
      if (c != 0) return c;
      c = Long.compare(get(trailing, a), get(trailing, b));
      return c != 0 ? c : Long.compare(get(FLAGS, a), get(FLAGS, b));
    }

    void swap(int a, int b) {
      for (int c = 0; c < columns; c++) {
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
    TemporalAdjacencyWindow window;
    final int source, target, valueColumn;

    /** Whether the value column is 64-bit; otherwise a 32-bit column widened on read. */
    boolean wide;

    Scan(
        int stepIndex,
        RecursiveGraph.RelStep spec,
        RelDirection direction,
        int valueColumn,
        ReadSnapshot snapshot,
        EdgeStepFactory factory,
        OrderedSteps ordered) {
      source = direction == RelDirection.FWD ? spec.sourceTable() : spec.targetTable();
      target = direction == RelDirection.FWD ? spec.targetTable() : spec.sourceTable();
      this.valueColumn = valueColumn;
      try {
        if (ordered != null) window = new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL);
        scan =
            spec.table()
                .scan(
                    snapshot,
                    direction,
                    spec.columns(),
                    null,
                    null,
                    window,
                    new GovernedMemory(governor, scope));
        if (valueColumn < 1
            || valueColumn >= spec.columns().size()
            || scan.vectorLayouts().get(valueColumn).form() != VectorLayout.Form.FIXED_WIDTH
            || (scan.vectorLayouts().get(valueColumn).byteWidth() != 8
                && scan.vectorLayouts().get(valueColumn).byteWidth() != 4))
          throw new IllegalArgumentException(
              "valueColumn: expected fixed-width 32- or 64-bit property");
        wide = scan.vectorLayouts().get(valueColumn).byteWidth() == 8;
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
        if (window != null) {
          // Pinned until the search closes; unavailable, it reads every edge.
          ordered
              .store()
              .attach(
                  new TemporalAdjacencyKey(
                      spec.table().relTableId(), direction, spec.columns().get(valueColumn)),
                  spec.table(),
                  snapshot,
                  ordered.cancellation(),
                  window);
        }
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
        if (window != null) window.close();
      }
    }
  }
}
