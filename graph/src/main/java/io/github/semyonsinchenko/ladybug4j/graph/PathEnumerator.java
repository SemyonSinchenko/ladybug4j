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
 * <p>The ACYCLIC rule keeps {@code v0 … v(L-2)} pairwise distinct. Native applies the immediate
 * predecessor comparison only on replace; this enumerator applies the same rule on append and
 * replace, so a self-loop is rejected deterministically instead of following parent-list order.
 */
public final class PathEnumerator {
  private final FrontierRuntime runtime;
  private int lowerBound;
  private PathSemantic semantic;
  private SemiMask[] pathNodeMask;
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
    int capacity = (int) Math.min(dstIds.capacity(), lengths.capacity());
    if (capacity == 0 || endedAtLimit || runtime.sourceRuns() == 0) return 0;
    if (control.stopRequested()) return 0;
    VectorView ids = dstIds.openWriteView(0, capacity);
    VectorView lens = lengths.openWriteView(0, capacity);
    if (dstIds.layout().nullable()) ids.fillAllValid();
    if (lengths.layout().nullable()) lens.fillAllValid();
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
      count++;
      if (++emitted >= limit) {
        endedAtLimit = true;
        break;
      }
    }
    dstIds.setBaseAndCount(0, count);
    lengths.setBaseAndCount(0, count);
    return count;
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
    while (true) {
      if (depth == 0) {
        if (!startDestination()) return false;
        continue;
      }
      if (!backtracking) {
        if (stackLevel[depth - 1] == 1) {
          backtracking = true;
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
      while (record != -1) {
        int level = runtime.recordLevel(record);
        if (level < lowerBound) {
          record = -1;
          break;
        }
        if (pathNodePasses(record)) break;
        rejected++;
        record = runtime.recordNext(record);
      }
      if (record == -1) continue;
      destinationTable = table;
      destinationOffset = offset;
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
      case ACYCLIC -> {
        int table = runtime.recordParentTable(record);
        long node = runtime.recordParentOffset(record);
        boolean free = true;
        for (int i = 1; i < depth; i++)
          if (stackParentTable[i] == table && stackParentOffset[i] == node) {
            free = false;
            break;
          }
        yield free;
      }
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
      case ACYCLIC -> {
        int table = runtime.recordParentTable(record);
        long node = runtime.recordParentOffset(record);
        boolean free = true;
        for (int i = 1; i < depth - 1; i++)
          if (stackParentTable[i] == table && stackParentOffset[i] == node) {
            free = false;
            break;
          }
        yield free;
      }
    };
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
