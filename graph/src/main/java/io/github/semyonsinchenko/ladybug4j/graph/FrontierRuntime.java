package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_INT;
import static io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Execution-global owner of reusable frontier, node-state, scan and contribution buffers. Close
 * after all borrowed level jobs finish; close is idempotent. Sources and snapshots are borrowed. A
 * runtime is driven by one coordinator and cannot execute concurrent runs.
 *
 * <p>Native counterpart: GDSFrontier and FrontierMorselDispatcher. Sparse levels execute inline;
 * dense levels expand into exclusive slot outboxes and apply through exclusive target partitions.
 * No target update needs a per-edge atomic. Steady-state runtime code allocates no heap per batch,
 * entry or edge; dispatch has an allowance of 1024 heap bytes per submitted job for executor
 * shells. One inline round counts as one job. Borrowed scans may additionally allocate up to {@code
 * DataChunkPool.borrowShellBudgetBytes(neighbour vector count)} per neighbour batch. Callback and
 * executor implementations must satisfy their own allocation budgets.
 *
 * <p>A first-visit run may expand a level bottom-up ({@link #chooseDirections}): every node no
 * earlier level reached scans its own lists and takes the first neighbour of the level as its one
 * parent, instead of the level's entries scanning theirs. The levels are the same in both
 * directions; only the parent records differ (one per node instead of every edge of its level).
 */
public final class FrontierRuntime implements AutoCloseable {
  public static final int DEFAULT_SPARSE_THRESHOLD = 1000;

  /** How the levels of a first-visit run choose between top-down and bottom-up expansion. */
  public enum Direction {
    /** Every level expands from its entries. */
    TOP_DOWN,
    /**
     * A level expands bottom-up when the unvisited nodes and their list entries are fewer than the
     * level's own list entries, counted exactly from per-node degrees.
     */
    PER_LEVEL,
    /** Every level that may expand bottom-up does: a test seam for equality with top-down. */
    BOTTOM_UP
  }

  private static final long STAMP_STRIDE = 1L << 31;

  /**
   * Node arrays are zeroed lazily, one page of {@code 1 << PAGE_SHIFT} offsets on its first touch,
   * so a run that reaches few nodes zeroes (and faults in) only their pages, not the whole table.
   */
  private static final int PAGE_SHIFT = 9;

  private static final long RECORD_POSITION_MASK = (1L << 40) - 1;
  private static final int MAX_RECORD_BUFFERS = 1 << 23;
  private final RecursiveGraph graph;
  private final RecursiveRun policy;
  private final boolean recordParents;
  private final long[] relTableIds;
  private final PathEnumerator enumerator;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final Node[] nodes;
  private final int[] nodeOrder;
  private final long[] tableIds;
  private boolean bitmapsDirty;
  private boolean buildingDense;
  private long buildingEntries;
  private long bitmapWordsTouched;
  private long neighbourBatches;
  private final List<List<List<MemorySegment>>> stateViews = new ArrayList<>(2);
  private final Slot[] slots;
  private final int[] partitionTable;
  private final long[] partitionStart;
  private final long[] partitionEnd;
  private final long[] morselBase;
  private final long[] morselSize;
  private final long morselCount;
  private final ScratchBuffers.Allocation sparseAllocation;
  private final MemorySegment[] sparseTable = new MemorySegment[2];
  private final MemorySegment[] sparseOffset = new MemorySegment[2];
  private final AtomicLong cursor = new AtomicLong();
  private final LevelJob expandJob = this::expand;
  private final LevelJob applyJob = this::apply;
  private final LevelJob bottomUpJob = this::expandBottomUp;

  /**
   * Whether a level may expand bottom-up: a first-visit run without multiplicity, state slots or
   * edge steps whose every relationship step scans both directions, so each top-down scan has a
   * mirror that reads the same edges from the other end.
   */
  private final boolean bottomUpCapable;

  private Direction direction = Direction.TOP_DOWN;
  // Per-node degree over every scan leaving the node, by graph node table; built at the first run
  // that may go bottom-up and kept for the runtime's life.
  private ScratchBuffers.Allocation degreeAllocation;
  private MemorySegment[] degrees;
  private long totalEdges, totalNodes, visitedEdges, visitedNodes, frontierEdges;
  private boolean bottomUp;
  private long bottomUpLevels;
  private long epoch;
  private long stamp;
  private int level;

  /**
   * The nodes a level above the sources may expand from, by graph node table, or {@code null} for
   * every node: a shortest-path search with a node predicate reaches a failing node as a
   * destination but never continues through it.
   */
  private io.github.semyonsinchenko.ladybug4j.storage.SemiMask[] expansionMask;

  private int parity;
  private long entries;
  private boolean dense;
  private boolean closed;
  private boolean running;
  private volatile boolean stopped;
  private IterationControl control;
  private long sourceRuns, levels, totalEntries, edgesScanned, stepCalls, rowsIn, rowsOut;
  private long denseSwitches, inlineLevels, dispatchedLevels;
  private final int stateCount;
  // The rows of every bound and neighbour batch, a power of two: the execution's vector capacity.
  private final int vectorCapacity;
  // Last recording run's single source, for the zero-length path of a zero lower bound.
  private int sourceTable = -1;
  private long sourceOffset;
  private boolean sourceSelected;

  /**
   * Allocates reusable state for {@code slotCount} workers. The optional factory runs once for each
   * slot's directional scan and receives that scan's neighbour chunk, including gathered state
   * columns; {@code step} is the index in {@link RecursiveGraph#steps()} the scan belongs to. An
   * AutoCloseable step is closed with its scan. Passing null disables the hook.
   *
   * <p>A recording run requires every step to project relationship column 1 ({@code _ID}) and
   * accepts exactly one selected source per {@link #run}; a non-recording run pays nothing for the
   * parent buffers.
   *
   * <p>{@code vectorCapacity}, a power of two, is the row capacity of every bound and neighbour
   * batch, the execution's vector capacity; the step factory's neighbour chunks have it.
   */
  public FrontierRuntime(
      RecursiveGraph graph,
      RecursiveRun policy,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      int slotCount,
      int vectorCapacity,
      EdgeStepFactory stepFactory) {
    this.graph = Objects.requireNonNull(graph, "graph");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.recordParents = policy.recordParents();
    this.governor = Objects.requireNonNull(governor, "governor");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(snapshot, "snapshot");
    if (slotCount < 1) throw new IllegalArgumentException("slotCount");
    if (vectorCapacity < 1 || Integer.bitCount(vectorCapacity) != 1)
      throw new IllegalArgumentException("vectorCapacity: not a positive power of two");
    this.vectorCapacity = vectorCapacity;
    if (recordParents && slotCount > MAX_RECORD_BUFFERS)
      throw new IllegalArgumentException("slotCount: too large for parent records");
    relTableIds = relTableIds(graph, recordParents);
    this.scope =
        scope.createChild(
            "recursive-runtime",
            io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole.WORKER);
    stateCount = policy.stateSlots().size();
    nodes = new Node[graph.nodes().size()];
    nodeOrder = new int[nodes.length];
    tableIds = new long[nodes.length];
    for (int t = 0; t < nodes.length; t++) tableIds[t] = graph.nodes().get(t).tableId();
    for (int t = 0; t < nodes.length; t++) {
      int insert = t;
      while (insert > 0
          && graph.nodes().get(nodeOrder[insert - 1]).tableId() > graph.nodes().get(t).tableId()) {
        nodeOrder[insert] = nodeOrder[insert - 1];
        insert--;
      }
      nodeOrder[insert] = t;
    }
    slots = new Slot[slotCount];
    morselBase = new long[nodes.length + 1];
    morselSize = new long[nodes.length];
    int partitions = 0;
    long morsels = 0;
    ScratchBuffers.Allocation sparse = null;
    try {
      for (int t = 0; t < nodes.length; t++) {
        long n = graph.nodes().get(t).maxOffset() + 1;
        long span = 4096;
        while (ceil(n, span) > 4L * slotCount) span = Math.multiplyExact(span, 2);
        int count = Math.toIntExact(ceil(n, span));
        nodes[t] = new Node(n, span, partitions);
        partitions = Math.addExact(partitions, count);
        long size =
            Math.max(512, Math.max(0, n - 1) / Math.max(128L, (long) slotCount * slotCount));
        size = Math.addExact(size, 63) & ~63L;
        morselBase[t] = morsels;
        morselSize[t] = size;
        morsels = Math.addExact(morsels, ceil(n, size));
      }
      morselBase[nodes.length] = morsels;
      partitionTable = new int[partitions];
      partitionStart = new long[partitions];
      partitionEnd = new long[partitions];
      for (int t = 0; t < nodes.length; t++) {
        Node node = nodes[t];
        for (long start = 0; start < node.size; start += node.span) {
          int p = node.partitionBase + (int) (start / node.span);
          partitionTable[p] = t;
          partitionStart[p] = start;
          partitionEnd[p] = Math.min(node.size, start + node.span);
        }
      }
      for (int parity = 0; parity < 2; parity++) {
        List<List<MemorySegment>> bySlot = new ArrayList<>(stateCount);
        for (int k = 0; k < stateCount; k++) {
          List<MemorySegment> byTable = new ArrayList<>(nodes.length);
          for (Node node : nodes) byTable.add(node.states[parity][k].asReadOnly());
          bySlot.add(List.copyOf(byTable));
        }
        stateViews.add(List.copyOf(bySlot));
      }
      long capacity = policy.sparseThreshold();
      sparse = ScratchBuffers.allocate(Math.multiplyExact(capacity, 24), governor, this.scope);
      for (int p = 0; p < 2; p++) {
        sparseTable[p] = sparse.segment().asSlice(p * capacity * 12, capacity * 4);
        sparseOffset[p] = sparse.segment().asSlice(p * capacity * 12 + capacity * 4, capacity * 8);
      }
      for (int s = 0; s < slots.length; s++)
        slots[s] = new Slot(s, partitions, snapshot, stepFactory);
    } catch (RuntimeException | Error failure) {
      for (Slot slot : slots) if (slot != null) slot.close();
      for (Node node : nodes) if (node != null) node.close();
      release(sparse);
      this.scope.close();
      throw failure;
    }
    sparseAllocation = sparse;
    morselCount = morsels;
    bottomUpCapable = bottomUpCapable(policy, graph, slots[0]);
    enumerator = recordParents ? new PathEnumerator(this) : null;
  }

  private static boolean bottomUpCapable(RecursiveRun policy, RecursiveGraph graph, Slot slot) {
    if (policy.activation() != Activation.FIRST_VISIT
        || policy.trackMultiplicity()
        || !policy.stateSlots().isEmpty()) return false;
    for (RecursiveGraph.RelStep step : graph.steps())
      if (step.directions().size() != 2) return false;
    for (Scan scan : slot.scans) if (scan.step != null) return false;
    return true;
  }

  /**
   * Chooses how later runs expand their levels. A run that cannot expand bottom-up (see the class
   * comment) expands top-down whatever is chosen. A bottom-up level records one parent per reached
   * node, so a caller that enumerates every shortest path keeps {@link Direction#TOP_DOWN}.
   * Coordinator only, between runs.
   */
  public void chooseDirections(Direction direction) {
    ensureOpen();
    if (running) throw new IllegalStateException("runtime is running");
    this.direction = Objects.requireNonNull(direction, "direction");
  }

  /** The levels expanded bottom-up over the runtime's life. */
  public long bottomUpLevels() {
    return bottomUpLevels;
  }

  /** Builds every node's degree over the scans leaving it, once, with the scans of slot 0. */
  private void buildDegrees() {
    long bytes = 0;
    for (Node node : nodes) bytes = Math.addExact(bytes, Math.multiplyExact(node.size, 8));
    degreeAllocation = ScratchBuffers.allocate(bytes, governor, scope);
    degrees = new MemorySegment[nodes.length];
    long position = 0;
    Slot slot = slots[0];
    MemorySegment scratch = slot.boundOffsets;
    for (int t = 0; t < nodes.length; t++) {
      Node node = nodes[t];
      MemorySegment degree = degreeAllocation.segment().asSlice(position, node.size * 8);
      position += node.size * 8;
      degree.fill((byte) 0);
      degrees[t] = degree;
      totalNodes += node.size;
      for (Scan scan : slot.scans) {
        if (scan.source != t) continue;
        for (long start = 0; start < node.size; start += vectorCapacity) {
          int count = (int) Math.min(vectorCapacity, node.size - start);
          scan.scan.degrees(start, count, scratch);
          for (int i = 0; i < count; i++) {
            long value = get(scratch, i);
            put(degree, start + i, get(degree, start + i) + value);
            totalEdges += value;
          }
        }
      }
    }
  }

  /** Whether the next level expands bottom-up. */
  private boolean expandsBottomUp() {
    if (degrees == null) return false;
    if (direction == Direction.BOTTOM_UP) return true;
    long unvisited = (totalEdges - visitedEdges) + (totalNodes - visitedNodes);
    return unvisited < frontierEdges;
  }

  private static long ceil(long n, long divisor) {
    return n / divisor + (n % divisor == 0 ? 0 : 1);
  }

  /**
   * Distinct relationship-table ids in {@link RecursiveGraph#steps()} order. A record stores this
   * index rather than the id, so the trail comparison stays a primitive int pair.
   */
  private static long[] relTableIds(RecursiveGraph graph, boolean recordParents) {
    long[] ids = new long[graph.steps().size()];
    int count = 0;
    for (RecursiveGraph.RelStep step : graph.steps()) {
      if (recordParents && !step.columns().contains(1))
        throw new IllegalArgumentException(
            "recordParents: step must project relationship column 1 (_ID)");
      long tableId = step.table().relTableId();
      boolean seen = false;
      for (int i = 0; i < count; i++) {
        if (ids[i] == tableId) {
          seen = true;
          break;
        }
      }
      if (!seen) ids[count++] = tableId;
    }
    return java.util.Arrays.copyOf(ids, count);
  }

  private int relTableIndex(long tableId) {
    for (int i = 0; i < relTableIds.length; i++) if (relTableIds[i] == tableId) return i;
    throw new IllegalArgumentException("relationship table outside recursive graph: " + tableId);
  }

  /**
   * Runs one search. Sources have IDs in column 0, optional multiplicity next, then one INT64
   * column per state slot. Sources remain borrowed and unchanged. Only selected sources activate.
   * Duplicate sources combine by the same rules as edges. Complete levels, including level 0, are
   * reported in table-index/offset order; a view expires on return from the sink.
   */
  public void run(
      DataChunk sources, LevelExecutor executor, IterationControl control, LevelSink sink) {
    ensureOpen();
    if (running) throw new IllegalStateException("runtime already running");
    if (executor.slots() != slots.length) throw new IllegalArgumentException("executor.slots");
    Objects.requireNonNull(control, "control");
    Objects.requireNonNull(sink, "sink");
    running = true;
    this.control = control;
    stopped = false;
    try {
      if (stop()) return;
      sourceRuns++;
      if (epoch == Long.MAX_VALUE / STAMP_STRIDE - 1) {
        for (Node node : nodes) {
          node.stamps.fill((byte) 0);
          if (node.visited != null) node.visited.fill((byte) 0);
          if (node.headEpoch != null) node.headEpoch.fill((byte) 0);
        }
        epoch = 0;
      }
      epoch++;
      level = 0;
      parity = 0;
      stamp = epoch * STAMP_STRIDE;
      entries = 0;
      dense = false;
      sourceTable = -1;
      sourceOffset = 0;
      sourceSelected = false;
      if (recordParents) for (Slot slot : slots) slot.parentBuffer.size = 0;
      if (bitmapsDirty) {
        for (Node node : nodes) {
          node.bits[0].fill((byte) 0);
          node.bits[1].fill((byte) 0);
          bitmapWordsTouched += node.bits[0].byteSize() / 4;
        }
        bitmapsDirty = false;
      }
      buildingDense = false;
      buildingEntries = 0;
      if (direction != Direction.TOP_DOWN && bottomUpCapable) {
        // A bottom-up level reads the stamps of every node, so every page must be zeroed.
        for (Node node : nodes) node.prepareAll();
        if (degrees == null) buildDegrees();
      }
      visitedEdges = visitedNodes = frontierEdges = 0;
      initialize(sources);
      entries = buildingEntries;
      dense = buildingDense;
      chooseRepresentation();
      while (entries > 0 && !stop()) {
        FrontierView view = new FrontierView(this, level, entries);
        levels++;
        totalEntries += entries;
        boolean more;
        try {
          more = sink.level(level, view);
        } finally {
          view.expire();
        }
        if (!more || level == policy.maxLevel() || stop()) return;
        for (Slot slot : slots) slot.reset();
        cursor.set(0);
        bottomUp = direction != Direction.TOP_DOWN && expandsBottomUp();
        if (bottomUp) bottomUpLevels++;
        if (dense) {
          dispatchedLevels++;
          executor.run(slots.length, bottomUp ? bottomUpJob : expandJob);
        } else {
          inlineLevels++;
          if (bottomUp) expandBottomUp(0);
          else expand(0);
        }
        if (stop()) return;
        cursor.set(0);
        stamp++;
        if (dense) {
          executor.run(slots.length, applyJob);
          entries = 0;
          for (Slot slot : slots) entries += slot.entries;
        } else {
          buildingDense = false;
          buildingEntries = 0;
          applySparse();
          entries = buildingEntries;
          dense = buildingDense;
        }
        if (stop()) return;
        if (degrees != null) {
          frontierEdges = 0;
          for (Slot slot : slots) frontierEdges += slot.activatedEdges;
          visitedEdges += frontierEdges;
          visitedNodes += entries;
        }
        for (Slot slot : slots) {
          edgesScanned += slot.edges;
          stepCalls += slot.stepCalls;
          rowsIn += slot.rowsIn;
          rowsOut += slot.rowsOut;
          neighbourBatches += slot.batches;
          bitmapWordsTouched += slot.bitmapWords;
        }
        parity ^= 1;
        level++;
        chooseRepresentation();
      }
    } finally {
      running = false;
    }
  }

  private void initialize(DataChunk sources) {
    int expected = 1 + (policy.trackMultiplicity() ? 1 : 0) + stateCount;
    if (sources.vectorSlots() != expected) throw new IllegalArgumentException("sources columns");
    SelectionCursor selected = slots[0].selection;
    selected.reset(sources.state().selection());
    ValueVector ids = sources.vector(0);
    int row;
    while ((row = selected.next()) >= 0) {
      if (ids.isNull(row)) throw new IllegalArgumentException("sources: null ID");
      int t = tableIndex(ids.tableIdAt(row));
      long offset = ids.offsetAt(row);
      Node node = nodes[t];
      checkOffset(node, offset);
      if (!sourceSelected) {
        sourceSelected = true;
        sourceTable = t;
        sourceOffset = offset;
      } else if (recordParents) {
        throw new IllegalArgumentException("recordParents: exactly one source per run");
      }
      if (policy.trackMultiplicity() && sources.vector(1).isNull(row))
        throw new IllegalArgumentException("sources multiplicity: null");
      long value = policy.trackMultiplicity() ? sources.vector(1).getLong(row) : 1;
      if (value < 1) throw new IllegalArgumentException("sources multiplicity");
      node.prepare(offset);
      boolean exists = get(node.stamps, offset) == stamp;
      if (!exists) {
        put(node.stamps, offset, stamp);
        if (node.visited != null) put(node.visited, offset, epoch);
        appendSparse(t, offset, 0);
        if (degrees != null) {
          long degree = get(degrees[t], offset);
          frontierEdges += degree;
          visitedEdges += degree;
          visitedNodes++;
        }
      }
      if (node.multiplicity != null)
        put(
            node.multiplicity[0],
            offset,
            exists ? sum(get(node.multiplicity[0], offset), value) : value);
      for (int k = 0; k < stateCount; k++) {
        ValueVector source = sources.vector(1 + (policy.trackMultiplicity() ? 1 : 0) + k);
        if (source.isNull(row)) throw new IllegalArgumentException("sources stateSlots: null");
        value = source.getLong(row);
        put(
            node.states[0][k],
            offset,
            exists ? combine(k, get(node.states[0][k], offset), value) : value);
      }
    }
  }

  private void chooseRepresentation() {
    if (!dense) sortSparse(parity, Math.toIntExact(entries));
  }

  /** Appends only newly activated entries; stamps already deduplicated them. */
  private void appendSparse(int table, long offset, int targetParity) {
    if (!buildingDense && buildingEntries == policy.sparseThreshold()) {
      for (long i = 0; i < buildingEntries; i++) {
        int t = sparseTable[targetParity].getAtIndex(LE_INT, i);
        bit(nodes[t].bits[targetParity], get(sparseOffset[targetParity], i));
        bitmapWordsTouched += 2;
      }
      buildingDense = true;
      bitmapsDirty = true;
      denseSwitches++;
    }
    if (buildingDense) {
      bit(nodes[table].bits[targetParity], offset);
      bitmapWordsTouched += 2;
    } else {
      sparseTable[targetParity].setAtIndex(LE_INT, buildingEntries, table);
      put(sparseOffset[targetParity], buildingEntries, offset);
    }
    buildingEntries++;
  }

  private void sortSparse(int parity, int count) {
    for (int root = count / 2 - 1; root >= 0; root--) siftSparse(parity, root, count);
    for (int end = count - 1; end > 0; end--) {
      swapSparse(parity, 0, end);
      siftSparse(parity, 0, end);
    }
  }

  private void siftSparse(int parity, int root, int count) {
    while (root < count / 2) {
      int child = root * 2 + 1;
      if (child + 1 < count && compareSparse(parity, child, child + 1) < 0) child++;
      if (compareSparse(parity, root, child) >= 0) return;
      swapSparse(parity, root, child);
      root = child;
    }
  }

  private int compareSparse(int parity, int a, int b) {
    int ta = sparseTable[parity].getAtIndex(LE_INT, a);
    int tb = sparseTable[parity].getAtIndex(LE_INT, b);
    int table = Long.compare(tableIds[ta], tableIds[tb]);
    return table != 0
        ? table
        : Long.compare(get(sparseOffset[parity], a), get(sparseOffset[parity], b));
  }

  private void swapSparse(int parity, int a, int b) {
    int table = sparseTable[parity].getAtIndex(LE_INT, a);
    long offset = get(sparseOffset[parity], a);
    sparseTable[parity].setAtIndex(LE_INT, a, sparseTable[parity].getAtIndex(LE_INT, b));
    put(sparseOffset[parity], a, get(sparseOffset[parity], b));
    sparseTable[parity].setAtIndex(LE_INT, b, table);
    put(sparseOffset[parity], b, offset);
  }

  private boolean stop() {
    return stop(control);
  }

  private boolean stop(IterationControl current) {
    if (stopped) return true;
    if (current.stopRequested()) {
      stopped = true;
      return true;
    }
    return false;
  }

  private void expand(int slotIndex) {
    Slot slot = slots[slotIndex];
    IterationControl current = control.forSlot(slotIndex);
    long claim;
    if (!dense) {
      if (stop(current)) return;
      // Sparse offsets are sorted by table then offset; batch only one table at a time.
      int from = 0;
      while (from < entries && !stop(current)) {
        int table = sparseTable[parity].getAtIndex(LE_INT, from);
        io.github.semyonsinchenko.ladybug4j.storage.SemiMask mask = expandable(table);
        int count = 0;
        while (from < entries
            && count < vectorCapacity
            && sparseTable[parity].getAtIndex(LE_INT, from) == table) {
          long offset = get(sparseOffset[parity], from++);
          if (mask == null || mask.isMasked(offset)) put(slot.boundOffsets, count++, offset);
        }
        if (count > 0) expandBound(slot, table, count, current);
      }
      return;
    }
    while (!stop(current) && (claim = cursor.getAndIncrement()) < morselCount) {
      int t = 0;
      while (claim >= morselBase[t + 1]) t++;
      Node node = nodes[t];
      io.github.semyonsinchenko.ladybug4j.storage.SemiMask mask = expandable(t);
      long start = (claim - morselBase[t]) * morselSize[t];
      long end = Math.min(node.size, start + morselSize[t]);
      int count = 0;
      for (long w = start >>> 6; w < ceil(end, 64); w++) {
        long word = get(node.bits[parity], w);
        slot.bitmapWords++;
        while (word != 0) {
          long offset = (w << 6) + Long.numberOfTrailingZeros(word);
          word &= word - 1;
          if (mask != null && !mask.isMasked(offset)) continue;
          put(slot.boundOffsets, count++, offset);
          if (count == vectorCapacity) {
            expandBound(slot, t, count, current);
            if (stop(current)) return;
            count = 0;
          }
        }
      }
      if (count > 0) expandBound(slot, t, count, current);
    }
  }

  /**
   * Restricts expansion above the sources to the nodes {@code mask} admits, one entry per graph
   * node table ({@code null} entries admit every node of their table); {@code null} lifts the
   * restriction. Coordinator only, between runs.
   */
  public void expandOnly(io.github.semyonsinchenko.ladybug4j.storage.SemiMask[] mask) {
    ensureOpen();
    if (running) throw new IllegalStateException("runtime is running");
    if (mask != null && mask.length != nodes.length)
      throw new IllegalArgumentException("mask: one entry per graph node table");
    expansionMask = mask;
  }

  /** The expansion mask of {@code table} at the current level, or {@code null} for every node. */
  private io.github.semyonsinchenko.ladybug4j.storage.SemiMask expandable(int table) {
    return level == 0 || expansionMask == null ? null : expansionMask[table];
  }

  private void expandBound(Slot slot, int table, int count, IterationControl current) {
    slot.bound.selectAll(count);
    slot.bound.vector(0).setBaseAndCount(0, count);
    final long boundTableId = tableIds[table];
    for (int i = 0; i < count; i++) put(slot.boundTables, i, boundTableId);
    for (int s = 0; s < slot.scans.length; s++) {
      Scan scan = slot.scans[s];
      if (scan.source != table || stop(current)) continue;
      scan.scan.init(slot.bound.vector(0));
      int rows;
      while (!stop(current) && (rows = scan.scan.next(scan.neighbours)) >= 0) {
        if (stop(current)) return;
        slot.edges += rows;
        slot.batches++;
        PackedChildSlices slices = scan.neighbours.state().packedSlices();
        // parentByChild is bounded reusable scratch, not an array per batch.
        MemorySegment parentRows = slot.parentRows;
        for (int p = 0; p < slices.parentCount(); p++) {
          int parent = slices.parentPosition(p);
          long begin = slices.parentChildStart(p);
          long end = begin + slices.parentChildCount(p);
          for (long r = begin; r < end; r++) parentRows.setAtIndex(LE_INT, r, parent);
        }
        if (stateCount != 0) {
          for (int k = 0; k < stateCount; k++) {
            MemorySegment source = nodes[table].states[parity][k];
            MemorySegment output = scan.neighbours.vector(scan.stateColumn + k).dataSnapshot();
            for (int r = 0; r < rows; r++)
              put(output, r, get(source, get(slot.boundOffsets, parentRows.getAtIndex(LE_INT, r))));
          }
        }
        slot.rowsIn += rows;
        if (scan.step != null) {
          slot.stepCalls++;
          if (!scan.step.refine(scan.neighbours)) continue;
        }
        slot.rowsOut += scan.neighbours.state().selection().selectedCount();
        slot.selection.reset(scan.neighbours.state().selection());
        MemorySegment targets = scan.neighbours.vector(0).idOffsetData();
        MemorySegment targetTables = scan.neighbours.vector(0).tableIdData();
        for (int k = 0; k < stateCount; k++) {
          var spec = policy.stateSlots().get(k);
          ValueVector vector =
              scan.neighbours.vector(
                  spec.source() == SlotSource.CARRY ? scan.stateColumn + k : spec.edgeColumn());
          slot.edgeValues[k] = vector.dataSnapshot();
          slot.edgeValidity[k] =
              vector.layout().nullable() ? vector.validityForCopy() : MemorySegment.NULL;
        }
        int row;
        Node target = nodes[scan.target];
        final long targetTableId = tableIds[scan.target];
        final MemorySegment edgeOffsets = recordParents ? scan.edgeOffsets : null;
        while ((row = slot.selection.next()) >= 0) {
          if (get(targetTables, row) != targetTableId)
            throw new IllegalArgumentException("neighbour tableId");
          long offset = get(targets, row);
          checkOffset(target, offset);
          boolean valid = true;
          for (int k = 0; k < stateCount; k++) {
            MemorySegment validity = slot.edgeValidity[k];
            if (validity.byteSize() != 0
                && (validity.get(java.lang.foreign.ValueLayout.JAVA_BYTE, row >>> 3)
                        & (1 << (row & 7)))
                    == 0) {
              valid = false;
              break;
            }
          }
          if (!valid) continue;
          long parentOffset =
              recordParents || policy.trackMultiplicity()
                  ? get(slot.boundOffsets, parentRows.getAtIndex(LE_INT, row))
                  : 0;
          int partition = target.partitionBase + (int) (offset >>> target.partitionShift);
          Bucket bucket = slot.buckets[partition];
          if (bucket.size == 0) slot.touched[slot.touchedCount++] = partition;
          bucket.ensure();
          int index = bucket.size++;
          bucket.peak = Math.max(bucket.peak, bucket.size);
          put(bucket.data, index, offset);
          if (policy.trackMultiplicity()) {
            put(
                bucket.data,
                bucket.capacity + (long) index,
                get(nodes[table].multiplicity[parity], parentOffset));
          }
          long stateBase = (long) bucket.capacity * (1L + (policy.trackMultiplicity() ? 1 : 0));
          long base =
              (long) bucket.capacity * (1L + (policy.trackMultiplicity() ? 1 : 0) + stateCount);
          if (recordParents) {
            put(bucket.data, base + index, table);
            put(bucket.data, base + bucket.capacity + index, parentOffset);
            put(bucket.data, base + 2L * bucket.capacity + index, scan.edgeRelTable);
            put(bucket.data, base + 3L * bucket.capacity + index, get(edgeOffsets, row));
          }
          for (int k = 0; k < stateCount; k++)
            put(
                bucket.data,
                stateBase + (long) bucket.capacity * k + index,
                get(slot.edgeValues[k], row));
        }
      }
    }
  }

  /**
   * Expands one level bottom-up: claims node-range morsels of every table and batches the nodes no
   * earlier level reached as bound nodes of the scans leaving their table. Inline on slot 0 for a
   * sparse level, whose apply reads only slot 0's buckets.
   */
  private void expandBottomUp(int slotIndex) {
    Slot slot = slots[slotIndex];
    IterationControl current = control.forSlot(slotIndex);
    long claim;
    while (!stop(current) && (claim = cursor.getAndIncrement()) < morselCount) {
      int t = 0;
      while (claim >= morselBase[t + 1]) t++;
      Node node = nodes[t];
      long start = (claim - morselBase[t]) * morselSize[t];
      long end = Math.min(node.size, start + morselSize[t]);
      int count = 0;
      for (long offset = start; offset < end; offset++) {
        if (get(node.visited, offset) == epoch) continue;
        put(slot.boundOffsets, count++, offset);
        if (count == vectorCapacity) {
          bottomUpBound(slot, t, count, current);
          if (stop(current)) return;
          count = 0;
        }
      }
      if (count > 0) bottomUpBound(slot, t, count, current);
    }
  }

  /**
   * Scans the lists of {@code count} unvisited bound nodes of {@code table} and records, for each,
   * the first neighbour that is an entry of the level (and may expand) as its parent, in scan
   * order.
   */
  private void bottomUpBound(Slot slot, int table, int count, IterationControl current) {
    slot.bound.selectAll(count);
    slot.bound.vector(0).setBaseAndCount(0, count);
    final long boundTableId = tableIds[table];
    for (int i = 0; i < count; i++) put(slot.boundTables, i, boundTableId);
    final long[] found = slot.found;
    java.util.Arrays.fill(found, 0, (count + 63) >>> 6, 0L);
    final Node bound = nodes[table];
    for (int s = 0; s < slot.scans.length; s++) {
      Scan scan = slot.scans[s];
      if (scan.source != table || stop(current)) continue;
      scan.scan.init(slot.bound.vector(0));
      final Node frontier = nodes[scan.target];
      final long frontierTableId = tableIds[scan.target];
      final io.github.semyonsinchenko.ladybug4j.storage.SemiMask mask = expandable(scan.target);
      int rows;
      while (!stop(current) && (rows = scan.scan.next(scan.neighbours)) >= 0) {
        slot.edges += rows;
        slot.batches++;
        PackedChildSlices slices = scan.neighbours.state().packedSlices();
        MemorySegment parentRows = slot.parentRows;
        for (int p = 0; p < slices.parentCount(); p++) {
          int parent = slices.parentPosition(p);
          long begin = slices.parentChildStart(p);
          long end = begin + slices.parentChildCount(p);
          for (long r = begin; r < end; r++) parentRows.setAtIndex(LE_INT, r, parent);
        }
        slot.selection.reset(scan.neighbours.state().selection());
        MemorySegment targets = scan.neighbours.vector(0).idOffsetData();
        MemorySegment targetTables = scan.neighbours.vector(0).tableIdData();
        int row;
        while ((row = slot.selection.next()) >= 0) {
          int position = parentRows.getAtIndex(LE_INT, row);
          if ((found[position >>> 6] & (1L << position)) != 0) continue;
          if (get(targetTables, row) != frontierTableId)
            throw new IllegalArgumentException("neighbour tableId");
          long neighbour = get(targets, row);
          checkOffset(frontier, neighbour);
          if (get(frontier.stamps, neighbour) != stamp
              || (mask != null && !mask.isMasked(neighbour))) continue;
          found[position >>> 6] |= 1L << position;
          long offset = get(slot.boundOffsets, position);
          Bucket bucket =
              slot.buckets[bound.partitionBase + (int) (offset >>> bound.partitionShift)];
          if (bucket.size == 0)
            slot.touched[slot.touchedCount++] =
                bound.partitionBase + (int) (offset >>> bound.partitionShift);
          bucket.ensure();
          int index = bucket.size++;
          bucket.peak = Math.max(bucket.peak, bucket.size);
          put(bucket.data, index, offset);
          if (recordParents) {
            long base = bucket.capacity;
            put(bucket.data, base + index, scan.target);
            put(bucket.data, base + bucket.capacity + index, neighbour);
            put(bucket.data, base + 2L * bucket.capacity + index, scan.edgeRelTable);
            put(bucket.data, base + 3L * bucket.capacity + index, get(scan.edgeOffsets, row));
          }
        }
      }
    }
  }

  private void apply(int slotIndex) {
    Slot slot = slots[slotIndex];
    IterationControl current = control.forSlot(slotIndex);
    long partition;
    int next = parity ^ 1;
    while (!stop(current) && (partition = cursor.getAndIncrement()) < partitionTable.length) {
      int p = (int) partition;
      Node node = nodes[partitionTable[p]];
      long start = partitionStart[p], end = partitionEnd[p];
      for (long w = start >>> 6; w < ceil(end, 64); w++) put(node.bits[next], w, 0);
      slot.bitmapWords += ceil(end, 64) - (start >>> 6);
      for (Slot producer : slots) {
        if (!applyBucket(slot, producer.buckets[p], partitionTable[p], next, true, current)) return;
      }
    }
  }

  private void applySparse() {
    Slot slot = slots[0];
    IterationControl current = control.forSlot(0);
    for (int i = 0; i < slot.touchedCount && !stop(current); i++) {
      int p = slot.touched[i];
      if (!applyBucket(slot, slot.buckets[p], partitionTable[p], parity ^ 1, false, current))
        return;
    }
  }

  /** Both representations share activation, deduplication and combination. */
  private boolean applyBucket(
      Slot writer,
      Bucket bucket,
      int table,
      int next,
      boolean denseRound,
      IterationControl current) {
    Node node = nodes[table];
    MemorySegment data = bucket.data;
    for (int i = 0; i < bucket.size; i++) {
      if ((i & (vectorCapacity - 1)) == 0 && stop(current)) return false;
      long offset = get(data, i);
      node.prepare(offset);
      boolean exists = get(node.stamps, offset) == stamp;
      if (!exists && node.visited != null && get(node.visited, offset) == epoch) continue;
      if (!exists) {
        put(node.stamps, offset, stamp);
        if (node.visited != null) put(node.visited, offset, epoch);
        if (denseRound) {
          bit(node.bits[next], offset);
          writer.bitmapWords += 2;
          writer.entries++;
        } else appendSparse(table, offset, next);
        if (degrees != null) writer.activatedEdges += get(degrees[table], offset);
      }
      if (node.multiplicity != null) {
        long value = get(data, (long) bucket.capacity + i);
        put(
            node.multiplicity[next],
            offset,
            exists ? sum(get(node.multiplicity[next], offset), value) : value);
      }
      long base = (long) bucket.capacity * (1L + (policy.trackMultiplicity() ? 1 : 0));
      for (int k = 0; k < stateCount; k++) {
        long value = get(data, base + (long) bucket.capacity * k + i);
        put(
            node.states[next][k],
            offset,
            exists ? combine(k, get(node.states[next][k], offset), value) : value);
      }
      if (recordParents) {
        long recordBase =
            (long) bucket.capacity * (1L + (policy.trackMultiplicity() ? 1 : 0) + stateCount);
        long previous = get(node.headEpoch, offset) == epoch ? get(node.head, offset) : -1;
        long record =
            writer.parentBuffer.append(
                previous,
                level + 1,
                (int) get(data, recordBase + i),
                get(data, recordBase + bucket.capacity + i),
                (int) get(data, recordBase + 2L * bucket.capacity + i),
                get(data, recordBase + 3L * bucket.capacity + i));
        put(node.head, offset, record);
        put(node.headEpoch, offset, epoch);
      }
    }
    return true;
  }

  private long combine(int slot, long a, long b) {
    return switch (policy.stateSlots().get(slot).combine()) {
      case MIN -> Math.min(a, b);
      case MAX -> Math.max(a, b);
    };
  }

  private static long sum(long a, long b) {
    try {
      return Math.addExact(a, b);
    } catch (ArithmeticException overflow) {
      throw new MultiplicityOverflowException(overflow);
    }
  }

  private static final class MultiplicityOverflowException extends ArithmeticException {
    MultiplicityOverflowException(ArithmeticException cause) {
      super("LBJ-graph-multiplicity-overflow: walk count exceeds signed 64-bit range");
      initCause(cause);
    }
  }

  private int tableIndex(long tableId) {
    for (int t = 0; t < nodes.length; t++) if (graph.nodes().get(t).tableId() == tableId) return t;
    throw new IllegalArgumentException("tableId outside recursive graph: " + tableId);
  }

  private static void checkOffset(Node node, long offset) {
    if (offset < 0 || offset >= node.size)
      throw new IllegalArgumentException("offset outside node extent: " + offset);
  }

  private static long get(MemorySegment data, long index) {
    return data.getAtIndex(LE_LONG, index);
  }

  private static void put(MemorySegment data, long index, long value) {
    data.setAtIndex(LE_LONG, index, value);
  }

  private static void bit(MemorySegment data, long offset) {
    long w = offset >>> 6;
    put(data, w, get(data, w) | (1L << (offset & 63)));
  }

  private static void release(ScratchBuffers.Allocation allocation) {
    if (allocation != null) {
      allocation.lease().close();
      allocation.owner().close();
    }
  }

  private void ensureOpen() {
    if (closed) throw new IllegalStateException("frontier runtime closed");
  }

  /**
   * Actual reserved bytes of per-node state and bitmap allocations, including allocator rounding.
   */
  public long nodeStateBytes() {
    long bytes = 0;
    for (Node node : nodes) bytes += node.allocation.owner().size();
    return bytes;
  }

  /** Logical bytes of optional slot arrays, excluding the shared allocation rounding. */
  public long stateBytes() {
    long bytes = 0;
    for (Node node : nodes) bytes += node.size * 16 * stateCount;
    return bytes;
  }

  /** Neighbour batches delivered by borrowed scans, before edge refinement. */
  public long neighbourBatches() {
    return neighbourBatches;
  }

  long bitmapWordsTouched() {
    return bitmapWordsTouched;
  }

  /** Node-array pages zeroed so far over every table; a run zeroes the pages it touches. */
  long preparedPages() {
    long pages = 0;
    for (Node node : nodes) {
      for (byte flag : node.prepared) pages += flag;
    }
    return pages;
  }

  int partitionCount() {
    return partitionTable.length;
  }

  int bucketCapacity(int slot, int partition) {
    return slots[slot].buckets[partition].capacity;
  }

  int bucketPeak(int slot, int partition) {
    return slots[slot].buckets[partition].peak;
  }

  /**
   * The enumerator of this runtime, valid after a recording run ends and until the next run starts.
   * A runtime that does not record parents has none.
   */
  public PathEnumerator pathEnumerator() {
    ensureOpen();
    if (enumerator == null) throw new IllegalStateException("runtime does not record parents");
    return enumerator;
  }

  boolean recordsParents() {
    return recordParents;
  }

  int nodeTableCount() {
    return nodes.length;
  }

  long nodeSize(int table) {
    return nodes[table].size;
  }

  long nodeTableId(int table) {
    return tableIds[table];
  }

  /** The catalog ID of the relationship table a parent record's edge index names. */
  long relTableId(int relTable) {
    return relTableIds[relTable];
  }

  /** Head of one node's parent list for the current recording run, or -1 when unreached. */
  long nodeHead(int table, long offset) {
    Node node = nodes[table];
    return node.isPrepared(offset) && get(node.headEpoch, offset) == epoch
        ? get(node.head, offset)
        : -1;
  }

  int sourceTableIndex() {
    return sourceTable;
  }

  /**
   * Catalog table id of the first source selected by the last run, or -1 when that run selected no
   * source. An operator that runs one source per call reads it to fill the bound-ID column.
   */
  public long sourceTableId() {
    return sourceTable < 0 ? -1 : tableIds[sourceTable];
  }

  /**
   * Offset of the first source selected by the last run; defined only when {@link #sourceTableId()}
   * is not -1.
   */
  public long sourceOffset() {
    return sourceOffset;
  }

  /**
   * Whether the current or last first-visit run reached node {@code offset} of graph node table
   * {@code tableIndex} at any level reported so far. Inside a level sink it covers every level up
   * to and including the reported one; before the first run, and for an offset outside the table's
   * extent, it is false. One stamp read, no allocation.
   *
   * @throws IllegalStateException when the run's activation is not first-visit
   */
  public boolean reached(int tableIndex, long offset) {
    Node node = nodes[tableIndex];
    if (node.visited == null) {
      throw new IllegalStateException("reached: only first-visit runs track visited nodes");
    }
    return epoch != 0
        && offset >= 0
        && offset < node.size
        && node.isPrepared(offset)
        && get(node.visited, offset) == epoch;
  }

  private ParentBuffer recordBuffer(long record) {
    return slots[(int) (record >>> 40)].parentBuffer;
  }

  private static int recordPosition(long record) {
    return (int) (record & RECORD_POSITION_MASK);
  }

  long recordNext(long record) {
    return recordBuffer(record).next(recordPosition(record));
  }

  int recordLevel(long record) {
    return recordBuffer(record).level(recordPosition(record));
  }

  int recordParentTable(long record) {
    return recordBuffer(record).parentTable(recordPosition(record));
  }

  long recordParentOffset(long record) {
    return recordBuffer(record).parentOffset(recordPosition(record));
  }

  int recordEdgeRelTable(long record) {
    return recordBuffer(record).edgeRelTable(recordPosition(record));
  }

  long recordEdgeOffset(long record) {
    return recordBuffer(record).edgeOffset(recordPosition(record));
  }

  /** Number of parent records held by one slot's buffer, for tests and profiling. */
  long parentRecordCount(int slot) {
    return slots[slot].parentBuffer.size;
  }

  /**
   * Parent records this runtime's recording runs appended, over every run; zero if none did. Each
   * writer job counts into its own slot's buffer, so the sum is taken here after the round's join
   * and no worker contends a shared field.
   */
  public long parentRecords() {
    if (!recordParents) return 0;
    long count = 0;
    for (Slot slot : slots) {
      count += slot.parentBuffer.records;
    }
    return count;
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

  public long denseSwitches() {
    return denseSwitches;
  }

  public long inlineLevels() {
    return inlineLevels;
  }

  public long dispatchedLevels() {
    return dispatchedLevels;
  }

  List<MemorySegment> state(int slot) {
    ensureOpen();
    return stateViews.get(parity).get(slot);
  }

  int fill(long from, ValueVector ids, long[] multiplicities, long[][] states) {
    ensureOpen();
    if (from < 0 || from > entries) throw new IllegalArgumentException("from");
    int count = (int) Math.min(ids.capacity(), entries - from);
    if (multiplicities != null && multiplicities.length < count)
      throw new IllegalArgumentException("multiplicities");
    if (states != null) {
      if (states.length != stateCount) throw new IllegalArgumentException("states");
      for (long[] state : states)
        if (state == null || state.length < count)
          throw new IllegalArgumentException("states capacity");
    }
    if (ids.layout().nullable()) ids.openWriteView(0, count).fillAllValid();
    MemorySegment tables = ids.tableIdData(), offsets = ids.idOffsetData();
    if (!dense) {
      for (int row = 0; row < count; row++) {
        int t = sparseTable[parity].getAtIndex(LE_INT, from + row);
        long offset = get(sparseOffset[parity], from + row);
        Node node = nodes[t];
        put(tables, row, tableIds[t]);
        put(offsets, row, offset);
        if (multiplicities != null)
          multiplicities[row] =
              node.multiplicity == null ? 1 : get(node.multiplicity[parity], offset);
        if (states != null)
          for (int k = 0; k < stateCount; k++) states[k][row] = get(node.states[parity][k], offset);
      }
      ids.setBaseAndCount(0, count);
      return count;
    }
    long seen = 0;
    int written = 0;
    for (int order = 0; order < nodes.length && written < count; order++) {
      int t = nodeOrder[order];
      Node node = nodes[t];
      for (long w = 0; w < node.bits[parity].byteSize() / 8 && written < count; w++) {
        long word = get(node.bits[parity], w);
        bitmapWordsTouched++;
        while (word != 0 && written < count) {
          long offset = (w << 6) + Long.numberOfTrailingZeros(word);
          word &= word - 1;
          if (seen++ < from) continue;
          put(tables, written, tableIds[t]);
          put(offsets, written, offset);
          if (multiplicities != null)
            multiplicities[written] =
                node.multiplicity == null ? 1 : get(node.multiplicity[parity], offset);
          if (states != null)
            for (int k = 0; k < stateCount; k++)
              states[k][written] = get(node.states[parity][k], offset);
          written++;
        }
      }
    }
    ids.setBaseAndCount(0, written);
    return written;
  }

  /** Releases every scan, callback and buffer after borrowed jobs have ended. */
  @Override
  public void close() {
    if (closed) return;
    closed = true;
    RuntimeException failure = null;
    for (Slot slot : slots) {
      try {
        slot.close();
      } catch (RuntimeException e) {
        if (failure == null) failure = e;
        else failure.addSuppressed(e);
      }
    }
    for (Node node : nodes) node.close();
    release(sparseAllocation);
    release(degreeAllocation);
    scope.close();
    if (failure != null) throw failure;
  }

  private final class Node {
    final long size, span;
    final int partitionBase, partitionShift;
    final ScratchBuffers.Allocation allocation;
    final MemorySegment stamps, visited;
    // Epoch-stamped parent list head and the epoch it belongs to; null for a non-recording run.
    final MemorySegment head, headEpoch;
    final MemorySegment[] bits = new MemorySegment[2];
    final MemorySegment[] multiplicity;
    final MemorySegment[][] states;
    // One flag per page: whether its stamps, visited epochs and parent epochs were zeroed. A page
    // lies inside one partition, whose single writer sets the flag; levels publish it.
    final byte[] prepared;
    boolean allPrepared;

    Node(long size, long span, int partitionBase) {
      this.size = size;
      this.span = span;
      this.partitionBase = partitionBase;
      this.partitionShift = Long.numberOfTrailingZeros(span);
      long arrays =
          1
              + (policy.activation() == Activation.FIRST_VISIT ? 1 : 0)
              + (policy.trackMultiplicity() ? 2 : 0)
              + (recordParents ? 2 : 0)
              + stateCount * 2L;
      long nodeBytes = Math.multiplyExact(size, 8);
      long bitmapBytes = Math.multiplyExact(ceil(size, 64), 8);
      allocation =
          ScratchBuffers.allocateUnzeroed(
              Math.addExact(
                  Math.multiplyExact(nodeBytes, arrays), Math.multiplyExact(bitmapBytes, 2)),
              governor,
              scope);
      prepared = new byte[Math.toIntExact(ceil(size, 1L << PAGE_SHIFT))];
      MemorySegment data = allocation.segment();
      long position = 0;
      stamps = data.asSlice(position, nodeBytes);
      position += nodeBytes;
      visited =
          policy.activation() == Activation.FIRST_VISIT ? data.asSlice(position, nodeBytes) : null;
      if (visited != null) position += nodeBytes;
      multiplicity = policy.trackMultiplicity() ? new MemorySegment[2] : null;
      if (multiplicity != null)
        for (int p = 0; p < 2; p++) {
          multiplicity[p] = data.asSlice(position, nodeBytes);
          position += nodeBytes;
        }
      states = new MemorySegment[2][stateCount];
      for (int p = 0; p < 2; p++)
        for (int k = 0; k < stateCount; k++) {
          states[p][k] = data.asSlice(position, nodeBytes);
          position += nodeBytes;
        }
      head = recordParents ? data.asSlice(position, nodeBytes) : null;
      if (head != null) position += nodeBytes;
      headEpoch = recordParents ? data.asSlice(position, nodeBytes) : null;
      if (headEpoch != null) position += nodeBytes;
      for (int p = 0; p < 2; p++) {
        bits[p] = data.asSlice(position, bitmapBytes);
        bits[p].fill((byte) 0);
        position += bitmapBytes;
      }
    }

    /**
     * Zeroes the page of {@code offset} on its first touch; multiplicities, states and parent heads
     * are written before they are read.
     */
    void prepare(long offset) {
      int page = (int) (offset >>> PAGE_SHIFT);
      if (prepared[page] == 0) preparePage(page);
    }

    boolean isPrepared(long offset) {
      return prepared[(int) (offset >>> PAGE_SHIFT)] != 0;
    }

    void prepareAll() {
      if (allPrepared) return;
      for (int page = 0; page < prepared.length; page++) {
        if (prepared[page] == 0) preparePage(page);
      }
      allPrepared = true;
    }

    private void preparePage(int page) {
      long start = ((long) page << PAGE_SHIFT) * 8;
      long bytes = Math.min(1L << PAGE_SHIFT, size - ((long) page << PAGE_SHIFT)) * 8;
      stamps.asSlice(start, bytes).fill((byte) 0);
      if (visited != null) visited.asSlice(start, bytes).fill((byte) 0);
      if (headEpoch != null) headEpoch.asSlice(start, bytes).fill((byte) 0);
      prepared[page] = 1;
    }

    void close() {
      release(allocation);
    }
  }

  private final class Bucket {
    ScratchBuffers.Allocation allocation;
    MemorySegment data;
    int size, capacity, peak;

    void ensure() {
      if (size == capacity) ensureCapacity(Math.addExact(size, 1));
    }

    void ensureCapacity(int required) {
      if (required <= capacity) return;
      int next = capacity == 0 ? 64 : capacity;
      while (next < required) next = Math.multiplyExact(next, 2);
      int columns = 1 + (policy.trackMultiplicity() ? 1 : 0) + stateCount + (recordParents ? 4 : 0);
      long bytes = Math.multiplyExact(Math.multiplyExact((long) next, columns), 8);
      ScratchBuffers.Allocation grown =
          capacity == 0
              ? ScratchBuffers.allocate(bytes, governor, scope)
              : ScratchBuffers.allocateGrown(bytes, governor, scope);
      MemorySegment target = grown.segment();
      if (size > 0)
        for (int c = 0; c < columns; c++)
          MemorySegment.copy(
              data, (long) c * capacity * 8, target, (long) c * next * 8, (long) size * 8);
      release(allocation);
      allocation = grown;
      data = target;
      capacity = next;
    }

    void close() {
      release(allocation);
    }
  }

  /**
   * One geometrically grown off-heap struct-of-arrays record buffer owned by one writer. A record
   * index is {@code (long) buffer << 40 | position}; the position is a record ordinal, not a byte
   * offset, so growth keeps every live index valid. Columns are {@code next}, {@code level}, {@code
   * parentTable}, {@code parentOffset}, {@code edgeRelTable}, {@code edgeOffset}.
   */
  private final class ParentBuffer {
    final int buffer;
    ScratchBuffers.Allocation allocation;
    MemorySegment data;
    int size, capacity;

    /** Cumulative records this buffer appended; written only by its owning job. */
    long records;

    ParentBuffer(int buffer) {
      this.buffer = buffer;
    }

    private long nextBase(int rows) {
      return 0;
    }

    private long levelBase(int rows) {
      return (long) rows * 8;
    }

    private long parentTableBase(int rows) {
      return levelBase(rows) + (long) rows * 4;
    }

    private long parentOffsetBase(int rows) {
      return parentTableBase(rows) + (long) rows * 4;
    }

    private long edgeRelTableBase(int rows) {
      return parentOffsetBase(rows) + (long) rows * 8;
    }

    private long edgeOffsetBase(int rows) {
      return edgeRelTableBase(rows) + (long) rows * 4;
    }

    private long recordBytes(int rows) {
      return edgeOffsetBase(rows) + (long) rows * 8;
    }

    long append(
        long next,
        int level,
        int parentTable,
        long parentOffset,
        int edgeRelTable,
        long edgeOffset) {
      if (size == capacity) grow();
      int position = size;
      data.set(LE_LONG, nextBase(capacity) + (long) position * 8, next);
      data.set(LE_INT, levelBase(capacity) + (long) position * 4, level);
      data.set(LE_INT, parentTableBase(capacity) + (long) position * 4, parentTable);
      data.set(LE_LONG, parentOffsetBase(capacity) + (long) position * 8, parentOffset);
      data.set(LE_INT, edgeRelTableBase(capacity) + (long) position * 4, edgeRelTable);
      data.set(LE_LONG, edgeOffsetBase(capacity) + (long) position * 8, edgeOffset);
      size++;
      records++;
      return ((long) buffer << 40) | position;
    }

    long next(int position) {
      return data.get(LE_LONG, nextBase(capacity) + (long) position * 8);
    }

    int level(int position) {
      return data.get(LE_INT, levelBase(capacity) + (long) position * 4);
    }

    int parentTable(int position) {
      return data.get(LE_INT, parentTableBase(capacity) + (long) position * 4);
    }

    long parentOffset(int position) {
      return data.get(LE_LONG, parentOffsetBase(capacity) + (long) position * 8);
    }

    int edgeRelTable(int position) {
      return data.get(LE_INT, edgeRelTableBase(capacity) + (long) position * 4);
    }

    long edgeOffset(int position) {
      return data.get(LE_LONG, edgeOffsetBase(capacity) + (long) position * 8);
    }

    private void grow() {
      long grownRows = capacity == 0 ? 64L : Math.multiplyExact((long) capacity, 2L);
      if (grownRows > Integer.MAX_VALUE) {
        throw new io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException(
            "memory limit denied: parent records exceed the addressable record index range");
      }
      int next = (int) grownRows;
      ScratchBuffers.Allocation grown =
          capacity == 0
              ? ScratchBuffers.allocate(recordBytes(next), governor, scope)
              : ScratchBuffers.allocateGrown(recordBytes(next), governor, scope);
      MemorySegment target = grown.segment();
      if (size > 0) {
        copyColumn(target, data, nextBase(capacity), nextBase(next), 8);
        copyColumn(target, data, levelBase(capacity), levelBase(next), 4);
        copyColumn(target, data, parentTableBase(capacity), parentTableBase(next), 4);
        copyColumn(target, data, parentOffsetBase(capacity), parentOffsetBase(next), 8);
        copyColumn(target, data, edgeRelTableBase(capacity), edgeRelTableBase(next), 4);
        copyColumn(target, data, edgeOffsetBase(capacity), edgeOffsetBase(next), 8);
      }
      release(allocation);
      allocation = grown;
      data = target;
      capacity = next;
    }

    private void copyColumn(
        MemorySegment target, MemorySegment source, long sourceBase, long targetBase, int width) {
      MemorySegment.copy(source, sourceBase, target, targetBase, (long) size * width);
    }

    void close() {
      release(allocation);
    }
  }

  private final class Scan {
    RelTableScan scan;
    DataChunk neighbours;
    EdgeStep step;
    final int source, target, stateColumn, edgeRelTable;
    final MemorySegment edgeOffsets;

    Scan(
        int slot,
        int stepIndex,
        RecursiveGraph.RelStep spec,
        RelDirection direction,
        ReadSnapshot snapshot,
        EdgeStepFactory factory) {
      source = direction == RelDirection.FWD ? spec.sourceTable() : spec.targetTable();
      target = direction == RelDirection.FWD ? spec.targetTable() : spec.sourceTable();
      stateColumn = spec.columns().size();
      try {
        scan =
            spec.table()
                .scan(
                    snapshot,
                    direction,
                    spec.columns(),
                    null,
                    null,
                    new GovernedMemory(governor, scope));
        neighbours = DataChunk.create(vectorCapacity, governor, scope);
        for (int c = 0; c < stateColumn; c++)
          neighbours.setVector(
              c,
              ValueVector.allocate(
                  scan.vectorLayouts().get(c),
                  vectorCapacity,
                  neighbours.state(),
                  governor,
                  scope));
        for (int k = 0; k < stateCount; k++) {
          RecursiveRun.StateSlot state = policy.stateSlots().get(k);
          if (state.source() == SlotSource.EDGE_COLUMN
              && (state.edgeColumn() >= stateColumn
                  || scan.vectorLayouts().get(state.edgeColumn()).form()
                      != VectorLayout.Form.FIXED_WIDTH
                  || scan.vectorLayouts().get(state.edgeColumn()).byteWidth() != 8))
            throw new IllegalArgumentException("edgeColumn: expected fixed-width 64-bit property");
          neighbours.setVector(
              stateColumn + k,
              ValueVector.allocate(
                  VectorLayout.fixedWidth(8, false),
                  vectorCapacity,
                  neighbours.state(),
                  governor,
                  scope));
        }
        neighbours.packedSliceWriter().begin(vectorCapacity, vectorCapacity);
        neighbours.reset(0);
        if (recordParents) {
          int edgeVector = spec.columns().indexOf(1);
          if (edgeVector < 0
              || scan.vectorLayouts().get(edgeVector).form() != VectorLayout.Form.INTERNAL_ID)
            throw new IllegalArgumentException("recordParents: relationship column 1 must be _ID");
          edgeRelTable = relTableIndex(spec.table().relTableId());
          edgeOffsets = neighbours.vector(edgeVector).idOffsetData();
        } else {
          edgeRelTable = -1;
          edgeOffsets = null;
        }
        if (factory != null) step = factory.create(slot, stepIndex, neighbours);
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

  private final class Slot {
    final SelectionCursor selection = new SelectionCursor();
    final MemorySegment[] edgeValues = new MemorySegment[stateCount];
    final MemorySegment[] edgeValidity = new MemorySegment[stateCount];
    final Bucket[] buckets;
    final Scan[] scans;
    final int[] touched;
    ParentBuffer parentBuffer;
    int touchedCount;
    DataChunk bound;
    ScratchBuffers.Allocation parents;
    MemorySegment parentRows, boundOffsets, boundTables;
    long entries, edges, stepCalls, rowsIn, rowsOut, batches, bitmapWords, activatedEdges;
    // One bit per bound row of a bottom-up batch: the row already found its parent.
    final long[] found = new long[(vectorCapacity + 63) >>> 6];

    Slot(int slot, int partitions, ReadSnapshot snapshot, EdgeStepFactory factory) {
      buckets = new Bucket[partitions];
      touched = new int[partitions];
      List<Scan> opened = new ArrayList<>();
      ParentBuffer buffer = null;
      try {
        for (int i = 0; i < partitions; i++) buckets[i] = new Bucket();
        if (recordParents) buffer = new ParentBuffer(slot);
        parentBuffer = buffer;
        bound = DataChunk.create(vectorCapacity, governor, scope);
        bound.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(false), vectorCapacity, bound.state(), governor, scope));
        boundOffsets = bound.vector(0).idOffsetData();
        boundTables = bound.vector(0).tableIdData();
        parents = ScratchBuffers.allocate((long) vectorCapacity * 4, governor, scope);
        parentRows = parents.segment();
        for (int step = 0; step < graph.steps().size(); step++)
          for (RelDirection direction : graph.steps().get(step).directions())
            opened.add(new Scan(slot, step, graph.steps().get(step), direction, snapshot, factory));
      } catch (RuntimeException | Error failure) {
        for (Scan scan : opened) scan.close();
        if (bound != null) bound.close();
        release(parents);
        if (buffer != null) buffer.close();
        throw failure;
      }
      scans = opened.toArray(Scan[]::new);
    }

    void reset() {
      entries = edges = stepCalls = rowsIn = rowsOut = batches = bitmapWords = activatedEdges = 0;
      for (int i = 0; i < touchedCount; i++) buckets[touched[i]].size = 0;
      touchedCount = 0;
    }

    void close() {
      try {
        for (Scan scan : scans) scan.close();
        for (Bucket bucket : buckets) bucket.close();
        bound.close();
      } finally {
        release(parents);
        if (parentBuffer != null) parentBuffer.close();
      }
    }
  }
}
