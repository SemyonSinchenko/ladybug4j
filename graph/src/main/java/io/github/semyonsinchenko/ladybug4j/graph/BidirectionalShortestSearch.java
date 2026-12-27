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
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The unweighted shortest search between one source and one destination node, run from both ends:
 * native {@code SHORTEST} and {@code ALL SHORTEST} when the destination is bound to a single node.
 *
 * <p>A forward side expands from the source over the graph's steps, a backward side from the
 * destination over the same steps read in their opposite stored direction. Each round expands every
 * frontier node of the side with the smaller frontier by one level, level-synchronously, and
 * records, for a node first reached in that level, every parent edge of the level (only the first
 * one when one path suffices). Before the first round that reaches a node of the other side, the
 * two reached sets are disjoint, so the fewest hops exceed the sum of both depths; a node the round
 * reaches that the other side holds closes a path of exactly that sum plus one, the fewest hops.
 * Every fewest-hop path crosses such a node at the expanded side's new depth, so the round's
 * meeting nodes and both sides' parent records hold every tied path, and none of them repeats a
 * node.
 *
 * <p>The search reads only the lists of nodes within about half the distance of either end, where a
 * one-sided search reads those within the whole distance of the source. A run with source equal to
 * destination, a distance above {@code maxLevel}, or an end without edges reports no path. Edge
 * steps refine each side's neighbours as for every recursive scan; node predicates are not
 * supported here, the caller keeps such searches one-sided.
 *
 * <p>Owns its scans, steps and buffers, leased from {@code governor} in {@code scope}; per-node
 * marks are reused across runs by epoch and the record columns grow geometrically. Coordinator
 * only: one run at a time. Close after the last run.
 */
public final class BidirectionalShortestSearch implements AutoCloseable {

  private static final int NONE = -1;

  private final int maxLevel;
  private final boolean allPaths;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final int vectorCapacity;
  private final long[] tableIds;
  private final DataChunk bound;
  private final ScratchBuffers.Allocation parentAllocation;
  private final MemorySegment parentRows;
  private final SelectionCursor selection = new SelectionCursor();
  private final Side forward;
  private final Side backward;
  // Meeting nodes of the last run: the forward and the backward state of each.
  private final Column meetForward = new Column(4);
  private final Column meetBackward = new Column(4);
  private int[] batchStates = new int[0];

  private int epoch;
  private int destinationTable = -1;
  private long destinationOffset;
  private int length;

  // Counters of every run so far.
  private long sourceRuns;
  private long levels;
  private long frontierEntries;
  private long edgesScanned;
  private long edgeStepRowsIn;
  private long edgeStepRowsOut;
  private long edgeStepCalls;
  private long parentRecords;

  // The resumable enumeration of the last run's paths.
  private int meet;
  private int forwardHops;
  private int[] choice = new int[0];
  private boolean started;
  private boolean ended;
  private long emitted;
  private long[] pathRelTables = new long[0];
  private long[] pathEdges = new long[0];
  private int[] pathNodeTables = new int[0];
  private long[] pathNodeOffsets = new long[0];

  private boolean closed;

  /**
   * Whether every step can be read in the opposite of each of its directions, which the backward
   * side needs.
   */
  public static boolean supports(RecursiveGraph graph) {
    for (RecursiveGraph.RelStep step : graph.steps()) {
      for (RelDirection direction : step.directions()) {
        if (!step.table().stores(direction.opposite())) return false;
      }
    }
    return true;
  }

  public BidirectionalShortestSearch(
      RecursiveGraph graph,
      int maxLevel,
      boolean allPaths,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      int vectorCapacity,
      EdgeStepFactory steps) {
    Objects.requireNonNull(graph, "graph");
    if (maxLevel < 1) throw new IllegalArgumentException("maxLevel");
    if (vectorCapacity < 1) throw new IllegalArgumentException("vectorCapacity");
    if (!supports(graph))
      throw new IllegalArgumentException("graph: a step's opposite direction is not stored");
    this.maxLevel = maxLevel;
    this.allPaths = allPaths;
    this.governor = governor;
    this.scope = scope;
    this.vectorCapacity = vectorCapacity;
    this.tableIds = new long[graph.nodes().size()];
    for (int t = 0; t < tableIds.length; t++) tableIds[t] = graph.nodes().get(t).tableId();
    DataChunk boundChunk = null;
    ScratchBuffers.Allocation parents = null;
    Side forwardSide = null;
    Side backwardSide = null;
    try {
      boundChunk = DataChunk.create(vectorCapacity, governor, scope);
      boundChunk.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(false), vectorCapacity, boundChunk.state(), governor, scope));
      parents = ScratchBuffers.allocate((long) vectorCapacity * 4, governor, scope);
      forwardSide = new Side(graph, false, snapshot, steps);
      backwardSide = new Side(graph, true, snapshot, steps);
    } catch (RuntimeException | Error failure) {
      if (forwardSide != null) forwardSide.close();
      if (backwardSide != null) backwardSide.close();
      if (boundChunk != null) boundChunk.close();
      release(parents);
      meetForward.close();
      meetBackward.close();
      throw failure;
    }
    this.bound = boundChunk;
    this.parentAllocation = parents;
    this.parentRows = parents.segment();
    this.forward = forwardSide;
    this.backward = backwardSide;
  }

  /**
   * Searches the fewest-hop paths from node {@code sourceOffset} of graph node table {@code
   * sourceTable} to node {@code targetOffset} of table {@code targetTable}; {@link #fill} then
   * returns them.
   */
  public void run(
      int sourceTable,
      long sourceOffset,
      int targetTable,
      long targetOffset,
      IterationControl control) {
    ensureOpen();
    Objects.requireNonNull(control, "control");
    if (epoch == Integer.MAX_VALUE) {
      forward.clearMarks();
      backward.clearMarks();
      epoch = 0;
    }
    epoch++;
    sourceRuns++;
    forward.reset();
    backward.reset();
    meetForward.size = 0;
    meetBackward.size = 0;
    destinationTable = targetTable;
    destinationOffset = targetOffset;
    length = 0;
    resetEnumeration();
    levels++;
    if (sourceTable == targetTable && sourceOffset == targetOffset) {
      ended = true;
      return;
    }
    forward.seed(sourceTable, sourceOffset);
    backward.seed(targetTable, targetOffset);
    frontierEntries += 2;
    while (forward.depth + backward.depth < maxLevel) {
      if (control.stopRequested()) {
        ended = true;
        return;
      }
      if (forward.frontier.size == 0 || backward.frontier.size == 0) break;
      Side side = forward.frontier.size <= backward.frontier.size ? forward : backward;
      Side other = side == forward ? backward : forward;
      side.expand(other, control);
      levels++;
      if (meetForward.size > 0) {
        length = forward.depth + backward.depth;
        return;
      }
    }
    ended = true;
  }

  /**
   * Fills up to the vectors' capacity with the last run's paths and returns the count, 0 at the
   * end: per path its destination and hop count, and, when {@code nodeIds} and {@code relIds} are
   * given, its intermediate node IDs and relationship IDs from the source, or from the destination
   * with {@code reverse}. Every vector is caller-owned and published from row 0.
   */
  public int fill(
      ValueVector dstIds,
      ValueVector lengths,
      ValueVector nodeIds,
      ValueVector relIds,
      boolean reverse) {
    ensureOpen();
    boolean elements = nodeIds != null;
    int capacity = (int) Math.min(dstIds.capacity(), lengths.capacity());
    if (elements) capacity = (int) Math.min(capacity, nodeIds.capacity());
    VectorView ids = dstIds.openWriteView(0, capacity);
    VectorView lens = lengths.openWriteView(0, capacity);
    if (dstIds.layout().nullable()) ids.fillAllValid();
    if (lengths.layout().nullable()) lens.fillAllValid();
    ElementWriter writer = elements ? new ElementWriter(nodeIds, relIds, capacity) : null;
    long destinationId = destinationTable < 0 ? 0 : tableIds[destinationTable];
    int count = 0;
    while (count < capacity && advance()) {
      ids.setId(count, destinationId, destinationOffset);
      lens.setLong(count, length);
      if (writer != null) writer.write(count, reverse);
      count++;
      emitted++;
    }
    dstIds.setBaseAndCount(0, count);
    lengths.setBaseAndCount(0, count);
    if (writer != null) writer.publish(count);
    return count;
  }

  private void resetEnumeration() {
    meet = 0;
    forwardHops = 0;
    started = false;
    ended = false;
    emitted = 0;
  }

  /** Moves to the next path of the last run; false at the end. */
  private boolean advance() {
    if (ended) return false;
    if (started && allPaths && nextChoice()) return true;
    if (started) meet++;
    started = true;
    if (meet >= meetForward.size || (!allPaths && meet > 0)) {
      ended = true;
      return false;
    }
    if (choice.length < length) choice = new int[Math.max(length, 2 * choice.length)];
    forwardHops = forward.stateLevel.getInt(meetForward.getInt(meet));
    fillFrom(0);
    return true;
  }

  /**
   * Takes the first record at every hop from {@code from} on. Hops {@code [0, forwardHops)} walk
   * the forward side from the meeting node toward the source, the rest the backward side from the
   * meeting node toward the destination.
   */
  private void fillFrom(int from) {
    for (int w = from; w < length; w++) {
      Side side = w < forwardHops ? forward : backward;
      int anchor;
      if (w == forwardHops) {
        anchor = meetBackward.getInt(meet);
      } else if (w == 0) {
        anchor = meetForward.getInt(meet);
      } else {
        anchor = side.recordParent.getInt(choice[w - 1]);
      }
      choice[w] = side.stateRecord.getInt(anchor);
    }
  }

  /** Steps the deepest hop that has another parent record; false when none has. */
  private boolean nextChoice() {
    for (int w = length - 1; w >= 0; w--) {
      Side side = w < forwardHops ? forward : backward;
      int next = side.recordNext.getInt(choice[w]);
      if (next != NONE) {
        choice[w] = next;
        fillFrom(w + 1);
        return true;
      }
    }
    return false;
  }

  /**
   * Lays the current path out from the source: relationship {@code h} joins node {@code h} to node
   * {@code h + 1}; nodes {@code 1..length-1} are the intermediate ones.
   */
  private void layOut() {
    if (pathEdges.length < length) {
      int size = Math.max(length, 2 * pathEdges.length);
      pathRelTables = new long[size];
      pathEdges = new long[size];
      pathNodeTables = new int[size + 1];
      pathNodeOffsets = new long[size + 1];
    }
    for (int w = 0; w < length; w++) {
      Side side = w < forwardHops ? forward : backward;
      int record = choice[w];
      int hop = w < forwardHops ? forwardHops - 1 - w : w;
      int node = w < forwardHops ? hop : hop + 1;
      int parent = side.recordParent.getInt(record);
      pathRelTables[hop] = side.recordRelTable.getLong(record);
      pathEdges[hop] = side.recordEdge.getLong(record);
      pathNodeTables[node] = side.stateTable.getInt(parent);
      pathNodeOffsets[node] = side.stateOffset.getLong(parent);
    }
    int meetState = meetForward.getInt(meet);
    pathNodeTables[forwardHops] = forward.stateTable.getInt(meetState);
    pathNodeOffsets[forwardHops] = forward.stateOffset.getLong(meetState);
  }

  /** Writes the current path's elements into two caller-owned {@code LIST(INTERNAL_ID)} vectors. */
  private final class ElementWriter {
    private final ValueVector nodeIds;
    private final ValueVector relIds;
    private final VectorView nodeLists;
    private final VectorView relLists;
    private final ValueVector nodeChild;
    private final ValueVector relChild;
    private VectorView nodeElements;
    private VectorView relElements;
    private int nodeCount;
    private int relCount;

    ElementWriter(ValueVector nodeIds, ValueVector relIds, int capacity) {
      this.nodeIds = nodeIds;
      this.relIds = relIds;
      nodeLists = openLists(nodeIds, capacity);
      relLists = openLists(relIds, capacity);
      nodeChild = nodeIds.child(0);
      relChild = relIds.child(0);
      nodeElements = openElements(nodeChild);
      relElements = openElements(relChild);
    }

    void write(int row, boolean reverse) {
      layOut();
      int intermediates = length - 1;
      if (nodeCount + intermediates > nodeChild.capacity()) {
        nodeIds.ensureChildCapacity(0, nodeCount + intermediates);
        nodeElements = openElements(nodeChild);
      }
      if (relCount + length > relChild.capacity()) {
        relIds.ensureChildCapacity(0, relCount + length);
        relElements = openElements(relChild);
      }
      for (int k = 0; k < intermediates; k++) {
        int node = reverse ? intermediates - k : 1 + k;
        nodeElements.setId(nodeCount++, tableIds[pathNodeTables[node]], pathNodeOffsets[node]);
      }
      for (int k = 0; k < length; k++) {
        int hop = reverse ? length - 1 - k : k;
        relElements.setId(relCount++, pathRelTables[hop], pathEdges[hop]);
      }
      nodeLists.setListOffset(row + 1, nodeCount);
      relLists.setListOffset(row + 1, relCount);
    }

    void publish(int count) {
      nodeChild.setBaseAndCount(0, nodeCount);
      relChild.setBaseAndCount(0, relCount);
      nodeIds.setBaseAndCount(0, count);
      relIds.setBaseAndCount(0, count);
    }
  }

  private static VectorView openLists(ValueVector lists, int capacity) {
    VectorView view = lists.openWriteView(0, capacity);
    if (lists.layout().nullable()) view.fillAllValid();
    view.setListOffset(0, 0);
    return view;
  }

  private static VectorView openElements(ValueVector child) {
    VectorView view = child.openWriteView(0, child.capacity());
    if (child.layout().nullable()) view.fillAllValid();
    return view;
  }

  /** Runs searched so far. */
  public long sourceRuns() {
    return sourceRuns;
  }

  /** Levels of every run so far: each run's start plus one per expanded side level. */
  public long levels() {
    return levels;
  }

  /** Nodes reached by either side in every run so far, both ends included. */
  public long frontierEntries() {
    return frontierEntries;
  }

  /** Neighbour rows scanned by either side in every run so far, before edge steps. */
  public long edgesScanned() {
    return edgesScanned;
  }

  public long edgeStepRowsIn() {
    return edgeStepRowsIn;
  }

  public long edgeStepRowsOut() {
    return edgeStepRowsOut;
  }

  public long edgeStepCalls() {
    return edgeStepCalls;
  }

  /** Parent records of every run so far. */
  public long parentRecords() {
    return parentRecords;
  }

  /** Paths returned since the last run started. */
  public long emittedPaths() {
    return emitted;
  }

  /** The governed bytes this search holds. */
  public long allocatedBytes() {
    return forward.bytes() + backward.bytes() + meetForward.bytes() + meetBackward.bytes();
  }

  private void ensureOpen() {
    if (closed) throw new IllegalStateException("bidirectional shortest search closed");
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    try {
      forward.close();
    } finally {
      try {
        backward.close();
      } finally {
        bound.close();
        release(parentAllocation);
        meetForward.close();
        meetBackward.close();
      }
    }
  }

  private static void release(ScratchBuffers.Allocation allocation) {
    if (allocation != null) {
      allocation.lease().close();
      allocation.owner().close();
    }
  }

  private int[] batchStates() {
    if (batchStates.length < vectorCapacity) batchStates = new int[vectorCapacity];
    return batchStates;
  }

  /**
   * One end's search: its scans, per-node marks, reached states with their parent records, and its
   * frontier. A state is one reached node; its records point to states one level nearer this side's
   * end.
   */
  private final class Side {
    final boolean backwardSide;
    final List<Scan> scans = new ArrayList<>();
    final NodeMarks[] marks;
    final Column stateTable = new Column(4);
    final Column stateOffset = new Column(8);
    final Column stateLevel = new Column(4);
    final Column stateRecord = new Column(4);
    final Column recordParent = new Column(4);
    final Column recordRelTable = new Column(8);
    final Column recordEdge = new Column(8);
    final Column recordNext = new Column(4);
    final Column frontier = new Column(4);
    final Column next = new Column(4);
    int depth;
    // Set when one path suffices and this side's current level met the other side.
    boolean met;

    Side(RecursiveGraph graph, boolean backwardSide, ReadSnapshot snapshot, EdgeStepFactory steps) {
      this.backwardSide = backwardSide;
      this.marks = new NodeMarks[graph.nodes().size()];
      try {
        for (int t = 0; t < marks.length; t++) {
          marks[t] = new NodeMarks(graph.nodes().get(t).maxOffset() + 1);
        }
        for (int s = 0; s < graph.steps().size(); s++) {
          RecursiveGraph.RelStep step = graph.steps().get(s);
          for (RelDirection direction : step.directions()) {
            scans.add(new Scan(s, step, direction, backwardSide, snapshot, steps));
          }
        }
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
    }

    void reset() {
      for (Column column : columns()) column.size = 0;
      depth = 0;
      met = false;
    }

    void seed(int table, long offset) {
      int state = newState(table, offset, 0);
      frontier.appendInt(state);
    }

    private int newState(int table, long offset, int level) {
      int state = stateTable.size;
      stateTable.appendInt(table);
      stateOffset.appendLong(offset);
      stateLevel.appendInt(level);
      stateRecord.appendInt(NONE);
      marks[table].mark(offset, epoch, state);
      return state;
    }

    private void addRecord(int state, int parent, long relTable, long edge) {
      int record = recordParent.size;
      recordParent.appendInt(parent);
      recordRelTable.appendLong(relTable);
      recordEdge.appendLong(edge);
      recordNext.appendInt(stateRecord.getInt(state));
      stateRecord.setInt(state, record);
      parentRecords++;
    }

    /** Expands every frontier state by one level, table by table in batches of the capacity. */
    void expand(Side other, IterationControl control) {
      int level = depth + 1;
      MemorySegment offsets = bound.vector(0).idOffsetData();
      int[] states = batchStates();
      for (int t = 0; t < marks.length && !met; t++) {
        int count = 0;
        for (int i = 0; i < frontier.size && !met; i++) {
          int state = frontier.getInt(i);
          if (stateTable.getInt(state) != t) continue;
          offsets.setAtIndex(LE_LONG, count, stateOffset.getLong(state));
          states[count++] = state;
          if (count == vectorCapacity) {
            expandBatch(t, count, states, level, other, control);
            count = 0;
          }
        }
        if (count > 0 && !met) expandBatch(t, count, states, level, other, control);
      }
      depth = level;
      frontier.size = 0;
      for (int i = 0; i < next.size; i++) frontier.appendInt(next.getInt(i));
      next.size = 0;
    }

    private void expandBatch(
        int table, int count, int[] states, int level, Side other, IterationControl control) {
      bound.selectAll(count);
      bound.vector(0).setBaseAndCount(0, count);
      MemorySegment boundTables = bound.vector(0).tableIdData();
      for (int i = 0; i < count; i++) boundTables.setAtIndex(LE_LONG, i, tableIds[table]);
      for (Scan scan : scans) {
        if (scan.source != table || met || control.stopRequested()) continue;
        scan.scan.init(bound.vector(0));
        int rows;
        while (!met && (rows = scan.scan.next(scan.neighbours)) >= 0) {
          PackedChildSlices slices = scan.neighbours.state().packedSlices();
          for (int p = 0; p < slices.parentCount(); p++) {
            int parent = slices.parentPosition(p);
            long begin = slices.parentChildStart(p);
            long end = begin + slices.parentChildCount(p);
            for (long r = begin; r < end; r++) parentRows.setAtIndex(LE_INT, r, parent);
          }
          edgesScanned += rows;
          edgeStepRowsIn += rows;
          if (scan.step != null) {
            edgeStepCalls++;
            if (!scan.step.refine(scan.neighbours)) continue;
          }
          edgeStepRowsOut += scan.neighbours.state().selection().selectedCount();
          collect(scan, states, level, other);
        }
      }
    }

    /** Reaches each selected neighbour of a batch, recording its parent edge. */
    private void collect(Scan scan, int[] states, int level, Side other) {
      MemorySegment targetOffsets = scan.neighbours.vector(0).idOffsetData();
      MemorySegment edgeOffsets = scan.neighbours.vector(scan.edgeColumn).idOffsetData();
      NodeMarks targetMarks = marks[scan.target];
      NodeMarks otherMarks = other.marks[scan.target];
      int currentEpoch = epoch;
      selection.reset(scan.neighbours.state().selection());
      for (int row = selection.next(); row >= 0; row = selection.next()) {
        long offset = targetOffsets.getAtIndex(LE_LONG, row);
        int parent = states[parentRows.getAtIndex(LE_INT, row)];
        long edge = edgeOffsets.getAtIndex(LE_LONG, row);
        if (targetMarks.epoch(offset) == currentEpoch) {
          int state = targetMarks.state(offset);
          if (allPaths && stateLevel.getInt(state) == level) {
            addRecord(state, parent, scan.relTableId, edge);
          }
          continue;
        }
        int state = newState(scan.target, offset, level);
        frontierEntries++;
        addRecord(state, parent, scan.relTableId, edge);
        next.appendInt(state);
        if (otherMarks.epoch(offset) == currentEpoch) {
          int otherState = otherMarks.state(offset);
          meetForward.appendInt(backwardSide ? otherState : state);
          meetBackward.appendInt(backwardSide ? state : otherState);
          if (!allPaths) {
            met = true;
            return;
          }
        }
      }
    }

    void clearMarks() {
      for (NodeMarks mark : marks) if (mark != null) mark.clear();
    }

    private Column[] columns() {
      return new Column[] {
        stateTable,
        stateOffset,
        stateLevel,
        stateRecord,
        recordParent,
        recordRelTable,
        recordEdge,
        recordNext,
        frontier,
        next
      };
    }

    long bytes() {
      long bytes = 0;
      for (NodeMarks mark : marks) if (mark != null) bytes += mark.bytes();
      for (Column column : columns()) bytes += column.bytes();
      return bytes;
    }

    void close() {
      try {
        for (Scan scan : scans) scan.close();
      } finally {
        for (NodeMarks mark : marks) if (mark != null) mark.close();
        for (Column column : columns()) column.close();
      }
    }
  }

  /** One node table's marks, off-heap: the epoch of the run that reached a node and its state. */
  private final class NodeMarks {
    private static final int WIDTH = 8;
    private final long size;
    private final ScratchBuffers.Allocation allocation;
    private final MemorySegment data;

    NodeMarks(long size) {
      this.size = size;
      this.allocation = size == 0 ? null : ScratchBuffers.allocate(size * WIDTH, governor, scope);
      this.data = allocation == null ? MemorySegment.NULL : allocation.segment();
    }

    int epoch(long offset) {
      return data.get(LE_INT, offset * WIDTH);
    }

    int state(long offset) {
      return data.get(LE_INT, offset * WIDTH + 4);
    }

    void mark(long offset, int epoch, int state) {
      data.set(LE_INT, offset * WIDTH, epoch);
      data.set(LE_INT, offset * WIDTH + 4, state);
    }

    void clear() {
      for (long o = 0; o < size; o++) data.set(LE_INT, o * WIDTH, 0);
    }

    long bytes() {
      return size * WIDTH;
    }

    void close() {
      release(allocation);
    }
  }

  /** A growable off-heap column of fixed-width values, leased and grown geometrically. */
  private final class Column {
    private final int width;
    private ScratchBuffers.Allocation allocation;
    private MemorySegment data = MemorySegment.NULL;
    private int capacity;
    int size;

    Column(int width) {
      this.width = width;
    }

    private void ensure(int needed) {
      if (needed <= capacity) return;
      int grown = Math.max(needed, Math.max(64, capacity * 2));
      ScratchBuffers.Allocation next =
          ScratchBuffers.allocateGrown((long) grown * width, governor, scope);
      if (size > 0) MemorySegment.copy(data, 0, next.segment(), 0, (long) size * width);
      release(allocation);
      allocation = next;
      data = next.segment();
      capacity = grown;
    }

    void appendInt(int value) {
      ensure(size + 1);
      data.set(LE_INT, (long) size++ * width, value);
    }

    void appendLong(long value) {
      ensure(size + 1);
      data.set(LE_LONG, (long) size++ * width, value);
    }

    int getInt(int index) {
      return data.get(LE_INT, (long) index * width);
    }

    long getLong(int index) {
      return data.get(LE_LONG, (long) index * width);
    }

    void setInt(int index, int value) {
      data.set(LE_INT, (long) index * width, value);
    }

    long bytes() {
      return (long) capacity * width;
    }

    void close() {
      release(allocation);
      allocation = null;
      data = MemorySegment.NULL;
      capacity = 0;
      size = 0;
    }
  }

  /**
   * One directional relationship scan with its neighbour chunk and edge step. The forward side
   * reads a step's direction from its bound table; the backward side reads the opposite stored
   * direction from the other table, so it walks the same edges against the pattern.
   */
  private final class Scan {
    final RelTableScan scan;
    final DataChunk neighbours;
    final EdgeStep step;
    final int source;
    final int target;
    final int edgeColumn;
    final long relTableId;

    Scan(
        int stepIndex,
        RecursiveGraph.RelStep spec,
        RelDirection patternDirection,
        boolean backwardSide,
        ReadSnapshot snapshot,
        EdgeStepFactory factory) {
      int from = patternDirection == RelDirection.FWD ? spec.sourceTable() : spec.targetTable();
      int to = patternDirection == RelDirection.FWD ? spec.targetTable() : spec.sourceTable();
      RelDirection direction = backwardSide ? patternDirection.opposite() : patternDirection;
      source = backwardSide ? to : from;
      target = backwardSide ? from : to;
      edgeColumn = spec.columns().indexOf(1);
      if (edgeColumn < 0)
        throw new IllegalArgumentException("step " + stepIndex + ": _ID column projected");
      relTableId = spec.table().relTableId();
      RelTableScan opened = null;
      DataChunk chunk = null;
      EdgeStep created = null;
      try {
        opened =
            spec.table()
                .scan(
                    snapshot,
                    direction,
                    spec.columns(),
                    null,
                    null,
                    new GovernedMemory(governor, scope));
        chunk = DataChunk.create(vectorCapacity, governor, scope);
        for (int c = 0; c < spec.columns().size(); c++)
          chunk.setVector(
              c,
              ValueVector.allocate(
                  opened.vectorLayouts().get(c), vectorCapacity, chunk.state(), governor, scope));
        chunk.packedSliceWriter().begin(vectorCapacity, vectorCapacity);
        chunk.reset(0);
        if (factory != null) created = factory.create(0, stepIndex, chunk);
      } catch (RuntimeException | Error failure) {
        if (chunk != null) chunk.close();
        if (opened != null) opened.close();
        throw failure;
      }
      scan = opened;
      neighbours = chunk;
      step = created;
    }

    void close() {
      try {
        if (step instanceof AutoCloseable resource) resource.close();
      } catch (Exception failure) {
        throw new IllegalStateException("edge step close", failure);
      } finally {
        neighbours.close();
        scan.close();
      }
    }
  }
}
