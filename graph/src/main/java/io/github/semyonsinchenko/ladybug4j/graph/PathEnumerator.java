package io.github.semyonsinchenko.ladybug4j.graph;

import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import java.util.Objects;

/**
 * Enumerates the paths a completed parent-recording run reached. One instance belongs to one {@link
 * FrontierRuntime} ({@code EXECUTION_GLOBAL}) and is reused: {@link #reset} starts an enumeration,
 * and {@link #fill} resumes it across caller-owned batches. The DFS mirrors native {@code
 * PathsOutputWriter::dfsSlow} with primitive stacks; it allocates no object per path or per parent
 * record.
 *
 * <p>Masks and the optional output-table filter are indexed by graph node-table index; a null mask
 * array or a null element means no mask, and a null table filter means every table. The path-node
 * mask is tested on every candidate except level 1 (the source), so it covers the intermediate
 * nodes only. A destination outside the output table filter or the output mask reports no path, so
 * the caller's limit counts only destinations it will emit.
 *
 * <p>With path elements (change 114), each reported path also gets its intermediate node IDs {@code
 * v1 … v(L-1)} and relationship IDs {@code e1 … eL} in source-to-destination order, read from the
 * same primitive stacks: {@code stack[0]} is the destination's record, whose parent is {@code
 * v(L-1)} and whose edge is {@code eL}, so relationships come from stack positions {@code depth-1 …
 * 0} and intermediate nodes from the parents at positions {@code depth-2 … 0}. The element lists'
 * child domains grow geometrically under the governor and are reused across batches.
 *
 * <p>The ACYCLIC rule is GQL's: every node of {@code v0 … vL} is distinct, the source and the
 * destination included, so a path that returns to its source or ends at an earlier node, and a
 * self-loop, are rejected. Native {@code v0.22.1} keeps only {@code v0 … v(L-2)} distinct (change
 * 135.17, D12). Each candidate parent is compared with the destination and the parents already on
 * the stack, on append, on replace and when a destination's first record is taken.
 */
public final class PathEnumerator {
  private final FrontierRuntime runtime;
  private int lowerBound;
  private PathSemantic semantic;
  private SemiMask[] pathNodeMask;

  /** Whether a destination reports only its first path (change 152, {@code SHORTEST}). */
  private boolean onePathPerDestination;

  /** Set when the last returned path ended a one-path destination. */
  private boolean destinationDone;

  private SemiMask[] outputNodeMask;
  private boolean[] outputTables;
  private long limit;
  private long emitted;
  private long rejected;
  private boolean endedAtLimit;
  private boolean zeroChecked;
  private int scanTable;
  private long scanOffset;
  private int destinationTable = -1;
  private long destinationOffset;
  private int depth;
  private boolean backtracking;
  private long[] stackRecord = new long[16];
  private int[] stackLevel = new int[16];
  private int[] stackParentTable = new int[16];
  private long[] stackParentOffset = new long[16];
  private int[] stackEdgeRelTable = new int[16];
  private long[] stackEdgeOffset = new long[16];

  PathEnumerator(FrontierRuntime runtime) {
    this.runtime = runtime;
  }

  /**
   * Starts a traversal over the last recording run's parent records. {@code lowerBound} is the
   * shortest path length to report; {@code limit} caps the number of paths emitted across all
   * subsequent {@link #fill} calls, with 0 emitting none.
   */
  public void reset(
      int lowerBound,
      PathSemantic semantic,
      SemiMask[] pathNodeMask,
      SemiMask[] outputNodeMask,
      long limit) {
    reset(lowerBound, semantic, pathNodeMask, outputNodeMask, null, limit);
  }

  /**
   * {@link #reset(int, PathSemantic, SemiMask[], SemiMask[], long)} with an output-table filter
   * indexed by graph node-table index: a destination whose table is not allowed reports no path. A
   * null filter allows every table. The filter keeps a caller's limit from being consumed by paths
   * it would drop afterwards.
   */
  public void reset(
      int lowerBound,
      PathSemantic semantic,
      SemiMask[] pathNodeMask,
      SemiMask[] outputNodeMask,
      boolean[] outputTables,
      long limit) {
    reset(lowerBound, semantic, pathNodeMask, outputNodeMask, outputTables, limit, false);
  }

  /**
   * {@link #reset(int, PathSemantic, SemiMask[], SemiMask[], boolean[], long)} that, with {@code
   * onePathPerDestination}, reports only the first path the traversal finds to each destination:
   * one shortest path when the run activated first visits (change 152).
   */
  public void reset(
      int lowerBound,
      PathSemantic semantic,
      SemiMask[] pathNodeMask,
      SemiMask[] outputNodeMask,
      boolean[] outputTables,
      long limit,
      boolean onePathPerDestination) {
    if (!runtime.recordsParents())
      throw new IllegalStateException("runtime does not record parents");
    if (lowerBound < 0) throw new IllegalArgumentException("lowerBound");
    Objects.requireNonNull(semantic, "semantic");
    if (limit < 0) throw new IllegalArgumentException("limit");
    validateMask(pathNodeMask, "pathNodeMask");
    validateMask(outputNodeMask, "outputNodeMask");
    if (outputTables != null && outputTables.length != runtime.nodeTableCount())
      throw new IllegalArgumentException("outputTables: one entry per graph node table");
    this.lowerBound = lowerBound;
    this.semantic = semantic;
    this.pathNodeMask = pathNodeMask;
    this.outputNodeMask = outputNodeMask;
    this.outputTables = outputTables;
    this.limit = limit;
    this.onePathPerDestination = onePathPerDestination;
    destinationDone = false;
    emitted = 0;
    rejected = 0;
    endedAtLimit = limit == 0;
    zeroChecked = false;
    scanTable = 0;
    scanOffset = 0;
    destinationTable = -1;
    destinationOffset = 0;
    depth = 0;
    backtracking = false;
  }

  private void validateMask(SemiMask[] mask, String name) {
    if (mask != null && mask.length != runtime.nodeTableCount())
      throw new IllegalArgumentException(name + ": one entry per graph node table");
  }

  /**
   * Fills up to {@code min(dstIds.capacity(), lengths.capacity())} paths and returns the count, 0
   * at the end. Both vectors are caller-owned and are published from row 0. The stop signal is
   * checked once per call.
   */
  public int fill(ValueVector dstIds, ValueVector lengths, IterationControl control) {
    return fill(dstIds, lengths, null, null, control);
  }

  /**
   * {@link #fill(ValueVector, ValueVector, IterationControl)} that also writes each path's
   * intermediate node IDs into {@code nodeIds} and its relationship IDs into {@code relIds}, two
   * caller-owned {@code LIST(INTERNAL_ID)} vectors published from row 0 with their child domains;
   * both are null for no elements. A length-0 path has empty lists.
   *
   * @throws IllegalArgumentException if only one element vector is given, or one is not a list of
   *     internal IDs
   */
  public int fill(
      ValueVector dstIds,
      ValueVector lengths,
      ValueVector nodeIds,
      ValueVector relIds,
      IterationControl control) {
    return fill(dstIds, lengths, nodeIds, relIds, false, control);
  }

  /**
   * {@link #fill(ValueVector, ValueVector, ValueVector, ValueVector, IterationControl)} that, when
   * {@code reverse} is set, writes each path's elements in destination-to-source order: a caller
   * whose search started from the pattern's right node reports them left to right this way.
   */
  public int fill(
      ValueVector dstIds,
      ValueVector lengths,
      ValueVector nodeIds,
      ValueVector relIds,
      boolean reverse,
      IterationControl control) {
    Objects.requireNonNull(dstIds, "dstIds");
    Objects.requireNonNull(lengths, "lengths");
    Objects.requireNonNull(control, "control");
    if (!runtime.recordsParents())
      throw new IllegalStateException("runtime does not record parents");
    if (dstIds.layout().form() != VectorLayout.Form.INTERNAL_ID)
      throw new IllegalArgumentException("dstIds: expected INTERNAL_ID");
    if (lengths.layout().form() != VectorLayout.Form.FIXED_WIDTH
        || lengths.layout().byteWidth() != 8)
      throw new IllegalArgumentException("lengths: expected fixed-width 64-bit");
    boolean elements = nodeIds != null || relIds != null;
    if (elements) {
      requireIdList(nodeIds, "nodeIds");
      requireIdList(relIds, "relIds");
    }
    int capacity = (int) Math.min(dstIds.capacity(), lengths.capacity());
    if (elements) {
      capacity = (int) Math.min(capacity, Math.min(nodeIds.capacity(), relIds.capacity()));
    }
    if (capacity == 0 || endedAtLimit || runtime.sourceRuns() == 0) {
      if (elements) {
        publishEmpty(nodeIds);
        publishEmpty(relIds);
      }
      return 0;
    }
    if (control.stopRequested()) return 0;
    VectorView ids = dstIds.openWriteView(0, capacity);
    VectorView lens = lengths.openWriteView(0, capacity);
    if (dstIds.layout().nullable()) ids.fillAllValid();
    if (lengths.layout().nullable()) lens.fillAllValid();
    VectorView nodeLists = null;
    VectorView relLists = null;
    ValueVector nodeChild = null;
    ValueVector relChild = null;
    VectorView nodeElements = null;
    VectorView relElements = null;
    int nodeCount = 0;
    int relCount = 0;
    if (elements) {
      nodeLists = openLists(nodeIds, capacity);
      relLists = openLists(relIds, capacity);
      nodeChild = nodeIds.child(0);
      relChild = relIds.child(0);
      nodeElements = openElements(nodeChild);
      relElements = openElements(relChild);
    }
    int count = 0;
    while (count < capacity) {
      if (!advance()) break;
      if (depth == 0) {
        ids.setId(count, runtime.nodeTableId(runtime.sourceTableIndex()), runtime.sourceOffset());
        lens.setLong(count, 0);
      } else {
        ids.setId(count, runtime.nodeTableId(destinationTable), destinationOffset);
        lens.setLong(count, stackLevel[0]);
      }
      if (elements) {
        int hops = depth;
        int intermediates = hops == 0 ? 0 : hops - 1;
        // No overflow: element counts stay within Limits.MAX_VECTOR_CAPACITY (1e9), which
        // ensureChildCapacity checks, and hops is bounded by the recursive upper bound.
        if (nodeCount + intermediates > nodeChild.capacity()) {
          nodeIds.ensureChildCapacity(0, nodeCount + intermediates);
          nodeElements = openElements(nodeChild);
        }
        if (relCount + hops > relChild.capacity()) {
          relIds.ensureChildCapacity(0, relCount + hops);
          relElements = openElements(relChild);
        }
        for (int k = 0; k < intermediates; k++) {
          int i = reverse ? k : intermediates - 1 - k;
          nodeElements.setId(
              nodeCount++, runtime.nodeTableId(stackParentTable[i]), stackParentOffset[i]);
        }
        for (int k = 0; k < hops; k++) {
          int i = reverse ? k : hops - 1 - k;
          relElements.setId(
              relCount++, runtime.relTableId(stackEdgeRelTable[i]), stackEdgeOffset[i]);
        }
        nodeLists.setListOffset(count + 1, nodeCount);
        relLists.setListOffset(count + 1, relCount);
      }
      count++;
      if (++emitted >= limit) {
        endedAtLimit = true;
        break;
      }
    }
    dstIds.setBaseAndCount(0, count);
    lengths.setBaseAndCount(0, count);
    if (elements) {
      nodeChild.setBaseAndCount(0, nodeCount);
      relChild.setBaseAndCount(0, relCount);
      nodeIds.setBaseAndCount(0, count);
      relIds.setBaseAndCount(0, count);
    }
    return count;
  }

  private static void requireIdList(ValueVector vector, String name) {
    if (vector == null
        || vector.layout().form() != VectorLayout.Form.LIST
        || vector.layout().child(0).form() != VectorLayout.Form.INTERNAL_ID)
      throw new IllegalArgumentException(name + ": expected LIST(INTERNAL_ID)");
  }

  /** The list rows' write view with every row valid and offset 0 at entry 0. */
  private static VectorView openLists(ValueVector lists, int capacity) {
    VectorView view = lists.openWriteView(0, capacity);
    if (lists.layout().nullable()) view.fillAllValid();
    view.setListOffset(0, 0);
    return view;
  }

  /** The element domain's write view over its whole capacity, every row valid. */
  private static VectorView openElements(ValueVector child) {
    VectorView view = child.openWriteView(0, child.capacity());
    if (child.layout().nullable()) view.fillAllValid();
    return view;
  }

  private static void publishEmpty(ValueVector lists) {
    lists.child(0).setBaseAndCount(0, 0);
    lists.setBaseAndCount(0, 0);
  }

  /** Whether the last enumeration stopped because it emitted the caller-given number of paths. */
  public boolean endedAtLimit() {
    return endedAtLimit;
  }

  /**
   * Paths this enumeration returned so far. It resets with {@link #reset}; a caller accumulating
   * over several runs adds one run's value before resetting.
   */
  public long emittedPaths() {
    return emitted;
  }

  /**
   * Paths this enumeration considered: every returned path plus every candidate the path-node mask
   * or the semantic rejected while the DFS followed parent records. It resets with {@link #reset}.
   */
  public long enumeratedPaths() {
    return emitted + rejected;
  }

  private boolean advance() {
    if (!zeroChecked) {
      zeroChecked = true;
      int source = runtime.sourceTableIndex();
      if (lowerBound == 0 && source >= 0 && destinationAllowed(source, runtime.sourceOffset()))
        return true;
    }
    if (destinationDone) {
      destinationDone = false;
      depth = 0;
      backtracking = false;
    }
    while (true) {
      if (depth == 0) {
        if (!startDestination()) return false;
        continue;
      }
      if (!backtracking) {
        if (stackLevel[depth - 1] == 1) {
          backtracking = true;
          destinationDone = onePathPerDestination;
          return true;
        }
        long parent =
            findParent(
                stackParentTable[depth - 1],
                stackParentOffset[depth - 1],
                stackLevel[depth - 1] - 1);
        if (parent == -1) {
          backtracking = true;
          continue;
        }
        push(parent);
        continue;
      }
      long next = runtime.recordNext(stackRecord[depth - 1]);
      while (true) {
        if (next == -1 || !nextViable(next)) {
          depth--;
          break;
        }
        if (!pathNodePasses(next) || !replaceSemanticPasses(next)) {
          rejected++;
          next = runtime.recordNext(next);
          continue;
        }
        replaceTop(next);
        backtracking = false;
        break;
      }
    }
  }

  private boolean startDestination() {
    while (scanTable < runtime.nodeTableCount()) {
      if (scanOffset >= runtime.nodeSize(scanTable)) {
        scanTable++;
        scanOffset = 0;
        continue;
      }
      int table = scanTable;
      long offset = scanOffset++;
      if (!destinationAllowed(table, offset)) continue;
      long record = runtime.nodeHead(table, offset);
      if (record == -1) continue;
      destinationTable = table;
      destinationOffset = offset;
      while (record != -1) {
        int level = runtime.recordLevel(record);
        if (level < lowerBound) {
          record = -1;
          break;
        }
        if (pathNodePasses(record) && appendSemanticPasses(record)) break;
        rejected++;
        record = runtime.recordNext(record);
      }
      if (record == -1) continue;
      depth = 1;
      store(0, record);
      backtracking = false;
      return true;
    }
    return false;
  }

  private long findParent(int table, long offset, int level) {
    long record = runtime.nodeHead(table, offset);
    while (record != -1) {
      int candidate = runtime.recordLevel(record);
      if (candidate < level) return -1;
      if (candidate == level) {
        if (pathNodePasses(record) && appendSemanticPasses(record)) return record;
        rejected++;
      }
      record = runtime.recordNext(record);
    }
    return -1;
  }

  private boolean pathNodePasses(long record) {
    return runtime.recordLevel(record) == 1
        || passes(
            pathNodeMask, runtime.recordParentTable(record), runtime.recordParentOffset(record));
  }

  private boolean appendSemanticPasses(long record) {
    return switch (semantic) {
      case WALK -> true;
      case TRAIL -> {
        int relTable = runtime.recordEdgeRelTable(record);
        long edge = runtime.recordEdgeOffset(record);
        boolean free = true;
        for (int i = 0; i < depth; i++)
          if (stackEdgeRelTable[i] == relTable && stackEdgeOffset[i] == edge) {
            free = false;
            break;
          }
        yield free;
      }
      case ACYCLIC -> acyclicPasses(record, depth);
    };
  }

  private boolean replaceSemanticPasses(long record) {
    return switch (semantic) {
      case WALK -> true;
      case TRAIL -> {
        int relTable = runtime.recordEdgeRelTable(record);
        long edge = runtime.recordEdgeOffset(record);
        boolean free = true;
        for (int i = 0; i < depth - 1; i++)
          if (stackEdgeRelTable[i] == relTable && stackEdgeOffset[i] == edge) {
            free = false;
            break;
          }
        yield free;
      }
      case ACYCLIC -> acyclicPasses(record, depth - 1);
    };
  }

  /**
   * Whether the record's parent differs from the destination and from the parents at stack
   * positions {@code 0 … kept-1}, the nodes of the path the record would extend.
   */
  private boolean acyclicPasses(long record, int kept) {
    int table = runtime.recordParentTable(record);
    long node = runtime.recordParentOffset(record);
    if (destinationTable == table && destinationOffset == node) return false;
    for (int i = 0; i < kept; i++)
      if (stackParentTable[i] == table && stackParentOffset[i] == node) return false;
    return true;
  }

  private boolean nextViable(long record) {
    int level = runtime.recordLevel(record);
    return depth == 1 ? level >= lowerBound : level == stackLevel[depth - 1];
  }

  /** Whether a destination's graph table and output mask admit it. */
  private boolean destinationAllowed(int table, long offset) {
    return (outputTables == null || outputTables[table]) && passes(outputNodeMask, table, offset);
  }

  private static boolean passes(SemiMask[] masks, int table, long offset) {
    if (masks == null) return true;
    SemiMask mask = masks[table];
    return mask == null || mask.isMasked(offset);
  }

  private void replaceTop(long record) {
    store(depth - 1, record);
  }

  private void push(long record) {
    if (depth == stackRecord.length) grow(depth + 1);
    store(depth, record);
    depth++;
  }

  private void store(int index, long record) {
    stackRecord[index] = record;
    stackLevel[index] = runtime.recordLevel(record);
    stackParentTable[index] = runtime.recordParentTable(record);
    stackParentOffset[index] = runtime.recordParentOffset(record);
    stackEdgeRelTable[index] = runtime.recordEdgeRelTable(record);
    stackEdgeOffset[index] = runtime.recordEdgeOffset(record);
  }

  private void grow(int required) {
    int next = Math.max(Math.multiplyExact(stackRecord.length, 2), required);
    stackRecord = java.util.Arrays.copyOf(stackRecord, next);
    stackLevel = java.util.Arrays.copyOf(stackLevel, next);
    stackParentTable = java.util.Arrays.copyOf(stackParentTable, next);
    stackParentOffset = java.util.Arrays.copyOf(stackParentOffset, next);
    stackEdgeRelTable = java.util.Arrays.copyOf(stackEdgeRelTable, next);
    stackEdgeOffset = java.util.Arrays.copyOf(stackEdgeOffset, next);
  }
}
