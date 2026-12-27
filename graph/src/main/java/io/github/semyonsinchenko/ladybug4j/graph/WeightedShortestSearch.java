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
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The search of a weighted shortest path: native {@code WSHORTEST} and {@code ALL WSHORTEST} from
 * one source at a time. A path's cost is the sum of its relationships' weights; the result to each
 * destination is the lowest cost over every path of at most {@code maxLevel} hops, and with {@code
 * allPaths} every path of that cost, otherwise the first one found.
 *
 * <p>Native relaxes costs in place over at most {@code maxLevel} frontier rounds, so a cost can mix
 * paths of different rounds and its result depends on thread order. This search keeps a state per
 * node and hop level instead: round {@code k} expands the states created in round {@code k - 1},
 * every candidate arrival of the round is collected first, and a node takes the round's lowest
 * candidate only when it is lower than every cost the node reached in fewer hops (or equal, under
 * {@code allPaths}). A state that is not lower than one with fewer hops is dominated, because any
 * extension of it is matched by the same extension of the cheaper, shorter one, so the result is
 * exact. Each state keeps its parent records, so a path is rebuilt along them, never by native's
 * stop at the first zero cost; under {@code allPaths} a path that repeats a node, possible over
 * zero weights, is not reported, as the acyclic semantic native maps every shortest kind to.
 *
 * <p>A weight is read from its step's projected column as a {@code double}. A negative weight fails
 * with native's runtime message naming {@code function}; a null weight fails the same way, where
 * native reads an undefined value. Neighbours pass the steps' predicates; a node the {@code
 * expansionMask} rejects is reached but not expanded, as for every recursive node predicate.
 *
 * <p>Owns its scans, steps and buffers, all leased from {@code governor} in {@code scope} and grown
 * geometrically; close after the last run. Coordinator only: one run at a time.
 */
public final class WeightedShortestSearch implements AutoCloseable {

  /** The storage type of a step's weight column, read as a {@code double}. */
  public enum WeightType {
    INT8,
    UINT8,
    INT16,
    UINT16,
    INT32,
    UINT32,
    INT64,
    UINT64,
    FLOAT,
    DOUBLE
  }

  /**
   * The weight of one relationship step: the index of its column among the step's projected
   * columns, and the column's type.
   */
  public record StepWeight(int column, WeightType type) {
    public StepWeight {
      Objects.requireNonNull(type, "type");
      if (column < 1) throw new IllegalArgumentException("column");
    }
  }

  /**
   * A weight the search cannot use: negative, or null. The message is native's runtime text without
   * its exception-kind prefix; the processor reports it as a native runtime error.
   */
  public static final class InvalidWeightException extends RuntimeException {
    InvalidWeightException(String message) {
      super(message);
    }
  }

  private static final int NO_STATE = -1;
  private static final int DECLINED = -2;

  private final RecursiveGraph graph;
  private final StepWeight[] weights;
  private final int maxLevel;
  private final boolean allPaths;
  private final String function;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final int vectorCapacity;
  private final long[] tableIds;
  private final List<Scan> scans = new ArrayList<>();
  private final NodeColumns[] nodes;
  private final DataChunk bound;
  private final ScratchBuffers.Allocation parentAllocation;
  private final MemorySegment parentRows;
  private final SelectionCursor selection = new SelectionCursor();

  // States: one per (node, level) that improved; records: their parent edges.
  private final Column stateTable = new Column(4);
  private final Column stateOffset = new Column(8);
  private final Column stateLevel = new Column(4);
  private final Column stateCost = new Column(8);
  private final Column stateRecord = new Column(4);
  private final Column stateNextOfNode = new Column(4);
  private final Column recordParent = new Column(4);
  private final Column recordRelTable = new Column(8);
  private final Column recordEdge = new Column(8);
  private final Column recordNext = new Column(4);

  // Candidates of one round, and the frontier of the next.
  private final Column candidateTable = new Column(4);
  private final Column candidateOffset = new Column(8);
  private final Column candidateCost = new Column(8);
  private final Column candidateParent = new Column(4);
  private final Column candidateRelTable = new Column(8);
  private final Column candidateEdge = new Column(8);
  private final Column frontier = new Column(4);
  private final Column nextFrontier = new Column(4);
  private final Column reached = new Column(4);

  private SemiMask[] expansionMask;
  private int epoch;
  private int round;
  private int sourceTable = -1;
  private long sourceOffset;
  private long relaxations;
  private boolean closed;

  // The resumable path enumeration of the last run.
  private int cursorNode;
  private int cursorState = NO_STATE;
  private int depth;
  private int[] pathStates = new int[0];
  private int[] pathRecords = new int[0];
  private long emitted;

  public WeightedShortestSearch(
      RecursiveGraph graph,
      StepWeight[] weights,
      int maxLevel,
      boolean allPaths,
      String function,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope,
      int vectorCapacity,
      EdgeStepFactory steps) {
    this.graph = Objects.requireNonNull(graph, "graph");
    if (weights.length != graph.steps().size())
      throw new IllegalArgumentException("weights: one per graph step");
    if (maxLevel < 1) throw new IllegalArgumentException("maxLevel");
    if (vectorCapacity < 1) throw new IllegalArgumentException("vectorCapacity");
    this.weights = weights.clone();
    this.maxLevel = maxLevel;
    this.allPaths = allPaths;
    this.function = Objects.requireNonNull(function, "function");
    this.governor = governor;
    this.scope = scope;
    this.vectorCapacity = vectorCapacity;
    this.tableIds = new long[graph.nodes().size()];
    this.nodes = new NodeColumns[graph.nodes().size()];
    DataChunk boundChunk = null;
    ScratchBuffers.Allocation parents = null;
    try {
      for (int t = 0; t < nodes.length; t++) {
        tableIds[t] = graph.nodes().get(t).tableId();
        nodes[t] = new NodeColumns(graph.nodes().get(t).maxOffset() + 1);
      }
      boundChunk = DataChunk.create(vectorCapacity, governor, scope);
      boundChunk.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(false), vectorCapacity, boundChunk.state(), governor, scope));
      parents = ScratchBuffers.allocate((long) vectorCapacity * 4, governor, scope);
      for (int s = 0; s < graph.steps().size(); s++) {
        RecursiveGraph.RelStep step = graph.steps().get(s);
        if (weights[s].column() >= step.columns().size() || !step.columns().contains(1))
          throw new IllegalArgumentException("step " + s + ": weight and _ID columns projected");
        for (RelDirection direction : step.directions()) {
          scans.add(new Scan(s, step, direction, snapshot, steps));
        }
      }
    } catch (RuntimeException | Error failure) {
      for (Scan scan : scans) scan.close();
      for (NodeColumns node : nodes) if (node != null) node.close();
      if (boundChunk != null) boundChunk.close();
      release(parents);
      closeColumns();
      throw failure;
    }
    this.bound = boundChunk;
    this.parentAllocation = parents;
    this.parentRows = parents.segment();
  }

  /**
   * Restricts expansion above the source to the nodes {@code mask} admits, one entry per graph node
   * table; {@code null} lifts the restriction.
   */
  public void expandOnly(SemiMask[] mask) {
    if (mask != null && mask.length != nodes.length)
      throw new IllegalArgumentException("mask: one entry per graph node table");
    expansionMask = mask;
  }

  /** Searches from node {@code offset} of graph node table {@code table}. */
  public void run(int table, long offset, IterationControl control) {
    ensureOpen();
    Objects.requireNonNull(control, "control");
    if (epoch == Integer.MAX_VALUE) {
      for (NodeColumns node : nodes) node.clearStamps();
      epoch = 0;
    }
    epoch++;
    sourceTable = table;
    sourceOffset = offset;
    stateTable.size = 0;
    stateOffset.size = 0;
    stateLevel.size = 0;
    stateCost.size = 0;
    stateRecord.size = 0;
    stateNextOfNode.size = 0;
    recordParent.size = 0;
    recordRelTable.size = 0;
    recordEdge.size = 0;
    recordNext.size = 0;
    frontier.size = 0;
    reached.size = 0;
    resetEnumeration();
    NodeColumns source = nodes[table];
    int sourceState = newState(table, offset, 0, 0.0);
    source.reach(offset, epoch, 0.0, sourceState);
    frontier.appendInt(sourceState);
    for (int level = 1; level <= maxLevel && frontier.size > 0; level++) {
      if (control.stopRequested()) return;
      clearCandidates();
      expandFrontier(level == 1, control);
      if (round == Integer.MAX_VALUE) {
        for (NodeColumns node : nodes) node.clearRounds();
        round = 0;
      }
      round++;
      applyCandidates(level);
      frontier.size = 0;
      for (int i = 0; i < nextFrontier.size; i++) frontier.appendInt(nextFrontier.getInt(i));
      nextFrontier.size = 0;
    }
  }

  private void clearCandidates() {
    candidateTable.size = 0;
    candidateOffset.size = 0;
    candidateCost.size = 0;
    candidateParent.size = 0;
    candidateRelTable.size = 0;
    candidateEdge.size = 0;
  }

  /** Scans the neighbours of every frontier state, table by table in batches of the capacity. */
  private void expandFrontier(boolean sources, IterationControl control) {
    MemorySegment offsets = bound.vector(0).idOffsetData();
    for (int t = 0; t < nodes.length; t++) {
      SemiMask mask = sources || expansionMask == null ? null : expansionMask[t];
      int count = 0;
      int[] batchStates = batchStates();
      for (int i = 0; i < frontier.size; i++) {
        int state = frontier.getInt(i);
        if (stateTable.getInt(state) != t) continue;
        long offset = stateOffset.getLong(state);
        if (mask != null && !mask.isMasked(offset)) continue;
        offsets.setAtIndex(LE_LONG, count, offset);
        batchStates[count++] = state;
        if (count == vectorCapacity) {
          expandBatch(t, count, batchStates, control);
          count = 0;
        }
      }
      if (count > 0) expandBatch(t, count, batchStates, control);
    }
  }

  private int[] batchStatesScratch = new int[0];

  private int[] batchStates() {
    if (batchStatesScratch.length < vectorCapacity) batchStatesScratch = new int[vectorCapacity];
    return batchStatesScratch;
  }

  private void expandBatch(int table, int count, int[] batchStates, IterationControl control) {
    bound.selectAll(count);
    bound.vector(0).setBaseAndCount(0, count);
    MemorySegment boundTables = bound.vector(0).tableIdData();
    for (int i = 0; i < count; i++) boundTables.setAtIndex(LE_LONG, i, tableIds[table]);
    for (Scan scan : scans) {
      if (scan.source != table || control.stopRequested()) continue;
      scan.scan.init(bound.vector(0));
      int rows;
      while ((rows = scan.scan.next(scan.neighbours)) >= 0) {
        PackedChildSlices slices = scan.neighbours.state().packedSlices();
        for (int p = 0; p < slices.parentCount(); p++) {
          int parent = slices.parentPosition(p);
          long begin = slices.parentChildStart(p);
          long end = begin + slices.parentChildCount(p);
          for (long r = begin; r < end; r++) parentRows.setAtIndex(LE_INT, r, parent);
        }
        if (scan.step != null && !scan.step.refine(scan.neighbours)) continue;
        collect(scan, batchStates);
      }
    }
  }

  /** Appends one candidate per selected neighbour of a batch. */
  private void collect(Scan scan, int[] batchStates) {
    ValueVector targets = scan.neighbours.vector(0);
    MemorySegment targetOffsets = targets.idOffsetData();
    MemorySegment edgeOffsets = scan.neighbours.vector(scan.edgeColumn).idOffsetData();
    VectorView weightView = scan.neighbours.vector(scan.weight.column()).view();
    selection.reset(scan.neighbours.state().selection());
    for (int row = selection.next(); row >= 0; row = selection.next()) {
      relaxations++;
      if (!weightView.isValid(row)) {
        throw new InvalidWeightException(
            "Found null weight. This is not a supported weight for " + function);
      }
      double weight = weight(weightView, row, scan.weight.type());
      if (weight < 0) {
        throw new InvalidWeightException(
            "Found negative weight "
                + render(weightView, row, scan.weight.type())
                + ". This is not a supported weight for "
                + function);
      }
      int parent = batchStates[parentRows.getAtIndex(LE_INT, row)];
      candidateTable.appendInt(scan.target);
      candidateOffset.appendLong(targetOffsets.getAtIndex(LE_LONG, row));
      candidateCost.appendDouble(stateCost.getDouble(parent) + weight);
      candidateParent.appendInt(parent);
      candidateRelTable.appendLong(scan.relTableId);
      candidateEdge.appendLong(edgeOffsets.getAtIndex(LE_LONG, row));
    }
  }

  private static double weight(VectorView view, int row, WeightType type) {
    return switch (type) {
      case INT8 -> view.getByte(row);
      case UINT8 -> Byte.toUnsignedInt(view.getByte(row));
      case INT16 -> view.getShort(row);
      case UINT16 -> Short.toUnsignedInt(view.getShort(row));
      case INT32 -> view.getInt(row);
      case UINT32 -> Integer.toUnsignedLong(view.getInt(row));
      case INT64 -> view.getLong(row);
      case UINT64 -> unsignedToDouble(view.getLong(row));
      case FLOAT -> view.getFloat(row);
      case DOUBLE -> view.getDouble(row);
    };
  }

  private static double unsignedToDouble(long value) {
    double high = (double) (value >>> 1) * 2.0;
    return high + (value & 1);
  }

  /** The weight as native's {@code std::format("{}", weight)} writes it in the error message. */
  private static String render(VectorView view, int row, WeightType type) {
    return switch (type) {
      case INT8, INT16, INT32, INT64 -> Long.toString((long) weight(view, row, type));
      case UINT8, UINT16, UINT32, UINT64 -> Long.toUnsignedString((long) weight(view, row, type));
      case FLOAT -> shortest(Float.toString(view.getFloat(row)));
      case DOUBLE -> shortest(Double.toString(view.getDouble(row)));
    };
  }

  private static String shortest(String text) {
    return text.endsWith(".0") ? text.substring(0, text.length() - 2) : text;
  }

  /** Keeps each node's lowest candidate of the round when it improves on fewer hops. */
  private void applyCandidates(int level) {
    for (int c = 0; c < candidateTable.size; c++) {
      NodeColumns node = nodes[candidateTable.getInt(c)];
      long offset = candidateOffset.getLong(c);
      node.offerRound(offset, round, candidateCost.getDouble(c));
    }
    for (int c = 0; c < candidateTable.size; c++) {
      int table = candidateTable.getInt(c);
      long offset = candidateOffset.getLong(c);
      if (table == sourceTable && offset == sourceOffset) continue;
      NodeColumns node = nodes[table];
      double cost = candidateCost.getDouble(c);
      if (cost != node.roundMin(offset)) continue;
      int existing = node.roundState(offset);
      if (existing == DECLINED) continue;
      if (existing >= 0) {
        if (allPaths) addRecord(existing, c);
        continue;
      }
      boolean seen = node.stamp(offset) == epoch;
      double best = seen ? node.best(offset) : Double.POSITIVE_INFINITY;
      if (!(cost < best || (allPaths && cost == best))) {
        node.setRoundState(offset, DECLINED);
        continue;
      }
      int state = newState(table, offset, level, cost);
      addRecord(state, c);
      if (!seen) {
        node.reach(offset, epoch, cost, state);
        reached.appendInt(state);
      } else {
        stateNextOfNode.setInt(state, node.head(offset));
        node.setHead(offset, state);
        if (cost < best) node.setBest(offset, cost, state);
      }
      node.setRoundState(offset, state);
      nextFrontier.appendInt(state);
    }
  }

  private int newState(int table, long offset, int level, double cost) {
    int state = stateTable.size;
    stateTable.appendInt(table);
    stateOffset.appendLong(offset);
    stateLevel.appendInt(level);
    stateCost.appendDouble(cost);
    stateRecord.appendInt(NO_STATE);
    stateNextOfNode.appendInt(NO_STATE);
    return state;
  }

  private void addRecord(int state, int candidate) {
    int record = recordParent.size;
    recordParent.appendInt(candidateParent.getInt(candidate));
    recordRelTable.appendLong(candidateRelTable.getLong(candidate));
    recordEdge.appendLong(candidateEdge.getLong(candidate));
    recordNext.appendInt(stateRecord.getInt(state));
    stateRecord.setInt(state, record);
  }

  /** Neighbour relaxations of every run so far: one per scanned, passing relationship. */
  public long relaxations() {
    return relaxations;
  }

  /** Paths returned since the last run started. */
  public long emittedPaths() {
    return emitted;
  }

  private void resetEnumeration() {
    cursorNode = 0;
    cursorState = NO_STATE;
    depth = 0;
    emitted = 0;
  }

  /**
   * Fills up to the vectors' capacity with the last run's paths and returns the count, 0 at the
   * end: per path its destination, hop count and cost, and, when {@code nodeIds} and {@code relIds}
   * are given, its intermediate node IDs and relationship IDs from the source, or from the
   * destination with {@code reverse}. Every vector is caller-owned and published from row 0.
   */
  public int fill(
      ValueVector dstIds,
      ValueVector lengths,
      ValueVector costs,
      ValueVector nodeIds,
      ValueVector relIds,
      boolean reverse) {
    ensureOpen();
    boolean elements = nodeIds != null;
    int capacity =
        (int) Math.min(dstIds.capacity(), Math.min(lengths.capacity(), costs.capacity()));
    if (elements) capacity = (int) Math.min(capacity, nodeIds.capacity());
    VectorView ids = dstIds.openWriteView(0, capacity);
    VectorView lens = lengths.openWriteView(0, capacity);
    VectorView costView = costs.openWriteView(0, capacity);
    if (dstIds.layout().nullable()) ids.fillAllValid();
    if (lengths.layout().nullable()) lens.fillAllValid();
    if (costs.layout().nullable()) costView.fillAllValid();
    ElementWriter writer = elements ? new ElementWriter(nodeIds, relIds, capacity) : null;
    int count = 0;
    while (count < capacity && advance()) {
      int destination = pathStates[0];
      int table = stateTable.getInt(destination);
      ids.setId(count, tableIds[table], stateOffset.getLong(destination));
      lens.setLong(count, depth);
      costView.setDouble(count, stateCost.getDouble(destination));
      if (writer != null) writer.write(count, reverse);
      count++;
      emitted++;
    }
    dstIds.setBaseAndCount(0, count);
    lengths.setBaseAndCount(0, count);
    costs.setBaseAndCount(0, count);
    if (writer != null) writer.publish(count);
    return count;
  }

  /**
   * Moves to the next path: {@link #pathStates} holds its states from the destination ({@code 0})
   * to the state after the source, {@link #pathRecords} the record taken from each, and {@link
   * #depth} its hop count.
   */
  private boolean advance() {
    while (true) {
      if (depth > 0) {
        if (!allPaths) {
          depth = 0;
        } else if (nextChoice()) {
          if (simple()) return true;
          continue;
        }
      }
      if (!nextDestinationState()) return false;
      if (!allPaths || simple()) return true;
    }
  }

  /** Starts the first path of the next destination state of the lowest cost; false at the end. */
  private boolean nextDestinationState() {
    while (true) {
      if (cursorState != NO_STATE) {
        cursorState = stateNextOfNode.getInt(cursorState);
      } else {
        if (cursorNode >= reached.size) return false;
        int first = reached.getInt(cursorNode++);
        NodeColumns node = nodes[stateTable.getInt(first)];
        long offset = stateOffset.getLong(first);
        cursorState = allPaths ? node.head(offset) : node.bestState(offset);
        if (!allPaths) {
          descend(cursorState);
          cursorState = NO_STATE;
          return true;
        }
      }
      if (cursorState == NO_STATE) continue;
      int table = stateTable.getInt(cursorState);
      long offset = stateOffset.getLong(cursorState);
      if (stateCost.getDouble(cursorState) != nodes[table].best(offset)) continue;
      descend(cursorState);
      return true;
    }
  }

  /** Follows the first record of every state from {@code state} down to the source. */
  private void descend(int state) {
    int level = stateLevel.getInt(state);
    if (pathStates.length < level) {
      pathStates = new int[Math.max(level, 2 * pathStates.length)];
      pathRecords = new int[pathStates.length];
    }
    depth = level;
    fillFrom(0, state);
  }

  private void fillFrom(int from, int state) {
    for (int k = from; k < depth; k++) {
      pathStates[k] = state;
      int record = stateRecord.getInt(state);
      pathRecords[k] = record;
      state = recordParent.getInt(record);
    }
  }

  /** Steps the deepest record that has another alternative; false when none has. */
  private boolean nextChoice() {
    for (int k = depth - 1; k >= 0; k--) {
      int next = recordNext.getInt(pathRecords[k]);
      if (next != NO_STATE) {
        pathRecords[k] = next;
        if (k + 1 < depth) fillFrom(k + 1, recordParent.getInt(next));
        return true;
      }
    }
    return false;
  }

  /** Whether the current path visits no node twice, the source included. */
  private boolean simple() {
    for (int i = 0; i <= depth; i++) {
      int tableI = i < depth ? stateTable.getInt(pathStates[i]) : sourceTable;
      long offsetI = i < depth ? stateOffset.getLong(pathStates[i]) : sourceOffset;
      for (int j = i + 1; j <= depth; j++) {
        int tableJ = j < depth ? stateTable.getInt(pathStates[j]) : sourceTable;
        long offsetJ = j < depth ? stateOffset.getLong(pathStates[j]) : sourceOffset;
        if (tableI == tableJ && offsetI == offsetJ) return false;
      }
    }
    return true;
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
      int intermediates = depth - 1;
      if (nodeCount + intermediates > nodeChild.capacity()) {
        nodeIds.ensureChildCapacity(0, nodeCount + intermediates);
        nodeElements = openElements(nodeChild);
      }
      if (relCount + depth > relChild.capacity()) {
        relIds.ensureChildCapacity(0, relCount + depth);
        relElements = openElements(relChild);
      }
      // pathStates[1..depth) are the intermediate nodes from the destination side.
      for (int k = 0; k < intermediates; k++) {
        int state = pathStates[reverse ? 1 + k : intermediates - k];
        nodeElements.setId(
            nodeCount++, tableIds[stateTable.getInt(state)], stateOffset.getLong(state));
      }
      for (int k = 0; k < depth; k++) {
        int record = pathRecords[reverse ? k : depth - 1 - k];
        relElements.setId(relCount++, recordRelTable.getLong(record), recordEdge.getLong(record));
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

  /** The graph node-table index of node table {@code tableId}, or -1. */
  public int nodeTableIndex(long tableId) {
    for (int t = 0; t < tableIds.length; t++) if (tableIds[t] == tableId) return t;
    return -1;
  }

  /** The governed bytes this search holds. */
  public long allocatedBytes() {
    long bytes = 0;
    for (NodeColumns node : nodes) bytes += node.bytes();
    for (Column column : columns()) bytes += column.bytes();
    return bytes;
  }

  private Column[] columns() {
    return new Column[] {
      stateTable, stateOffset, stateLevel, stateCost, stateRecord, stateNextOfNode,
      recordParent, recordRelTable, recordEdge, recordNext, candidateTable, candidateOffset,
      candidateCost, candidateParent, candidateRelTable, candidateEdge, frontier, nextFrontier,
      reached
    };
  }

  private void closeColumns() {
    for (Column column : columns()) column.close();
  }

  private void ensureOpen() {
    if (closed) throw new IllegalStateException("weighted shortest search closed");
  }

  @Override
  public void close() {
    if (closed) return;
    closed = true;
    try {
      for (Scan scan : scans) scan.close();
    } finally {
      for (NodeColumns node : nodes) node.close();
      bound.close();
      release(parentAllocation);
      closeColumns();
    }
  }

  private static void release(ScratchBuffers.Allocation allocation) {
    if (allocation != null) {
      allocation.lease().close();
      allocation.owner().close();
    }
  }

  /**
   * One node table's per-node state, off-heap: the run stamp, best cost and head state of the
   * node's states (its best state under one path), and the round stamp, minimum and state.
   */
  private final class NodeColumns {
    private static final int STAMP = 0;
    private static final int HEAD = 4;
    private static final int BEST_STATE = 8;
    private static final int ROUND_STAMP = 12;
    private static final int ROUND_STATE = 16;
    private static final int BEST = 24;
    private static final int ROUND_MIN = 32;
    private static final int WIDTH = 40;

    private final long size;
    private final ScratchBuffers.Allocation allocation;
    private final MemorySegment data;

    NodeColumns(long size) {
      this.size = size;
      this.allocation = size == 0 ? null : ScratchBuffers.allocate(size * WIDTH, governor, scope);
      this.data = allocation == null ? MemorySegment.NULL : allocation.segment();
      if (size > 0) data.fill((byte) 0);
    }

    private long at(long offset, int field) {
      return offset * WIDTH + field;
    }

    int stamp(long offset) {
      return data.get(LE_INT, at(offset, STAMP));
    }

    void reach(long offset, int epoch, double cost, int state) {
      data.set(LE_INT, at(offset, STAMP), epoch);
      data.set(LE_INT, at(offset, HEAD), state);
      data.set(LE_INT, at(offset, BEST_STATE), state);
      data.set(DOUBLE, at(offset, BEST), cost);
    }

    double best(long offset) {
      return data.get(DOUBLE, at(offset, BEST));
    }

    int bestState(long offset) {
      return data.get(LE_INT, at(offset, BEST_STATE));
    }

    void setBest(long offset, double cost, int state) {
      data.set(DOUBLE, at(offset, BEST), cost);
      data.set(LE_INT, at(offset, BEST_STATE), state);
    }

    int head(long offset) {
      return data.get(LE_INT, at(offset, HEAD));
    }

    void setHead(long offset, int state) {
      data.set(LE_INT, at(offset, HEAD), state);
    }

    void offerRound(long offset, int round, double cost) {
      if (data.get(LE_INT, at(offset, ROUND_STAMP)) != round) {
        data.set(LE_INT, at(offset, ROUND_STAMP), round);
        data.set(DOUBLE, at(offset, ROUND_MIN), cost);
        data.set(LE_INT, at(offset, ROUND_STATE), NO_STATE);
      } else if (cost < data.get(DOUBLE, at(offset, ROUND_MIN))) {
        data.set(DOUBLE, at(offset, ROUND_MIN), cost);
      }
    }

    double roundMin(long offset) {
      return data.get(DOUBLE, at(offset, ROUND_MIN));
    }

    int roundState(long offset) {
      return data.get(LE_INT, at(offset, ROUND_STATE));
    }

    void setRoundState(long offset, int state) {
      data.set(LE_INT, at(offset, ROUND_STATE), state);
    }

    void clearStamps() {
      for (long o = 0; o < size; o++) data.set(LE_INT, at(o, STAMP), 0);
    }

    void clearRounds() {
      for (long o = 0; o < size; o++) data.set(LE_INT, at(o, ROUND_STAMP), 0);
    }

    long bytes() {
      return size * WIDTH;
    }

    void close() {
      release(allocation);
    }
  }

  private static final ValueLayout.OfDouble DOUBLE =
      ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);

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
      int next = Math.max(needed, Math.max(64, capacity * 2));
      ScratchBuffers.Allocation grown =
          ScratchBuffers.allocateGrown((long) next * width, governor, scope);
      if (size > 0) MemorySegment.copy(data, 0, grown.segment(), 0, (long) size * width);
      release(allocation);
      allocation = grown;
      data = grown.segment();
      capacity = next;
    }

    void appendInt(int value) {
      ensure(size + 1);
      data.set(LE_INT, (long) size++ * width, value);
    }

    void appendLong(long value) {
      ensure(size + 1);
      data.set(LE_LONG, (long) size++ * width, value);
    }

    void appendDouble(double value) {
      ensure(size + 1);
      data.set(DOUBLE, (long) size++ * width, value);
    }

    int getInt(int index) {
      return data.get(LE_INT, (long) index * width);
    }

    long getLong(int index) {
      return data.get(LE_LONG, (long) index * width);
    }

    double getDouble(int index) {
      return data.get(DOUBLE, (long) index * width);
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

  /** One directional relationship scan with its neighbour chunk and edge step. */
  private final class Scan {
    final RelTableScan scan;
    final DataChunk neighbours;
    final EdgeStep step;
    final int source;
    final int target;
    final int edgeColumn;
    final long relTableId;
    final StepWeight weight;

    Scan(
        int stepIndex,
        RecursiveGraph.RelStep spec,
        RelDirection direction,
        ReadSnapshot snapshot,
        EdgeStepFactory factory) {
      source = direction == RelDirection.FWD ? spec.sourceTable() : spec.targetTable();
      target = direction == RelDirection.FWD ? spec.targetTable() : spec.sourceTable();
      edgeColumn = spec.columns().indexOf(1);
      relTableId = spec.table().relTableId();
      weight = weights[stepIndex];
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
