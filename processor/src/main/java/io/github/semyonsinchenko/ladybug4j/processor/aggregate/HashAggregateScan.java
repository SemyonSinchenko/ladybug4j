package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableConsumer;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableRun;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTableRun;
import io.github.semyonsinchenko.ladybug4j.processor.scan.TableColumnGather;
import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The grouped-aggregate result source: native {@code HashAggregateScan} ({@code
 * src/processor/operator/aggregate/hash_aggregate_scan.cpp}) over the runs its {@link
 * HashAggregate} sink published, merging one partition per morsel. A worker takes the next
 * non-empty partition from an atomic cursor, then:
 *
 * <ol>
 *   <li>leases a merge directory sized to the partition's entries;
 *   <li>walks the partition's runs: the first entry of each key is its group's representative, and
 *       every later equal entry is combined into it in place and marked merged;
 *   <li>applies each {@code DISTINCT} table's distinct, non-null arguments of the partition to
 *       their groups' representatives;
 *   <li>emits the representatives in batches: keys copied, results finalized ({@code AVG} through
 *       {@code ExactAverage}, null when unseen);
 *   <li>releases the partition of every table and the directory before taking another.
 * </ol>
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the partition cursor is per execution.
 */
public final class HashAggregateScan implements PhysicalOperator {

  /** Hash bits a merge pass level adds; at most 16 sub-partitions. */
  public static final int PASS_BITS = 4;

  static final long PASS_FAN_OUT = 1L << PASS_BITS;

  /** The hash bits below the partition bits that passes may use: bits 22 to 51. */
  public static final int MAX_PASS_BITS = HashTable.PARTITION_SHIFT - 22;

  /**
   * The hash bits of the sub-partitions one level below a pass of {@code bits} bits, or -1 when
   * that level would use bits below bit 22, which directory slots may use.
   */
  public static int deeperBits(int bits) {
    return bits + PASS_BITS > MAX_PASS_BITS ? -1 : bits + PASS_BITS;
  }

  /** The entries one pass copies per call. */
  private static final int PASS_ROWS = 2048;

  private final int id;
  private final HashAggregate child;
  private final int chunkPosition;
  private final int[] keySlots;
  private final int[] payloadSlots;
  private final int[] aggregateSlots;
  private final List<VectorLayout> layouts;
  private final int[] outputScope;
  private final int hash;

  /**
   * @param chunkPosition the output chunk: the aggregate's group of keys and results
   * @param keySlots each key's vector slot in the output chunk
   * @param payloadSlots each payload's vector slot in the output chunk
   * @param aggregateSlots each aggregate's vector slot in the output chunk
   * @param layouts the output chunk's vector layouts in slot order
   */
  public HashAggregateScan(
      int id,
      HashAggregate child,
      int chunkPosition,
      int[] keySlots,
      int[] payloadSlots,
      int[] aggregateSlots,
      List<VectorLayout> layouts,
      int[] outputScope) {
    if (payloadSlots.length != child.payloadLayouts().size()) {
      throw new IllegalArgumentException(
          payloadSlots.length
              + " payload slots for "
              + child.payloadLayouts().size()
              + " payloads");
    }
    this.id = id;
    this.child = child;
    this.chunkPosition = chunkPosition;
    this.keySlots = keySlots.clone();
    this.payloadSlots = payloadSlots.clone();
    this.aggregateSlots = aggregateSlots.clone();
    this.layouts = List.copyOf(layouts);
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.AGGREGATE_SCAN.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public int[] sharedStateReads() {
    return new int[] {child.id()};
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.AGGREGATE_SCAN;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public boolean isSource() {
    return true;
  }

  /** One morsel is one partition, so the partitions bound the useful workers. */
  @Override
  public int maxParallelism(ExecutionOptions options) {
    return 1 << options.hashPartitionBits();
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new Partitions((HashAggregate.Tables) context.sharedState(child.id()));
  }

  /** Hands out the non-empty partitions of the finalized tables, once each. */
  static final class Partitions implements OperatorSharedState {

    private final HashAggregate.Tables tables;
    private final AtomicInteger cursor = new AtomicInteger();

    Partitions(HashAggregate.Tables tables) {
      this.tables = tables;
    }

    /**
     * The rows of every partition, the empty ones holding none, and of every {@code DISTINCT}
     * table's partitions: a group's distinct arguments are merged when its partition is scanned, so
     * {@code COUNT(DISTINCT)} over few groups is still as much work as its distinct rows.
     */
    long rows() {
      long rows = 0;
      for (int p = 0; p < tables.main.partitionCount(); p++) {
        rows += tables.main.partitionRows(p);
        for (HashTable table : tables.distinct) {
          if (table != null) {
            rows += table.partitionRows(p);
          }
        }
      }
      return rows;
    }

    /** The next non-empty partition, or -1. */
    public int next() {
      int count = tables.main.partitionCount();
      while (true) {
        int p = cursor.getAndIncrement();
        if (p >= count) {
          return -1;
        }
        if (tables.main.partitionRows(p) > 0) {
          return p;
        }
      }
    }
  }

  @Override
  public long exactWork(ExecutionContext context) {
    return ((Partitions) context.sharedState(id)).rows();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    Partitions partitions = (Partitions) worker.execution().sharedState(id);
    DataChunk chunk = worker.chunk(chunkPosition);
    ValueVector[] vectors = VectorLayouts.install(chunk, layouts, worker);
    return new LocalState(worker, partitions, chunk, vectors);
  }

  @Override
  public String describe() {
    List<String> names = new ArrayList<>(child.keyNames());
    for (AggregateSpec aggregate : child.aggregates()) {
      names.add(aggregate.name());
    }
    return "HashAggregateScan of #"
        + child.id()
        + " columns="
        + names
        + " out=chunk "
        + chunkPosition;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class LocalState extends StreamingState {

    private final Partitions partitions;
    private final HashTable main;
    private final HashTable[] distinct;
    // This worker's nested key operations of the main table and of each DISTINCT table.
    private final NestedValues[] mainNested;
    private final NestedValues[][] distinctNested;
    private final TableColumnGather.Nested[] keyNested;
    private final ValueForm[] payloadForms;
    private final TableColumnGather.Nested[] payloadNested;
    private final AggregateSpec[] aggregates;
    private final DataChunk chunk;
    private final ValueVector[] vectors;
    private final DataChunk[] chunks;
    private final AggregateEntries target = new AggregateEntries(1);
    private final AggregateEntries source = new AggregateEntries(1);
    private final AggregateEntries output;
    // The list writer of each COLLECT aggregate's result vector, null for the others.
    private final ListWriter[] listWriters;
    private final long[] emitted;
    private final int[] positions;

    private int partition = -1;
    private AggregateMerge merge;
    // The spill state, the runs of the partition being merged with their consumers and
    // whether each was read back, and the scope read-back state is leased in.
    private final OperatorSpill spill;
    private final List<HashTableRun> pinnedRuns = new ArrayList<>();
    private final List<SpillableConsumer> pinnedConsumers = new ArrayList<>();
    private final List<Boolean> pinnedRestored = new ArrayList<>();
    private long restoredBytes;
    private MemoryScope readScope;
    // The tables and partition the merge and emission read: the shared tables and the claimed
    // partition, or a pass's tables and their one partition.
    private HashTable curMain;
    private HashTable[] curDistinct;
    private int curPartition;
    // The queued sub-partitions of the claimed partition, each {bits, value}, and the
    // current pass's tables; null outside passes.
    private ArrayDeque<long[]> passes;
    private long passRoom;
    private HashTable passMain;
    private HashTable[] passDistinct;
    private long[] copyRows = HeapScratch.emptyLongs();
    private long[] copyHandles = HeapScratch.emptyLongs();
    private long[] scratchRows = HeapScratch.emptyLongs();
    private int chunkIndex;
    // Whether the current merge has started combining states into representatives.
    private boolean combining;
    private long localRow;
    private long ordinal;

    LocalState(
        WorkerContext worker, Partitions partitions, DataChunk chunk, ValueVector[] vectors) {
      super(id, worker);
      this.partitions = partitions;
      this.main = partitions.tables.main;
      this.distinct = partitions.tables.distinct;
      this.mainNested = main.newNestedKeys(worker.governor());
      this.keyNested = new TableColumnGather.Nested[main.keyCount()];
      for (int k = 0; k < keyNested.length; k++) {
        keyNested[k] = TableColumnGather.nested(main.keyShape(k).layout(), worker.governor());
      }
      List<VectorLayout> payloadLayouts = child.payloadLayouts();
      this.payloadForms = new ValueForm[payloadLayouts.size()];
      this.payloadNested = new TableColumnGather.Nested[payloadLayouts.size()];
      for (int c = 0; c < payloadForms.length; c++) {
        payloadForms[c] = ValueForm.of(payloadLayouts.get(c));
        payloadNested[c] = TableColumnGather.nested(payloadLayouts.get(c), worker.governor());
      }
      this.distinctNested = new NestedValues[distinct.length][];
      for (int a = 0; a < distinct.length; a++) {
        distinctNested[a] =
            distinct[a] == null ? null : distinct[a].newNestedKeys(worker.governor());
      }
      this.aggregates = child.aggregates();
      this.spill = partitions.tables.spill;
      this.curMain = main;
      this.curDistinct = distinct;
      this.chunk = chunk;
      this.vectors = vectors;
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      // Grown per batch to the emitted rows: a DISTINCT scan with few groups never pays for the
      // full-capacity entry arrays.
      this.output = AggregateEntries.growable(chunk.capacity());
      this.listWriters = listWriters(aggregates, vectors, aggregateSlots, worker);
      this.emitted = new long[chunk.capacity()];
      this.positions = new int[chunk.capacity()];
      for (int i = 0; i < positions.length; i++) {
        positions[i] = i;
      }
    }

    @Override
    public boolean next() {
      while (true) {
        if (partition < 0) {
          if (completedEarly()) {
            return false;
          }
          int p = partitions.next();
          if (p < 0) {
            worker.morsels().sourceExhausted();
            return false;
          }
          worker.morsels().morselClaimed(operatorId, p, p + 1, null);
          profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
          mergePartition(p);
        }
        int rows = gather();
        if (rows > 0) {
          write(rows);
        }
        if (chunkIndex >= curMain.chunkCount(curPartition)) {
          if (passes == null) {
            releasePartition();
          } else {
            finishPass();
            if (!startNextPass()) {
              releasePartition();
            }
          }
        }
        if (rows > 0) {
          profile.add(QueryProfile.Metric.AGGREGATE_GROUPS, operatorId, rows);
          profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, rows);
          profile.add(
              QueryProfile.Metric.OUTPUT_ROWS,
              operatorId,
              SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
          return true;
        }
      }
    }

    /**
     * Pins every run of partition {@code p} of every table, reading spilled runs back, and reads
     * the partition's chunk buffers.
     */
    private void pinPartition(int p) {
      for (SpillableConsumer consumer : spill.consumers()) {
        for (SpillableRun run : consumer.runs()) {
          if (!(run instanceof HashTableRun tableRun) || tableRun.partition() != p) {
            continue;
          }
          worker.checkCancelled(operatorId);
          boolean spilled = tableRun.pin() == SpillableRun.Pin.SPILLED;
          pinnedRuns.add(tableRun);
          pinnedConsumers.add(consumer);
          pinnedRestored.add(false);
          if (spilled) {
            long bytes = tableRun.restore(worker.governor(), readScope());
            pinnedRestored.set(pinnedRestored.size() - 1, true);
            restoredBytes += bytes;
            spill.addReadBack(bytes);
            spill.plan().pinned(bytes);
          }
        }
      }
      main.refreshPartition(p);
      for (HashTable table : distinct) {
        if (table != null) {
          table.refreshPartition(p);
        }
      }
    }

    /**
     * Unpins the pinned runs, releasing what was read back; with {@code drop}, drops them and
     * removes them from their consumers, as the partition is released.
     */
    private RuntimeException unpinRuns(boolean drop, RuntimeException failure) {
      for (int i = 0; i < pinnedRuns.size(); i++) {
        HashTableRun run = pinnedRuns.get(i);
        try {
          if (pinnedRestored.get(i)) {
            run.releaseRestored();
          } else if (!run.isSpilled()) {
            run.unpin();
          }
          if (drop) {
            run.drop();
            pinnedConsumers.get(i).removeRun(run);
          }
        } catch (RuntimeException e) {
          failure = Cleanup.attach(failure, e);
        }
      }
      pinnedRuns.clear();
      pinnedConsumers.clear();
      pinnedRestored.clear();
      if (restoredBytes > 0) {
        spill.plan().pinned(-restoredBytes);
        restoredBytes = 0;
      }
      return failure;
    }

    /** Drops the runs of partition {@code p} that are not pinned, as passes leave them. */
    private RuntimeException dropRuns(int p, RuntimeException failure) {
      for (SpillableConsumer consumer : spill.consumers()) {
        for (SpillableRun run : consumer.runs()) {
          if (run instanceof HashTableRun tableRun && tableRun.partition() == p) {
            try {
              run.drop();
              consumer.removeRun(run);
            } catch (RuntimeException e) {
              failure = Cleanup.attach(failure, e);
            }
          }
        }
      }
      return failure;
    }

    /** Steps 1-3 for partition {@code p}, directly or, when it exceeds the room, in passes. */
    private void mergePartition(int p) {
      partition = p;
      if (spill == null) {
        mergeTables(main, distinct, p);
        return;
      }
      long room = room();
      long runs = runBytes(p);
      // A combine copies the source's COLLECT elements into the representative's store: at most
      // every stored element once more.
      long bytes = runs + (collects() ? runs : 0) + mergeBytes(main.partitionRows(p));
      if (bytes <= room) {
        combining = false;
        try {
          pinPartition(p);
          mergeTables(main, distinct, p);
          return;
        } catch (MemoryLimitExceededException denied) {
          if (combining) {
            // States already combined into their representatives would be combined again by the
            // passes, so a denial after the first combine fails the query.
            throw denied;
          }
          // Other readers hold the memory the grants promised; nothing was combined yet, so the
          // partition merges in passes within what is free now.
          RuntimeException cleanup = Cleanup.close(merge, null);
          merge = null;
          cleanup = unpinRuns(false, cleanup);
          if (cleanup != null) {
            denied.addSuppressed(cleanup);
          }
          room = Math.min(room, available() / 2);
          if (room <= 0) {
            throw denied;
          }
        }
      }
      startPasses(p, bytes, room);
      if (!startNextPass()) {
        // Every pass was empty; the partition holds no group of its own.
        curMain = main;
        curDistinct = distinct;
        curPartition = p;
        chunkIndex = main.chunkCount(p);
      }
    }

    /** Steps 1-3 over partition {@code p} of {@code table} and {@code distinctTables}. */
    private void mergeTables(HashTable table, HashTable[] distinctTables, int p) {
      curMain = table;
      curDistinct = distinctTables;
      curPartition = p;
      chunkIndex = 0;
      localRow = 0;
      ordinal = 0;
      merge =
          new AggregateMerge(
              table.partitionRows(p), true, mainNested, worker.governor(), mergeScope());
      AggregateMerge[] distinctMerges = new AggregateMerge[aggregates.length];
      if (spill != null) {
        // With spilling, every directory is leased before any state is combined, so a denial
        // leaves the runs unchanged and the partition can merge in passes instead.
        try {
          for (int a = 0; a < aggregates.length; a++) {
            distinctMerges[a] = distinctMerge(distinctTables, p, a);
          }
        } catch (RuntimeException | Error failure) {
          RuntimeException cleanup = closeAll(distinctMerges, null);
          if (cleanup != null) {
            failure.addSuppressed(cleanup);
          }
          throw failure;
        }
      }
      try {
        combineTables(table, distinctTables, p, distinctMerges);
      } finally {
        RuntimeException failure = closeAll(distinctMerges, null);
        if (failure != null) {
          throw failure;
        }
      }
    }

    /** A directory for aggregate {@code a}'s distinct entries of partition {@code p}, or null. */
    private AggregateMerge distinctMerge(HashTable[] distinctTables, int p, int a) {
      HashTable distinctTable = distinctTables[a];
      if (distinctTable == null || distinctTable.partitionRows(p) == 0) {
        return null;
      }
      return new AggregateMerge(
          distinctTable.partitionRows(p),
          false,
          distinctNested[a],
          worker.governor(),
          mergeScope());
    }

    private static RuntimeException closeAll(AggregateMerge[] merges, RuntimeException failure) {
      for (int a = 0; a < merges.length; a++) {
        failure = Cleanup.close(merges[a], failure);
        merges[a] = null;
      }
      return failure;
    }

    private void combineTables(
        HashTable table, HashTable[] distinctTables, int p, AggregateMerge[] distinctMerges) {
      combining = true;
      long partitionBits = (long) p << HashTable.REFERENCE_BITS;
      long merged = 0;
      long position = 0;
      for (int c = 0; c < table.chunkCount(p); c++) {
        worker.checkCancelled(operatorId);
        long rows = table.chunkRows(p, c);
        long chunkBits = (long) c << table.chunkShift;
        for (long local = 0; local < rows; local++, position++) {
          long entry = partitionBits | chunkBits | local;
          long representative = merge.findOrInsert(table, entry);
          if (representative == HashTable.NO_ENTRY) {
            continue;
          }
          table.locate(representative, target, 0);
          table.locate(entry, source, 0);
          for (AggregateSpec aggregate : aggregates) {
            if (!aggregate.distinct()) {
              aggregate.function().combine(target, 0, source, 0);
            }
          }
          merge.markMerged(position);
          merged++;
        }
      }
      profile.add(QueryProfile.Metric.AGGREGATE_MERGED, operatorId, merged);
      if (aggregates.length == 0) {
        profile.add(QueryProfile.Metric.AGGREGATE_DISTINCT_DUPLICATES, child.id(), merged);
      }
      int keyCount = table.keyCount();
      for (int a = 0; a < aggregates.length; a++) {
        HashTable distinctTable = distinctTables[a];
        if (distinctTable == null || distinctTable.partitionRows(p) == 0) {
          continue;
        }
        worker.checkCancelled(operatorId);
        AggregateMerge leased = distinctMerges[a];
        distinctMerges[a] = null;
        try (AggregateMerge distinctMerge =
            leased != null ? leased : distinctMerge(distinctTables, p, a)) {
          distinctMerge.applyDistinct(
              distinctTable, p, keyCount, aggregates[a].function(), merge, table, target);
          profile.add(
              QueryProfile.Metric.AGGREGATE_DISTINCT_DUPLICATES,
              child.id(),
              distinctMerge.duplicates());
        }
      }
    }

    /**
     * The room of one partition's merge: the operator's grants over the partitions this source may
     * merge at once.
     */
    private long room() {
      long grants = spill.grants();
      if (grants == Long.MAX_VALUE) {
        return Long.MAX_VALUE;
      }
      int readers = Math.min(worker.execution().options().maxThreads(), main.partitionCount());
      return grants / Math.max(1, readers);
    }

    /** Whether an aggregate of this operator is a {@code COLLECT}, whose combines allocate. */
    private boolean collects() {
      for (AggregateSpec aggregate : aggregates) {
        if (aggregate.kind() == AggregateKind.COLLECT) {
          return true;
        }
      }
      return false;
    }

    /** The bytes the query's governor can still admit below its limit. */
    private long available() {
      return Math.max(0, worker.governor().limitBytes() - worker.governor().outstandingBytes());
    }

    /** The bytes of a merge directory over {@code entries} entries; see {@link AggregateMerge}. */
    private static long mergeBytes(long entries) {
      long slots = Long.highestOneBit(Math.max(1, entries) * 2 - 1) << 1;
      return slots * Long.BYTES + (entries + 63) / 64 * Long.BYTES;
    }

    /** The bytes of partition {@code p}'s runs of every table, spilled ones as sealed. */
    private long runBytes(int p) {
      long total = 0;
      for (SpillableConsumer consumer : spill.consumers()) {
        for (SpillableRun run : consumer.runs()) {
          if (run instanceof HashTableRun tableRun && tableRun.partition() == p) {
            total += tableRun.bytes();
          }
        }
      }
      return total;
    }

    /**
     * Queues the first-level sub-partitions of partition {@code p}: twice its bytes over the room,
     * a power of two from 2 to 16.
     */
    private void startPasses(int p, long bytes, long room) {
      long wanted = Math.max(2, Math.min(PASS_FAN_OUT, 2 * divideUp(bytes, Math.max(1, room))));
      int bits = 64 - Long.numberOfLeadingZeros(wanted - 1);
      passes = new ArrayDeque<>();
      passRoom = room;
      for (long value = (1L << bits) - 1; value >= 0; value--) {
        passes.push(new long[] {bits, value});
      }
    }

    private static long divideUp(long value, long divisor) {
      return value / divisor + (value % divisor == 0 ? 0 : 1);
    }

    /**
     * Builds the next queued pass and merges it; a pass whose tables exceed the room is replaced by
     * its 16 sub-partitions one level deeper. Returns false when no pass is left.
     *
     * @throws QueryExecutionException {@code LBJ-processor-memory-limit} when a pass at the deepest
     *     level exceeds the room
     */
    private boolean startNextPass() {
      long room = passRoom;
      while (!passes.isEmpty()) {
        long[] prefix = passes.pop();
        int bits = (int) prefix[0];
        long value = prefix[1];
        if (buildPass(bits, value, room)) {
          spill.addMergePass();
          mergeTables(passMain, passDistinct, 0);
          return true;
        }
        int deeper = deeperBits(bits);
        if (deeper < 0) {
          throw QueryExecutionException.rejected(
              QueryExecutionException.MEMORY_LIMIT,
              "memory limit denied: partition "
                  + partition
                  + " of aggregate "
                  + child.id()
                  + " does not fit its merge room of "
                  + room
                  + " bytes at the deepest sub-partition level, "
                  + bits
                  + " hash bits",
              operatorId,
              worker.pipeline().id());
        }
        for (long low = (1L << PASS_BITS) - 1; low >= 0; low--) {
          passes.push(new long[] {deeper, (value << PASS_BITS) | low});
        }
      }
      passes = null;
      return false;
    }

    /**
     * Copies the entries of partition {@link #partition} whose group hash has {@code value} in its
     * {@code bits} bits below the partition bits into new pass tables; returns false, releasing
     * them, when they exceed {@code room}.
     */
    private boolean buildPass(int bits, long value, long room) {
      passMain = main.passTable();
      passDistinct = new HashTable[distinct.length];
      HashTable.WorkerPartitions mainCopy = null;
      HashTable.WorkerPartitions[] distinctCopies = new HashTable.WorkerPartitions[distinct.length];
      boolean fits = false;
      try {
        int pipeline = worker.pipeline().id();
        mainCopy = passMain.openPartitions(worker.governor(), 0, pipeline, PASS_ROWS);
        for (int a = 0; a < distinct.length; a++) {
          if (distinct[a] != null) {
            passDistinct[a] = distinct[a].passTable();
            distinctCopies[a] =
                passDistinct[a].openPartitions(worker.governor(), 0, pipeline, PASS_ROWS);
          }
        }
        try {
          fits = copyRuns(bits, value, room, mainCopy, distinctCopies);
        } catch (MemoryLimitExceededException denied) {
          // The pass's own tables did not fit what is free; a deeper level splits them.
          fits = false;
        }
        if (fits) {
          passMain.publish(0, mainCopy);
          mainCopy = null;
          passMain.finalizeRuns();
          for (int a = 0; a < distinct.length; a++) {
            if (passDistinct[a] != null) {
              passDistinct[a].publish(0, distinctCopies[a]);
              distinctCopies[a] = null;
              passDistinct[a].finalizeRuns();
            }
          }
        }
      } finally {
        RuntimeException failure = Cleanup.close(mainCopy, null);
        for (HashTable.WorkerPartitions copy : distinctCopies) {
          failure = Cleanup.close(copy, failure);
        }
        if (!fits) {
          failure = closePassTables(failure);
        }
        if (failure != null) {
          throw failure;
        }
      }
      return fits;
    }

    /** Copies the matching entries of every run of the partition; false once past the room. */
    private boolean copyRuns(
        int bits,
        long value,
        long room,
        HashTable.WorkerPartitions mainCopy,
        HashTable.WorkerPartitions[] distinctCopies) {
      int shift = HashTable.PARTITION_SHIFT - bits;
      long mask = (1L << bits) - 1;
      for (SpillableConsumer consumer : spill.consumers()) {
        for (SpillableRun run : consumer.runs()) {
          if (!(run instanceof HashTableRun tableRun) || tableRun.partition() != partition) {
            continue;
          }
          worker.checkCancelled(operatorId);
          int t = tableIndex(tableRun.table());
          boolean spilled = tableRun.pin() == SpillableRun.Pin.SPILLED;
          long restored = 0;
          try {
            if (spilled) {
              restored = tableRun.restore(worker.governor(), readScope());
              spill.addReadBack(restored);
              spill.plan().pinned(restored);
            }
            for (HashTable.Chunk chunk : tableRun.chunks()) {
              if (t == 0) {
                copyMain(chunk, shift, mask, value, mainCopy);
              } else {
                copyDistinct(chunk, shift, mask, value, distinctCopies[t - 1]);
              }
            }
          } finally {
            if (spilled) {
              tableRun.releaseRestored();
              if (restored > 0) {
                spill.plan().pinned(-restored);
              }
            } else {
              tableRun.unpin();
            }
          }
          long used = mainCopy.bytes() + mergeBytes(mainCopy.appendedEntries());
          for (HashTable.WorkerPartitions copy : distinctCopies) {
            used += copy == null ? 0 : copy.bytes();
          }
          if (used > room) {
            return false;
          }
        }
      }
      return true;
    }

    /** The table index of {@code table}: 0 the main table, {@code 1 + a} aggregate a's. */
    private int tableIndex(HashTable table) {
      if (table == main) {
        return 0;
      }
      for (int a = 0; a < distinct.length; a++) {
        if (distinct[a] == table) {
          return 1 + a;
        }
      }
      throw new IllegalStateException("a run of another table");
    }

    /** Copies the entries of {@code chunk} in the pass's sub-partition, with their states. */
    private void copyMain(
        HashTable.Chunk chunk, int shift, long mask, long value, HashTable.WorkerPartitions copy) {
      int n = 0;
      copyRows = HeapScratch.ensure(copyRows, chunk.rows, chunk.capacity);
      for (int local = 0; local < chunk.rows; local++) {
        long hash = chunk.hashes.getAtIndex(NativeLayouts.LE_LONG, local);
        if (((hash >>> shift) & mask) == value) {
          copyRows[n++] = local;
        }
      }
      copyHandles = HeapScratch.ensure(copyHandles, n, chunk.capacity);
      for (int from = 0; from < n; from += PASS_ROWS) {
        int count = Math.min(PASS_ROWS, n - from);
        System.arraycopy(copyRows, from, copyScratch(count), 0, count);
        copy.appendStored(
            chunk.keys, chunk.payloads, chunk.hashes, scratchRows, count, copyHandles);
        for (int i = 0; i < count; i++) {
          long handle = copyHandles[i];
          target.set(
              0,
              copy.stateRegion(handle),
              copy.stateBase(handle),
              copy.chunkCapacity(handle),
              handle & passMain.chunkMask,
              copy.strings(handle));
          target.defineElements(0, copy.lists(handle));
          source.set(
              0, chunk.region, chunk.stateBase, chunk.capacity, scratchRows[i], chunk.strings);
          source.defineElements(0, chunk.lists);
          for (AggregateSpec aggregate : aggregates) {
            if (!aggregate.distinct()) {
              aggregate.function().combine(target, 0, source, 0);
            }
          }
        }
      }
      target.clear();
      source.clear();
    }

    /** Copies the distinct entries of {@code chunk} whose group hash is in the sub-partition. */
    private void copyDistinct(
        HashTable.Chunk chunk, int shift, long mask, long value, HashTable.WorkerPartitions copy) {
      int n = 0;
      copyRows = HeapScratch.ensure(copyRows, chunk.rows, chunk.capacity);
      // Payload column 0 of a distinct entry is its group hash; without group keys, every entry
      // belongs to the one group, so the entry's own hash places it.
      boolean grouped = main.keyCount() > 0 && chunk.payloads.columnCount() > 0;
      MemorySegment groupHashes = grouped ? chunk.payloads.values(0) : chunk.hashes;
      for (int local = 0; local < chunk.rows; local++) {
        long hash = groupHashes.getAtIndex(NativeLayouts.LE_LONG, local);
        if (((hash >>> shift) & mask) == value) {
          copyRows[n++] = local;
        }
      }
      copyHandles = HeapScratch.ensure(copyHandles, n, chunk.capacity);
      for (int from = 0; from < n; from += PASS_ROWS) {
        int count = Math.min(PASS_ROWS, n - from);
        System.arraycopy(copyRows, from, copyScratch(count), 0, count);
        copy.appendStored(
            chunk.keys, chunk.payloads, chunk.hashes, scratchRows, count, copyHandles);
      }
    }

    private long[] copyScratch(int count) {
      scratchRows = HeapScratch.ensure(scratchRows, count, PASS_ROWS);
      return scratchRows;
    }

    /**
     * The scope of merge directories: with spilling on, the spillable read scope, so a released
     * directory returns its bytes at once instead of staying reserved in the execution region until
     * the execution ends.
     */
    private MemoryScope mergeScope() {
      return spill == null ? worker.scope() : readScope();
    }

    private MemoryScope readScope() {
      if (readScope == null) {
        readScope = worker.scope().createChild("aggregate-" + operatorId + "-read", ScopeRole.SINK);
        readScope.markSpillable();
      }
      return readScope;
    }

    /** Releases the merged pass's tables and directory, keeping the partition's runs. */
    private void finishPass() {
      output.clear();
      target.clear();
      source.clear();
      RuntimeException failure = Cleanup.close(merge, null);
      merge = null;
      failure = closePassTables(failure);
      curMain = main;
      curDistinct = distinct;
      curPartition = partition;
      if (failure != null) {
        throw failure;
      }
    }

    private RuntimeException closePassTables(RuntimeException failure) {
      failure = Cleanup.close(passMain, failure);
      passMain = null;
      if (passDistinct != null) {
        for (HashTable table : passDistinct) {
          failure = Cleanup.close(table, failure);
        }
        passDistinct = null;
      }
      return failure;
    }

    /** Collects up to a batch of the partition's representatives into {@link #emitted}. */
    private int gather() {
      int rows = 0;
      long partitionBits = (long) curPartition << HashTable.REFERENCE_BITS;
      while (rows < emitted.length && chunkIndex < curMain.chunkCount(curPartition)) {
        long chunkRows = curMain.chunkRows(curPartition, chunkIndex);
        long chunkBits = (long) chunkIndex << curMain.chunkShift;
        while (rows < emitted.length && localRow < chunkRows) {
          if (!merge.isMerged(ordinal)) {
            emitted[rows++] = partitionBits | chunkBits | localRow;
          }
          localRow++;
          ordinal++;
        }
        if (localRow == chunkRows) {
          chunkIndex++;
          localRow = 0;
        }
      }
      return rows;
    }

    /** Step 4: the keys and finalized results of {@link #emitted}'s first {@code rows} groups. */
    private void write(int rows) {
      chunk.reset(rows);
      long copied = 0;
      for (int k = 0; k < keySlots.length; k++) {
        copied +=
            TableColumnGather.write(
                curMain,
                TableColumnGather.Part.KEY,
                curMain.keyForm(k),
                k,
                emitted,
                positions,
                rows,
                vectors[keySlots[k]],
                rows,
                keyNested[k],
                worker.governor().metrics());
      }
      // A payload is the value stored at its group's first insert, which is the representative's.
      for (int c = 0; c < payloadSlots.length; c++) {
        copied +=
            TableColumnGather.write(
                curMain,
                TableColumnGather.Part.PAYLOAD,
                payloadForms[c],
                c,
                emitted,
                positions,
                rows,
                vectors[payloadSlots[c]],
                rows,
                payloadNested[c],
                worker.governor().metrics());
      }
      output.ensure(rows);
      for (int i = 0; i < rows; i++) {
        curMain.locate(emitted[i], output, i);
      }
      for (int a = 0; a < aggregates.length; a++) {
        ValueVector vector = vectors[aggregateSlots[a]];
        AggregateFunction function = aggregates[a].function();
        if (listWriters[a] != null) {
          copied += writeLists(function, listWriters[a], vector, rows);
          continue;
        }
        if (HashAggregate.stringState(aggregates[a])) {
          copied += writeStrings(function, vector, rows);
          continue;
        }
        VectorView out = vector.openWriteView(0, rows);
        for (int i = 0; i < rows; i++) {
          function.write(output, i, out, i);
        }
      }
      profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
    }

    /** Writes a {@code COLLECT} result column; returns the bytes copied. */
    private long writeLists(
        AggregateFunction function, ListWriter writer, ValueVector vector, int rows) {
      writer.bind(vector);
      for (int i = 0; i < rows; i++) {
        function.writeList(output, i, writer, i);
      }
      writer.finish();
      return writer.takeCopiedBytes();
    }

    /** Writes a {@code STRING} {@code MIN} or {@code MAX} result column; returns bytes copied. */
    private long writeStrings(AggregateFunction function, ValueVector vector, int rows) {
      long total = 0;
      for (int i = 0; i < rows; i++) {
        if (!function.isNull(output, i)) {
          total += function.stringLength(output, i);
        }
      }
      long cursor = vector.reserveUtf8(0, total);
      VectorView out = vector.openWriteView(0, rows);
      MemorySegment data = out.data();
      MemorySegment endOffsets = out.offsets();
      long base = out.base();
      out.fillAllValid();
      for (int i = 0; i < rows; i++) {
        if (function.isNull(output, i)) {
          out.setNull(i);
        } else {
          function.copyString(output, i, data, cursor);
          cursor += function.stringLength(output, i);
        }
        endOffsets.set(NativeLayouts.LE_INT, (base + i + 1) << 2, (int) cursor);
      }
      vector.commitUtf8(0, rows);
      return total + 4L * rows;
    }

    /** Step 5: releases the partition of every table and the merge directory. */
    private void releasePartition() {
      int p = partition;
      partition = -1;
      output.clear();
      target.clear();
      source.clear();
      RuntimeException failure = Cleanup.close(merge, null);
      merge = null;
      profile.add(
          QueryProfile.Metric.AGGREGATE_STRING_GARBAGE, child.id(), main.partitionStringGarbage(p));
      if (spill != null) {
        // Runs are dropped first, waiting for a spill in progress, before their chunks close.
        failure = unpinRuns(true, failure);
        failure = dropRuns(p, failure);
      }
      curMain = main;
      curDistinct = distinct;
      main.releasePartition(p);
      for (HashTable table : distinct) {
        if (table != null) {
          table.releasePartition(p);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }

    @Override
    public void close() {
      output.clear();
      target.clear();
      source.clear();
      RuntimeException failure = Cleanup.close(merge, null);
      merge = null;
      if (spill != null) {
        // The shared state drops the runs when it closes.
        failure = closePassTables(failure);
        passes = null;
        failure = unpinRuns(false, failure);
        failure = Cleanup.close(readScope, failure);
        readScope = null;
      }
      failure = HashTable.closeNestedKeys(mainNested, failure);
      for (NestedValues[] nested : distinctNested) {
        failure = HashTable.closeNestedKeys(nested, failure);
      }
      for (TableColumnGather.Nested nested : keyNested) {
        failure = Cleanup.close(nested, failure);
      }
      for (TableColumnGather.Nested nested : payloadNested) {
        failure = Cleanup.close(nested, failure);
      }
      for (ListWriter writer : listWriters) {
        failure = Cleanup.close(writer, failure);
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  /** A list writer over each {@code COLLECT} aggregate's result vector, null for the others. */
  static ListWriter[] listWriters(
      AggregateSpec[] aggregates, ValueVector[] vectors, int[] slots, WorkerContext worker) {
    ListWriter[] writers = new ListWriter[aggregates.length];
    for (int a = 0; a < aggregates.length; a++) {
      if (aggregates[a].kind() == AggregateKind.COLLECT) {
        writers[a] = new ListWriter(vectors[slots[a]].layout(), worker.governor());
      }
    }
    return writers;
  }
}
