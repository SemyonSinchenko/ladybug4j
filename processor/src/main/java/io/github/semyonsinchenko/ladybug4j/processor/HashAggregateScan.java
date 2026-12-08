package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.X87;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The grouped-aggregate result source: native {@code HashAggregateScan} ({@code
 * src/processor/operator/aggregate/hash_aggregate_scan.cpp}) over the runs its {@link
 * HashAggregate} sink published, merging one partition per morsel (change 43 design D5). A worker
 * takes the next non-empty partition from an atomic cursor, then:
 *
 * <ol>
 *   <li>leases a merge directory sized to the partition's entries;
 *   <li>walks the partition's runs: the first entry of each key is its group's representative, and
 *       every later equal entry is combined into it in place and marked merged;
 *   <li>applies each {@code DISTINCT} table's distinct, non-null arguments of the partition to
 *       their groups' representatives;
 *   <li>emits the representatives in batches: keys copied, results finalized ({@code AVG} through
 *       {@link X87}, null when unseen);
 *   <li>releases the partition of every table and the directory before taking another.
 * </ol>
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the partition cursor is per execution.
 */
final class HashAggregateScan implements PhysicalOperator {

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
  HashAggregateScan(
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

    /** The rows of every partition, the empty ones holding none. */
    long rows() {
      long rows = 0;
      for (int p = 0; p < tables.main.partitionCount(); p++) {
        rows += tables.main.partitionRows(p);
      }
      return rows;
    }

    /** The next non-empty partition, or -1. */
    int next() {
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
    ValueVector[] vectors =
        VectorLayouts.install(chunk, layouts, worker.governor(), worker.scope());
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
    private final long[] emitted;
    private final int[] positions;
    private final X87 x87 = new X87();

    private int partition = -1;
    private AggregateMerge merge;
    private int chunkIndex;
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
      this.chunk = chunk;
      this.vectors = vectors;
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      // Grown per batch to the emitted rows: a DISTINCT scan with few groups never pays for the
      // full-capacity entry arrays (change 131.1).
      this.output = AggregateEntries.growable(chunk.capacity());
      this.emitted = new long[chunk.capacity()];
      this.positions = new int[chunk.capacity()];
      for (int i = 0; i < positions.length; i++) {
        positions[i] = i;
      }
    }

    @Override
    boolean next() {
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
        if (chunkIndex >= main.chunkCount(partition)) {
          releasePartition();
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

    /** Steps 1-3: the merge directory, the runs' merge, and the distinct arguments. */
    private void mergePartition(int p) {
      partition = p;
      chunkIndex = 0;
      localRow = 0;
      ordinal = 0;
      merge =
          new AggregateMerge(
              main.partitionRows(p), true, mainNested, worker.governor(), worker.scope());
      long partitionBits = (long) p << HashTable.REFERENCE_BITS;
      long merged = 0;
      long position = 0;
      for (int c = 0; c < main.chunkCount(p); c++) {
        worker.checkCancelled(operatorId);
        long rows = main.chunkRows(p, c);
        long chunkBits = (long) c << main.chunkShift;
        for (long local = 0; local < rows; local++, position++) {
          long entry = partitionBits | chunkBits | local;
          long representative = merge.findOrInsert(main, entry);
          if (representative == HashTable.NO_ENTRY) {
            continue;
          }
          main.locate(representative, target, 0);
          main.locate(entry, source, 0);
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
      int keyCount = main.keyCount();
      for (int a = 0; a < aggregates.length; a++) {
        HashTable table = distinct[a];
        if (table == null || table.partitionRows(p) == 0) {
          continue;
        }
        worker.checkCancelled(operatorId);
        try (AggregateMerge distinctMerge =
            new AggregateMerge(
                table.partitionRows(p),
                false,
                distinctNested[a],
                worker.governor(),
                worker.scope())) {
          distinctMerge.applyDistinct(
              table, p, keyCount, aggregates[a].function(), merge, main, target);
          profile.add(
              QueryProfile.Metric.AGGREGATE_DISTINCT_DUPLICATES,
              child.id(),
              distinctMerge.duplicates());
        }
      }
    }

    /** Collects up to a batch of the partition's representatives into {@link #emitted}. */
    private int gather() {
      int rows = 0;
      long partitionBits = (long) partition << HashTable.REFERENCE_BITS;
      while (rows < emitted.length && chunkIndex < main.chunkCount(partition)) {
        long chunkRows = main.chunkRows(partition, chunkIndex);
        long chunkBits = (long) chunkIndex << main.chunkShift;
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
                main,
                TableColumnGather.Part.KEY,
                main.keyForm(k),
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
                main,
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
        main.locate(emitted[i], output, i);
      }
      for (int a = 0; a < aggregates.length; a++) {
        ValueVector vector = vectors[aggregateSlots[a]];
        AggregateFunction function = aggregates[a].function();
        if (HashAggregate.stringState(aggregates[a])) {
          copied += writeStrings(function, vector, rows);
          continue;
        }
        VectorView out = vector.openWriteView(0, rows);
        for (int i = 0; i < rows; i++) {
          function.write(output, i, out, i, x87);
        }
      }
      profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, copied);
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
      if (failure != null) {
        throw failure;
      }
    }
  }
}
