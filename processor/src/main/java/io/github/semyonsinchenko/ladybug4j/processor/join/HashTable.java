package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillBatch;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillException;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillReader;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillSchema;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillVectors;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.Int128Definitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.InternalIdValues;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PassFilter;
import io.github.semyonsinchenko.ladybug4j.processor.ProcessorContracts;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.sort.PartitionStrings;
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
 * io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions} values, so a test forces
 * collisions by passing a constant hash. Hash bits 52 and up pick one of {@code
 * 2^hashPartitionBits} partitions, the low bits pick a directory slot, and bits 60-63 pick one of
 * 16 tag-filter bits.
 *
 * <p>Keys have complete schemas ({@link KeyShape}): a nested key column is stored as a row-buffer
 * nested column (its parent validity in the chunk, its value tree in a governed nested store) and
 * compared stored/probe, probe/probe, and stored/stored through the shared {@link NestedValues}
 * traversal of the calling thread ({@link #newNestedKeys}); scalar keys keep their stored bytes and
 * per-type comparisons.
 *
 * <p>Layout: each worker appends into its own lazily created partitions, each a list of chunks
 * growing geometrically from 256 rows up to {@code min(2^joinChunkShift, 2^20)} rows, each sized to
 * fill the allocator's rounded size ({@link #nextChunkCapacity}). A chunk holds its key and flat
 * payload columns as {@link RowBuffer#forHashTable} buffers in the Arrow execution layout, and an
 * entry region of little-endian arrays: {@code hash int64[]}, in a chained table {@code next
 * int64[]} (the chain link, reference plus one), each list group's {@code start int64[]} and {@code
 * count int32[]}, then a zeroed state area of {@code stateBytes} bytes per row, which its user lays
 * out as one little-endian array per state column (see {@link #stateBase}). A list group is stored
 * once per batch in the list store of every receiving worker partition, so a partition is
 * self-contained. A table with string state gives every worker partition an append-only {@link
 * PartitionStrings} store for it.
 *
 * <p>Insert-or-find ({@link WorkerPartitions#findOrAppend}): a worker opens a fixed-capacity
 * directory and finds each tuple's entry among those it inserted since the directory's last reset,
 * appending a new entry on a miss. When half the directory is used at its maximum, the worker
 * clears it, and later appends continue in the partitions' last chunks. A key can therefore have
 * one entry per directory run; {@link #finalizeRuns} publishes each partition without merging them.
 * An aggregate's table stores no chain links ({@code chained} false), since only {@link
 * #finalizeState} reads them.
 *
 * <p>{@link #finalizeState} merges partition {@code p} of every worker, in worker order, without
 * copying. An entry reference within a merged partition is {@code chunkIndex << joinChunkShift |
 * localRow}; a handle is {@code partition << 48 | reference}, and {@link #NO_ENTRY} is the explicit
 * no-match outcome. Each partition gets a chained directory of {@code long} words, {@code reference
 * + 1} in bits 0-47 and the tag filter in bits 48-63, with rows pushed last-in first-out. A single
 * {@code INTERNAL_ID} key of one table with dense unique offsets instead gets one direct-address
 * array of handles plus one.
 *
 * <p>Lifetime: the {@code EXECUTION_GLOBAL} shared state of one build. Worker partitions are {@code
 * WORKER_LOCAL} in their own {@code SINK} scope until published; the table then owns them. Readers
 * borrow the finalized table and never retain it. {@link #releasePartition} releases one partition
 * early; {@link #close()} releases the rest exactly once, on every path.
 */
public final class HashTable implements OperatorSharedState {

  /** The probe structure a finalized table chose. */
  public enum Variant {
    EMPTY,
    DIRECT,
    CHAINED,
    /** {@link #finalizeRuns}: merged partitions with their runs, and no probe structure. */
    RUNS
  }

  /** The no-match outcome of every lookup. */
  public static final long NO_ENTRY = -1;

  private static final int[] NO_LIST_COUNTS = new int[0];

  /** No row limit beyond the reference space; tests set a smaller one. */
  public static final long NO_ROW_LIMIT = Long.MAX_VALUE;

  public static final int FIRST_CHUNK_ROWS = 256;

  /**
   * The first chunk rows of a join table's worker partition: a build spreads its rows over every
   * partition of every worker, so a build of a few dozen rows opened one zeroed 256-row chunk per
   * touched partition (LDBC SF1 q04: 28 rows, 2.4 % of the samples in that allocation). The ladder
   * doubles from here, so a large build adds three small chunks per partition.
   */
  public static final int JOIN_FIRST_CHUNK_ROWS = 32;

  /**
   * The slots a worker's aggregate directory opens with: 1 024 slots and 512 handles, 12 KiB
   * rounded to a 16 KiB allocation. The directory doubles from here up to the configured maximum,
   * so a query with few groups never zero-fills the maximum.
   */
  public static final int INITIAL_DIRECTORY_SLOTS = 1 << 10;

  static final int MAX_CHUNK_ROWS = 1 << 20;
  public static final int PARTITION_SHIFT = 52;
  public static final int REFERENCE_BITS = 48;
  public static final long REFERENCE_MASK = (1L << REFERENCE_BITS) - 1;

  private static final int TAG_BASE = 48;

  /** The hash bits a worker directory word keeps to filter slots before comparing keys. */
  private static final long DIRECTORY_TAG = ~REFERENCE_MASK;

  /** Bit 47 of a worker directory word: the entry has a null key (see the key words). */
  private static final long NULL_KEY_MARK = 1L << (REFERENCE_BITS - 1);

  /** The handle index plus one in a worker directory word. */
  private static final long DIRECTORY_INDEX_MASK = NULL_KEY_MARK - 1;

  /** The most key words a worker directory keeps per entry. */
  private static final int KEY_WORDS = 2;

  private final int operatorId;
  private final ExecutionContext context;
  private final KeyShape[] keyShapes;
  private final List<LogicalType> logicalKeyTypes;
  // The scalar key type of each key, null for a nested key.
  private final KeyType[] keyTypes;
  private final List<VectorLayout> keyLayouts;
  private final List<VectorLayout> payloadLayouts;
  private final List<List<VectorLayout>> listLayouts;
  private final int stateBytes;
  private final boolean stringState;
  private final KeyEquality equality;
  // Whether FLOAT and DOUBLE keys use grouping equality (every NaN equal), decided once here.
  private final boolean groupingFloats;
  // The FLOAT and DOUBLE key columns whose stored NaNs are rewritten as the canonical NaN on
  // append, so an emitted group key does not depend on which NaN arrived first; empty for joins.
  private final int[] canonicalNaNKeys;
  // The top-level INTERVAL key columns and the nested key columns with an INTERVAL leaf, whose
  // stored values are rewritten in their canonical spelling on append; empty for joins, which
  // keep each key's spelling.
  private final int[] canonicalIntervalKeys;
  private final int[] canonicalNestedIntervalKeys;
  private final boolean uniqueKeys;
  private final boolean chained;
  // nextChunkCapacity's remembered steps: from a previous capacity to the next one.
  private final int[] ladderFrom = new int[32];
  private final int[] ladderTo = new int[32];
  private int ladderSize;
  // chunkGroupBytes' reused member sizes.
  private long[] keySizes = new long[0];
  private long[] payloadSizes = new long[0];
  private final long rowLimit;
  private final AtomicReferenceArray<WorkerPartitions> workers;
  public final int chunkShift;
  public final long chunkMask;
  private final int maxChunkRows;

  /** {@link #JOIN_FIRST_CHUNK_ROWS} for a join table, else {@link #FIRST_CHUNK_ROWS}. */
  private final int firstChunkRows;

  private final int partitionMask;
  private final int partitionCount;

  private volatile int pipelineId = -1;
  // Set before the first worker opens its partitions; see enableSpill.
  boolean spillEnabled;
  // Whether worker partitions lease in spillable scopes: a spilling table's and a pass table's.
  private boolean spillableScopes;
  // A join table whose entries carry a walk weight: its state area is one INT64 column, the number
  // of equal tuples the entry stands for; see enableWeights.
  private boolean weighted;
  private int[] stateWidths;
  // The entry-region columns a spill writes after the hash: each list group's starts, each one's
  // counts, then the state columns, each an array of chunk-capacity rows from listStartBase.
  private int[] entryColumnWidths;
  private boolean finalized;
  private boolean closed;
  // A join table's spill state, null without spilling; its probe plan once planned;
  // whether finalize may choose the direct variant (a pass table's may not); the merged build
  // facts the direct variant needs, kept from a deferred finalize.
  private OperatorSpill joinSpill;
  private JoinPasses joinPasses;
  private boolean directAllowed = true;
  private long buildTableId = -1;
  private long buildMinOffset = Long.MAX_VALUE;
  private long buildMaxOffset = Long.MIN_VALUE;
  private boolean buildMixedTables;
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
   * @param keyTypes the complete type of each key column, in key order; a nested key's child
   *     schemas come from it, never from its physical type alone
   * @param payloadLayouts the flat payload columns stored per entry
   * @param listLayouts the columns of each list group, stored once per batch and referenced
   * @param stateBytes the zeroed per-entry state bytes; zero allocates no state
   * @param stringState whether the state holds out-of-line strings, so every worker partition needs
   *     a {@link PartitionStrings} store
   * @param uniqueKeys whether finalize verifies that no two entries have equal keys
   * @param chained whether each entry stores a chain link, so {@link #finalizeState} can chain the
   *     entries; a table without links, an aggregate's, only finalizes with {@link #finalizeRuns}
   * @param rowLimit the most entries; {@link #NO_ROW_LIMIT} outside tests
   * @throws QueryExecutionException {@code LBJ-processor-hash-table} for a missing key type or one
   *     {@link KeyShape} does not admit (an unsupported leaf, an empty struct, a graph type),
   *     before anything is allocated
   */
  public HashTable(
      int operatorId,
      ExecutionContext context,
      List<LogicalType> keyTypes,
      List<VectorLayout> payloadLayouts,
      List<List<VectorLayout>> listLayouts,
      int stateBytes,
      boolean stringState,
      KeyEquality equality,
      boolean uniqueKeys,
      boolean chained,
      long rowLimit) {
    this(
        operatorId,
        context,
        keyTypes,
        payloadLayouts,
        listLayouts,
        stateBytes,
        stringState,
        equality,
        uniqueKeys,
        chained,
        rowLimit,
        context.options().hashPartitionBits());
  }

  private HashTable(
      int operatorId,
      ExecutionContext context,
      List<LogicalType> keyTypes,
      List<VectorLayout> payloadLayouts,
      List<List<VectorLayout>> listLayouts,
      int stateBytes,
      boolean stringState,
      KeyEquality equality,
      boolean uniqueKeys,
      boolean chained,
      long rowLimit,
      int partitionBits) {
    if (keyTypes.isEmpty()) {
      throw new IllegalArgumentException("a hash table needs at least one key");
    }
    if (stateBytes < 0) {
      throw new IllegalArgumentException("stateBytes must not be negative: " + stateBytes);
    }
    List<VectorLayout> layouts = new ArrayList<>();
    KeyShape[] shapes = new KeyShape[keyTypes.size()];
    KeyType[] scalars = new KeyType[keyTypes.size()];
    for (int k = 0; k < keyTypes.size(); k++) {
      LogicalType type = keyTypes.get(k);
      KeyShape shape = KeyShape.storedOrNull(type);
      if (shape == null) {
        throw QueryExecutionException.rejected(
            ProcessorContracts.HASH_TABLE.diagnosticId(),
            type == null
                ? "a hash-table key needs its complete type"
                : "no hash-table key of type " + type,
            operatorId,
            -1);
      }
      shapes[k] = shape;
      scalars[k] = shape.scalar();
      layouts.add(shape.layout());
    }
    this.operatorId = operatorId;
    this.context = context;
    this.keyShapes = shapes;
    this.keyTypes = scalars;
    this.keyLayouts = List.copyOf(layouts);
    this.payloadLayouts = List.copyOf(payloadLayouts);
    this.listLayouts = List.copyOf(listLayouts);
    this.stateBytes = stateBytes;
    this.stringState = stringState;
    this.equality = equality;
    this.groupingFloats = equality == KeyEquality.GROUPING;
    int floating = 0;
    for (KeyType scalar : scalars) {
      if (groupingFloats && (scalar == KeyType.FLOAT || scalar == KeyType.DOUBLE)) {
        floating++;
      }
    }
    this.canonicalNaNKeys = new int[floating];
    floating = 0;
    for (int k = 0; k < scalars.length; k++) {
      if (groupingFloats && (scalars[k] == KeyType.FLOAT || scalars[k] == KeyType.DOUBLE)) {
        canonicalNaNKeys[floating++] = k;
      }
    }
    this.canonicalIntervalKeys = groupingFloats ? intervalKeys(keyShapes, false) : new int[0];
    this.canonicalNestedIntervalKeys = groupingFloats ? intervalKeys(keyShapes, true) : new int[0];
    this.uniqueKeys = uniqueKeys;
    this.chained = chained;
    this.rowLimit = rowLimit;
    this.workers = new AtomicReferenceArray<>(context.workerSlots());
    this.chunkShift = context.options().joinChunkShift();
    this.chunkMask = (1L << chunkShift) - 1;
    this.maxChunkRows = chunkShift >= 20 ? MAX_CHUNK_ROWS : 1 << chunkShift;
    this.firstChunkRows = equality == KeyEquality.JOIN ? JOIN_FIRST_CHUNK_ROWS : FIRST_CHUNK_ROWS;
    this.partitionCount = 1 << partitionBits;
    this.logicalKeyTypes = List.copyOf(keyTypes);
    this.partitionMask = partitionCount - 1;
  }

  /**
   * The complete type of a key known only by its ID, or {@code null}, which the constructor rejects
   * as a missing schema, when the ID needs parameters it does not carry ({@code DECIMAL} and the
   * nested IDs).
   */
  public static LogicalType keyTypeOf(LogicalTypeId id) {
    if (id == LogicalTypeId.DECIMAL || LogicalTypeUtils.isNested(id)) {
      return null;
    }
    return LogicalType.of(id);
  }

  /** The partition of a key hash: hash bits 52 and up. */
  public int partitionOf(long hash) {
    return (int) (hash >>> PARTITION_SHIFT) & partitionMask;
  }

  public int partitionCount() {
    return partitionCount;
  }

  /** The mask of a partition index over hash bits 52 and up. */
  int partitionMask() {
    return partitionMask;
  }

  /** The key type of key {@code key}, or {@code null} for a nested key. */
  public KeyType keyType(int key) {
    return keyTypes[key];
  }

  public int keyCount() {
    return keyTypes.length;
  }

  /** The admitted shape of key column {@code key}. */
  public KeyShape keyShape(int key) {
    return keyShapes[key];
  }

  /**
   * New worker-local nested key operations for this table's keys: element {@code k} serves nested
   * key {@code k} and is {@code null} for a scalar key. Every key-equality call of one thread
   * passes its own array; the operations hold scratch accounted under {@code governor}, are not
   * thread-safe, and their owner closes them with {@link #closeNestedKeys}.
   */
  public NestedValues[] newNestedKeys(MemoryGovernor governor) {
    NestedValues[] nested = new NestedValues[keyShapes.length];
    for (int k = 0; k < keyShapes.length; k++) {
      if (keyShapes[k].nested()) {
        nested[k] = new NestedValues(keyShapes[k], governor);
      }
    }
    return nested;
  }

  /** Closes the nested key operations of {@link #newNestedKeys}; {@code null} is accepted. */
  public static RuntimeException closeNestedKeys(NestedValues[] nested, RuntimeException failure) {
    if (nested != null) {
      for (NestedValues values : nested) {
        failure = Cleanup.close(values, failure);
      }
    }
    return failure;
  }

  /**
   * Rejects a probe whose declared key types are not this table's admitted key schemas, before any
   * comparison: equal physical layouts do not make different parameterized types comparable.
   *
   * @throws QueryExecutionException {@code LBJ-processor-hash-table} naming both types
   */
  public void requireProbeKeys(List<LogicalType> probeTypes) {
    if (probeTypes.size() != keyShapes.length) {
      throw QueryExecutionException.rejected(
          ProcessorContracts.HASH_TABLE.diagnosticId(),
          probeTypes.size() + " probe keys for a table of " + keyShapes.length + " keys",
          operatorId,
          -1);
    }
    for (int k = 0; k < keyShapes.length; k++) {
      LogicalType probe = probeTypes.get(k);
      if (!keyShapes[k].type().equals(probe)) {
        throw QueryExecutionException.rejected(
            ProcessorContracts.HASH_TABLE.diagnosticId(),
            "probe key "
                + k
                + " of type "
                + probe
                + " cannot match build key type "
                + keyShapes[k].type(),
            operatorId,
            -1);
      }
    }
  }

  int payloadCount() {
    return payloadLayouts.size();
  }

  List<List<VectorLayout>> listLayouts() {
    return listLayouts;
  }

  public KeyEquality equality() {
    return equality;
  }

  /**
   * Makes the table's worker partitions spillable: their scopes are spillable, seals close their
   * chunks, string stores and list stores into runs, and {@link #finalizeRuns} reads no chunk
   * buffer until a reader pins the partition. {@code stateWidths} are the widths of the state
   * columns in entry order, summing to the state bytes. A chained table's links are not spilled;
   * loading a partition rebuilds them. Called once, before any worker opens its partitions.
   */
  public void enableSpill(int[] stateWidths) {
    int sum = 0;
    for (int width : stateWidths) {
      if (width <= 0) {
        throw new IllegalArgumentException("state column width must be positive: " + width);
      }
      sum += width;
    }
    if (sum != stateBytes) {
      throw new IllegalArgumentException(
          "state columns of " + sum + " bytes for " + stateBytes + " state bytes");
    }
    int groups = listLayouts.size();
    int[] columns = new int[2 * groups + stateWidths.length];
    Arrays.fill(columns, 0, groups, Long.BYTES);
    Arrays.fill(columns, groups, 2 * groups, Integer.BYTES);
    System.arraycopy(stateWidths, 0, columns, 2 * groups, stateWidths.length);
    this.stateWidths = stateWidths.clone();
    this.entryColumnWidths = columns;
    this.spillEnabled = true;
    this.spillableScopes = true;
  }

  /**
   * Makes a join table store each appended tuple once with its batch multiplicity as an {@code
   * INT64} weight in its state area, instead of that many equal entries; {@link #weight} reads it.
   * The table must have been created with {@link Long#BYTES} state bytes. Called once, before any
   * worker opens its partitions and before {@link #enableJoinSpill}.
   */
  public void enableWeights() {
    if (stateBytes != Long.BYTES) {
      throw new IllegalStateException(
          "a weighted join table has one INT64 state column, not " + stateBytes + " bytes");
    }
    this.weighted = true;
  }

  /** Whether entries carry a weight; see {@link #enableWeights}. */
  public boolean weighted() {
    return weighted;
  }

  /** The number of equal tuples {@code entry} stands for: its weight, or one without weights. */
  public long weight(long entry) {
    if (!weighted) {
      return 1;
    }
    Chunk chunk = chunk(entry);
    return chunk.region.get(NativeLayouts.LE_LONG, chunk.stateBase + (localRow(entry) << 3));
  }

  /** The operator this table belongs to. */
  int operatorId() {
    return operatorId;
  }

  /**
   * Makes a join table spill: its workers' partitions spill as runs of {@code spill}, and {@link
   * #finalizeState} defers the probe structure to {@link #planProbe}.
   */
  void enableJoinSpill(OperatorSpill spill) {
    enableSpill(weighted ? new int[] {Long.BYTES} : new int[0]);
    this.joinSpill = spill;
  }

  /** The join's spill state, or {@code null} without spilling. */
  OperatorSpill joinSpill() {
    return joinSpill;
  }

  /** The execution this table belongs to. */
  ExecutionContext context() {
    return context;
  }

  /** A join build's finished workers' runs move to one archive consumer. */
  @Override
  public void passEnded() {
    if (joinSpill != null) {
      joinSpill.archiveFinished();
    }
  }

  /**
   * Whether a spilling join's finalize deferred its probe structure and no probe planned it yet.
   */
  boolean awaitsProbePlan() {
    return joinSpill != null && finalized && joinPasses == null && !closed;
  }

  /**
   * Plans the probe passes of a spilling join on the coordinating thread and loads the first: one
   * pass over the whole table unless {@code drive}, else as many as the room needs. {@code
   * sinkWorkers} is the number of spillable consumers the probe pipeline's sink registers. Returns
   * the number of passes.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException if a
   *     pass does not fit
   */
  int planProbe(int probePipelineId, boolean drive, int sinkWorkers) {
    if (!awaitsProbePlan()) {
      throw new IllegalStateException("hash table " + operatorId + " awaits no probe plan");
    }
    JoinPasses planned = JoinPasses.plan(this, probePipelineId, drive, sinkWorkers);
    joinPasses = planned;
    planned.load(0);
    return planned.count();
  }

  /** Loads pass {@code pass} of the probe plan, releasing the previous one. */
  void loadProbePass(int pass) {
    joinPasses.load(pass);
  }

  /** The table the current probe pass reads: this table, or a sub-partition's pass table. */
  public HashTable probeTable() {
    return joinPasses == null ? this : joinPasses.probeTable();
  }

  /** The current probe pass's filter, or {@code null} when every probe tuple is probed. */
  PassFilter probeFilter() {
    return joinPasses == null ? null : joinPasses.filter();
  }

  /**
   * A one-partition chained table of this join table's schema for a sub-partition pass: its
   * partitions lease in spillable scopes and it never chooses the direct variant.
   */
  public HashTable joinPassTable() {
    HashTable pass =
        new HashTable(
            operatorId,
            context,
            logicalKeyTypes,
            payloadLayouts,
            listLayouts,
            stateBytes,
            stringState,
            equality,
            uniqueKeys,
            true,
            NO_ROW_LIMIT,
            0);
    pass.spillableScopes = true;
    pass.directAllowed = false;
    pass.weighted = weighted;
    return pass;
  }

  /**
   * A table of this table's schema with one partition, for a merge pass over a sub-partition: its
   * worker partitions take copies of this table's stored entries through {@link
   * WorkerPartitions#appendStored} and finalize with {@link #finalizeRuns}.
   */
  public HashTable passTable() {
    HashTable pass =
        new HashTable(
            operatorId,
            context,
            logicalKeyTypes,
            payloadLayouts,
            listLayouts,
            stateBytes,
            stringState,
            equality,
            false,
            false,
            NO_ROW_LIMIT,
            0);
    pass.spillableScopes = true;
    return pass;
  }

  /** The widths of the state columns in entry order; set by {@link #enableSpill}. */
  int[] stateWidths() {
    return stateWidths.clone();
  }

  /** Whether every worker partition keeps a string store for out-of-line state. */
  boolean stringState() {
    return stringState;
  }

  private static final MemorySegment NO_BUFFER = MemorySegment.NULL;

  /**
   * The Arrow schema of this table's spilled chunks: {@code hash}, one field per entry column (list
   * starts and counts, then state columns), then the key and payload columns in their row-buffer
   * spill form.
   */
  SpillSchema spillSchema() {
    SpillSchema.Builder schema = SpillSchema.builder().fixed("hash", Long.BYTES, false);
    for (int j = 0; j < entryColumnWidths.length; j++) {
      schema.fixed("s" + j, entryColumnWidths[j], false);
    }
    RowBuffer.addSpillFields(schema, "k", keyLayouts, logicalKeyTypes);
    RowBuffer.addSpillFields(schema, "p", payloadLayouts, null);
    return schema.build();
  }

  /** The record batch of a sealed, resident chunk in {@link #spillSchema}, its buffers borrowed. */
  SpillBatch describeChunk(Chunk chunk) {
    long rows = chunk.rows;
    List<SpillBatch.FieldNode> nodes = new ArrayList<>();
    List<MemorySegment> buffers = new ArrayList<>();
    nodes.add(new SpillBatch.FieldNode(rows, 0));
    buffers.add(NO_BUFFER);
    buffers.add(chunk.hashes.asSlice(0, rows << 3));
    long prefix = 0;
    for (int width : entryColumnWidths) {
      nodes.add(new SpillBatch.FieldNode(rows, 0));
      buffers.add(NO_BUFFER);
      buffers.add(
          chunk.region.asSlice(chunk.listStartBase + chunk.capacity * prefix, rows * width));
      prefix += width;
    }
    chunk.keys.describe(nodes, buffers);
    chunk.payloads.describe(nodes, buffers);
    return new SpillBatch(rows, nodes, buffers);
  }

  /**
   * Restores spilled {@code chunk} from {@code batch}, written by {@link #describeChunk}: a new
   * entry region of the chunk's capacity holding its hashes and state columns, and key and payload
   * buffers of its own, all spillable owners leased from {@code governor} in {@code scope}; {@code
   * strings} becomes the chunk's string store.
   *
   * @throws SpillException if the batch does not match the chunk
   */
  void restoreChunk(
      Chunk chunk,
      SpillReader.Batch batch,
      MemoryGovernor governor,
      MemoryScope scope,
      PartitionStrings strings) {
    long rows = chunk.rows;
    if (batch.rows() != rows) {
      throw new SpillException(
          "a spilled chunk of hash table "
              + operatorId
              + " has "
              + batch.rows()
              + " rows, not "
              + rows);
    }
    SpillVectors.BatchCursor cursor =
        new SpillVectors.BatchCursor("hash table " + operatorId, batch);
    ScratchBuffers.Allocation region =
        ScratchBuffers.allocateSpillable(
            chunkRegionBytes(chunk.capacity, listLayouts.size(), stateBytes, chained),
            governor,
            scope);
    RowBuffer keys = null;
    RowBuffer payloads = null;
    try {
      MemorySegment target = region.lease().segment();
      cursor.node(rows);
      cursor.buffer();
      MemorySegment.copy(cursor.buffer(), 0, target, 0, rows << 3);
      long prefix = 0;
      for (int width : entryColumnWidths) {
        cursor.node(rows);
        cursor.buffer();
        MemorySegment.copy(
            cursor.buffer(),
            0,
            target,
            chunk.listStartBase + chunk.capacity * prefix,
            rows * width);
        prefix += width;
      }
      keys = RowBuffer.restore(keyLayouts, rows, cursor, governor, scope);
      payloads = RowBuffer.restore(payloadLayouts, rows, cursor, governor, scope);
      if (!cursor.atEnd()) {
        throw new SpillException(
            "a spilled chunk of hash table " + operatorId + " has more fields than its schema");
      }
      chunk.restore(region.owner(), region.lease(), keys, payloads, strings, chained);
    } catch (IndexOutOfBoundsException malformed) {
      RuntimeException cleanup = closeRestore(region, keys, payloads);
      SpillException failure =
          new SpillException(
              "a spilled chunk of hash table " + operatorId + " is malformed: " + malformed,
              malformed);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = closeRestore(region, keys, payloads);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private static RuntimeException closeRestore(
      ScratchBuffers.Allocation region, RowBuffer keys, RowBuffer payloads) {
    RuntimeException failure = Cleanup.close(keys, null);
    failure = Cleanup.close(payloads, failure);
    failure = Cleanup.close(region.lease(), failure);
    return Cleanup.close(region.owner(), failure);
  }

  /**
   * Reads the current buffers of every chunk of merged partition {@code p} after its runs were
   * pinned or read back.
   */
  public void refreshPartition(int p) {
    if (partitions[p] != null) {
      partitions[p].refresh();
    }
  }

  /**
   * Opens one worker's partitions in its own {@code SINK} scope; {@code batchCapacity} bounds the
   * tuples of one {@link WorkerPartitions#append} call. Nothing is allocated until an entry lands.
   */
  public WorkerPartitions openPartitions(
      MemoryGovernor governor, int workerIndex, int pipeline, int batchCapacity) {
    pipelineId = pipeline;
    MemoryScope scope =
        context
            .queryScope()
            .createChild("hash-table-" + operatorId + "-worker-" + workerIndex, ScopeRole.SINK);
    if (spillableScopes) {
      scope.markSpillable();
    }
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
  public void publish(int workerIndex, WorkerPartitions partitions) {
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
    if (!chained) {
      throw new IllegalStateException("hash table " + operatorId + " stores no chain links");
    }
    finalized = true;
    mergeJoinPartitions(joinSpill == null);
    if (joinSpill == null) {
      buildProbeStructure();
    }
  }

  /**
   * Merges partition {@code p} of every worker in worker order, checks the reference space and the
   * row limit, and keeps the build facts the direct variant needs; {@code fill} reads the chunks'
   * buffers now, while a spilling join reads them when a pass loads the partition.
   */
  private void mergeJoinPartitions(boolean fill) {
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
      merged[p] = new Partition(chunks, partitionRows, fill);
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
    buildTableId = tableId;
    buildMinOffset = minOffset;
    buildMaxOffset = maxOffset;
    buildMixedTables = mixedTables;
  }

  /**
   * Chooses the probe structure from exact build facts and builds it over every merged partition,
   * whose buffers are readable: the direct array or one chained directory per partition.
   */
  private void buildProbeStructure() {
    if (rows == 0) {
      variant = Variant.EMPTY;
    } else if (keyTypes.length == 1
        && keyTypes[0] == KeyType.INTERNAL_ID
        && equality == KeyEquality.JOIN
        && directAllowed
        && context.options().directJoinEnabled()
        && !buildMixedTables
        && buildMaxOffset - buildMinOffset + 1
            <= (long) context.options().directJoinDensity() * rows
        && buildDirect(buildTableId, buildMinOffset, buildMaxOffset - buildMinOffset + 1)) {
      variant = Variant.DIRECT;
    } else {
      buildChainedPartitions(null);
      variant = Variant.CHAINED;
    }
    context.profile().add(QueryProfile.Metric.JOIN_TABLE_BYTES, operatorId, bytes());
    context.profile().recordJoinVariant(operatorId, variant.name());
  }

  /**
   * Builds the chained directory of every merged partition, or of {@code only}'s partitions; their
   * buffers are readable.
   */
  private void buildChainedPartitions(int[] only) {
    NestedValues[] nested = uniqueKeys ? newNestedKeys(context.governor()) : null;
    try {
      int count = only == null ? partitionCount : only.length;
      for (int i = 0; i < count; i++) {
        int p = only == null ? i : only[i];
        if (partitions[p] != null) {
          buildChained(p, partitions[p], nested);
        }
      }
    } finally {
      RuntimeException failure = closeNestedKeys(nested, null);
      if (failure != null) {
        throw failure;
      }
    }
  }

  /**
   * Loads a spilling join's whole table after every run was pinned or read back: the probe
   * structure as without spilling.
   */
  void loadWhole() {
    for (int p = 0; p < partitionCount; p++) {
      refreshPartition(p);
    }
    buildProbeStructure();
  }

  /**
   * Loads the partitions {@code group} of a spilling join for one pass after their runs were pinned
   * or read back: their chained directories. Other partitions are never probed in the pass.
   */
  void loadGroup(int[] group) {
    for (int p : group) {
      refreshPartition(p);
    }
    buildChainedPartitions(group);
    if (variant == null) {
      context.profile().recordJoinVariant(operatorId, Variant.CHAINED.name());
    }
    variant = Variant.CHAINED;
  }

  /**
   * Releases the directories of {@code group}, loaded by {@link #loadGroup}, and marks them
   * released: a later lookup there fails. Their runs are dropped by the caller.
   */
  void unloadGroup(int[] group) {
    RuntimeException failure = null;
    for (int p : group) {
      Partition partition = partitions[p];
      if (partition != null && !partition.released) {
        partition.released = true;
        failure = merge(failure, partition.releaseDirectory());
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  /** The rows of merged partition {@code p} of a finalized table; zero when it is empty. */
  long mergedRows(int p) {
    return partitions[p] == null ? 0 : partitions[p].rows;
  }

  /** The bytes of the chained directory finalize would build for {@code rows} rows. */
  public static long directoryBytes(long rows) {
    return rows == 0 ? 0 : (Long.highestOneBit(rows * 2 - 1) << 1) * Long.BYTES;
  }

  /**
   * Publishes each partition, once, on the coordinating thread, and merges nothing: the chunks of
   * partition {@code p} of every worker, in worker order and within a worker in append order, so a
   * key has at most one entry per worker and directory run. Entry references are those of {@link
   * #finalizeState}; no directory is built. The aggregate result source merges the entries one
   * partition at a time.
   */
  public void finalizeRuns() {
    if (finalized) {
      throw new IllegalStateException("hash table " + operatorId + " finalized twice");
    }
    finalized = true;
    Partition[] merged = new Partition[partitionCount];
    for (int p = 0; p < partitionCount; p++) {
      List<Chunk> chunks = new ArrayList<>();
      long partitionRows = 0;
      for (int w = 0; w < workers.length(); w++) {
        WorkerPartitions worker = workers.get(w);
        WorkerPartition part = worker == null ? null : worker.partitions[p];
        if (part == null || part.rows == 0) {
          continue;
        }
        for (Chunk chunk : part.chunks) {
          if (chunk.rows > 0) {
            chunks.add(chunk);
          }
        }
        partitionRows += part.rows;
      }
      if (partitionRows == 0) {
        continue;
      }
      requireReferenceSpace(p, chunks, partitionRows);
      merged[p] = new Partition(chunks, partitionRows, !spillEnabled);
      rows += partitionRows;
    }
    partitions = merged;
    variant = Variant.RUNS;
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

  private void buildChained(int p, Partition partition, NestedValues[] nested) {
    long slots = Long.highestOneBit(partition.rows * 2 - 1) << 1;
    partition.allocateDirectory(MemorySizes.checkedMultiply(slots, Long.BYTES));
    MemorySegment table = partition.directory;
    long slotMask = slots - 1;
    for (int c = 0; c < partition.chunkCount; c++) {
      int used = Math.toIntExact(partition.chunkRows[c]);
      long firstReference = (long) c << chunkShift;
      if (uniqueKeys) {
        chainUnique(p, table, slotMask, partition.hashes[c], partition.nexts[c], used, c, nested);
      } else {
        chain(table, slotMask, partition.hashes[c], partition.nexts[c], used, firstReference);
      }
    }
    partition.slotMask = slotMask;
  }

  /**
   * Pushes the {@code used} entries of one chunk onto their chains, last in first out. The chunk's
   * hash and link arrays are sliced to the used rows once, so the loop reads and writes them by a
   * counted index.
   */
  private static void chain(
      MemorySegment table,
      long slotMask,
      MemorySegment hashArray,
      MemorySegment nextArray,
      int used,
      long firstReference) {
    MemorySegment hashes = hashArray.asSlice(0, (long) used << 3);
    MemorySegment nexts = nextArray.asSlice(0, (long) used << 3);
    for (int local = 0; local < used; local++) {
      long hash = hashes.getAtIndex(NativeLayouts.LE_LONG, local);
      long slot = hash & slotMask;
      long word = table.getAtIndex(NativeLayouts.LE_LONG, slot);
      nexts.setAtIndex(NativeLayouts.LE_LONG, local, word & REFERENCE_MASK);
      long tag = 1L << (TAG_BASE + (int) (hash >>> 60));
      table.setAtIndex(
          NativeLayouts.LE_LONG,
          slot,
          (word & ~REFERENCE_MASK) | tag | (firstReference + local + 1));
    }
  }

  /** {@link #chain} for a build whose keys must be unique: each entry checks its chain first. */
  private void chainUnique(
      int p,
      MemorySegment table,
      long slotMask,
      MemorySegment hashes,
      MemorySegment nexts,
      int used,
      int c,
      NestedValues[] nested) {
    for (int local = 0; local < used; local++) {
      long reference = ((long) c << chunkShift) | local;
      long hash = hashes.getAtIndex(NativeLayouts.LE_LONG, local);
      long slot = hash & slotMask;
      long word = table.getAtIndex(NativeLayouts.LE_LONG, slot);
      requireNewKey(p, reference, hash, (word & REFERENCE_MASK) - 1, nested);
      nexts.setAtIndex(NativeLayouts.LE_LONG, local, word & REFERENCE_MASK);
      long tag = 1L << (TAG_BASE + (int) (hash >>> 60));
      table.setAtIndex(
          NativeLayouts.LE_LONG, slot, (word & ~REFERENCE_MASK) | tag | (reference + 1));
    }
  }

  /**
   * Fails the build when {@code reference}'s keys already sit on the chain starting at {@code
   * head}; sound per partition because equal keys share a partition.
   */
  private void requireNewKey(int p, long reference, long hash, long head, NestedValues[] nested) {
    long entry = ((long) p << REFERENCE_BITS) | reference;
    long partitionBits = (long) p << REFERENCE_BITS;
    for (long other = head; other >= 0; other = nextReference(partitions[p], other)) {
      long otherEntry = partitionBits | other;
      if (hash(otherEntry) == hash && entryKeysEqual(otherEntry, entry, nested)) {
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
    ScratchBuffers.Allocation scratch =
        ScratchBuffers.allocate(bytes, context.governor(), tableScope());
    directLease = scratch.lease();
    directOwner = scratch.owner();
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

  /**
   * The scope of the table's directories and direct array, and of a spilling join's read-back runs;
   * spillable when the table's partitions are.
   */
  MemoryScope tableScope() {
    if (tableScope == null) {
      tableScope = context.queryScope().createChild("hash-table-" + operatorId, ScopeRole.SINK);
      if (spillableScopes) {
        tableScope.markSpillable();
      }
    }
    return tableScope;
  }

  // ---------------------------------------------------------------------------------------------
  // The finalized table: borrowed by readers, read-only.

  /** Whether {@link #finalizeState()} built the probe structure. */
  public boolean isFinalized() {
    return finalized && variant != null;
  }

  public Variant variant() {
    return variant;
  }

  /** The stored entries. */
  public long rows() {
    return rows;
  }

  /** The native bytes of every partition and the direct array. */
  public long bytes() {
    long total = directOwner == null ? 0 : directOwner.size();
    if (partitions != null) {
      for (int p = 0; p < partitionCount; p++) {
        total += partitionBytes(p);
      }
    }
    return total;
  }

  /**
   * The bytes of the published worker partitions by component, as {@link
   * QueryProfile.DistinctState} defines them; on the coordinating thread.
   */
  public QueryProfile.DistinctState footprint() {
    long entries = 0;
    long keyBytes = 0;
    long payloadBytes = 0;
    long stateBytes = 0;
    long allocated = 0;
    long roundingBytes = 0;
    long directoryBytes = 0;
    int groups = listLayouts.size();
    for (int w = 0; w < workers.length(); w++) {
      WorkerPartitions worker = workers.get(w);
      if (worker == null) {
        continue;
      }
      directoryBytes += worker.peakDirectoryBytes;
      for (WorkerPartition part : worker.partitions) {
        if (part == null || part.closed) {
          continue;
        }
        allocated += part.allocatedBytes();
        for (Chunk chunk : part.chunks) {
          if (!chunk.resident) {
            continue;
          }
          roundingBytes += chunk.owner.size() - chunkGroupBytes(chunk.capacity);
          entries += chunk.rows;
          keyBytes += usedBytes(keyLayouts, chunk.rows) + chunk.keys.allocatedBytes();
          payloadBytes += usedBytes(payloadLayouts, chunk.rows) + chunk.payloads.allocatedBytes();
          stateBytes += (long) chunk.rows * (12L * groups + this.stateBytes);
        }
        for (RowBuffer list : part.lists) {
          stateBytes += list.allocatedBytes();
        }
        if (part.strings != null) {
          stateBytes += part.strings.allocatedBytes();
        }
      }
    }
    long hashBytes = entries * Long.BYTES;
    long linkBytes = chained ? entries * Long.BYTES : 0;
    long slackBytes =
        allocated - keyBytes - payloadBytes - hashBytes - linkBytes - stateBytes - roundingBytes;
    return new QueryProfile.DistinctState(
        entries,
        keyBytes,
        payloadBytes,
        hashBytes,
        linkBytes,
        stateBytes,
        slackBytes,
        roundingBytes,
        directoryBytes);
  }

  /**
   * The member offsets of one chunk's buffer group, its total last: the entry region first, so its
   * arrays keep their offsets from byte 0, then the fixed-size buffers of the key and payload
   * columns.
   */
  public long[] chunkOffsets(int capacity) {
    long[] keyBytes = RowBuffer.chunkBufferBytes(keyLayouts, capacity);
    long[] payloadBytes = RowBuffer.chunkBufferBytes(payloadLayouts, capacity);
    long[] members = new long[1 + keyBytes.length + payloadBytes.length];
    members[0] = chunkRegionBytes(capacity, listLayouts.size(), stateBytes, chained);
    System.arraycopy(keyBytes, 0, members, 1, keyBytes.length);
    System.arraycopy(payloadBytes, 0, members, 1 + keyBytes.length, payloadBytes.length);
    return MemorySizes.groupOffsets(members);
  }

  /**
   * The capacity of a worker partition's next chunk, {@code previous} being the capacity of its
   * last chunk, or 0 before the first. The request is twice {@code previous}, {@value
   * #FIRST_CHUNK_ROWS} rows first ({@value #JOIN_FIRST_CHUNK_ROWS} for a join table), at most the
   * maximum rows. Below its chunk size the allocator rounds a buffer group up to a power of two, so
   * the chunk gets the most rows that fit the rounded size of that request. A request of the
   * maximum rows that would round up fills the next smaller power of two instead, so the
   * steady-state chunks of a large table waste no rounding.
   *
   * <p>Every worker partition grows through the same few capacities, so each is computed once per
   * table and remembered; called when a chunk opens, never per entry.
   */
  public synchronized int nextChunkCapacity(int previous) {
    for (int i = 0; i < ladderSize; i++) {
      if (ladderFrom[i] == previous) {
        return ladderTo[i];
      }
    }
    int next = computeNextChunkCapacity(previous);
    if (ladderSize < ladderFrom.length) {
      ladderFrom[ladderSize] = previous;
      ladderTo[ladderSize++] = next;
    }
    return next;
  }

  private int computeNextChunkCapacity(int previous) {
    int wanted =
        previous == 0
            ? Math.min(firstChunkRows, maxChunkRows)
            : (int) Math.min(2L * previous, maxChunkRows);
    long requested = chunkGroupBytes(wanted);
    long target = MemorySizes.roundedAllocationBytes(requested);
    if (wanted == maxChunkRows
        && target > requested
        && Long.bitCount(target) == 1
        && chunkGroupBytes(1) <= target / 2) {
      target /= 2;
    }
    // The bytes grow almost linearly in rows: bracket the proportional estimate, then bisect.
    int estimate =
        (int) Math.max(1, Math.min(maxChunkRows, (long) ((double) wanted * target / requested)));
    int low;
    int high;
    if (chunkGroupBytes(estimate) <= target) {
      low = estimate;
      high = estimate;
      for (int step = 16; high < maxChunkRows; step *= 2) {
        int probe = (int) Math.min(maxChunkRows, (long) high + step);
        if (chunkGroupBytes(probe) > target) {
          high = probe - 1;
          break;
        }
        low = probe;
        high = probe;
      }
    } else {
      high = estimate - 1;
      low = high;
      for (int step = 16; low > 1; step *= 2) {
        int probe = Math.max(1, low - step);
        if (chunkGroupBytes(probe) <= target) {
          low = probe;
          break;
        }
        high = probe - 1;
        low = probe;
      }
    }
    while (low < high) {
      int middle = (int) (((long) low + high + 1) >>> 1);
      if (chunkGroupBytes(middle) <= target) {
        low = middle;
      } else {
        high = middle - 1;
      }
    }
    return low;
  }

  /**
   * The requested bytes of one chunk of {@code capacity} rows, before the allocator rounds them.
   */
  public synchronized long chunkGroupBytes(int capacity) {
    // The end of MemorySizes.groupOffsets over chunkOffsets' members, without their arrays.
    long end = chunkRegionBytes(capacity, listLayouts.size(), stateBytes, chained);
    int n;
    while ((n = RowBuffer.chunkBufferBytes(keyLayouts, capacity, keySizes)) < 0) {
      keySizes = new long[2 * keySizes.length + 3];
    }
    for (int m = 0; m < n; m++) {
      end = groupMemberEnd(end, keySizes[m]);
    }
    while ((n = RowBuffer.chunkBufferBytes(payloadLayouts, capacity, payloadSizes)) < 0) {
      payloadSizes = new long[2 * payloadSizes.length + 3];
    }
    for (int m = 0; m < n; m++) {
      end = groupMemberEnd(end, payloadSizes[m]);
    }
    return end;
  }

  private static long groupMemberEnd(long end, long bytes) {
    return MemorySizes.checkedAdd(
        MemorySizes.alignedSize(end, MemorySizes.GROUP_MEMBER_ALIGNMENT), bytes);
  }

  private static long usedBytes(List<VectorLayout> layouts, long rows) {
    long total = 0;
    for (long bytes : RowBuffer.chunkBufferBytes(layouts, rows)) {
      total += bytes;
    }
    return total;
  }

  /** The native bytes partition {@code p} holds; zero once released or when it is empty. */
  public long partitionBytes(int p) {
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
  public int chunkCount(int p) {
    return partitions[p] == null ? 0 : partitions[p].chunkCount;
  }

  /** The entries of chunk {@code c} of merged partition {@code p}. */
  public long chunkRows(int p, int c) {
    return partitions[p].chunkRows[c];
  }

  /** The key columns of chunk {@code c} of merged partition {@code p}. */
  public RowBuffer chunkKeys(int p, int c) {
    return partitions[p].keys[c];
  }

  /** The flat payload columns of chunk {@code c} of merged partition {@code p}. */
  public RowBuffer chunkPayloads(int p, int c) {
    return partitions[p].payloads[c];
  }

  /**
   * One publication retain of chunk {@code c}'s entry region: the {@code hash int64[]} array at
   * byte 0 and, in a chained table, the {@code next int64[]} array at {@code capacity * 8}. The
   * caller closes it.
   */
  public PublicationRetain retainEntryRegion(int p, int c) {
    return partitions[p].chunks[c].lease.retainForPublication();
  }

  /** The first entry of the chain {@code hash} maps to, or {@link #NO_ENTRY}; chained only. */
  public long first(long hash) {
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
  public long slotWord(long hash) {
    Partition partition = partitions[partitionOf(hash)];
    return partition == null
        ? 0
        : partition.directory.getAtIndex(NativeLayouts.LE_LONG, hash & partition.slotMask);
  }

  /** The entry after {@code entry} on its chain, or {@link #NO_ENTRY}. */
  public long next(long entry) {
    Partition partition = partitions[(int) (entry >>> REFERENCE_BITS)];
    long reference = entry & REFERENCE_MASK;
    long next =
        partition.nexts[(int) (reference >>> chunkShift)].get(
            NativeLayouts.LE_LONG, (reference & chunkMask) << 3);
    return next == 0 ? NO_ENTRY : (entry & ~REFERENCE_MASK) | (next - 1);
  }

  /**
   * The table ID every build row's first key carries when that key is an internal ID of a single
   * node table, else {@code -1}; an exact build fact of the merged partitions.
   */
  long uniformKeyTableId() {
    return rows > 0 && keyTypes[0] == KeyType.INTERNAL_ID && !buildMixedTables ? buildTableId : -1;
  }

  /** The direct-address entry of an internal-ID key, or {@link #NO_ENTRY}; direct only. */
  public long directEntry(long tableId, long offset) {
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

  public long hash(long entry) {
    Partition partition = partitions[(int) (entry >>> REFERENCE_BITS)];
    long reference = entry & REFERENCE_MASK;
    return partition.hashes[(int) (reference >>> chunkShift)].get(
        NativeLayouts.LE_LONG, (reference & chunkMask) << 3);
  }

  /** The row of {@code entry} within its chunk's columns. */
  public long localRow(long entry) {
    return entry & chunkMask;
  }

  /** The key columns of {@code entry}'s chunk, at {@link #localRow}. */
  public RowBuffer keys(long entry) {
    long reference = entry & REFERENCE_MASK;
    return partitions[(int) (entry >>> REFERENCE_BITS)].keys[(int) (reference >>> chunkShift)];
  }

  /** The flat payload columns of {@code entry}'s chunk, at {@link #localRow}. */
  public RowBuffer payloads(long entry) {
    long reference = entry & REFERENCE_MASK;
    return partitions[(int) (entry >>> REFERENCE_BITS)].payloads[(int) (reference >>> chunkShift)];
  }

  public long keyTableId(int key, long entry) {
    return keys(entry).tableIdAt(localRow(entry), key);
  }

  public long keyOffset(int key, long entry) {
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

  /** The entry region holding {@code entry}'s chunk's state area at {@link #stateBase}. */
  public MemorySegment stateRegion(long entry) {
    return chunk(entry).region;
  }

  /**
   * The byte offset of the state area of {@code entry}'s chunk within {@link #stateRegion}: {@link
   * #chunkCapacity} rows of {@code stateBytes} bytes, laid out by the table's user as one array per
   * state column, so the column whose entries start {@code k} state bytes in begins at {@code
   * stateBase + chunkCapacity * k} and the entry is row {@link #localRow} of it.
   */
  public long stateBase(long entry) {
    return chunk(entry).stateBase;
  }

  /** The rows {@code entry}'s chunk can hold. */
  public int chunkCapacity(long entry) {
    return chunk(entry).capacity;
  }

  /** The string store of {@code entry}'s worker partition, or {@code null} without string state. */
  public PartitionStrings strings(long entry) {
    return chunk(entry).strings;
  }

  /** The value form of key column {@code key}. */
  public ValueForm keyForm(int key) {
    return ValueForm.of(keyLayouts.get(key));
  }

  /** The replaced string bytes the stores of partition {@code p} of every worker hold. */
  public long partitionStringGarbage(int p) {
    long total = 0;
    for (int w = 0; w < workers.length(); w++) {
      WorkerPartitions worker = workers.get(w);
      WorkerPartition part = worker == null ? null : worker.partitions[p];
      if (part != null) {
        total += part.stringGarbage();
      }
    }
    return total;
  }

  /** Points {@code entries[index]} at {@code entry}'s state. */
  public void locate(long entry, AggregateEntries entries, int index) {
    Chunk chunk = chunk(entry);
    entries.set(
        index, chunk.region, chunk.stateBase, chunk.capacity, localRow(entry), chunk.strings);
    entries.defineElements(index, chunk.lists);
  }

  /** The entries merged partition {@code p} holds; zero when it is empty. */
  public long partitionRows(int p) {
    return partitions[p] == null ? 0 : partitions[p].rows;
  }

  /** The chunk region of chunk {@code c} of merged partition {@code p}; its hashes start at 0. */
  MemorySegment chunkRegion(int p, int c) {
    return partitions[p].chunks[c].region;
  }

  /** The capacity of chunk {@code c} of merged partition {@code p}. */
  public int chunkCapacity(int p, int c) {
    return partitions[p].chunks[c].capacity;
  }

  /** The state-area offset of chunk {@code c} of merged partition {@code p}. */
  public long chunkStateBase(int p, int c) {
    return partitions[p].chunks[c].stateBase;
  }

  private Chunk chunk(long entry) {
    long reference = entry & REFERENCE_MASK;
    return partitions[(int) (entry >>> REFERENCE_BITS)].chunks[(int) (reference >>> chunkShift)];
  }

  /**
   * Whether key {@code key} of {@code entry} equals {@code probe} at {@code position} under native
   * {@code Equals}; nulls follow the table's {@link KeyEquality}. {@code nested} is the calling
   * thread's {@link #newNestedKeys}; {@code probeShape} is the probe key's declared shape, and a
   * nested probe of another schema fails instead of comparing raw bytes.
   */
  public boolean keyEquals(
      int key,
      long entry,
      KeyShape probeShape,
      VectorView probe,
      int position,
      NestedValues[] nested) {
    return storedKeyEquals(key, keys(entry), localRow(entry), probeShape, probe, position, nested);
  }

  /** Whether key {@code key} at row {@code local} of {@code keys} equals {@code probe}'s value. */
  private boolean storedKeyEquals(
      int key,
      RowBuffer keys,
      long local,
      KeyShape probeShape,
      VectorView probe,
      int position,
      NestedValues[] nested) {
    boolean storedNull = keys.isNull(local, key);
    boolean probeNull = probe.mayHaveNulls() && !probe.isValid(position);
    int outcome = nullOutcome(storedNull, probeNull);
    if (outcome >= 0) {
      return outcome == 1;
    }
    KeyType type = keyTypes[key];
    if (type == null) {
      return nested[key].equalAt(
          keyShapes[key], keys.nestedView(key), (int) local, probeShape, probe, position);
    }
    MemorySegment values = keys.values(key);
    return switch (type) {
      case BOOL ->
          ComparisonDefinitions.equalsBool(keys.booleanAt(local, key), probe.getBoolean(position));
      case INT8, UINT8 ->
          ComparisonDefinitions.equalsInt64(
              FixedWidthValues.byteAt(values, local), probe.getByte(position));
      case INT16, UINT16 ->
          ComparisonDefinitions.equalsInt64(
              FixedWidthValues.shortAt(values, local), probe.getShort(position));
      case INT32, UINT32 ->
          ComparisonDefinitions.equalsInt64(
              FixedWidthValues.intAt(values, local), probe.getInt(position));
      case INT64, UINT64 ->
          ComparisonDefinitions.equalsInt64(
              FixedWidthValues.longValueAt(values, local), probe.getLong(position));
      case INT128, UINT128 ->
          Int128Definitions.equalsInt128(
              FixedWidthValues.int128LowAt(values, local),
              FixedWidthValues.int128HighAt(values, local),
              probe.int128Low(position),
              probe.int128High(position));
      case INTERVAL ->
          IntervalDefinitions.equalsInterval(
              FixedWidthValues.int128LowAt(values, local),
              FixedWidthValues.int128HighAt(values, local),
              probe.int128Low(position),
              probe.int128High(position));
      case FLOAT ->
          floatEquals(
              Float.intBitsToFloat((int) FixedWidthValues.intAt(values, local)),
              probe.getFloat(position));
      case DOUBLE ->
          doubleEquals(
              Double.longBitsToDouble(FixedWidthValues.longValueAt(values, local)),
              probe.getDouble(position));
      case STRING -> {
        long start = probe.utf8Start(position);
        yield stringEquals(keys, key, local, probe.data(), start, probe.utf8End(position) - start);
      }
      case INTERNAL_ID ->
          ComparisonDefinitions.equalsInternalId(
              InternalIdValues.tableIdAt(values, local),
              InternalIdValues.offsetAt(keys.offsets(key), local),
              probe.tableIdAt(position),
              probe.offsetAt(position));
    };
  }

  /**
   * Whether key {@code key}'s values at probe rows {@code left} and {@code right} are equal under
   * native {@code Equals}; nulls follow the table's {@link KeyEquality}.
   */
  public boolean probeKeyEquals(
      int key, KeyShape probeShape, VectorView probe, int left, int right, NestedValues[] nested) {
    boolean leftNull = probe.mayHaveNulls() && !probe.isValid(left);
    boolean rightNull = probe.mayHaveNulls() && !probe.isValid(right);
    int outcome = nullOutcome(leftNull, rightNull);
    if (outcome >= 0) {
      return outcome == 1;
    }
    KeyType type = keyTypes[key];
    if (type == null) {
      return nested[key].equalAt(probeShape, probe, left, probeShape, probe, right);
    }
    return switch (type) {
      case BOOL ->
          ComparisonDefinitions.equalsBool(probe.getBoolean(left), probe.getBoolean(right));
      case INT8, UINT8 ->
          ComparisonDefinitions.equalsInt64(probe.getByte(left), probe.getByte(right));
      case INT16, UINT16 ->
          ComparisonDefinitions.equalsInt64(probe.getShort(left), probe.getShort(right));
      case INT32, UINT32 ->
          ComparisonDefinitions.equalsInt64(probe.getInt(left), probe.getInt(right));
      case INT64, UINT64 ->
          ComparisonDefinitions.equalsInt64(probe.getLong(left), probe.getLong(right));
      case INT128, UINT128 ->
          Int128Definitions.equalsInt128(
              probe.int128Low(left),
              probe.int128High(left),
              probe.int128Low(right),
              probe.int128High(right));
      case INTERVAL ->
          IntervalDefinitions.equalsInterval(
              probe.int128Low(left),
              probe.int128High(left),
              probe.int128Low(right),
              probe.int128High(right));
      case FLOAT -> floatEquals(probe.getFloat(left), probe.getFloat(right));
      case DOUBLE -> doubleEquals(probe.getDouble(left), probe.getDouble(right));
      case STRING -> {
        long leftStart = probe.utf8Start(left);
        long rightStart = probe.utf8Start(right);
        yield ComparisonDefinitions.equalsString(
            probe.data(),
            leftStart,
            (int) (probe.utf8End(left) - leftStart),
            probe.data(),
            rightStart,
            (int) (probe.utf8End(right) - rightStart));
      }
      case INTERNAL_ID ->
          ComparisonDefinitions.equalsInternalId(
              probe.tableIdAt(left),
              probe.offsetAt(left),
              probe.tableIdAt(right),
              probe.offsetAt(right));
    };
  }

  /** Whether two stored entries have equal keys under native {@code Equals}. */
  public boolean entryKeysEqual(long left, long right, NestedValues[] nested) {
    return keysEqual(
        keyTypes.length, keys(left), localRow(left), keys(right), localRow(right), nested);
  }

  /**
   * Whether the first {@code count} keys of {@code entry} equal the first {@code count} keys of
   * {@code otherEntry} of {@code other}, whose key types must start with this table's first {@code
   * count} key shapes; nulls follow this table's {@link KeyEquality}, and {@code nested} is this
   * table's {@link #newNestedKeys} of the calling thread.
   */
  public boolean prefixKeysEqual(
      long entry, HashTable other, long otherEntry, int count, NestedValues[] nested) {
    return keysEqual(
        count,
        keys(entry),
        localRow(entry),
        other.keys(otherEntry),
        other.localRow(otherEntry),
        nested);
  }

  private boolean keysEqual(
      int count, RowBuffer leftKeys, long l, RowBuffer rightKeys, long r, NestedValues[] nested) {
    for (int key = 0; key < count; key++) {
      boolean leftNull = leftKeys.isNull(l, key);
      boolean rightNull = rightKeys.isNull(r, key);
      int outcome = nullOutcome(leftNull, rightNull);
      if (outcome >= 0) {
        if (outcome == 0) {
          return false;
        }
        continue;
      }
      KeyType type = keyTypes[key];
      if (type == null) {
        KeyShape shape = keyShapes[key];
        if (!nested[key].equalAt(
            shape, leftKeys.nestedView(key), (int) l, shape, rightKeys.nestedView(key), (int) r)) {
          return false;
        }
        continue;
      }
      MemorySegment leftValues = leftKeys.values(key);
      MemorySegment rightValues = rightKeys.values(key);
      boolean equal =
          switch (type) {
            case BOOL ->
                ComparisonDefinitions.equalsBool(
                    leftKeys.booleanAt(l, key), rightKeys.booleanAt(r, key));
            case INT8, UINT8 ->
                ComparisonDefinitions.equalsInt64(
                    FixedWidthValues.byteAt(leftValues, l),
                    FixedWidthValues.byteAt(rightValues, r));
            case INT16, UINT16 ->
                ComparisonDefinitions.equalsInt64(
                    FixedWidthValues.shortAt(leftValues, l),
                    FixedWidthValues.shortAt(rightValues, r));
            case INT32, UINT32 ->
                ComparisonDefinitions.equalsInt64(
                    FixedWidthValues.intAt(leftValues, l), FixedWidthValues.intAt(rightValues, r));
            case INT64, UINT64 ->
                ComparisonDefinitions.equalsInt64(
                    FixedWidthValues.longValueAt(leftValues, l),
                    FixedWidthValues.longValueAt(rightValues, r));
            case INT128, UINT128 ->
                Int128Definitions.equalsInt128(
                    FixedWidthValues.int128LowAt(leftValues, l),
                    FixedWidthValues.int128HighAt(leftValues, l),
                    FixedWidthValues.int128LowAt(rightValues, r),
                    FixedWidthValues.int128HighAt(rightValues, r));
            case INTERVAL ->
                IntervalDefinitions.equalsInterval(
                    FixedWidthValues.int128LowAt(leftValues, l),
                    FixedWidthValues.int128HighAt(leftValues, l),
                    FixedWidthValues.int128LowAt(rightValues, r),
                    FixedWidthValues.int128HighAt(rightValues, r));
            case FLOAT ->
                floatEquals(
                    Float.intBitsToFloat((int) FixedWidthValues.intAt(leftValues, l)),
                    Float.intBitsToFloat((int) FixedWidthValues.intAt(rightValues, r)));
            case DOUBLE ->
                doubleEquals(
                    Double.longBitsToDouble(FixedWidthValues.longValueAt(leftValues, l)),
                    Double.longBitsToDouble(FixedWidthValues.longValueAt(rightValues, r)));
            case STRING -> {
              MemorySegment leftEnds = leftKeys.offsets(key);
              MemorySegment rightEnds = rightKeys.offsets(key);
              long leftStart = Utf8Values.start(leftEnds, l);
              long rightStart = Utf8Values.start(rightEnds, r);
              yield ComparisonDefinitions.equalsString(
                  leftKeys.bytes(key),
                  leftStart,
                  Utf8Values.length(leftEnds, l),
                  rightKeys.bytes(key),
                  rightStart,
                  Utf8Values.length(rightEnds, r));
            }
            case INTERNAL_ID ->
                ComparisonDefinitions.equalsInternalId(
                    InternalIdValues.tableIdAt(leftValues, l),
                    InternalIdValues.offsetAt(leftKeys.offsets(key), l),
                    InternalIdValues.tableIdAt(rightValues, r),
                    InternalIdValues.offsetAt(rightKeys.offsets(key), r));
          };
      if (!equal) {
        return false;
      }
    }
    return true;
  }

  /** {@code FLOAT} key equality under this table's {@link KeyEquality}. */
  private boolean floatEquals(float left, float right) {
    return groupingFloats
        ? ComparisonDefinitions.groupingEqualsFloat(left, right)
        : ComparisonDefinitions.equalsFloat(left, right);
  }

  /** {@code DOUBLE} key equality under this table's {@link KeyEquality}. */
  private boolean doubleEquals(double left, double right) {
    return groupingFloats
        ? ComparisonDefinitions.groupingEqualsDouble(left, right)
        : ComparisonDefinitions.equalsDouble(left, right);
  }

  /**
   * Rewrites every NaN among rows {@code [from, from + count)} of the {@link #canonicalNaNKeys}
   * columns of {@code keys} as the canonical NaN ({@code 0x7fc00000}, {@code 0x7ff8000000000000});
   * a null row's value bytes are rewritten alike and stay unread.
   */
  private void canonicalizeNaNKeys(RowBuffer keys, long from, int count) {
    for (int key : canonicalNaNKeys) {
      MemorySegment values = keys.values(key);
      long end = from + count;
      if (keyTypes[key] == KeyType.FLOAT) {
        for (long row = from; row < end; row++) {
          int bits = values.get(NativeLayouts.LE_INT, row << 2);
          if (Float.isNaN(Float.intBitsToFloat(bits))) {
            values.set(NativeLayouts.LE_INT, row << 2, Float.floatToIntBits(Float.NaN));
          }
        }
      } else {
        for (long row = from; row < end; row++) {
          long bits = values.get(NativeLayouts.LE_LONG, row << 3);
          if (Double.isNaN(Double.longBitsToDouble(bits))) {
            values.set(NativeLayouts.LE_LONG, row << 3, Double.doubleToLongBits(Double.NaN));
          }
        }
      }
    }
  }

  /** The key positions that are nested with an INTERVAL leaf, or scalar INTERVAL keys. */
  private static int[] intervalKeys(KeyShape[] shapes, boolean nested) {
    int[] found = new int[shapes.length];
    int count = 0;
    for (int k = 0; k < shapes.length; k++) {
      if (shapes[k].nested() == nested && holdsInterval(shapes[k])) {
        found[count++] = k;
      }
    }
    return Arrays.copyOf(found, count);
  }

  private static boolean holdsInterval(KeyShape shape) {
    if (!shape.nested()) {
      return shape.scalar() == KeyType.INTERVAL;
    }
    for (KeyShape child : shape.children()) {
      if (holdsInterval(child)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Rewrites the {@code INTERVAL} keys of rows {@code [from, from + count)} in their canonical
   * spelling, top-level and nested, so a group's key does not depend on which spelling arrived
   * first; a null row's bytes are rewritten alike and stay unread.
   */
  private void canonicalizeIntervalKeys(
      RowBuffer keys, long from, int count, NestedValues[] nested) {
    for (int key : canonicalIntervalKeys) {
      canonicalizeIntervalColumn(keys.values(key), from, count);
    }
    for (int key : canonicalNestedIntervalKeys) {
      nested[key].canonicalizeIntervalLeaves(keys.nestedStore(key), Math.toIntExact(from), count);
    }
  }

  private static void canonicalizeIntervalColumn(MemorySegment values, long from, int count) {
    long end = from + count;
    for (long row = from; row < end; row++) {
      long at = row << 4;
      long word0 = values.get(NativeLayouts.LE_LONG, at);
      long micros = values.get(NativeLayouts.LE_LONG, at + 8);
      values.set(NativeLayouts.LE_LONG, at, IntervalMath.canonicalWord0(word0, micros));
      values.set(NativeLayouts.LE_LONG, at + 8, IntervalMath.canonicalMicros(word0, micros));
    }
  }

  private static boolean stringEquals(
      RowBuffer keys, int key, long local, MemorySegment other, long otherStart, long otherLength) {
    MemorySegment ends = keys.offsets(key);
    long start = Utf8Values.start(ends, local);
    long length = Utf8Values.end(ends, local) - start;
    if (length > Integer.MAX_VALUE || otherLength < 0 || otherLength > Integer.MAX_VALUE) {
      throw new IllegalStateException("string key of " + otherLength + " bytes out of range");
    }
    return ComparisonDefinitions.equalsString(
        keys.bytes(key), start, (int) length, other, otherStart, (int) otherLength);
  }

  /**
   * The shared null outcome of every key equality path: {@code 1} when both keys are null and nulls
   * are equal, {@code 0} when exactly one is null or nulls are not equal, and {@code -1} when both
   * are valid and their values decide.
   */
  private int nullOutcome(boolean leftNull, boolean rightNull) {
    if (!leftNull && !rightNull) {
      return -1;
    }
    return leftNull && rightNull && equality.nullsEqual() ? 1 : 0;
  }

  /**
   * Releases partition {@code p}'s chunks, list stores, and directory, once; its bytes return to
   * the governor now, and a later lookup that lands in it fails. The other partitions stay
   * readable. Only spilling releases early.
   */
  public void releasePartition(int p) {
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
    RuntimeException failure = null;
    if (joinPasses != null) {
      failure = joinPasses.close(failure);
    }
    if (joinSpill != null) {
      // Runs are dropped first, waiting for a spill in progress, before their chunks close.
      failure = joinSpill.dropAll(context.profile(), failure);
    }
    failure = Cleanup.close(directLease, failure);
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
  public static long chunkRegionBytes(int capacity, int groups, int stateBytes, boolean chained) {
    return (long) capacity * ((chained ? 16L : 8L) + 12L * groups + stateBytes);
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
    public final long rows;
    final Chunk[] chunks;
    final long[] chunkRows;
    public final MemorySegment[] hashes;
    final MemorySegment[] nexts;
    public final RowBuffer[] keys;
    public final RowBuffer[] payloads;
    final RowBuffer[][] lists;
    MemoryOwner directoryOwner;
    BufferLease directoryLease;
    MemorySegment directory;
    long slotMask;
    boolean released;

    /**
     * @param fill whether to read the chunks' buffers now; a table that spills reads them only in
     *     {@link #refresh}, after its reader pinned the partition's runs
     */
    Partition(List<Chunk> merged, long rows, boolean fill) {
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
        chunkRows[c] = chunks[c].rows;
        lists[c] = chunks[c].lists;
      }
      if (fill) {
        refresh();
      }
    }

    /** Reads every chunk's current buffers; each chunk must be resident. */
    void refresh() {
      for (int c = 0; c < chunkCount; c++) {
        Chunk chunk = chunks[c];
        if (!chunk.resident) {
          throw new IllegalStateException(
              "hash table " + operatorId + " chunk " + c + " is spilled and not read back");
        }
        hashes[c] = chunk.hashes;
        nexts[c] = chunk.nexts;
        keys[c] = chunk.keys;
        payloads[c] = chunk.payloads;
        // Merged chunks never change again; readers on any thread share these views.
        chunk.keys.prepareNestedViews();
        chunk.payloads.prepareNestedViews();
      }
    }

    void allocateDirectory(long bytes) {
      ScratchBuffers.Allocation scratch =
          ScratchBuffers.allocate(bytes, context.governor(), tableScope());
      directoryLease = scratch.lease();
      directoryOwner = scratch.owner();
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
   * One chunk: its entry region of little-endian arrays (hash, next in a chained table, list
   * starts, list counts, state), its key columns, and its flat payload columns. The region and the
   * fixed-size buffers of the key and payload columns are one allocation under {@code owner}; only
   * string bytes have owners of their own. The list stores belong to the worker partition, and the
   * string store to the chunks appended between two seals of the worker partition.
   *
   * <p>Spilling: a sealed chunk's buffers are written and released by the thread that spills its
   * run ({@link #release}), and restored from a read-back batch into new owners of the same
   * capacity ({@link #restore}) by the thread that pinned the run; the run's state transitions
   * order those writes before any reader. A chunk restored this way owns its key and payload
   * buffers itself, and its region holds only the entry region.
   */
  public static final class Chunk {
    public final int capacity;
    public PartitionStrings strings;
    MemoryOwner owner;
    BufferLease lease;
    public MemorySegment region;
    public MemorySegment hashes;
    // The chain links; null in a table without them.
    MemorySegment nexts;
    final long listStartBase;
    final long listCountBase;
    public final long stateBase;
    public RowBuffer keys;
    public RowBuffer payloads;
    public final RowBuffer[] lists;
    public int rows;
    // No entry is appended after a seal; a spilled chunk holds no buffers.
    boolean sealed;
    public boolean resident = true;

    Chunk(
        int capacity,
        boolean chained,
        int groups,
        MemoryOwner owner,
        BufferLease lease,
        RowBuffer keys,
        RowBuffer payloads,
        RowBuffer[] lists,
        PartitionStrings strings) {
      this.capacity = capacity;
      this.strings = strings;
      long longs = (long) capacity << 3;
      this.listStartBase = chained ? 2 * longs : longs;
      this.listCountBase = listStartBase + groups * longs;
      this.stateBase = listCountBase + ((long) groups * capacity << 2);
      this.lists = lists;
      install(owner, lease, keys, payloads, chained);
    }

    private void install(
        MemoryOwner owner, BufferLease lease, RowBuffer keys, RowBuffer payloads, boolean chained) {
      this.owner = owner;
      this.lease = lease;
      this.region = lease.segment();
      long longs = (long) capacity << 3;
      this.hashes = region.asSlice(0, longs);
      this.nexts = chained ? region.asSlice(longs, longs) : null;
      this.keys = keys;
      this.payloads = payloads;
      this.resident = true;
    }

    /**
     * The native bytes the chunk holds: its allocation and its key and payload buffers; zero once
     * released. A diagnostic reader on another thread may see a release in progress as zero.
     */
    public long bytes() {
      MemoryOwner region = owner;
      RowBuffer keyColumns = keys;
      RowBuffer payloadColumns = payloads;
      if (!resident || region == null || keyColumns == null || payloadColumns == null) {
        return 0;
      }
      return region.size() + keyColumns.allocatedBytes() + payloadColumns.allocatedBytes();
    }

    /** Releases the chunk's buffers, keeping its shape and rows; idempotent. */
    RuntimeException release(RuntimeException failure) {
      if (!resident) {
        return failure;
      }
      resident = false;
      failure = Cleanup.close(keys, failure);
      failure = Cleanup.close(payloads, failure);
      failure = Cleanup.close(lease, failure);
      failure = Cleanup.close(owner, failure);
      keys = null;
      payloads = null;
      lease = null;
      owner = null;
      region = null;
      hashes = null;
      nexts = null;
      return failure;
    }

    /**
     * Installs restored buffers into a released chunk; a chained chunk's links are zero until its
     * partition is loaded.
     */
    void restore(
        MemoryOwner owner,
        BufferLease lease,
        RowBuffer keys,
        RowBuffer payloads,
        PartitionStrings strings,
        boolean chained) {
      if (resident) {
        throw new IllegalStateException("a resident chunk cannot be restored");
      }
      this.strings = strings;
      install(owner, lease, keys, payloads, chained);
    }

    RuntimeException close(RuntimeException failure) {
      return release(failure);
    }
  }

  /**
   * One worker's entries of one partition: its chunks, its list stores, and the key facts finalize
   * uses to choose the direct variant.
   */
  private static final class WorkerPartition {
    final List<Chunk> chunks = new ArrayList<>();
    // The scope of the chunks and stores appended since the last seal: a spill unit of its own
    // when the table's scopes are spillable, else the worker scope; and every unit scope this
    // partition opened, closed with it.
    MemoryScope scope;
    final List<MemoryScope> unitScopes = new ArrayList<>(1);
    // The list stores of the chunks appended since the last seal; the chunks of a
    // sealed run keep the array they were created with.
    RowBuffer[] lists;
    // The store of the chunks appended since the last seal; one store without seals.
    public PartitionStrings strings;
    public long rows;
    // The chunks before this index belong to sealed runs; the bytes of the open chunks
    // before the last one, which no longer grow; and the bytes a next chunk would take.
    int sealedChunks;
    long fullOpenBytes;
    long nextChunkBytes;
    // Per chunk, the call of WorkerPartitions.locateAll that last gave it a slot, and that slot.
    long[] slotCalls = HeapScratch.emptyLongs();
    int[] slots = HeapScratch.emptyInts();

    long minOffset = Long.MAX_VALUE;
    long maxOffset = Long.MIN_VALUE;
    long tableId = -1;
    boolean mixedTables;
    boolean closed;

    WorkerPartition(RowBuffer[] lists, PartitionStrings strings, MemoryScope scope) {
      this.lists = lists;
      this.strings = strings;
      this.scope = scope;
    }

    /** The bytes of the resident chunks, the list stores, and the string stores. */
    long allocatedBytes() {
      if (closed) {
        return 0;
      }
      long total = 0;
      PartitionStrings counted = null;
      RowBuffer[] countedLists = null;
      for (Chunk chunk : chunks) {
        if (chunk.resident) {
          total += chunk.bytes();
          if (chunk.strings != null && chunk.strings != counted && chunk.strings != strings) {
            total += chunk.strings.allocatedBytes();
            counted = chunk.strings;
          }
          if (chunk.lists != lists && chunk.lists != countedLists) {
            total += listBytes(chunk.lists);
            countedLists = chunk.lists;
          }
        }
      }
      total += listBytes(lists);
      return strings == null ? total : total + strings.allocatedBytes();
    }

    /** The bytes of {@code stores}; a released store counts zero. */
    static long listBytes(RowBuffer[] stores) {
      long total = 0;
      for (RowBuffer list : stores) {
        if (list != null) {
          total += list.allocatedBytes();
        }
      }
      return total;
    }

    /** The bytes of the chunks appended since the last seal and of their string and list stores. */
    public long openBytes() {
      long stores = closed ? 0 : listBytes(lists);
      if (strings != null) {
        stores += strings.allocatedBytes();
      }
      if (closed || sealedChunks == chunks.size()) {
        return stores;
      }
      return fullOpenBytes + chunks.getLast().bytes() + stores;
    }

    /** The replaced string bytes of every string store the resident chunks reference. */
    long stringGarbage() {
      long total = strings == null ? 0 : strings.garbageBytes();
      PartitionStrings counted = strings;
      for (Chunk chunk : chunks) {
        if (chunk.resident && chunk.strings != null && chunk.strings != counted) {
          total += chunk.strings.garbageBytes();
          counted = chunk.strings;
        }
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
        // A sealed run's stores, when the run was not dropped first; closing is idempotent.
        failure = Cleanup.close(chunk.strings, failure);
        if (chunk.lists != lists) {
          for (RowBuffer list : chunk.lists) {
            failure = Cleanup.close(list, failure);
          }
        }
      }
      for (RowBuffer list : lists) {
        failure = Cleanup.close(list, failure);
      }
      failure = Cleanup.close(strings, failure);
      // The units return their bytes once their scopes closed; a spilled run closed its own.
      for (MemoryScope unit : unitScopes) {
        failure = Cleanup.close(unit, failure);
      }
      return failure;
    }
  }

  /**
   * One worker's partitions, written by that worker only and read by the coordinator after the
   * worker joined. Heap scratch arrays grow once per call to the call's tuple count, at most the
   * batch capacity, and are reused across batches.
   */
  public static final class WorkerPartitions implements AutoCloseable {

    private final HashTable table;
    private final MemoryGovernor governor;
    private final MemoryScope scope;
    private final WorkerPartition[] partitions;
    private final int batchCapacity;
    private int[] kept = HeapScratch.emptyInts();
    // The bytes of a partition's first chunk; computed once when the table spills.
    private final long firstChunkBytes;
    private long[] storedRows = HeapScratch.emptyLongs();
    private long[] listRows = HeapScratch.emptyLongs();
    private int[] ordered = HeapScratch.emptyInts();
    private final int[] partitionStarts;
    private final int[] partitionFill;
    private final int[][] keyPositions;
    private final int[][] payloadPositions;
    private final int[] keyIdentity;
    private final int[] payloadIdentity;
    private final long[] listStarts;
    private final int[][] listChunkOf;
    private final int[][] listPositionHolder = new int[1][];
    private final NestedValues[] nestedKeys;
    private boolean closed;

    // The insert-or-find directory, open only for findOrAppend: `slots` words of `tag | (index +
    // 1)`, then the handle array the index points into. A handle is a worker handle, `partition <<
    // 48 | reference` into this worker's partition chunks, or, while its tuple waits to be
    // appended, the complement of the tuple's index in the current call.
    private MemoryOwner directoryOwner;
    private BufferLease directoryLease;
    private MemorySegment directory;
    private MemorySegment handles;
    private long slotMask;
    private int slots;
    private int maxSlots;
    private int resetLimit;
    private int inserted;
    private long resets;
    private long appended;
    private long peakDirectoryBytes;
    private int[] pendingTuples = HeapScratch.emptyInts();
    private int[] pendingIndexes = HeapScratch.emptyInts();
    private long[] pendingHandles = HeapScratch.emptyLongs();

    // Key words: when every key is integer-like and the keys fit KEY_WORDS words,
    // the directory also keeps each entry's keys as `keyWords` words per handle index, written when
    // the entry is inserted. A call whose key views hold no null compares those words with the
    // tuple's words instead of reading the stored entry; a directory word with NULL_KEY_MARK set
    // belongs to an entry with a null key and never matches such a call.
    private final int keyWords;
    private MemorySegment storedWords;
    private long[] probeWords = HeapScratch.emptyLongs();
    private long locateCalls;

    // The grant check's byte terms per partition, as last measured, and their totals (see
    // refreshTerms): open bytes, the next chunk's bytes when a batch may open it, and the larger
    // of the next string buffer and the list stores' bytes. A partition an append or an aggregate
    // update touched is listed in staleList and measured again at the next read.
    private final long[] openTerm;
    private final long[] chunkTerm;
    private final long[] storeTerm;
    private final boolean[] stale;
    private final int[] staleList;
    private int staleCount;
    private boolean allStale = true;
    private int termBatch = -1;
    private long openTotal;
    private long chunkTotal;
    private long storeMax;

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
      this.partitionStarts = new int[table.partitionCount + 1];
      this.partitionFill = new int[table.partitionCount];
      int keyCount = table.keyTypes.length;
      int payloadCount = table.payloadLayouts.size();
      this.keyPositions = new int[keyCount][];
      Arrays.fill(keyPositions, HeapScratch.emptyInts());
      this.payloadPositions = new int[payloadCount][];
      Arrays.fill(payloadPositions, HeapScratch.emptyInts());
      this.keyIdentity = identity(keyCount);
      this.payloadIdentity = identity(payloadCount);
      this.nestedKeys = table.newNestedKeys(governor);
      int groups = table.listLayouts.size();
      this.listStarts = new long[groups];
      this.listChunkOf = new int[groups][];
      for (int g = 0; g < groups; g++) {
        listChunkOf[g] = new int[table.listLayouts.get(g).size()];
      }
      this.keyWords = keyWordsOf(table.keyTypes);
      this.openTerm = new long[table.partitionCount];
      this.chunkTerm = new long[table.partitionCount];
      this.storeTerm = new long[table.partitionCount];
      this.stale = new boolean[table.partitionCount];
      this.staleList = new int[table.partitionCount];
      this.firstChunkBytes =
          table.spillEnabled ? table.chunkGroupBytes(table.nextChunkCapacity(0)) : 0;
    }

    /** The key words of keys of {@code types}, or 0 when they do not qualify (see the fields). */
    private static int keyWordsOf(KeyType[] types) {
      int words = 0;
      for (KeyType type : types) {
        if (type == null) {
          return 0;
        }
        words += wordsOf(type);
      }
      return words <= KEY_WORDS ? words : 0;
    }

    /** The key words of one key of {@code type}; more than {@link #KEY_WORDS} when it has none. */
    private static int wordsOf(KeyType type) {
      return switch (type) {
        case BOOL, INT8, INT16, INT32, INT64, UINT8, UINT16, UINT32, UINT64 -> 1;
        case INT128, UINT128, INTERNAL_ID -> 2;
        // Floating keys compare by value (0.0 equals -0.0), and intervals by their normalized key
        // (1 month equals 30 days), not by bits.
        case FLOAT, DOUBLE, STRING, INTERVAL -> KEY_WORDS + 1;
      };
    }

    /** Grows the per-call heap scratch to {@code count} tuples, once per call. */
    private void ensureBatchScratch(int count) {
      kept = HeapScratch.ensure(kept, count, batchCapacity);
      ordered = HeapScratch.ensure(ordered, count, batchCapacity);
      for (int k = 0; k < keyPositions.length; k++) {
        keyPositions[k] = HeapScratch.ensure(keyPositions[k], count, batchCapacity);
      }
      for (int c = 0; c < payloadPositions.length; c++) {
        payloadPositions[c] = HeapScratch.ensure(payloadPositions[c], count, batchCapacity);
      }
    }

    private static int[] identity(int count) {
      int[] out = new int[count];
      for (int i = 0; i < count; i++) {
        out[i] = i;
      }
      return out;
    }

    /**
     * Seals the entries appended since the last seal: resets the directory, so no handle refers to
     * an older entry, and turns the chunks since the last seal of the partitions with the most open
     * bytes into one run of {@code home} each, with the string store they reference, until at most
     * {@code keepOpenBytes} stay open; a sealed partition's later entries go to new chunks and a
     * new store. The partitions left open keep appending to their chunks; their older entries are
     * no longer found, so a key may get another entry there, as after any directory reset. Called
     * by the owning worker at a batch boundary.
     */
    public List<HashTableRun> seal(HashTableRun.Home home, long keepOpenBytes) {
      if (directory != null) {
        resetDirectory();
      }
      List<HashTableRun> runs = new ArrayList<>();
      long open = openBytes();
      while (open > keepOpenBytes) {
        int largest = -1;
        long largestBytes = 0;
        for (int p = 0; p < partitions.length; p++) {
          WorkerPartition part = partitions[p];
          if (part == null || part.closed || part.sealedChunks == part.chunks.size()) {
            continue;
          }
          long bytes = part.openBytes();
          if (largest < 0 || bytes > largestBytes) {
            largest = p;
            largestBytes = bytes;
          }
        }
        if (largest < 0) {
          break;
        }
        runs.add(sealPartition(largest, home));
        open -= largestBytes;
      }
      markAllStale();
      return runs;
    }

    private HashTableRun sealPartition(int p, HashTableRun.Home home) {
      WorkerPartition part = partitions[p];
      MemoryScope next = openUnitScope(part, p);
      PartitionStrings store = part.strings;
      RowBuffer[] lists = part.lists;
      PartitionStrings nextStrings;
      RowBuffer[] nextLists;
      try {
        nextStrings = store == null ? null : new PartitionStrings(governor, next);
        nextLists = lists.length > 0 ? newLists(next) : lists;
      } catch (RuntimeException | Error failure) {
        if (next != scope) {
          RuntimeException cleanup = Cleanup.close(next, null);
          if (cleanup != null) {
            failure.addSuppressed(cleanup);
          }
        }
        throw failure;
      }
      Chunk[] sealed =
          part.chunks.subList(part.sealedChunks, part.chunks.size()).toArray(Chunk[]::new);
      for (Chunk chunk : sealed) {
        chunk.sealed = true;
      }
      MemoryScope sealedScope = part.scope;
      part.scope = next;
      part.strings = nextStrings;
      part.lists = nextLists;
      part.sealedChunks = part.chunks.size();
      part.fullOpenBytes = 0;
      part.nextChunkBytes = firstChunkBytes;
      return new HashTableRun(
          table, p, sealed, store, lists, home, sealedScope == scope ? null : sealedScope);
    }

    /**
     * The scope of partition {@code p}'s open state from now on: with spillable scopes a spill unit
     * of its own ({@link MemoryScope#markSpillUnit()}), since a sealed run of the partition spills
     * or is released as a whole; else the worker scope. {@code part} is {@code null} while the
     * partition is created; the caller then records the scope.
     */
    private MemoryScope openUnitScope(WorkerPartition part, int p) {
      if (!table.spillableScopes) {
        return scope;
      }
      MemoryScope unit = scope.createChild(scope.name() + "-p" + p, ScopeRole.SINK);
      unit.markSpillUnit();
      if (part != null) {
        part.unitScopes.add(unit);
      }
      return unit;
    }

    /** The bytes of every partition and of the directory. */
    public long bytes() {
      long total = directoryBytes();
      for (WorkerPartition part : partitions) {
        if (part != null) {
          total += part.allocatedBytes();
        }
      }
      return total;
    }

    /**
     * The bytes of the chunks appended since the last seal and of their string and list stores;
     * read by the owning worker at its grant checks. Only the partitions an append or an aggregate
     * update touched since the last read are measured again (see {@link #refreshTerms}).
     */
    public long openBytes() {
      refreshTerms(termBatch < 0 ? batchCapacity : termBatch, false);
      return openTotal;
    }

    /**
     * An upper bound of the chunk bytes one batch of at most {@code batch} entries may open: per
     * partition, the next chunk's bytes when its last chunk has fewer free rows than the batch. One
     * string store's next buffer or one partition's list stores doubling is added: a batch's
     * strings rarely fill several stores at once, and a denial beyond the bound spills sealed runs.
     * Nested buffer growth is not included.
     */
    public long growthBytes(int batch) {
      refreshTerms(batch, false);
      // A full directory below its maximum doubles within one batch.
      long directoryGrowth = directory != null && slots < maxSlots ? 2 * directoryOwner.size() : 0;
      return directoryGrowth + chunkTotal + storeMax;
    }

    /**
     * The owner's grant check at a batch boundary, where every append and aggregate update of the
     * batch before it has finished: measures the partitions they touched and clears their marks. A
     * read between two boundaries, such as one a reservation denial makes in the middle of a batch,
     * measures them too but keeps the marks, so the rest of the batch is measured again.
     */
    public void settleTerms(int batch) {
      refreshTerms(batch, true);
    }

    /** Marks partition {@code p}'s byte terms for measuring at the next grant check. */
    public void markStale(int p) {
      if (!stale[p]) {
        stale[p] = true;
        staleList[staleCount++] = p;
      }
    }

    /** Marks every partition's byte terms for measuring at the next grant check. */
    private void markAllStale() {
      allStale = true;
    }

    /**
     * Brings the cached per-partition terms of {@link #openBytes} and {@link #growthBytes} up to
     * date for batches of {@code batch} entries: every partition after a seal, a close or a change
     * of {@code batch}, otherwise only the partitions marked since the last settling check; with
     * {@code settle}, the marks are cleared. The totals then equal a walk over every partition.
     */
    private void refreshTerms(int batch, boolean settle) {
      if (batch != termBatch) {
        termBatch = batch;
        allStale = true;
      }
      boolean maxDropped = false;
      if (allStale) {
        allStale = false;
        openTotal = 0;
        chunkTotal = 0;
        storeMax = 0;
        for (int p = 0; p < partitions.length; p++) {
          openTerm[p] = 0;
          chunkTerm[p] = 0;
          storeTerm[p] = 0;
          refreshTerm(p, batch);
        }
      } else {
        for (int i = 0; i < staleCount; i++) {
          maxDropped |= refreshTerm(staleList[i], batch);
        }
      }
      if (settle) {
        for (int i = 0; i < staleCount; i++) {
          stale[staleList[i]] = false;
        }
        staleCount = 0;
        allStale = false;
      }
      if (maxDropped) {
        storeMax = 0;
        for (long term : storeTerm) {
          storeMax = Math.max(storeMax, term);
        }
      }
      assert termsMatchWalk(batch) : "cached grant-check terms differ from a walk";
    }

    private boolean termsMatchWalk(int batch) {
      long directoryGrowth = directory != null && slots < maxSlots ? 2 * directoryOwner.size() : 0;
      return openBytesByWalk() == openTotal
          && growthBytesByWalk(batch) == directoryGrowth + chunkTotal + storeMax;
    }

    /**
     * Measures partition {@code p}'s terms into the caches and totals; returns whether its store
     * term fell from the current maximum, so the maximum must be found again.
     */
    private boolean refreshTerm(int p, int batch) {
      WorkerPartition part = partitions[p];
      long open = 0;
      long chunk = firstChunkBytes;
      long store = 0;
      if (part != null) {
        open = part.openBytes();
        List<Chunk> chunks = part.chunks;
        chunk =
            chunks.size() == part.sealedChunks
                    || chunks.getLast().capacity - chunks.getLast().rows < batch
                ? part.nextChunkBytes
                : 0;
        if (part.strings != null) {
          store = part.strings.nextBufferBytes();
        }
        if (part.lists.length > 0) {
          store = Math.max(store, WorkerPartition.listBytes(part.lists));
        }
      }
      openTotal += open - openTerm[p];
      chunkTotal += chunk - chunkTerm[p];
      openTerm[p] = open;
      chunkTerm[p] = chunk;
      boolean dropped = store < storeTerm[p] && storeTerm[p] == storeMax;
      storeTerm[p] = store;
      storeMax = Math.max(storeMax, store);
      return dropped;
    }

    /** {@link #openBytes} recomputed by walking every partition; a check of the cached terms. */
    public long openBytesByWalk() {
      long open = 0;
      for (WorkerPartition part : partitions) {
        if (part != null) {
          open += part.openBytes();
        }
      }
      return open;
    }

    /** {@link #growthBytes} recomputed by walking every partition; a check of the cached terms. */
    public long growthBytesByWalk(int batch) {
      long total = directory != null && slots < maxSlots ? 2 * directoryOwner.size() : 0;
      long strings = 0;
      for (WorkerPartition part : partitions) {
        if (part == null) {
          total += firstChunkBytes;
          continue;
        }
        if (part.strings != null) {
          strings = Math.max(strings, part.strings.nextBufferBytes());
        }
        if (part.lists.length > 0) {
          strings = Math.max(strings, WorkerPartition.listBytes(part.lists));
        }
        List<Chunk> chunks = part.chunks;
        if (chunks.size() == part.sealedChunks
            || chunks.getLast().capacity - chunks.getLast().rows < batch) {
          total += part.nextChunkBytes;
        }
      }
      return total + strings;
    }

    /**
     * Appends copies of the stored entries {@code rows[0..count)} of one chunk of another table of
     * this table's schema: their keys, payloads and hashes, with zeroed state, each to the
     * partition of its hash. The worker handle of the copy of {@code rows[t]} lands at {@code
     * handlesOut[t]}. A merge pass copies the state with the aggregate's combine.
     */
    public void appendStored(
        RowBuffer keys,
        RowBuffer payloads,
        MemorySegment hashes,
        long[] rows,
        int count,
        long[] handlesOut) {
      int done = 0;
      while (done < count) {
        long hash = hashes.getAtIndex(NativeLayouts.LE_LONG, rows[done]);
        int p = table.partitionOf(hash);
        WorkerPartition partition = partition(p);
        Chunk chunk = writableChunk(partition);
        int base = chunk.rows;
        // One run of consecutive rows of one partition, at most the chunk's free rows.
        int segment = 1;
        int room = chunk.capacity - base;
        while (done + segment < count
            && segment < room
            && table.partitionOf(hashes.getAtIndex(NativeLayouts.LE_LONG, rows[done + segment]))
                == p) {
          segment++;
        }
        long chunkIndex = partition.chunks.size() - 1L;
        if (chunkIndex > (REFERENCE_MASK >>> table.chunkShift)) {
          throw referenceSpaceExhausted(p, chunkIndex);
        }
        storedRows = HeapScratch.ensure(storedRows, segment, count);
        System.arraycopy(rows, done, storedRows, 0, segment);
        chunk.keys.appendRows(keys, storedRows, segment);
        chunk.payloads.appendRows(payloads, storedRows, segment);
        long first = ((long) p << REFERENCE_BITS) | (chunkIndex << table.chunkShift) | base;
        for (int t = 0; t < segment; t++) {
          chunk.hashes.setAtIndex(
              NativeLayouts.LE_LONG,
              base + t,
              hashes.getAtIndex(NativeLayouts.LE_LONG, storedRows[t]));
          handlesOut[done + t] = first + t;
        }
        chunk.rows += segment;
        partition.rows += segment;
        done += segment;
      }
      appended += count;
    }

    /**
     * Appends copies of the entries {@code rows[0..count)} of {@code source}, a resident chunk of a
     * chained table of this table's schema, to partition 0: their keys, payloads, hashes and list
     * rows. Consecutive entries with one list start share one copy of their list rows. Only a
     * one-partition join pass table calls it.
     */
    public void appendFromChunk(Chunk source, long[] rows, int count) {
      WorkerPartition partition = partition(0);
      int groups = listStarts.length;
      long[] lastSource = new long[groups];
      Arrays.fill(lastSource, -1);
      long[] lastCopy = new long[groups];
      int done = 0;
      while (done < count) {
        Chunk chunk = writableChunk(partition);
        int base = chunk.rows;
        int segment = Math.min(count - done, chunk.capacity - base);
        long chunkIndex = partition.chunks.size() - 1L;
        if (chunkIndex > (REFERENCE_MASK >>> table.chunkShift)) {
          throw referenceSpaceExhausted(0, chunkIndex);
        }
        storedRows = HeapScratch.ensure(storedRows, segment, count);
        System.arraycopy(rows, done, storedRows, 0, segment);
        chunk.keys.appendRows(source.keys, storedRows, segment);
        chunk.payloads.appendRows(source.payloads, storedRows, segment);
        for (int t = 0; t < segment; t++) {
          chunk.hashes.setAtIndex(
              NativeLayouts.LE_LONG,
              base + t,
              source.hashes.getAtIndex(NativeLayouts.LE_LONG, storedRows[t]));
        }
        for (int g = 0; g < groups; g++) {
          copyListHeads(source, chunk, partition.lists[g], g, base, segment, lastSource, lastCopy);
        }
        if (table.weighted) {
          for (int t = 0; t < segment; t++) {
            chunk.region.set(
                NativeLayouts.LE_LONG,
                chunk.stateBase + ((long) (base + t) << 3),
                source.region.get(
                    NativeLayouts.LE_LONG, source.stateBase + ((long) storedRows[t] << 3)));
          }
        }
        chunk.rows += segment;
        partition.rows += segment;
        done += segment;
      }
      appended += count;
    }

    /** Copies group {@code g}'s list rows and heads of the segment's entries; see the caller. */
    private void copyListHeads(
        Chunk source,
        Chunk chunk,
        RowBuffer target,
        int g,
        int base,
        int segment,
        long[] lastSource,
        long[] lastCopy) {
      MemorySegment from = source.region;
      MemorySegment to = chunk.region;
      for (int t = 0; t < segment; t++) {
        long at = (long) g * source.capacity + storedRows[t];
        long start = from.get(NativeLayouts.LE_LONG, source.listStartBase + (at << 3));
        int listCount = from.get(NativeLayouts.LE_INT, source.listCountBase + (at << 2));
        if (start != lastSource[g]) {
          lastSource[g] = start;
          lastCopy[g] = target.rows();
          listRows = HeapScratch.ensure(listRows, listCount, Integer.MAX_VALUE);
          for (int i = 0; i < listCount; i++) {
            listRows[i] = start + i;
          }
          target.appendRows(source.lists[g], listRows, listCount);
        }
        long out = (long) g * chunk.capacity + base + t;
        to.set(NativeLayouts.LE_LONG, chunk.listStartBase + (out << 3), lastCopy[g]);
        to.set(NativeLayouts.LE_INT, chunk.listCountBase + (out << 2), listCount);
      }
    }

    /** The entries this worker appended to partition {@code p}. */
    public long rows(int p) {
      return partitions[p] == null ? 0 : partitions[p].rows;
    }

    /** The native bytes partition {@code p} of this worker holds; zero when it is empty. */
    public long bytes(int p) {
      return partitions[p] == null ? 0 : partitions[p].allocatedBytes();
    }

    /** The chunks of partition {@code p}, in append order. */
    public int chunkCount(int p) {
      return partitions[p] == null ? 0 : partitions[p].chunks.size();
    }

    /** The flat payload columns of chunk {@code c} of partition {@code p}. */
    public RowBuffer payloads(int p, int c) {
      return partitions[p].chunks.get(c).payloads;
    }

    /** The rows of chunk {@code c} of partition {@code p}. */
    public int chunkRows(int p, int c) {
      return partitions[p].chunks.get(c).rows;
    }

    /**
     * The state array of chunk {@code c} of partition {@code p}: {@code stateBytes} per row. A
     * worker writes the state of the entries it appended here before the table merges them.
     */
    public MemorySegment stateSlice(int p, int c) {
      Chunk chunk = partitions[p].chunks.get(c);
      return chunk.region.asSlice(chunk.stateBase, (long) chunk.capacity * table.stateBytes);
    }

    /** The rows of list group {@code group} stored in partition {@code p}. */
    public long listRows(int p, int group) {
      return partitions[p] == null ? 0 : partitions[p].lists[group].rows();
    }

    /**
     * Leases the insert-or-find directory from the worker's scope. It opens at {@link
     * #INITIAL_DIRECTORY_SLOTS} slots, or at {@code maxSlots} when that is smaller, and grows by
     * doubling up to {@code maxSlots}, a power of two, until {@link #closeDirectory}.
     */
    public void openDirectory(int maxSlots) {
      openDirectory(Math.min(INITIAL_DIRECTORY_SLOTS, maxSlots), maxSlots);
    }

    /** Opens the directory at {@code initialSlots}, a power of two at most {@code maxSlots}. */
    public void openDirectory(int initialSlots, int maxSlots) {
      if (directory != null) {
        throw new IllegalStateException("the directory is already open");
      }
      if (Integer.bitCount(maxSlots) != 1 || maxSlots < 2) {
        throw new IllegalArgumentException("directory slots must be a power of two: " + maxSlots);
      }
      if (Integer.bitCount(initialSlots) != 1 || initialSlots < 2 || initialSlots > maxSlots) {
        throw new IllegalArgumentException(
            "initial directory slots must be a power of two in [2, "
                + maxSlots
                + "]: "
                + initialSlots);
      }
      this.maxSlots = maxSlots;
      leaseDirectory(initialSlots, false);
    }

    /**
     * Leases an empty directory of {@code slots} slots and makes it current; {@code grown} marks
     * the replacement of a directory that grew.
     */
    private void leaseDirectory(int slots, boolean grown) {
      int handleCount = slots / 2;
      long bytes = ((long) slots + (long) handleCount * (1 + keyWords)) * Long.BYTES;
      ScratchBuffers.Allocation scratch =
          grown
              ? ScratchBuffers.allocateGrown(bytes, governor, scope)
              : ScratchBuffers.allocate(bytes, governor, scope);
      directoryLease = scratch.lease();
      directoryOwner = scratch.owner();
      MemorySegment region = directoryLease.segment();
      directory = region.asSlice(0, (long) slots * Long.BYTES);
      handles = region.asSlice((long) slots * Long.BYTES, (long) handleCount * Long.BYTES);
      storedWords =
          region.asSlice(
              ((long) slots + handleCount) * Long.BYTES,
              (long) handleCount * keyWords * Long.BYTES);
      this.slots = slots;
      slotMask = slots - 1;
      resetLimit = handleCount;
      peakDirectoryBytes = Math.max(peakDirectoryBytes, directoryOwner.size());
    }

    /**
     * Replaces the half-full directory with one of twice the slots and reinserts every entry since
     * the last reset from the hash stored with it. Callers ensure no tuple is pending, so every
     * handle is a stored worker handle. Partitions keep their runs; this is not a reset.
     */
    private void growDirectory() {
      MemoryOwner oldOwner = directoryOwner;
      BufferLease oldLease = directoryLease;
      MemorySegment oldHandles = handles;
      MemorySegment oldWords = storedWords;
      leaseDirectory(slots * 2, true);
      MemorySegment.copy(oldHandles, 0, handles, 0, (long) inserted * Long.BYTES);
      MemorySegment.copy(oldWords, 0, storedWords, 0, (long) inserted * keyWords * Long.BYTES);
      for (int index = 0; index < inserted; index++) {
        long handle = handles.getAtIndex(NativeLayouts.LE_LONG, index);
        Chunk chunk = chunkOf(handle);
        long local = handle & table.chunkMask;
        long hash = chunk.hashes.getAtIndex(NativeLayouts.LE_LONG, local);
        long slot = hash & slotMask;
        while (directory.getAtIndex(NativeLayouts.LE_LONG, slot) != 0) {
          slot = (slot + 1) & slotMask;
        }
        long mark = keyWords > 0 && anyStoredNull(chunk.keys, local) ? NULL_KEY_MARK : 0;
        directory.setAtIndex(
            NativeLayouts.LE_LONG, slot, (hash & DIRECTORY_TAG) | mark | (index + 1L));
      }
      RuntimeException failure = Cleanup.close(oldLease, null);
      failure = Cleanup.close(oldOwner, failure);
      if (failure != null) {
        throw failure;
      }
    }

    /** The directory's native bytes; zero when it is closed. */
    public long directoryBytes() {
      return directoryOwner == null ? 0 : directoryOwner.size();
    }

    /** Releases the directory; the partitions stay. Idempotent. */
    public void closeDirectory() {
      RuntimeException failure = Cleanup.close(directoryLease, null);
      failure = Cleanup.close(directoryOwner, failure);
      directoryLease = null;
      directoryOwner = null;
      directory = null;
      handles = null;
      storedWords = null;
      if (failure != null) {
        throw failure;
      }
    }

    /** The directory resets so far: each closed the runs of every partition. */
    public long resets() {
      return resets;
    }

    /**
     * The entries {@link #findOrAppend} inserted since the directory's last reset: distinct keys,
     * since equal keys share one entry until a reset.
     */
    public long entriesSinceReset() {
      return inserted;
    }

    /** The entries {@link #findOrAppend} appended so far. */
    public long appendedEntries() {
      return appended;
    }

    /**
     * Native {@code findHashSlots}: finds the entry of each tuple among those this worker inserted
     * since its directory's last reset, appending a new entry with zeroed state on a miss, and
     * writes the worker handle of tuple {@code t}'s entry to {@code entriesOut[t]}. Tuples are read
     * as by {@link #append}; their payloads are stored only when they create an entry. Equal keys
     * of one call, null keys and NaNs included under {@link KeyEquality#GROUPING}, share one entry
     * until the directory resets. A miss that finds half the directory used first grows it to twice
     * the slots, keeping its entries, while it is below the maximum, and otherwise resets it, also
     * within a call: the reset clears the directory (see the class description), so that tuple and
     * later new keys open new entries even when an earlier run stored their keys.
     */
    public void findOrAppend(
        VectorView[] keys,
        int[] keyFlat,
        VectorView hashes,
        VectorView[] payloads,
        int[] payloadFlat,
        int[] tuples,
        int count,
        long[] entriesOut) {
      if (directory == null) {
        throw new IllegalStateException("findOrAppend needs an open directory");
      }
      if (count > batchCapacity) {
        throw new IllegalArgumentException(
            count + " tuples exceed the batch capacity " + batchCapacity);
      }
      ensureBatchScratch(count);
      pendingTuples = HeapScratch.ensure(pendingTuples, count, batchCapacity);
      pendingIndexes = HeapScratch.ensure(pendingIndexes, count, batchCapacity);
      pendingHandles = HeapScratch.ensure(pendingHandles, count, batchCapacity);
      boolean nullable = false;
      for (VectorView key : keys) {
        nullable |= key.mayHaveNulls();
      }
      if (keyWords > 0) {
        loadProbeWords(keys, keyFlat, tuples, count);
      }
      boolean compareWords = keyWords > 0 && !nullable;
      int done = 0;
      while (done < count) {
        int pending = 0;
        int end = done;
        boolean full = false;
        tuples:
        for (; end < count; end++) {
          int tuple = tuples[end];
          long hash = hashes.getLong(tuple);
          long tag = hash & DIRECTORY_TAG;
          long slot = hash & slotMask;
          while (true) {
            long word = directory.getAtIndex(NativeLayouts.LE_LONG, slot);
            if (word == 0) {
              if (inserted == resetLimit) {
                full = true;
                break tuples;
              }
              int index = inserted++;
              handles.setAtIndex(NativeLayouts.LE_LONG, index, ~(long) end);
              long mark = 0;
              if (keyWords > 0) {
                storeWords(index, end);
                if (nullable && anyProbeNull(keys, keyFlat, tuple)) {
                  mark = NULL_KEY_MARK;
                }
              }
              directory.setAtIndex(NativeLayouts.LE_LONG, slot, tag | mark | (index + 1L));
              pendingTuples[pending] = tuple;
              pendingIndexes[pending] = index;
              pending++;
              entriesOut[end] = ~(long) index;
              break;
            }
            if ((word & DIRECTORY_TAG) == tag) {
              int index = (int) ((word & DIRECTORY_INDEX_MASK) - 1);
              boolean equal;
              long handle;
              if (compareWords) {
                equal = (word & NULL_KEY_MARK) == 0 && wordsEqual(index, end);
                handle = equal ? handles.getAtIndex(NativeLayouts.LE_LONG, index) : 0;
              } else {
                handle = handles.getAtIndex(NativeLayouts.LE_LONG, index);
                equal =
                    handle < 0
                        ? probeKeysEqual(keys, keyFlat, tuples[(int) ~handle], tuple)
                        : storedKeysEqual(handle, keys, keyFlat, tuple);
              }
              if (equal) {
                entriesOut[end] = handle < 0 ? ~(long) index : handle;
                break;
              }
            }
            slot = (slot + 1) & slotMask;
          }
        }
        appendPending(keys, keyFlat, hashes, payloads, payloadFlat, pending);
        for (int t = done; t < end; t++) {
          long entry = entriesOut[t];
          if (entry < 0) {
            entriesOut[t] = handles.getAtIndex(NativeLayouts.LE_LONG, ~entry);
          }
        }
        done = end;
        if (full) {
          if (slots < maxSlots) {
            growDirectory();
          } else {
            resetDirectory();
          }
        }
      }
    }

    /** Appends the pending tuples in partition order and stores their handles. */
    private void appendPending(
        VectorView[] keys,
        int[] keyFlat,
        VectorView hashes,
        VectorView[] payloads,
        int[] payloadFlat,
        int pending) {
      if (pending == 0) {
        return;
      }
      int partitionCount = table.partitionCount;
      int[] starts = partitionStarts;
      Arrays.fill(starts, 0);
      for (int i = 0; i < pending; i++) {
        starts[table.partitionOf(hashes.getLong(pendingTuples[i])) + 1]++;
      }
      for (int p = 0; p < partitionCount; p++) {
        starts[p + 1] += starts[p];
        partitionFill[p] = starts[p];
      }
      // `ordered` holds the tuples by partition and `kept` the index of each in the pending list.
      for (int i = 0; i < pending; i++) {
        int at = partitionFill[table.partitionOf(hashes.getLong(pendingTuples[i]))]++;
        ordered[at] = pendingTuples[i];
        kept[at] = i;
      }
      for (int p = 0; p < partitionCount; p++) {
        int n = starts[p + 1] - starts[p];
        if (n == 0) {
          continue;
        }
        appendEntries(
            p,
            partition(p),
            ordered,
            starts[p],
            n,
            keys,
            keyFlat,
            hashes,
            payloads,
            payloadFlat,
            NO_LIST_COUNTS,
            pendingHandles,
            0);
      }
      for (int at = 0; at < pending; at++) {
        handles.setAtIndex(NativeLayouts.LE_LONG, pendingIndexes[kept[at]], pendingHandles[at]);
      }
      appended += pending;
    }

    /** Clears the directory; the partitions keep their entries and their last chunks. */
    private void resetDirectory() {
      directory.fill((byte) 0);
      inserted = 0;
      resets++;
    }

    /**
     * Writes the key words of tuple {@code tuples[t]} to {@code probeWords[t * keyWords..]} for
     * every {@code t < count}, one key type dispatch per key; a null key's words are not read.
     */
    private void loadProbeWords(VectorView[] keys, int[] keyFlat, int[] tuples, int count) {
      int stride = keyWords;
      probeWords = HeapScratch.ensure(probeWords, count * stride, batchCapacity * stride);
      long[] words = probeWords;
      int word = 0;
      for (int k = 0; k < keys.length; k++) {
        VectorView key = keys[k];
        int flat = keyFlat[k];
        switch (table.keyTypes[k]) {
          case BOOL -> {
            for (int t = 0; t < count; t++) {
              words[t * stride + word] = key.getBoolean(flat >= 0 ? flat : tuples[t]) ? 1 : 0;
            }
          }
          case INT8, UINT8 -> {
            for (int t = 0; t < count; t++) {
              words[t * stride + word] = key.getByte(flat >= 0 ? flat : tuples[t]);
            }
          }
          case INT16, UINT16 -> {
            for (int t = 0; t < count; t++) {
              words[t * stride + word] = key.getShort(flat >= 0 ? flat : tuples[t]);
            }
          }
          case INT32, UINT32 -> {
            for (int t = 0; t < count; t++) {
              words[t * stride + word] = key.getInt(flat >= 0 ? flat : tuples[t]);
            }
          }
          case INT64, UINT64 -> {
            for (int t = 0; t < count; t++) {
              words[t * stride + word] = key.getLong(flat >= 0 ? flat : tuples[t]);
            }
          }
          case INT128, UINT128 -> {
            for (int t = 0; t < count; t++) {
              int position = flat >= 0 ? flat : tuples[t];
              words[t * stride + word] = key.int128Low(position);
              words[t * stride + word + 1] = key.int128High(position);
            }
          }
          case INTERNAL_ID -> {
            for (int t = 0; t < count; t++) {
              int position = flat >= 0 ? flat : tuples[t];
              words[t * stride + word] = key.tableIdAt(position);
              words[t * stride + word + 1] = key.offsetAt(position);
            }
          }
          case FLOAT, DOUBLE, STRING, INTERVAL ->
              throw new IllegalStateException(table.keyTypes[k] + " keys have no key words");
        }
        word += wordsOf(table.keyTypes[k]);
      }
    }

    /** Stores the key words of call position {@code t} as those of handle index {@code index}. */
    private void storeWords(int index, int t) {
      long at = (long) index * keyWords;
      for (int w = 0; w < keyWords; w++) {
        storedWords.setAtIndex(NativeLayouts.LE_LONG, at + w, probeWords[t * keyWords + w]);
      }
    }

    /** Whether handle index {@code index} has the key words of call position {@code t}. */
    private boolean wordsEqual(int index, int t) {
      long at = (long) index * keyWords;
      int from = t * keyWords;
      if (storedWords.getAtIndex(NativeLayouts.LE_LONG, at) != probeWords[from]) {
        return false;
      }
      return keyWords == 1
          || storedWords.getAtIndex(NativeLayouts.LE_LONG, at + 1) == probeWords[from + 1];
    }

    private static boolean anyProbeNull(VectorView[] keys, int[] keyFlat, int tuple) {
      for (int k = 0; k < keys.length; k++) {
        if (!keys[k].isValid(keyFlat[k] >= 0 ? keyFlat[k] : tuple)) {
          return true;
        }
      }
      return false;
    }

    private boolean anyStoredNull(RowBuffer keys, long local) {
      for (int k = 0; k < table.keyTypes.length; k++) {
        if (keys.isNull(local, k)) {
          return true;
        }
      }
      return false;
    }

    private boolean probeKeysEqual(VectorView[] keys, int[] keyFlat, int left, int right) {
      for (int k = 0; k < keys.length; k++) {
        // The inserting operator's keys are the table's own admitted schemas.
        if (keyFlat[k] < 0
            && !table.probeKeyEquals(k, table.keyShapes[k], keys[k], left, right, nestedKeys)) {
          return false;
        }
      }
      return true;
    }

    private boolean storedKeysEqual(long handle, VectorView[] keys, int[] keyFlat, int tuple) {
      Chunk chunk = chunkOf(handle);
      long local = handle & table.chunkMask;
      for (int k = 0; k < keys.length; k++) {
        int position = keyFlat[k] >= 0 ? keyFlat[k] : tuple;
        if (!table.storedKeyEquals(
            k, chunk.keys, local, table.keyShapes[k], keys[k], position, nestedKeys)) {
          return false;
        }
      }
      return true;
    }

    private Chunk chunkOf(long handle) {
      long reference = handle & REFERENCE_MASK;
      return partitions[(int) (handle >>> REFERENCE_BITS)].chunks.get(
          (int) (reference >>> table.chunkShift));
    }

    /**
     * Points entry {@code t} of {@code entries} at the state of worker handle {@code handles[t]}'s
     * entry for every {@code t < count}. The entries of one chunk share one slot, defined when the
     * call first meets the chunk.
     */
    public void locateAll(long[] handles, int count, AggregateEntries entries) {
      long call = ++locateCalls;
      int slotCount = 0;
      for (int t = 0; t < count; t++) {
        long handle = handles[t];
        long reference = handle & REFERENCE_MASK;
        WorkerPartition part = partitions[(int) (handle >>> REFERENCE_BITS)];
        int c = (int) (reference >>> table.chunkShift);
        if (c >= part.slotCalls.length) {
          int length = part.chunks.size();
          part.slotCalls = Arrays.copyOf(part.slotCalls, length);
          part.slots = Arrays.copyOf(part.slots, length);
        }
        int slot;
        if (part.slotCalls[c] == call) {
          slot = part.slots[c];
        } else {
          Chunk chunk = part.chunks.get(c);
          // An aggregate update may grow the chunk's string store.
          markStale((int) (handle >>> REFERENCE_BITS));
          slot = slotCount++;
          entries.defineSlot(slot, chunk.region, chunk.stateBase, chunk.capacity, chunk.strings);
          entries.defineElements(slot, chunk.lists);
          part.slotCalls[c] = call;
          part.slots[c] = slot;
        }
        entries.point(t, slot, reference & table.chunkMask);
      }
    }

    /** The entry region of worker handle {@code handle}'s chunk. */
    public MemorySegment stateRegion(long handle) {
      return chunkOf(handle).region;
    }

    /** The state-area offset of worker handle {@code handle}'s chunk; see {@link #stateBase}. */
    public long stateBase(long handle) {
      return chunkOf(handle).stateBase;
    }

    /** The rows worker handle {@code handle}'s chunk can hold. */
    public int chunkCapacity(long handle) {
      return chunkOf(handle).capacity;
    }

    /** The string store of worker handle {@code handle}'s partition, or {@code null}. */
    public PartitionStrings strings(long handle) {
      return chunkOf(handle).strings;
    }

    /** The list stores of worker handle {@code handle}'s chunk, one per list group. */
    public RowBuffer[] lists(long handle) {
      return chunkOf(handle).lists;
    }

    /** The key columns of worker handle {@code handle}'s chunk, at {@code handle}'s local row. */
    public RowBuffer keys(long handle) {
      return chunkOf(handle).keys;
    }

    /** The rows chunk {@code c} of partition {@code p} can hold. */
    public int chunkCapacity(int p, int c) {
      return partitions[p].chunks.get(c).capacity;
    }

    /**
     * Appends {@code count} tuples, at most the batch capacity, and returns how many were stored.
     * Tuple {@code t} reads key {@code k} at {@code keyFlat[k]} when that is non-negative and at
     * {@code tuples[t]} otherwise, and its combined key hash at {@code hashes} row {@code
     * tuples[t]}; payloads read like keys through {@code payloadFlat}. With {@link
     * KeyEquality#JOIN} a tuple with a null key is not stored. List group {@code g}'s rows {@code
     * listPositions[g][0..listCounts[g])} are stored once per receiving partition and referenced by
     * each of its tuples. Each stored tuple becomes {@code copies} equal entries.
     */
    public int append(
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
      ensureBatchScratch(count);
      // A weighted table stores each tuple once with the copies as its weight.
      long weight = table.weighted ? copies : 0;
      if (table.weighted) {
        copies = 1;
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
            copies,
            weight);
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
              copies,
              weight);
        }
      }
      return stored;
    }

    /** Copies the tuples to store into {@link #kept}: every tuple, or those without a null key. */
    private int keepTuples(VectorView[] keys, int[] keyFlat, int[] tuples, int count) {
      boolean skip = !table.equality.nullsEqual();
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
        long copies,
        long weight) {
      WorkerPartition partition = partition(p);
      for (int g = 0; g < listStarts.length; g++) {
        RowBuffer list = partition.lists[g];
        listStarts[g] = list.rows();
        listPositionHolder[0] = listPositions[g];
        list.append(listViews[g], listChunkOf[g], listPositionHolder, listCounts[g]);
      }
      for (long copy = 0; copy < copies; copy++) {
        appendEntries(
            p,
            partition,
            source,
            from,
            count,
            keys,
            keyFlat,
            hashes,
            payloads,
            payloadFlat,
            listCounts,
            null,
            weight);
      }
    }

    /**
     * Appends {@code source[from, from + count)} to partition {@code p}; when {@code handlesOut} is
     * set, the worker handle of each appended entry lands at {@code handlesOut[from + t]}. A
     * positive {@code weight} is written as every new entry's weight (a weighted join table).
     */
    private void appendEntries(
        int p,
        WorkerPartition partition,
        int[] source,
        int from,
        int count,
        VectorView[] keys,
        int[] keyFlat,
        VectorView hashes,
        VectorView[] payloads,
        int[] payloadFlat,
        int[] listCounts,
        long[] handlesOut,
        long weight) {
      boolean trackIds = table.keyTypes[0] == KeyType.INTERNAL_ID;
      // Each per-entry loop is its own small method, so this method runs one
      // iteration per chunk and C2 never compiles it on stack replacement, whose size depended on
      // the early profile (70-94 KB of code against 11-13 KB in a normal compilation).
      int done = 0;
      while (done < count) {
        Chunk chunk = writableChunk(partition);
        int base = chunk.rows;
        int segment = Math.min(count - done, chunk.capacity - base);
        int first = from + done;
        if (handlesOut != null) {
          // Worker handles exist before finalize checks the reference space, so check here.
          long chunkIndex = partition.chunks.size() - 1L;
          if (chunkIndex > (REFERENCE_MASK >>> table.chunkShift)) {
            throw referenceSpaceExhausted(p, chunkIndex);
          }
          long chunkBits = chunkIndex << table.chunkShift;
          long partitionBits = (long) p << REFERENCE_BITS;
          writeHandles(handlesOut, first, segment, partitionBits | chunkBits | base);
        }
        for (int k = 0; k < keys.length; k++) {
          fillPositions(keyPositions[k], keyFlat[k], source, first, segment);
        }
        for (int c = 0; c < payloads.length; c++) {
          fillPositions(payloadPositions[c], payloadFlat[c], source, first, segment);
        }
        chunk.keys.append(keys, keyIdentity, keyPositions, segment);
        if (table.canonicalNaNKeys.length > 0) {
          table.canonicalizeNaNKeys(chunk.keys, base, segment);
        }
        if (table.canonicalIntervalKeys.length + table.canonicalNestedIntervalKeys.length > 0) {
          table.canonicalizeIntervalKeys(chunk.keys, base, segment, nestedKeys);
        }
        chunk.payloads.append(payloads, payloadIdentity, payloadPositions, segment);
        writeHashes(chunk.hashes, base, hashes, source, first, segment);
        // An aggregate's list groups hold COLLECT elements, which no batch appends.
        if (listStarts.length > 0 && listCounts != NO_LIST_COUNTS) {
          writeListHeads(chunk, base, segment, listStarts, listCounts);
        }
        if (weight > 0) {
          writeWeights(chunk, base, segment, weight);
        }
        if (trackIds) {
          trackIds(partition, keys[0], keyPositions[0], segment);
        }
        chunk.rows += segment;
        partition.rows += segment;
        done += segment;
      }
    }

    private QueryExecutionException referenceSpaceExhausted(int p, long chunkIndex) {
      return QueryExecutionException.rejected(
          QueryExecutionException.JOIN_ROW_LIMIT,
          "partition "
              + p
              + " holds "
              + (chunkIndex + 1)
              + " chunks; the reference space is 2^"
              + REFERENCE_BITS
              + " references of 2^"
              + table.chunkShift
              + " rows per chunk",
          table.operatorId,
          table.pipelineId);
    }

    /** Writes the handles {@code first + t} of consecutive rows from {@code firstHandle}. */
    private static void writeHandles(long[] handlesOut, int first, int count, long firstHandle) {
      for (int t = 0; t < count; t++) {
        handlesOut[first + t] = firstHandle + t;
      }
    }

    /** The positions of one column: its flat position, or each source row. */
    private static void fillPositions(
        int[] positions, int flat, int[] source, int first, int count) {
      if (flat >= 0) {
        Arrays.fill(positions, 0, count, flat);
      } else {
        System.arraycopy(source, first, positions, 0, count);
      }
    }

    private static void writeHashes(
        MemorySegment hashOut, int base, VectorView hashes, int[] source, int first, int count) {
      for (int t = 0; t < count; t++) {
        hashOut.set(
            NativeLayouts.LE_LONG, (long) (base + t) << 3, hashes.getLong(source[first + t]));
      }
    }

    /** Every new entry's weight, the state area's one {@code INT64} column. */
    private static void writeWeights(Chunk chunk, int base, int count, long weight) {
      MemorySegment region = chunk.region;
      long at = chunk.stateBase + ((long) base << 3);
      for (int t = 0; t < count; t++) {
        region.set(NativeLayouts.LE_LONG, at + ((long) t << 3), weight);
      }
    }

    /** Every new entry's list start and count of each list group. */
    private static void writeListHeads(
        Chunk chunk, int base, int count, long[] listStarts, int[] listCounts) {
      MemorySegment region = chunk.region;
      for (int g = 0; g < listStarts.length; g++) {
        long start = listStarts[g];
        int listCount = listCounts[g];
        long groupBase = (long) g * chunk.capacity + base;
        for (int t = 0; t < count; t++) {
          long at = groupBase + t;
          region.set(NativeLayouts.LE_LONG, chunk.listStartBase + (at << 3), start);
          region.set(NativeLayouts.LE_INT, chunk.listCountBase + (at << 2), listCount);
        }
      }
    }

    private static void trackIds(
        WorkerPartition partition, VectorView ids, int[] positions, int count) {
      boolean nullable = ids.mayHaveNulls();
      for (int t = 0; t < count; t++) {
        int position = positions[t];
        if (!nullable || ids.isValid(position)) {
          track(partition, ids.tableIdAt(position), ids.offsetAt(position));
        }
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
      markStale(p);
      WorkerPartition partition = partitions[p];
      if (partition == null) {
        MemoryScope unit = openUnitScope(null, p);
        try {
          partition =
              new WorkerPartition(
                  newLists(unit),
                  table.stringState ? new PartitionStrings(governor, unit) : null,
                  unit);
        } catch (RuntimeException | Error failure) {
          if (unit != scope) {
            RuntimeException cleanup = Cleanup.close(unit, null);
            if (cleanup != null) {
              failure.addSuppressed(cleanup);
            }
          }
          throw failure;
        }
        if (unit != scope) {
          partition.unitScopes.add(unit);
        }
        partition.nextChunkBytes = firstChunkBytes;
        partitions[p] = partition;
      }
      return partition;
    }

    /** New, empty list stores, one per list group, in {@code scope}. */
    private RowBuffer[] newLists(MemoryScope scope) {
      int groups = table.listLayouts.size();
      RowBuffer[] lists = new RowBuffer[groups];
      try {
        for (int g = 0; g < groups; g++) {
          lists[g] =
              RowBuffer.forHashTable(table.listLayouts.get(g), governor, scope, FIRST_CHUNK_ROWS);
        }
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = null;
        for (RowBuffer list : lists) {
          cleanup = Cleanup.close(list, cleanup);
        }
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      return lists;
    }

    /**
     * The chunk the next entry of {@code partition} goes to: the last one while it has room, else a
     * new one of {@link #nextChunkCapacity} rows. A directory reset does not close the last chunk.
     */
    private Chunk writableChunk(WorkerPartition partition) {
      List<Chunk> chunks = partition.chunks;
      if (!chunks.isEmpty()
          && chunks.getLast().rows < chunks.getLast().capacity
          && !chunks.getLast().sealed) {
        return chunks.getLast();
      }
      if (chunks.size() > partition.sealedChunks) {
        // The open run's last chunk is full; it no longer grows.
        partition.fullOpenBytes += chunks.getLast().bytes();
      }
      // After a seal the capacities start over, so a run's first chunk is small.
      int capacity =
          table.nextChunkCapacity(
              chunks.isEmpty() || chunks.getLast().sealed ? 0 : chunks.getLast().capacity);
      int groups = table.listLayouts.size();
      long[] keyBytes = RowBuffer.chunkBufferBytes(table.keyLayouts, capacity);
      long[] offsets = table.chunkOffsets(capacity);
      MemoryScope scope = partition.scope;
      ScratchBuffers.Allocation allocation =
          ScratchBuffers.allocateUnzeroed(offsets[offsets.length - 1], governor, scope);
      MemoryOwner owner = allocation.owner();
      BufferLease lease = allocation.lease();
      RowBuffer keys = null;
      RowBuffer payloads;
      try {
        zeroReadBeforeWritten(lease.segment(), capacity, offsets, keyBytes.length);
        keys =
            RowBuffer.forHashTableChunk(
                table.keyLayouts, governor, scope, capacity, owner, lease, offsets, 1);
        payloads =
            RowBuffer.forHashTableChunk(
                table.payloadLayouts,
                governor,
                scope,
                capacity,
                owner,
                lease,
                offsets,
                1 + keyBytes.length);
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(keys, null);
        cleanup = Cleanup.close(lease, cleanup);
        cleanup = Cleanup.close(owner, cleanup);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      Chunk chunk =
          new Chunk(
              capacity,
              table.chained,
              groups,
              owner,
              lease,
              keys,
              payloads,
              partition.lists,
              partition.strings);
      chunks.add(chunk);
      if (table.spillEnabled) {
        partition.nextChunkBytes = table.chunkGroupBytes(table.nextChunkCapacity(capacity));
      }
      return chunk;
    }

    /**
     * Zeroes what a new chunk's appends read before they write: the list heads and state of its
     * entry region (an aggregate's state starts at zero, and stored-entry copies write no list
     * heads) and the key and payload members of {@link RowBuffer#zeroReadBeforeWritten}. The hash
     * of every appended entry is written by its append and its chain link by the build, so neither
     * array, nor the fixed-width key and payload values, is zeroed.
     */
    private void zeroReadBeforeWritten(
        MemorySegment region, int capacity, long[] offsets, int keyMembers) {
      long longs = (long) capacity << 3;
      long entryHeads = table.chained ? 2 * longs : longs;
      region.asSlice(entryHeads, offsets[1] - entryHeads).fill((byte) 0);
      RowBuffer.zeroReadBeforeWritten(table.keyLayouts, capacity, region, offsets, 1);
      RowBuffer.zeroReadBeforeWritten(
          table.payloadLayouts, capacity, region, offsets, 1 + keyMembers);
    }

    /** Releases partition {@code p}'s chunks and list stores, once; returns a close failure. */
    RuntimeException closePartition(int p) {
      markAllStale();
      return partitions[p] == null ? null : partitions[p].close();
    }

    /** Releases every partition and the worker scope; idempotent. */
    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      markAllStale();
      RuntimeException failure = Cleanup.close(directoryLease, null);
      failure = Cleanup.close(directoryOwner, failure);
      directoryLease = null;
      directoryOwner = null;
      directory = null;
      handles = null;
      for (WorkerPartition partition : partitions) {
        if (partition != null) {
          failure = merge(failure, partition.close());
        }
      }
      failure = closeNestedKeys(nestedKeys, failure);
      failure = Cleanup.close(scope, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
