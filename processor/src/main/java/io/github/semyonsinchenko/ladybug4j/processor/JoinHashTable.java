package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The ID-keyed join table of one hash join (design D2-D5, D10): per-worker partitions of off-heap
 * build chunks while the build pipeline runs, then, after one finalize, an immutable probe
 * structure over the combined chunks, either a direct-address array or a chained directory.
 *
 * <p>A chunk holds {@code 2^chunkShift} rows as struct-of-arrays regions: the key table IDs and
 * offsets, the hash, the chain link, and the {@code (start, count)} reference of every list payload
 * group (the control region), plus a {@link RowBuffer} of the flat payload columns. A global row ID
 * is {@code chunkIndex << chunkShift | localRow}; combine only concatenates chunk lists, so no row
 * is copied. Chained-directory slots hold {@code headRowId + 1} in bits 0-31 and a 16-bit tag
 * filter in bits 48-63, one bit per {@code hash >>> 60}; rows are pushed onto their slot's chain
 * last-in first-out through the link column, which holds the previous head's row ID plus one. A
 * direct-address entry holds the row ID plus one; zero means absent.
 *
 * <p>Native counterpart: {@code JoinHashTable} and {@code HashJoinSharedState} ({@code
 * src/processor/operator/hash_join/join_hash_table.cpp}).
 *
 * <p>Lifetime: the shared state of a hash-join build for one execution ({@code EXECUTION_GLOBAL}).
 * Worker partitions are {@code WORKER_LOCAL} until their worker combines them; the table then owns
 * them. Probe workers borrow the finalized structure and never retain it. {@link #close()} releases
 * every partition, the directory, and the table scope exactly once, on every path.
 */
final class JoinHashTable implements OperatorSharedState {

  /** The probe structure a finalized table chose. */
  enum Variant {
    EMPTY,
    DIRECT,
    CHAINED
  }

  /** The most build rows: row IDs and row ID plus one stay positive int32 values (design D5). */
  static final long MAX_ROWS = Integer.MAX_VALUE - 1L;

  private static final long HEAD_MASK = 0xFFFF_FFFFL;
  private static final int TAG_BASE = 48;

  private final int operatorId;
  private final ExecutionContext context;
  private final int keyCount;
  private final List<VectorLayout> payloadLayouts;
  private final List<List<VectorLayout>> listLayouts;
  private final boolean uniqueKeys;
  private final long rowLimit;
  private final AtomicReferenceArray<Partition> partitions;
  final int chunkShift;
  final int chunkRows;
  final int chunkMask;
  private final long keyTablesBase;
  private final long keyOffsetsBase;
  private final long hashBase;
  private final long nextBase;
  private final long listStartBase;
  private final long listCountBase;
  private final long controlBytes;

  private volatile int pipelineId = -1;
  private boolean finalized;
  private boolean closed;
  private MemoryScope tableScope;
  private MemoryOwner structureOwner;
  private BufferLease structureLease;

  Variant variant;
  long rows;
  private MemorySegment[] controls;
  private RowBuffer[] payloads;
  private RowBuffer[][] chunkLists;
  private MemorySegment directory;
  private long slotMask;
  private MemorySegment direct;
  private long directTableId;
  private long directMin;
  private long directRange;

  JoinHashTable(
      int operatorId,
      ExecutionContext context,
      int keyCount,
      List<VectorLayout> payloadLayouts,
      List<List<VectorLayout>> listLayouts,
      boolean uniqueKeys,
      long rowLimit) {
    this.operatorId = operatorId;
    this.context = context;
    this.keyCount = keyCount;
    this.payloadLayouts = List.copyOf(payloadLayouts);
    this.listLayouts = List.copyOf(listLayouts);
    this.uniqueKeys = uniqueKeys;
    this.rowLimit = rowLimit;
    this.partitions = new AtomicReferenceArray<>(context.options().maxThreads());
    this.chunkShift = context.options().joinChunkShift();
    this.chunkRows = 1 << chunkShift;
    this.chunkMask = chunkRows - 1;
    long rowsBytes = (long) chunkRows * Long.BYTES;
    this.keyTablesBase = 0;
    this.keyOffsetsBase = keyCount * rowsBytes;
    this.hashBase = 2L * keyCount * rowsBytes;
    this.nextBase = hashBase + rowsBytes;
    this.listStartBase = nextBase + (long) chunkRows * Integer.BYTES;
    this.listCountBase = listStartBase + listLayouts.size() * rowsBytes;
    this.controlBytes = listCountBase + (long) listLayouts.size() * chunkRows * Integer.BYTES;
  }

  /** The native internal-ID hash of one key: {@code mm(offset) ^ mm(tableId)}. */
  static long idHash(long tableId, long offset) {
    return StringKernels.murmurHash64(offset) ^ StringKernels.murmurHash64(tableId);
  }

  /** Several keys combine left to right, as the native {@code combineHash}. */
  static long combine(long previous, long keyHash) {
    return StringKernels.combineHashScalar(previous, keyHash);
  }

  /**
   * Opens one worker's partition in its own {@code SINK} scope; {@code batchCapacity} bounds the
   * tuples of one {@link Partition#append} call.
   */
  Partition openPartition(
      MemoryGovernor governor, int workerIndex, int pipeline, int batchCapacity) {
    pipelineId = pipeline;
    MemoryScope scope =
        context
            .queryScope()
            .createChild("hash-join-" + operatorId + "-worker-" + workerIndex, ScopeRole.SINK);
    try {
      return new Partition(this, governor, scope, batchCapacity);
    } catch (RuntimeException | Error failure) {
      RuntimeException closeFailure = Cleanup.close(scope, null);
      if (closeFailure != null) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  /** Hands a worker's partition to the table; exactly once per worker. */
  void publish(int workerIndex, Partition partition) {
    if (!partitions.compareAndSet(workerIndex, null, partition)) {
      throw new IllegalStateException(
          "worker " + workerIndex + " combined twice into hash join " + operatorId);
    }
  }

  /**
   * Native {@code finalizeInternal}: concatenates the worker chunks in worker order, checks the row
   * limit, and builds the probe structure, once, on the coordinating thread.
   */
  @Override
  public void finalizeState() {
    if (finalized) {
      throw new IllegalStateException("hash join " + operatorId + " finalized twice");
    }
    finalized = true;
    List<Chunk> chunks = new ArrayList<>();
    long minOffset = Long.MAX_VALUE;
    long maxOffset = Long.MIN_VALUE;
    long tableId = -1;
    boolean mixedTables = false;
    long bytes = 0;
    for (int i = 0; i < partitions.length(); i++) {
      Partition partition = partitions.get(i);
      if (partition == null || partition.rows == 0) {
        continue;
      }
      chunks.addAll(partition.chunks);
      rows += partition.rows;
      minOffset = Math.min(minOffset, partition.minOffset);
      maxOffset = Math.max(maxOffset, partition.maxOffset);
      if (tableId < 0) {
        tableId = partition.tableId;
      }
      mixedTables |= partition.mixedTables || partition.tableId != tableId;
      for (RowBuffer list : partition.lists) {
        bytes += list.allocatedBytes();
      }
    }
    long addressRows = (long) chunks.size() << chunkShift;
    if (rows > rowLimit || addressRows - 1 > MAX_ROWS) {
      throw QueryExecutionException.rejected(
          QueryExecutionException.JOIN_ROW_LIMIT,
          "the build holds "
              + rows
              + " rows in "
              + chunks.size()
              + " chunks; the limit is "
              + rowLimit
              + " rows",
          operatorId,
          pipelineId);
    }
    int count = chunks.size();
    controls = new MemorySegment[count];
    payloads = new RowBuffer[count];
    chunkLists = new RowBuffer[count][];
    for (int c = 0; c < count; c++) {
      Chunk chunk = chunks.get(c);
      controls[c] = chunk.control;
      payloads[c] = chunk.payloads;
      chunkLists[c] = chunk.lists;
      bytes += controlBytes + chunk.payloads.allocatedBytes();
    }
    if (rows == 0) {
      variant = Variant.EMPTY;
    } else if (keyCount == 1
        && context.options().directJoinEnabled()
        && !mixedTables
        && maxOffset - minOffset + 1 <= (long) context.options().directJoinDensity() * rows
        && buildDirect(tableId, minOffset, maxOffset - minOffset + 1)) {
      variant = Variant.DIRECT;
    } else {
      buildChained();
      variant = Variant.CHAINED;
    }
    if (structureOwner != null) {
      bytes += structureOwner.size();
    }
    context.profile().add(QueryProfile.Metric.JOIN_TABLE_BYTES, operatorId, bytes);
    context.profile().recordJoinVariant(operatorId, variant.name());
  }

  /** Fills the direct array; returns false, releasing it, at the first duplicate key. */
  private boolean buildDirect(long tableId, long minOffset, long range) {
    MemorySegment array = allocateStructure(range * Integer.BYTES);
    for (int c = 0; c < controls.length; c++) {
      int chunkRowsUsed = rowsIn(c);
      for (int local = 0; local < chunkRowsUsed; local++) {
        int row = (c << chunkShift) | local;
        long index = keyOffset(0, row) - minOffset;
        if (array.getAtIndex(NativeLayouts.LE_INT, index) != 0) {
          releaseStructure();
          return false;
        }
        array.setAtIndex(NativeLayouts.LE_INT, index, row + 1);
      }
    }
    direct = array;
    directTableId = tableId;
    directMin = minOffset;
    directRange = range;
    return true;
  }

  private void buildChained() {
    long slots = Long.highestOneBit(rows * 2 - 1) << 1;
    MemorySegment table = allocateStructure(slots * Long.BYTES);
    slotMask = slots - 1;
    for (int c = 0; c < controls.length; c++) {
      MemorySegment control = controls[c];
      int chunkRowsUsed = rowsIn(c);
      for (int local = 0; local < chunkRowsUsed; local++) {
        int row = (c << chunkShift) | local;
        long hash = control.get(NativeLayouts.LE_LONG, hashBase + ((long) local << 3));
        long slot = hash & slotMask;
        long word = table.getAtIndex(NativeLayouts.LE_LONG, slot);
        if (uniqueKeys) {
          requireNewKey(row, hash, (int) (word & HEAD_MASK) - 1);
        }
        control.set(NativeLayouts.LE_INT, nextBase + ((long) local << 2), (int) (word & HEAD_MASK));
        long tag = 1L << (TAG_BASE + (int) (hash >>> 60));
        table.setAtIndex(NativeLayouts.LE_LONG, slot, (word & ~HEAD_MASK) | tag | (row + 1L));
      }
    }
    directory = table;
  }

  /** Fails the join when {@code row}'s keys already sit on the chain starting at {@code head}. */
  private void requireNewKey(int row, long hash, int head) {
    for (int other = head; other >= 0; other = next(other)) {
      if (hash(other) == hash && sameKeys(other, row)) {
        throw QueryExecutionException.rejected(
            QueryExecutionException.JOIN_DUPLICATE_KEY,
            "the unflat probe key needs unique build keys, but key ("
                + keyTableId(0, row)
                + ":"
                + keyOffset(0, row)
                + ") occurs more than once",
            operatorId,
            pipelineId);
      }
    }
  }

  private boolean sameKeys(int left, int right) {
    for (int key = 0; key < keyCount; key++) {
      if (keyTableId(key, left) != keyTableId(key, right)
          || keyOffset(key, left) != keyOffset(key, right)) {
        return false;
      }
    }
    return true;
  }

  private MemorySegment allocateStructure(long bytes) {
    if (tableScope == null) {
      tableScope = context.queryScope().createChild("hash-join-" + operatorId, ScopeRole.SINK);
    }
    MemoryOwner owner = ScratchBuffers.allocate(bytes, context.governor(), tableScope);
    try {
      structureLease = owner.lease();
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    structureOwner = owner;
    return structureLease.segment();
  }

  private void releaseStructure() {
    RuntimeException failure = Cleanup.close(structureLease, null);
    failure = Cleanup.close(structureOwner, failure);
    structureLease = null;
    structureOwner = null;
    if (failure != null) {
      throw failure;
    }
  }

  private int rowsIn(int chunkIndex) {
    return (int) payloads[chunkIndex].rows();
  }

  // ---------------------------------------------------------------------------------------------
  // The finalized probe structure: borrowed by probe workers, read-only.

  /** Whether {@link #finalizeState()} built the probe structure. */
  boolean isFinalized() {
    return finalized && variant != null;
  }

  /** The head row of the chain {@code hash} maps to, or -1 when the tag filter rejects it. */
  int head(long hash) {
    long word = directory.getAtIndex(NativeLayouts.LE_LONG, hash & slotMask);
    if (((word >>> (TAG_BASE + (int) (hash >>> 60))) & 1L) == 0) {
      return -1;
    }
    return (int) (word & HEAD_MASK) - 1;
  }

  /** The raw directory word {@code hash} maps to; a diagnostic for directory tests. */
  long slotWord(long hash) {
    return directory.getAtIndex(NativeLayouts.LE_LONG, hash & slotMask);
  }

  /** The next row on {@code row}'s chain, or -1. */
  int next(int row) {
    return controls[row >>> chunkShift].get(
            NativeLayouts.LE_INT, nextBase + ((long) (row & chunkMask) << 2))
        - 1;
  }

  /** The direct-address row of a key, or -1. */
  int directRow(long tableId, long offset) {
    long index = offset - directMin;
    if (tableId != directTableId || index < 0 || index >= directRange) {
      return -1;
    }
    return direct.getAtIndex(NativeLayouts.LE_INT, index) - 1;
  }

  long hash(int row) {
    return controls[row >>> chunkShift].get(
        NativeLayouts.LE_LONG, hashBase + ((long) (row & chunkMask) << 3));
  }

  long keyTableId(int key, int row) {
    return controls[row >>> chunkShift].get(
        NativeLayouts.LE_LONG,
        keyTablesBase + (((long) key << chunkShift) + (row & chunkMask)) * Long.BYTES);
  }

  long keyOffset(int key, int row) {
    return controls[row >>> chunkShift].get(
        NativeLayouts.LE_LONG,
        keyOffsetsBase + (((long) key << chunkShift) + (row & chunkMask)) * Long.BYTES);
  }

  /** The payload chunk holding {@code row} at local row {@code row & chunkMask}. */
  RowBuffer payloadChunk(int row) {
    return payloads[row >>> chunkShift];
  }

  /** The list store of group {@code group} that {@code row}'s list reference points into. */
  RowBuffer list(int group, int row) {
    return chunkLists[row >>> chunkShift][group];
  }

  long listStart(int group, int row) {
    return controls[row >>> chunkShift].get(
        NativeLayouts.LE_LONG,
        listStartBase + (((long) group << chunkShift) + (row & chunkMask)) * Long.BYTES);
  }

  int listCount(int group, int row) {
    return controls[row >>> chunkShift].get(
        NativeLayouts.LE_INT,
        listCountBase + (((long) group << chunkShift) + (row & chunkMask)) * Integer.BYTES);
  }

  int payloadCount() {
    return payloadLayouts.size();
  }

  List<List<VectorLayout>> listLayouts() {
    return listLayouts;
  }

  /** Releases every partition, the probe structure, and the table scope; idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException failure = Cleanup.close(structureLease, null);
    failure = Cleanup.close(structureOwner, failure);
    structureLease = null;
    structureOwner = null;
    directory = null;
    direct = null;
    controls = null;
    payloads = null;
    chunkLists = null;
    for (int i = 0; i < partitions.length(); i++) {
      failure = Cleanup.close(partitions.get(i), failure);
    }
    failure = Cleanup.close(tableScope, failure);
    if (failure != null) {
      throw failure;
    }
  }

  /** One build chunk: its control region and its flat payload rows. */
  private static final class Chunk {
    final MemoryOwner owner;
    final BufferLease lease;
    final MemorySegment control;
    final RowBuffer payloads;
    final RowBuffer[] lists;

    Chunk(MemoryOwner owner, BufferLease lease, RowBuffer payloads, RowBuffer[] lists) {
      this.owner = owner;
      this.lease = lease;
      this.control = lease.segment();
      this.payloads = payloads;
      this.lists = lists;
    }
  }

  /**
   * One worker's build rows: its chunk list, its list stores, and the key statistics finalize uses
   * to choose the variant. Written by one worker; read by the coordinator after the join.
   */
  static final class Partition implements AutoCloseable {

    private final JoinHashTable table;
    private final MemoryGovernor governor;
    private final MemoryScope scope;
    private final List<Chunk> chunks = new ArrayList<>();
    private final RowBuffer[] lists;
    private final int[][] segmentPositions;
    private final int[] identity;
    private final int batchCapacity;
    private final int[][] listChunkOf;
    private final int[][] listPositions = new int[1][];
    private Chunk current;
    private long rows;
    private long minOffset = Long.MAX_VALUE;
    private long maxOffset = Long.MIN_VALUE;
    private long tableId = -1;
    private boolean mixedTables;
    private boolean closed;

    private Partition(
        JoinHashTable table, MemoryGovernor governor, MemoryScope scope, int batchCapacity) {
      if (batchCapacity < 1) {
        throw new IllegalArgumentException("batch capacity must be positive: " + batchCapacity);
      }
      this.table = table;
      this.governor = governor;
      this.scope = scope;
      this.lists = new RowBuffer[table.listLayouts.size()];
      for (int g = 0; g < lists.length; g++) {
        lists[g] = new RowBuffer(table.listLayouts.get(g), governor, scope);
      }
      this.listChunkOf = new int[lists.length][];
      for (int g = 0; g < lists.length; g++) {
        listChunkOf[g] = new int[table.listLayouts.get(g).size()];
      }
      int payloadCount = table.payloadLayouts.size();
      this.segmentPositions = new int[payloadCount][batchCapacity];
      this.batchCapacity = batchCapacity;
      this.identity = new int[payloadCount];
      for (int c = 0; c < payloadCount; c++) {
        identity[c] = c;
      }
    }

    /** The build rows this partition holds. */
    long rows() {
      return rows;
    }

    /**
     * Appends the selected rows of list group {@code group} once and returns their start row; the
     * build tuples of the batch reference them with their count.
     */
    long appendList(int group, VectorView[] views, int[] positions, int count) {
      RowBuffer list = lists[group];
      long start = list.rows();
      listPositions[0] = positions;
      list.append(views, listChunkOf[group], listPositions, count);
      return start;
    }

    /**
     * Appends {@code count} build tuples, at most the partition's batch capacity. Tuple {@code t}
     * reads key {@code k} at {@code keyFlat[k]} when that is non-negative and at {@code tuples[t]}
     * otherwise, and its combined key hash at {@code hashes} row {@code tuples[t]}; payloads read
     * like keys through {@code payloadFlat}. Every tuple references this batch's lists {@code
     * (listStarts[g], listCounts[g])}.
     */
    void append(
        VectorView[] keys,
        int[] keyFlat,
        VectorView hashes,
        VectorView[] payloadViews,
        int[] payloadFlat,
        int[] tuples,
        int count,
        long[] listStarts,
        int[] listCounts) {
      if (count > batchCapacity) {
        throw new IllegalArgumentException(
            count + " build tuples exceed the batch capacity " + batchCapacity);
      }
      int done = 0;
      while (done < count) {
        Chunk chunk = writableChunk();
        int base = (int) chunk.payloads.rows();
        int segment = Math.min(count - done, table.chunkRows - base);
        MemorySegment control = chunk.control;
        for (int t = 0; t < segment; t++) {
          int tuple = tuples[done + t];
          long local = base + t;
          for (int k = 0; k < keys.length; k++) {
            int position = keyFlat[k] >= 0 ? keyFlat[k] : tuple;
            long keyTable = keys[k].tableIdAt(position);
            long keyOffset = keys[k].offsetAt(position);
            long at = (((long) k << table.chunkShift) + local) * Long.BYTES;
            control.set(NativeLayouts.LE_LONG, table.keyTablesBase + at, keyTable);
            control.set(NativeLayouts.LE_LONG, table.keyOffsetsBase + at, keyOffset);
            if (k == 0) {
              track(keyTable, keyOffset);
            }
          }
          control.set(NativeLayouts.LE_LONG, table.hashBase + (local << 3), hashes.getLong(tuple));
          for (int g = 0; g < listStarts.length; g++) {
            long at = ((long) g << table.chunkShift) + local;
            control.set(
                NativeLayouts.LE_LONG, table.listStartBase + at * Long.BYTES, listStarts[g]);
            control.set(
                NativeLayouts.LE_INT, table.listCountBase + at * Integer.BYTES, listCounts[g]);
          }
        }
        for (int c = 0; c < payloadViews.length; c++) {
          int[] positions = segmentPositions[c];
          for (int t = 0; t < segment; t++) {
            positions[t] = payloadFlat[c] >= 0 ? payloadFlat[c] : tuples[done + t];
          }
        }
        chunk.payloads.append(payloadViews, identity, segmentPositions, segment);
        rows += segment;
        done += segment;
      }
    }

    private void track(long keyTable, long keyOffset) {
      if (tableId < 0) {
        tableId = keyTable;
      } else if (tableId != keyTable) {
        mixedTables = true;
      }
      minOffset = Math.min(minOffset, keyOffset);
      maxOffset = Math.max(maxOffset, keyOffset);
    }

    private Chunk writableChunk() {
      if (current != null && current.payloads.rows() < table.chunkRows) {
        return current;
      }
      MemoryOwner owner = ScratchBuffers.allocate(table.controlBytes, governor, scope);
      BufferLease lease;
      try {
        lease = owner.lease();
      } catch (RuntimeException | Error failure) {
        owner.close();
        throw failure;
      }
      Chunk chunk =
          new Chunk(
              owner,
              lease,
              new RowBuffer(table.payloadLayouts, governor, scope, table.chunkRows),
              lists);
      chunks.add(chunk);
      current = chunk;
      return chunk;
    }

    /** Releases every chunk, list store, and the partition scope; idempotent. */
    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      RuntimeException failure = null;
      for (Chunk chunk : chunks) {
        failure = Cleanup.close(chunk.payloads, failure);
        failure = Cleanup.close(chunk.lease, failure);
        failure = Cleanup.close(chunk.owner, failure);
      }
      for (RowBuffer list : lists) {
        failure = Cleanup.close(list, failure);
      }
      failure = Cleanup.close(scope, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
