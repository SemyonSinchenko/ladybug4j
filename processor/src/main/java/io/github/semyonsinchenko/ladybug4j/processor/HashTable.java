package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.hash.KeyEquality;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The one hash table of the processor: off-heap, hash-partitioned build state that the hash join
 * uses and that aggregation, DISTINCT, and spilling extend. Native counterpart: {@code
 * JoinHashTable} and {@code AggregateHashTable} over {@code FactorizedTable} ({@code
 * src/processor/operator/hash_join/join_hash_table.cpp}).
 *
 * <p>Callers hash: append and lookup take precomputed {@link
 * io.github.semyonsinchenko.ladybug4j.function.hash.KeyHash} values, so a test forces collisions by
 * passing a constant hash. Hash bits 52 and up pick one of {@code 2^joinPartitionBits} partitions,
 * the low bits pick a directory slot, and bits 60-63 pick one of 16 tag-filter bits.
 *
 * <p>Layout: each worker appends into its own lazily created partitions, each a list of chunks of
 * 256 rows doubling up to {@code min(2^joinChunkShift, 2^20)}. A chunk holds its key and flat
 * payload columns as {@link RowBuffer#forHashTable} buffers in the Arrow execution layout, and an
 * entry region of little-endian arrays: {@code hash int64[]}, {@code next int64[]} (the chain link,
 * reference plus one), each list group's {@code start int64[]} and {@code count int32[]}, then
 * {@code stateBytes} zeroed bytes per entry. A list group is stored once per batch in the list
 * store of every receiving worker partition, so a partition is self-contained.
 *
 * <p>Finalize merges partition {@code p} of every worker, in worker order, without copying. An
 * entry reference within a merged partition is {@code chunkIndex << joinChunkShift | localRow}; a
 * handle is {@code partition << 48 | reference}, and {@link #NO_ENTRY} is the explicit no-match
 * outcome. Each partition gets a chained directory of {@code long} words, {@code reference + 1} in
 * bits 0-47 and the tag filter in bits 48-63, with rows pushed last-in first-out. A single {@code
 * INTERNAL_ID} key of one table with dense unique offsets instead gets one direct-address array of
 * handles plus one.
 *
 * <p>Lifetime: the {@code EXECUTION_GLOBAL} shared state of one build. Worker partitions are {@code
 * WORKER_LOCAL} in their own {@code SINK} scope until published; the table then owns them. Readers
 * borrow the finalized table and never retain it. {@link #releasePartition} releases one partition
 * early; {@link #close()} releases the rest exactly once, on every path.
 */
public final class HashTable implements OperatorSharedState {

  /** Whether a null key is never stored and matches nothing, or equals another null. */
  enum NullKeys {
    SKIP,
    EQUAL
  }

  /** The probe structure a finalized table chose. */
  enum Variant {
    EMPTY,
    DIRECT,
    CHAINED
  }

  /** The no-match outcome of every lookup. */
  static final long NO_ENTRY = -1;

  /** No row limit beyond the reference space; tests set a smaller one. */
  static final long NO_ROW_LIMIT = Long.MAX_VALUE;

  static final int FIRST_CHUNK_ROWS = 256;
  static final int MAX_CHUNK_ROWS = 1 << 20;
  static final int PARTITION_SHIFT = 52;
  static final int REFERENCE_BITS = 48;
  static final long REFERENCE_MASK = (1L << REFERENCE_BITS) - 1;

  private static final int TAG_BASE = 48;

  private final int operatorId;
  private final ExecutionContext context;
  private final PhysicalTypeId[] keyTypes;
  private final List<VectorLayout> keyLayouts;
  private final List<VectorLayout> payloadLayouts;
  private final List<List<VectorLayout>> listLayouts;
  private final int stateBytes;
  private final NullKeys nullKeys;
  private final boolean uniqueKeys;
  private final long rowLimit;
  private final AtomicReferenceArray<WorkerPartitions> workers;
  final int chunkShift;
  final long chunkMask;
  private final int maxChunkRows;
  private final int partitionMask;
  private final int partitionCount;

  private volatile int pipelineId = -1;
  private boolean finalized;
  private boolean closed;
  private MemoryScope tableScope;
  private MemoryOwner directOwner;
  private BufferLease directLease;

  private Variant variant;
  private long rows;
  private Partition[] partitions;
  private MemorySegment direct;
  private long directTableId;
  private long directMin;
  private long directRange;

  /**
   * @param keyTypes the physical type of each key column, in key order
   * @param payloadLayouts the flat payload columns stored per entry
   * @param listLayouts the columns of each list group, stored once per batch and referenced
   * @param stateBytes the zeroed per-entry state bytes; zero allocates no state
   * @param uniqueKeys whether finalize verifies that no two entries have equal keys
   * @param rowLimit the most entries; {@link #NO_ROW_LIMIT} outside tests
   * @throws QueryExecutionException {@code LBJ-processor-hash-table} for a key type execution
   *     cannot hold, before anything is allocated
   */
  HashTable(
      int operatorId,
      ExecutionContext context,
      List<PhysicalTypeId> keyTypes,
      List<VectorLayout> payloadLayouts,
      List<List<VectorLayout>> listLayouts,
      int stateBytes,
      NullKeys nullKeys,
      boolean uniqueKeys,
      long rowLimit) {
    if (keyTypes.isEmpty()) {
      throw new IllegalArgumentException("a hash table needs at least one key");
    }
    if (stateBytes < 0) {
      throw new IllegalArgumentException("stateBytes must not be negative: " + stateBytes);
    }
    List<VectorLayout> layouts = new ArrayList<>();
    for (PhysicalTypeId type : keyTypes) {
      VectorLayout layout = VectorLayout.forPhysicalType(type);
      // INT128 has an execution layout but no key hash or equality kernel yet.
      if (layout.form() == VectorLayout.Form.UNSUPPORTED || type == PhysicalTypeId.INT128) {
        throw QueryExecutionException.rejected(
            ProcessorContracts.HASH_TABLE.diagnosticId(),
            "no hash-table key of physical type " + type,
            operatorId,
            -1);
      }
      layouts.add(layout);
    }
    this.operatorId = operatorId;
    this.context = context;
    this.keyTypes = keyTypes.toArray(PhysicalTypeId[]::new);
    this.keyLayouts = List.copyOf(layouts);
    this.payloadLayouts = List.copyOf(payloadLayouts);
    this.listLayouts = List.copyOf(listLayouts);
    this.stateBytes = stateBytes;
    this.nullKeys = nullKeys;
    this.uniqueKeys = uniqueKeys;
    this.rowLimit = rowLimit;
    this.workers = new AtomicReferenceArray<>(context.options().maxThreads());
    this.chunkShift = context.options().joinChunkShift();
    this.chunkMask = (1L << chunkShift) - 1;
    this.maxChunkRows = chunkShift >= 20 ? MAX_CHUNK_ROWS : 1 << chunkShift;
    this.partitionCount = 1 << context.options().joinPartitionBits();
    this.partitionMask = partitionCount - 1;
  }

  /** The partition of a key hash: hash bits 52 and up. */
  int partitionOf(long hash) {
    return (int) (hash >>> PARTITION_SHIFT) & partitionMask;
  }

  int partitionCount() {
    return partitionCount;
  }

  int keyCount() {
    return keyTypes.length;
  }

  int payloadCount() {
    return payloadLayouts.size();
  }

  List<List<VectorLayout>> listLayouts() {
    return listLayouts;
  }

  NullKeys nullKeys() {
    return nullKeys;
  }

  /**
   * Opens one worker's partitions in its own {@code SINK} scope; {@code batchCapacity} bounds the
   * tuples of one {@link WorkerPartitions#append} call. Nothing is allocated until an entry lands.
   */
  WorkerPartitions openPartitions(
      MemoryGovernor governor, int workerIndex, int pipeline, int batchCapacity) {
    pipelineId = pipeline;
    MemoryScope scope =
        context
            .queryScope()
            .createChild("hash-table-" + operatorId + "-worker-" + workerIndex, ScopeRole.SINK);
    try {
      return new WorkerPartitions(this, governor, scope, batchCapacity);
    } catch (RuntimeException | Error failure) {
      RuntimeException closeFailure = Cleanup.close(scope, null);
      if (closeFailure != null) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  /** Hands a worker's partitions to the table; exactly once per worker. */
  void publish(int workerIndex, WorkerPartitions partitions) {
    if (finalized || !workers.compareAndSet(workerIndex, null, partitions)) {
      throw new IllegalStateException(
          "worker " + workerIndex + " published twice into hash table " + operatorId);
    }
  }

  /**
   * Native {@code finalizeInternal}, once, on the coordinating thread: merges each partition of
   * every worker in worker order, checks the reference space and the row limit before any directory
   * is allocated, then builds the probe structure.
   */
  @Override
  public void finalizeState() {
    if (finalized) {
      throw new IllegalStateException("hash table " + operatorId + " finalized twice");
    }
    finalized = true;
    Partition[] merged = new Partition[partitionCount];
    long minOffset = Long.MAX_VALUE;
    long maxOffset = Long.MIN_VALUE;
    long tableId = -1;
    boolean mixedTables = false;
    for (int p = 0; p < partitionCount; p++) {
      List<Chunk> chunks = new ArrayList<>();
      long partitionRows = 0;
      for (int w = 0; w < workers.length(); w++) {
        WorkerPartitions worker = workers.get(w);
        WorkerPartition part = worker == null ? null : worker.partitions[p];
        if (part == null || part.rows == 0) {
          continue;
        }
        chunks.addAll(part.chunks);
        partitionRows += part.rows;
        minOffset = Math.min(minOffset, part.minOffset);
        maxOffset = Math.max(maxOffset, part.maxOffset);
        if (tableId < 0) {
          tableId = part.tableId;
        }
        mixedTables |= part.mixedTables || part.tableId != tableId;
      }
      if (partitionRows == 0) {
        continue;
      }
      requireReferenceSpace(p, chunks, partitionRows);
      merged[p] = new Partition(chunks, partitionRows);
      rows += partitionRows;
    }
    if (rows > rowLimit) {
      throw QueryExecutionException.rejected(
          QueryExecutionException.JOIN_ROW_LIMIT,
          "the build holds " + rows + " rows; the limit is " + rowLimit + " rows",
          operatorId,
          pipelineId);
    }
    partitions = merged;
    if (rows == 0) {
      variant = Variant.EMPTY;
    } else if (keyTypes.length == 1
        && keyTypes[0] == PhysicalTypeId.INTERNAL_ID
        && nullKeys == NullKeys.SKIP
        && context.options().directJoinEnabled()
        && !mixedTables
        && maxOffset - minOffset + 1 <= (long) context.options().directJoinDensity() * rows
        && buildDirect(tableId, minOffset, maxOffset - minOffset + 1)) {
      variant = Variant.DIRECT;
    } else {
      for (int p = 0; p < partitionCount; p++) {
        if (merged[p] != null) {
          buildChained(p, merged[p]);
        }
      }
      variant = Variant.CHAINED;
    }
    context.profile().add(QueryProfile.Metric.JOIN_TABLE_BYTES, operatorId, bytes());
    context.profile().recordJoinVariant(operatorId, variant.name());
  }

  /**
   * Fails the build when a merged partition's largest reference plus one does not fit the 48
   * reference bits: {@code (chunks - 1) << joinChunkShift} plus the last chunk's rows.
   */
  private void requireReferenceSpace(int partition, List<Chunk> chunks, long partitionRows) {
    long lastChunk = chunks.size() - 1L;
    boolean fits =
        lastChunk <= (REFERENCE_MASK >>> chunkShift)
            && (lastChunk << chunkShift) + chunks.getLast().rows <= REFERENCE_MASK;
    if (!fits) {
      throw QueryExecutionException.rejected(
          QueryExecutionException.JOIN_ROW_LIMIT,
          "partition "
              + partition
              + " holds "
              + partitionRows
              + " rows in "
              + chunks.size()
              + " chunks; the reference space is 2^"
              + REFERENCE_BITS
              + " references of 2^"
              + chunkShift
              + " rows per chunk",
          operatorId,
          pipelineId);
    }
  }

  /** Fills the direct array; returns false, releasing it, at the first duplicate key. */
  private boolean buildDirect(long tableId, long minOffset, long range) {
    allocateDirect(MemorySizes.checkedMultiply(range, Long.BYTES));
    MemorySegment array = directLease.segment();
    for (int p = 0; p < partitionCount; p++) {
      Partition partition = partitions[p];
      if (partition == null) {
        continue;
      }
      for (int c = 0; c < partition.chunkCount; c++) {
        RowBuffer keys = partition.keys[c];
        long used = partition.chunkRows[c];
        for (long local = 0; local < used; local++) {
          long index = keys.offsetAt(local, 0) - minOffset;
          if (array.getAtIndex(NativeLayouts.LE_LONG, index) != 0) {
            releaseDirect();
            return false;
          }
          long reference = ((long) c << chunkShift) | local;
          array.setAtIndex(
              NativeLayouts.LE_LONG, index, ((long) p << REFERENCE_BITS) | (reference + 1));
        }
      }
    }
    direct = array;
    directTableId = tableId;
    directMin = minOffset;
    directRange = range;
    return true;
  }

  private void buildChained(int p, Partition partition) {
    long slots = Long.highestOneBit(partition.rows * 2 - 1) << 1;
    partition.allocateDirectory(MemorySizes.checkedMultiply(slots, Long.BYTES));
    MemorySegment table = partition.directory;
    long slotMask = slots - 1;
    for (int c = 0; c < partition.chunkCount; c++) {
      MemorySegment hashes = partition.hashes[c];
      MemorySegment nexts = partition.nexts[c];
      long used = partition.chunkRows[c];
      for (long local = 0; local < used; local++) {
        long reference = ((long) c << chunkShift) | local;
        long hash = hashes.get(NativeLayouts.LE_LONG, local << 3);
        long slot = hash & slotMask;
        long word = table.getAtIndex(NativeLayouts.LE_LONG, slot);
        if (uniqueKeys) {
          requireNewKey(p, reference, hash, (word & REFERENCE_MASK) - 1);
        }
        nexts.set(NativeLayouts.LE_LONG, local << 3, word & REFERENCE_MASK);
        long tag = 1L << (TAG_BASE + (int) (hash >>> 60));
        table.setAtIndex(
            NativeLayouts.LE_LONG, slot, (word & ~REFERENCE_MASK) | tag | (reference + 1));
      }
    }
    partition.slotMask = slotMask;
  }

  /**
   * Fails the build when {@code reference}'s keys already sit on the chain starting at {@code
   * head}; sound per partition because equal keys share a partition.
   */
  private void requireNewKey(int p, long reference, long hash, long head) {
    long entry = ((long) p << REFERENCE_BITS) | reference;
    long partitionBits = (long) p << REFERENCE_BITS;
    for (long other = head; other >= 0; other = nextReference(partitions[p], other)) {
      long otherEntry = partitionBits | other;
      if (hash(otherEntry) == hash && entryKeysEqual(otherEntry, entry)) {
        throw QueryExecutionException.rejected(
            QueryExecutionException.JOIN_DUPLICATE_KEY,
            "the unflat probe key needs unique build keys, but a build key occurs more than once",
            operatorId,
            pipelineId);
      }
    }
  }

  private long nextReference(Partition partition, long reference) {
    int chunk = (int) (reference >>> chunkShift);
    return partition.nexts[chunk].get(NativeLayouts.LE_LONG, (reference & chunkMask) << 3) - 1;
  }

  private void allocateDirect(long bytes) {
    MemoryOwner owner = ScratchBuffers.allocate(bytes, context.governor(), tableScope());
    try {
      directLease = owner.lease();
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    directOwner = owner;
  }

  private void releaseDirect() {
    RuntimeException failure = Cleanup.close(directLease, null);
    failure = Cleanup.close(directOwner, failure);
    directLease = null;
    directOwner = null;
    if (failure != null) {
      throw failure;
    }
  }

  private MemoryScope tableScope() {
    if (tableScope == null) {
      tableScope = context.queryScope().createChild("hash-table-" + operatorId, ScopeRole.SINK);
    }
    return tableScope;
  }

  // ---------------------------------------------------------------------------------------------
  // The finalized table: borrowed by readers, read-only.

  /** Whether {@link #finalizeState()} built the probe structure. */
  boolean isFinalized() {
    return finalized && variant != null;
  }

  Variant variant() {
    return variant;
  }

  /** The stored entries. */
  long rows() {
    return rows;
  }

  /** The native bytes of every partition and the direct array. */
  long bytes() {
    long total = directOwner == null ? 0 : directOwner.size();
    if (partitions != null) {
      for (int p = 0; p < partitionCount; p++) {
        total += partitionBytes(p);
      }
    }
    return total;
  }

  /** The native bytes partition {@code p} holds; zero once released or when it is empty. */
  long partitionBytes(int p) {
    Partition partition = partitions[p];
    if (partition == null || partition.released) {
      return 0;
    }
    long total = partition.directoryOwner == null ? 0 : partition.directoryOwner.size();
    for (int w = 0; w < workers.length(); w++) {
      WorkerPartitions worker = workers.get(w);
      WorkerPartition part = worker == null ? null : worker.partitions[p];
      if (part != null) {
        total += part.allocatedBytes();
      }
    }
    return total;
  }

  /** The chunks of merged partition {@code p}, in worker order; zero when it is empty. */
  int chunkCount(int p) {
    return partitions[p] == null ? 0 : partitions[p].chunkCount;
  }

  /** The entries of chunk {@code c} of merged partition {@code p}. */
  long chunkRows(int p, int c) {
    return partitions[p].chunkRows[c];
  }

  /** The key columns of chunk {@code c} of merged partition {@code p}. */
  RowBuffer chunkKeys(int p, int c) {
    return partitions[p].keys[c];
  }

  /** The flat payload columns of chunk {@code c} of merged partition {@code p}. */
  RowBuffer chunkPayloads(int p, int c) {
    return partitions[p].payloads[c];
  }

  /**
   * One publication retain of chunk {@code c}'s entry region: the {@code hash int64[]} array at
   * byte 0 and the {@code next int64[]} array at {@code capacity * 8}. The caller closes it.
   */
  PublicationRetain retainEntryRegion(int p, int c) {
    return partitions[p].chunks[c].lease.retainForPublication();
  }

  /** The first entry of the chain {@code hash} maps to, or {@link #NO_ENTRY}; chained only. */
  long first(long hash) {
    int p = partitionOf(hash);
    Partition partition = partitions[p];
    if (partition == null) {
      return NO_ENTRY;
    }
    if (partition.released) {
      throw new IllegalStateException("hash table " + operatorId + " partition " + p + " released");
    }
    long word = partition.directory.getAtIndex(NativeLayouts.LE_LONG, hash & partition.slotMask);
    if (((word >>> (TAG_BASE + (int) (hash >>> 60))) & 1L) == 0) {
      return NO_ENTRY;
    }
    return ((long) p << REFERENCE_BITS) | ((word & REFERENCE_MASK) - 1);
  }

  /** The raw directory word {@code hash} maps to; a diagnostic for directory tests. */
  long slotWord(long hash) {
    Partition partition = partitions[partitionOf(hash)];
    return partition == null
        ? 0
        : partition.directory.getAtIndex(NativeLayouts.LE_LONG, hash & partition.slotMask);
  }

  /** The entry after {@code entry} on its chain, or {@link #NO_ENTRY}. */
  long next(long entry) {
    Partition partition = partitions[(int) (entry >>> REFERENCE_BITS)];
    long reference = entry & REFERENCE_MASK;
    long next =
        partition.nexts[(int) (reference >>> chunkShift)].get(
            NativeLayouts.LE_LONG, (reference & chunkMask) << 3);
    return next == 0 ? NO_ENTRY : (entry & ~REFERENCE_MASK) | (next - 1);
  }

  /** The direct-address entry of an internal-ID key, or {@link #NO_ENTRY}; direct only. */
  long directEntry(long tableId, long offset) {
    long index = offset - directMin;
    if (tableId != directTableId || index < 0 || index >= directRange) {
      return NO_ENTRY;
    }
    long entry = direct.getAtIndex(NativeLayouts.LE_LONG, index) - 1;
    if (entry >= 0 && partitions[(int) (entry >>> REFERENCE_BITS)].released) {
      throw new IllegalStateException(
          "hash table " + operatorId + " partition " + (entry >>> REFERENCE_BITS) + " released");
    }
    return entry;
  }

  long hash(long entry) {
    Partition partition = partitions[(int) (entry >>> REFERENCE_BITS)];
    long reference = entry & REFERENCE_MASK;
    return partition.hashes[(int) (reference >>> chunkShift)].get(
        NativeLayouts.LE_LONG, (reference & chunkMask) << 3);
  }

  /** The row of {@code entry} within its chunk's columns. */
  long localRow(long entry) {
    return entry & chunkMask;
  }

  /** The key columns of {@code entry}'s chunk, at {@link #localRow}. */
  RowBuffer keys(long entry) {
    long reference = entry & REFERENCE_MASK;
    return partitions[(int) (entry >>> REFERENCE_BITS)].keys[(int) (reference >>> chunkShift)];
  }

  /** The flat payload columns of {@code entry}'s chunk, at {@link #localRow}. */
  RowBuffer payloads(long entry) {
    long reference = entry & REFERENCE_MASK;
    return partitions[(int) (entry >>> REFERENCE_BITS)].payloads[(int) (reference >>> chunkShift)];
  }

  long keyTableId(int key, long entry) {
    return keys(entry).tableIdAt(localRow(entry), key);
  }

  long keyOffset(int key, long entry) {
    return keys(entry).offsetAt(localRow(entry), key);
  }

  /** The list store of group {@code group} that {@code entry}'s list reference points into. */
  RowBuffer list(int group, long entry) {
    long reference = entry & REFERENCE_MASK;
    return partitions[(int) (entry >>> REFERENCE_BITS)]
        .lists[(int) (reference >>> chunkShift)][group];
  }

  long listStart(int group, long entry) {
    Chunk chunk = chunk(entry);
    return chunk.region.get(
        NativeLayouts.LE_LONG,
        chunk.listStartBase + (((long) group * chunk.capacity + localRow(entry)) << 3));
  }

  int listCount(int group, long entry) {
    Chunk chunk = chunk(entry);
    return chunk.region.get(
        NativeLayouts.LE_INT,
        chunk.listCountBase + (((long) group * chunk.capacity + localRow(entry)) << 2));
  }

  /** The entry region holding {@code entry}'s state at {@link #stateOffset}. */
  MemorySegment stateRegion(long entry) {
    return chunk(entry).region;
  }

  /** The byte offset of {@code entry}'s {@code stateBytes} state within {@link #stateRegion}. */
  long stateOffset(long entry) {
    Chunk chunk = chunk(entry);
    return chunk.stateBase + localRow(entry) * stateBytes;
  }

  private Chunk chunk(long entry) {
    long reference = entry & REFERENCE_MASK;
    return partitions[(int) (entry >>> REFERENCE_BITS)].chunks[(int) (reference >>> chunkShift)];
  }

  /**
   * Whether key {@code key} of {@code entry} equals {@code probe} at {@code position} under native
   * {@code Equals}; nulls follow the table's {@link NullKeys}.
   */
  boolean keyEquals(int key, long entry, VectorView probe, int position) {
    RowBuffer keys = keys(entry);
    long local = localRow(entry);
    boolean storedNull = keys.isNull(local, key);
    boolean probeNull = probe.mayHaveNulls() && !probe.isValid(position);
    if (storedNull || probeNull) {
      return storedNull && probeNull && nullKeys == NullKeys.EQUAL;
    }
    return switch (keyTypes[key]) {
      case BOOL -> KeyEquality.ofBool(keys.booleanAt(local, key), probe.getBoolean(position));
      case INT8, UINT8 -> KeyEquality.ofInteger(keys.getFixed(local, key), probe.getByte(position));
      case INT16, UINT16 ->
          KeyEquality.ofInteger(keys.getFixed(local, key), probe.getShort(position));
      case INT32, UINT32 ->
          KeyEquality.ofInteger(keys.getFixed(local, key), probe.getInt(position));
      case INT64, UINT64 ->
          KeyEquality.ofInteger(keys.getFixed(local, key), probe.getLong(position));
      case FLOAT ->
          KeyEquality.ofFloat(
              Float.intBitsToFloat((int) keys.getFixed(local, key)), probe.getFloat(position));
      case DOUBLE ->
          KeyEquality.ofDouble(
              Double.longBitsToDouble(keys.getFixed(local, key)), probe.getDouble(position));
      case STRING -> {
        long start = probe.utf8Start(position);
        yield stringEquals(keys, key, local, probe.data(), start, probe.utf8End(position) - start);
      }
      case INTERNAL_ID ->
          KeyEquality.ofInternalId(
              keys.tableIdAt(local, key),
              keys.offsetAt(local, key),
              probe.tableIdAt(position),
              probe.offsetAt(position));
      case ANY,
          INT128,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalStateException("unreachable key type " + keyTypes[key]);
    };
  }

  /** Whether two stored entries have equal keys under native {@code Equals}. */
  boolean entryKeysEqual(long left, long right) {
    RowBuffer leftKeys = keys(left);
    RowBuffer rightKeys = keys(right);
    long l = localRow(left);
    long r = localRow(right);
    for (int key = 0; key < keyTypes.length; key++) {
      boolean leftNull = leftKeys.isNull(l, key);
      boolean rightNull = rightKeys.isNull(r, key);
      if (leftNull || rightNull) {
        if (leftNull && rightNull && nullKeys == NullKeys.EQUAL) {
          continue;
        }
        return false;
      }
      boolean equal =
          switch (keyTypes[key]) {
            case BOOL ->
                KeyEquality.ofBool(leftKeys.booleanAt(l, key), rightKeys.booleanAt(r, key));
            case INT8, UINT8, INT16, UINT16, INT32, UINT32, INT64, UINT64 ->
                KeyEquality.ofInteger(leftKeys.getFixed(l, key), rightKeys.getFixed(r, key));
            case FLOAT ->
                KeyEquality.ofFloat(
                    Float.intBitsToFloat((int) leftKeys.getFixed(l, key)),
                    Float.intBitsToFloat((int) rightKeys.getFixed(r, key)));
            case DOUBLE ->
                KeyEquality.ofDouble(
                    Double.longBitsToDouble(leftKeys.getFixed(l, key)),
                    Double.longBitsToDouble(rightKeys.getFixed(r, key)));
            case STRING -> {
              MemorySegment ends = rightKeys.offsets(key);
              long start = ends.get(NativeLayouts.LE_LONG, r << 3);
              long end = ends.get(NativeLayouts.LE_LONG, (r + 1) << 3);
              yield stringEquals(leftKeys, key, l, rightKeys.bytes(key), start, end - start);
            }
            case INTERNAL_ID ->
                KeyEquality.ofInternalId(
                    leftKeys.tableIdAt(l, key),
                    leftKeys.offsetAt(l, key),
                    rightKeys.tableIdAt(r, key),
                    rightKeys.offsetAt(r, key));
            case ANY,
                INT128,
                INTERVAL,
                ALP_EXCEPTION_FLOAT,
                ALP_EXCEPTION_DOUBLE,
                UINT128,
                JSON,
                LIST,
                ARRAY,
                STRUCT,
                POINTER ->
                throw new IllegalStateException("unreachable key type " + keyTypes[key]);
          };
      if (!equal) {
        return false;
      }
    }
    return true;
  }

  private static boolean stringEquals(
      RowBuffer keys, int key, long local, MemorySegment other, long otherStart, long otherLength) {
    MemorySegment ends = keys.offsets(key);
    long start = ends.get(NativeLayouts.LE_LONG, local << 3);
    long length = ends.get(NativeLayouts.LE_LONG, (local + 1) << 3) - start;
    if (length > Integer.MAX_VALUE || otherLength < 0 || otherLength > Integer.MAX_VALUE) {
      throw new IllegalStateException("string key of " + otherLength + " bytes out of range");
    }
    return KeyEquality.ofString(
        keys.bytes(key), start, (int) length, other, otherStart, (int) otherLength);
  }

  /**
   * Releases partition {@code p}'s chunks, list stores, and directory, once; its bytes return to
   * the governor now, and a later lookup that lands in it fails. The other partitions stay
   * readable. Only spilling releases early.
   */
  void releasePartition(int p) {
    if (!isFinalized()) {
      throw new IllegalStateException("hash table " + operatorId + " is not finalized");
    }
    Partition partition = partitions[p];
    if (partition == null || partition.released) {
      return;
    }
    partition.released = true;
    RuntimeException failure = partition.releaseDirectory();
    for (int w = 0; w < workers.length(); w++) {
      WorkerPartitions worker = workers.get(w);
      if (worker != null) {
        failure = merge(failure, worker.closePartition(p));
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  /** Releases every partition, the direct array, and the table scope; idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException failure = Cleanup.close(directLease, null);
    failure = Cleanup.close(directOwner, failure);
    directLease = null;
    directOwner = null;
    direct = null;
    if (partitions != null) {
      for (Partition partition : partitions) {
        if (partition != null) {
          failure = merge(failure, partition.releaseDirectory());
        }
      }
    }
    for (int w = 0; w < workers.length(); w++) {
      failure = Cleanup.close(workers.get(w), failure);
    }
    failure = Cleanup.close(tableScope, failure);
    if (failure != null) {
      throw failure;
    }
  }

  /**
   * The entry-region bytes of a chunk: hash and next ({@code 16} bytes), a list start and count per
   * group ({@code 12} bytes each), and the state, per row.
   */
  static long chunkRegionBytes(int capacity, int groups, int stateBytes) {
    return (long) capacity * (16L + 12L * groups + stateBytes);
  }

  /** {@code primary}, with {@code next} attached when both failed. */
  private static RuntimeException merge(RuntimeException primary, RuntimeException next) {
    return next == null ? primary : Cleanup.attach(primary, next);
  }

  /**
   * One merged partition: flat arrays over its chunks in worker order, and its directory. The
   * chunks stay owned by their worker partitions.
   */
  private final class Partition {
    final int chunkCount;
    final long rows;
    final Chunk[] chunks;
    final long[] chunkRows;
    final MemorySegment[] hashes;
    final MemorySegment[] nexts;
    final RowBuffer[] keys;
    final RowBuffer[] payloads;
    final RowBuffer[][] lists;
    MemoryOwner directoryOwner;
    BufferLease directoryLease;
    MemorySegment directory;
    long slotMask;
    boolean released;

    Partition(List<Chunk> merged, long rows) {
      this.chunkCount = merged.size();
      this.rows = rows;
      this.chunks = merged.toArray(Chunk[]::new);
      this.chunkRows = new long[chunkCount];
      this.hashes = new MemorySegment[chunkCount];
      this.nexts = new MemorySegment[chunkCount];
      this.keys = new RowBuffer[chunkCount];
      this.payloads = new RowBuffer[chunkCount];
      this.lists = new RowBuffer[chunkCount][];
      for (int c = 0; c < chunkCount; c++) {
        Chunk chunk = chunks[c];
        chunkRows[c] = chunk.rows;
        hashes[c] = chunk.hashes;
        nexts[c] = chunk.nexts;
        keys[c] = chunk.keys;
        payloads[c] = chunk.payloads;
        lists[c] = chunk.lists;
      }
    }

    void allocateDirectory(long bytes) {
      MemoryOwner owner = ScratchBuffers.allocate(bytes, context.governor(), tableScope());
      try {
        directoryLease = owner.lease();
      } catch (RuntimeException | Error failure) {
        owner.close();
        throw failure;
      }
      directoryOwner = owner;
      directory = directoryLease.segment();
    }

    RuntimeException releaseDirectory() {
      RuntimeException failure = Cleanup.close(directoryLease, null);
      failure = Cleanup.close(directoryOwner, failure);
      directoryLease = null;
      directoryOwner = null;
      directory = null;
      return failure;
    }
  }

  /**
   * One chunk: its entry region of little-endian arrays (hash, next, list starts, list counts,
   * state), its key columns, and its flat payload columns. The list stores belong to the worker
   * partition.
   */
  private static final class Chunk {
    final int capacity;
    final MemoryOwner owner;
    final BufferLease lease;
    final MemorySegment region;
    final MemorySegment hashes;
    final MemorySegment nexts;
    final long listStartBase;
    final long listCountBase;
    final long stateBase;
    final RowBuffer keys;
    final RowBuffer payloads;
    final RowBuffer[] lists;
    int rows;

    Chunk(
        int capacity,
        int groups,
        MemoryOwner owner,
        BufferLease lease,
        RowBuffer keys,
        RowBuffer payloads,
        RowBuffer[] lists) {
      this.capacity = capacity;
      this.owner = owner;
      this.lease = lease;
      this.region = lease.segment();
      long longs = (long) capacity << 3;
      this.hashes = region.asSlice(0, longs);
      this.nexts = region.asSlice(longs, longs);
      this.listStartBase = 2 * longs;
      this.listCountBase = listStartBase + groups * longs;
      this.stateBase = listCountBase + ((long) groups * capacity << 2);
      this.keys = keys;
      this.payloads = payloads;
      this.lists = lists;
    }

    RuntimeException close(RuntimeException failure) {
      failure = Cleanup.close(keys, failure);
      failure = Cleanup.close(payloads, failure);
      failure = Cleanup.close(lease, failure);
      return Cleanup.close(owner, failure);
    }
  }

  /**
   * One worker's entries of one partition: its chunks, its list stores, and the key facts finalize
   * uses to choose the direct variant.
   */
  private static final class WorkerPartition {
    final List<Chunk> chunks = new ArrayList<>();
    final RowBuffer[] lists;
    long rows;
    long minOffset = Long.MAX_VALUE;
    long maxOffset = Long.MIN_VALUE;
    long tableId = -1;
    boolean mixedTables;
    boolean closed;

    WorkerPartition(RowBuffer[] lists) {
      this.lists = lists;
    }

    long allocatedBytes() {
      if (closed) {
        return 0;
      }
      long total = 0;
      for (Chunk chunk : chunks) {
        total += chunk.owner.size() + chunk.keys.allocatedBytes() + chunk.payloads.allocatedBytes();
      }
      for (RowBuffer list : lists) {
        total += list.allocatedBytes();
      }
      return total;
    }

    RuntimeException close() {
      if (closed) {
        return null;
      }
      closed = true;
      RuntimeException failure = null;
      for (Chunk chunk : chunks) {
        failure = chunk.close(failure);
      }
      for (RowBuffer list : lists) {
        failure = Cleanup.close(list, failure);
      }
      return failure;
    }
  }

  /**
   * One worker's partitions, written by that worker only and read by the coordinator after the
   * worker joined. Scratch arrays are sized once to the batch capacity and reused per batch.
   */
  static final class WorkerPartitions implements AutoCloseable {

    private final HashTable table;
    private final MemoryGovernor governor;
    private final MemoryScope scope;
    private final WorkerPartition[] partitions;
    private final int batchCapacity;
    private final int[] kept;
    private final int[] ordered;
    private final int[] partitionStarts;
    private final int[] partitionFill;
    private final int[][] keyPositions;
    private final int[][] payloadPositions;
    private final int[] keyIdentity;
    private final int[] payloadIdentity;
    private final long[] listStarts;
    private final int[][] listChunkOf;
    private final int[][] listPositionHolder = new int[1][];
    private boolean closed;

    private WorkerPartitions(
        HashTable table, MemoryGovernor governor, MemoryScope scope, int batchCapacity) {
      if (batchCapacity < 1) {
        throw new IllegalArgumentException("batch capacity must be positive: " + batchCapacity);
      }
      this.table = table;
      this.governor = governor;
      this.scope = scope;
      this.partitions = new WorkerPartition[table.partitionCount];
      this.batchCapacity = batchCapacity;
      this.kept = new int[batchCapacity];
      this.ordered = new int[batchCapacity];
      this.partitionStarts = new int[table.partitionCount + 1];
      this.partitionFill = new int[table.partitionCount];
      int keyCount = table.keyTypes.length;
      int payloadCount = table.payloadLayouts.size();
      this.keyPositions = new int[keyCount][batchCapacity];
      this.payloadPositions = new int[payloadCount][batchCapacity];
      this.keyIdentity = identity(keyCount);
      this.payloadIdentity = identity(payloadCount);
      int groups = table.listLayouts.size();
      this.listStarts = new long[groups];
      this.listChunkOf = new int[groups][];
      for (int g = 0; g < groups; g++) {
        listChunkOf[g] = new int[table.listLayouts.get(g).size()];
      }
    }

    private static int[] identity(int count) {
      int[] out = new int[count];
      for (int i = 0; i < count; i++) {
        out[i] = i;
      }
      return out;
    }

    /** The entries this worker appended to partition {@code p}. */
    long rows(int p) {
      return partitions[p] == null ? 0 : partitions[p].rows;
    }

    /** The native bytes partition {@code p} of this worker holds; zero when it is empty. */
    long bytes(int p) {
      return partitions[p] == null ? 0 : partitions[p].allocatedBytes();
    }

    /** The chunks of partition {@code p}, in append order. */
    int chunkCount(int p) {
      return partitions[p] == null ? 0 : partitions[p].chunks.size();
    }

    /** The flat payload columns of chunk {@code c} of partition {@code p}. */
    RowBuffer payloads(int p, int c) {
      return partitions[p].chunks.get(c).payloads;
    }

    /** The rows of chunk {@code c} of partition {@code p}. */
    int chunkRows(int p, int c) {
      return partitions[p].chunks.get(c).rows;
    }

    /**
     * The state array of chunk {@code c} of partition {@code p}: {@code stateBytes} per row. A
     * worker writes the state of the entries it appended here before the table merges them.
     */
    MemorySegment stateSlice(int p, int c) {
      Chunk chunk = partitions[p].chunks.get(c);
      return chunk.region.asSlice(chunk.stateBase, (long) chunk.capacity * table.stateBytes);
    }

    /** The rows of list group {@code group} stored in partition {@code p}. */
    long listRows(int p, int group) {
      return partitions[p] == null ? 0 : partitions[p].lists[group].rows();
    }

    /**
     * Appends {@code count} tuples, at most the batch capacity, and returns how many were stored.
     * Tuple {@code t} reads key {@code k} at {@code keyFlat[k]} when that is non-negative and at
     * {@code tuples[t]} otherwise, and its combined key hash at {@code hashes} row {@code
     * tuples[t]}; payloads read like keys through {@code payloadFlat}. With {@link NullKeys#SKIP} a
     * tuple with a null key is not stored. List group {@code g}'s rows {@code
     * listPositions[g][0..listCounts[g])} are stored once per receiving partition and referenced by
     * each of its tuples. Each stored tuple becomes {@code copies} equal entries.
     */
    int append(
        VectorView[] keys,
        int[] keyFlat,
        VectorView hashes,
        VectorView[] payloads,
        int[] payloadFlat,
        int[] tuples,
        int count,
        VectorView[][] listViews,
        int[][] listPositions,
        int[] listCounts,
        long copies) {
      if (count > batchCapacity) {
        throw new IllegalArgumentException(
            count + " tuples exceed the batch capacity " + batchCapacity);
      }
      int stored = keepTuples(keys, keyFlat, tuples, count);
      if (stored == 0) {
        return 0;
      }
      int partitionCount = table.partitionCount;
      if (partitionCount == 1) {
        appendToPartition(
            0,
            kept,
            0,
            stored,
            keys,
            keyFlat,
            hashes,
            payloads,
            payloadFlat,
            listViews,
            listPositions,
            listCounts,
            copies);
        return stored;
      }
      // A counting sort by partition keeps each partition's tuples in batch order.
      int[] starts = partitionStarts;
      Arrays.fill(starts, 0);
      for (int i = 0; i < stored; i++) {
        starts[table.partitionOf(hashes.getLong(kept[i])) + 1]++;
      }
      for (int p = 0; p < partitionCount; p++) {
        starts[p + 1] += starts[p];
        partitionFill[p] = starts[p];
      }
      for (int i = 0; i < stored; i++) {
        int tuple = kept[i];
        ordered[partitionFill[table.partitionOf(hashes.getLong(tuple))]++] = tuple;
      }
      for (int p = 0; p < partitionCount; p++) {
        int n = starts[p + 1] - starts[p];
        if (n > 0) {
          appendToPartition(
              p,
              ordered,
              starts[p],
              n,
              keys,
              keyFlat,
              hashes,
              payloads,
              payloadFlat,
              listViews,
              listPositions,
              listCounts,
              copies);
        }
      }
      return stored;
    }

    /** Copies the tuples to store into {@link #kept}: every tuple, or those without a null key. */
    private int keepTuples(VectorView[] keys, int[] keyFlat, int[] tuples, int count) {
      boolean skip = table.nullKeys == NullKeys.SKIP;
      boolean unflatNulls = false;
      for (int k = 0; k < keys.length; k++) {
        if (!skip || !keys[k].mayHaveNulls()) {
          continue;
        }
        if (keyFlat[k] >= 0) {
          if (!keys[k].isValid(keyFlat[k])) {
            return 0;
          }
        } else {
          unflatNulls = true;
        }
      }
      if (!unflatNulls) {
        System.arraycopy(tuples, 0, kept, 0, count);
        return count;
      }
      int stored = 0;
      for (int t = 0; t < count; t++) {
        int tuple = tuples[t];
        boolean valid = true;
        for (int k = 0; k < keys.length && valid; k++) {
          valid = keyFlat[k] >= 0 || keys[k].isValid(tuple);
        }
        if (valid) {
          kept[stored++] = tuple;
        }
      }
      return stored;
    }

    private void appendToPartition(
        int p,
        int[] source,
        int from,
        int count,
        VectorView[] keys,
        int[] keyFlat,
        VectorView hashes,
        VectorView[] payloads,
        int[] payloadFlat,
        VectorView[][] listViews,
        int[][] listPositions,
        int[] listCounts,
        long copies) {
      WorkerPartition partition = partition(p);
      for (int g = 0; g < listStarts.length; g++) {
        RowBuffer list = partition.lists[g];
        listStarts[g] = list.rows();
        listPositionHolder[0] = listPositions[g];
        list.append(listViews[g], listChunkOf[g], listPositionHolder, listCounts[g]);
      }
      for (long copy = 0; copy < copies; copy++) {
        appendEntries(
            partition,
            source,
            from,
            count,
            keys,
            keyFlat,
            hashes,
            payloads,
            payloadFlat,
            listCounts);
      }
    }

    private void appendEntries(
        WorkerPartition partition,
        int[] source,
        int from,
        int count,
        VectorView[] keys,
        int[] keyFlat,
        VectorView hashes,
        VectorView[] payloads,
        int[] payloadFlat,
        int[] listCounts) {
      boolean trackIds = table.keyTypes[0] == PhysicalTypeId.INTERNAL_ID;
      int done = 0;
      while (done < count) {
        Chunk chunk = writableChunk(partition);
        int base = chunk.rows;
        int segment = Math.min(count - done, chunk.capacity - base);
        for (int k = 0; k < keys.length; k++) {
          int[] positions = keyPositions[k];
          int flat = keyFlat[k];
          for (int t = 0; t < segment; t++) {
            positions[t] = flat >= 0 ? flat : source[from + done + t];
          }
        }
        for (int c = 0; c < payloads.length; c++) {
          int[] positions = payloadPositions[c];
          int flat = payloadFlat[c];
          for (int t = 0; t < segment; t++) {
            positions[t] = flat >= 0 ? flat : source[from + done + t];
          }
        }
        chunk.keys.append(keys, keyIdentity, keyPositions, segment);
        chunk.payloads.append(payloads, payloadIdentity, payloadPositions, segment);
        MemorySegment region = chunk.region;
        MemorySegment hashOut = chunk.hashes;
        for (int t = 0; t < segment; t++) {
          long local = base + t;
          hashOut.set(NativeLayouts.LE_LONG, local << 3, hashes.getLong(source[from + done + t]));
          for (int g = 0; g < listStarts.length; g++) {
            long at = (long) g * chunk.capacity + local;
            region.set(NativeLayouts.LE_LONG, chunk.listStartBase + (at << 3), listStarts[g]);
            region.set(NativeLayouts.LE_INT, chunk.listCountBase + (at << 2), listCounts[g]);
          }
        }
        if (trackIds) {
          VectorView ids = keys[0];
          int[] positions = keyPositions[0];
          boolean nullable = ids.mayHaveNulls();
          for (int t = 0; t < segment; t++) {
            int position = positions[t];
            if (!nullable || ids.isValid(position)) {
              track(partition, ids.tableIdAt(position), ids.offsetAt(position));
            }
          }
        }
        chunk.rows += segment;
        partition.rows += segment;
        done += segment;
      }
    }

    private static void track(WorkerPartition partition, long tableId, long offset) {
      if (partition.tableId < 0) {
        partition.tableId = tableId;
      } else if (partition.tableId != tableId) {
        partition.mixedTables = true;
      }
      partition.minOffset = Math.min(partition.minOffset, offset);
      partition.maxOffset = Math.max(partition.maxOffset, offset);
    }

    private WorkerPartition partition(int p) {
      WorkerPartition partition = partitions[p];
      if (partition == null) {
        int groups = table.listLayouts.size();
        RowBuffer[] lists = new RowBuffer[groups];
        for (int g = 0; g < groups; g++) {
          lists[g] =
              RowBuffer.forHashTable(table.listLayouts.get(g), governor, scope, FIRST_CHUNK_ROWS);
        }
        partition = new WorkerPartition(lists);
        partitions[p] = partition;
      }
      return partition;
    }

    private Chunk writableChunk(WorkerPartition partition) {
      List<Chunk> chunks = partition.chunks;
      if (!chunks.isEmpty() && chunks.getLast().rows < chunks.getLast().capacity) {
        return chunks.getLast();
      }
      int capacity =
          chunks.isEmpty()
              ? Math.min(FIRST_CHUNK_ROWS, table.maxChunkRows)
              : Math.min(chunks.getLast().capacity * 2, table.maxChunkRows);
      int groups = table.listLayouts.size();
      MemoryOwner owner =
          ScratchBuffers.allocate(
              chunkRegionBytes(capacity, groups, table.stateBytes), governor, scope);
      BufferLease lease;
      try {
        lease = owner.lease();
      } catch (RuntimeException | Error failure) {
        owner.close();
        throw failure;
      }
      Chunk chunk =
          new Chunk(
              capacity,
              groups,
              owner,
              lease,
              RowBuffer.forHashTable(table.keyLayouts, governor, scope, capacity),
              RowBuffer.forHashTable(table.payloadLayouts, governor, scope, capacity),
              partition.lists);
      chunks.add(chunk);
      return chunk;
    }

    /** Releases partition {@code p}'s chunks and list stores, once; returns a close failure. */
    RuntimeException closePartition(int p) {
      return partitions[p] == null ? null : partitions[p].close();
    }

    /** Releases every partition and the worker scope; idempotent. */
    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      RuntimeException failure = null;
      for (WorkerPartition partition : partitions) {
        if (partition != null) {
          failure = merge(failure, partition.close());
        }
      }
      failure = Cleanup.close(scope, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
