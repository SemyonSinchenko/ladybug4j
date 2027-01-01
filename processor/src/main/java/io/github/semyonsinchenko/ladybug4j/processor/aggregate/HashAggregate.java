package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageTap;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSetDescriptor;
import io.github.semyonsinchenko.ladybug4j.processor.Sink;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTableConsumer;
import io.github.semyonsinchenko.ladybug4j.processor.join.KeyDomainHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * The grouped-aggregate sink: native {@code HashAggregate} with {@code HashAggregateFinalize}
 * folded into its shared state ({@code src/processor/operator/aggregate/hash_aggregate.cpp}). Each
 * worker finds or appends every tuple's group in its own partitions of the aggregate table through
 * a bounded directory ({@link HashTable.WorkerPartitions#findOrAppend}), updates the group's state
 * columns in place ({@link AggregateWorker}), and stores each {@code DISTINCT} aggregate's (group,
 * argument) tuples in that aggregate's own table. {@code combine} publishes the partitions;
 * finalize publishes each partition's runs without merging them ({@link HashTable#finalizeRuns}).
 * The {@link HashAggregateScan} merges them one partition at a time.
 *
 * <p>A distinct is this sink with no aggregates, as native {@code createDistinctHashAggregate} maps
 * it. Its optional cap ({@code skip + limit} of a pushed-down limit) ends a worker's pull after the
 * batch at which its directory holds at least that many entries since its last reset, as native
 * {@code HashAggregate::executeInternal} checks its worker-local table: every such entry is a
 * distinct key, and the limit operator above still selects the rows. That worker also completes the
 * pipeline early at the sink's index ({@link WorkerContext#completeAt}), so every other worker
 * stops pulling its input at its next batch or morsel and then combines as usual: the stopping
 * worker's entries alone are {@code cap} distinct groups that survive the merge. Native stops only
 * the worker that reaches its cap.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the tables are the execution's shared
 * state of this operator, partitions are worker-local until combined.
 */
public final class HashAggregate implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final List<String> keyNames;
  private final List<DataPos> keys;
  private final List<LogicalType> keyTypes;
  private final List<DataPos> payloads;
  private final List<VectorLayout> payloadLayouts;
  private final AggregateSpec[] aggregates;
  private final ResultSetDescriptor descriptor;
  private final int[] inputScope;
  private final OptionalLong distinctLimit;
  private final int stateBytes;
  private final boolean stringState;
  private final int hash;

  /**
   * @param keys the group keys' data positions; at most one lies in an unflat group
   * @param payloads the data positions of the node and relationship values carried with their
   *     internal-ID keys: stored once, at the first insert of a group, never hashed or compared;
   *     each lies in a flat group or in the unflat key group
   * @param payloadLayouts the payloads' layouts, in payload order
   * @param aggregates the aggregates, with state offsets assigned in order
   * @param inputScope the chunk positions of the input's groups in scope
   * @param distinctLimit the positive cap of a distinct, empty for no cap and for every aggregate
   */
  public HashAggregate(
      int id,
      PhysicalOperator child,
      List<String> keyNames,
      List<DataPos> keys,
      List<LogicalType> keyTypes,
      List<DataPos> payloads,
      List<VectorLayout> payloadLayouts,
      List<AggregateSpec> aggregates,
      ResultSetDescriptor descriptor,
      int[] inputScope,
      OptionalLong distinctLimit) {
    if (keys.isEmpty()) {
      throw new IllegalArgumentException("a hash aggregate needs a key");
    }
    if (payloads.size() != payloadLayouts.size()) {
      throw new IllegalArgumentException(
          payloads.size() + " payloads with " + payloadLayouts.size() + " layouts");
    }
    if (distinctLimit.isPresent() && (!aggregates.isEmpty() || distinctLimit.getAsLong() <= 0)) {
      throw new IllegalArgumentException(
          "a cap needs a distinct and a positive value: " + distinctLimit);
    }
    this.id = id;
    this.child = child;
    this.keyNames = List.copyOf(keyNames);
    this.keys = List.copyOf(keys);
    this.keyTypes = List.copyOf(keyTypes);
    this.payloads = List.copyOf(payloads);
    this.payloadLayouts = List.copyOf(payloadLayouts);
    this.aggregates = aggregates.toArray(AggregateSpec[]::new);
    this.descriptor = descriptor;
    this.inputScope = inputScope.clone();
    this.distinctLimit = distinctLimit;
    int bytes = 0;
    boolean strings = false;
    for (AggregateSpec aggregate : aggregates) {
      bytes += aggregate.function().stateBytes();
      strings |= stringState(aggregate) || aggregate.kind() == AggregateKind.COLLECT;
    }
    this.stateBytes = bytes;
    this.stringState = strings;
    this.hash = 31 * id + PhysicalOperatorType.AGGREGATE.stableCode();
  }

  /**
   * One list group per {@code COLLECT} over nested values, in aggregate order, whose one column is
   * the argument's layout: the element store of that aggregate's element group.
   */
  static List<List<VectorLayout>> elementLayouts(AggregateSpec[] aggregates) {
    List<List<VectorLayout>> groups = new ArrayList<>();
    for (AggregateSpec aggregate : aggregates) {
      if (aggregate.function().collectsNested()) {
        if (aggregate.function().elementGroup() != groups.size()) {
          throw new IllegalStateException(
              "COLLECT "
                  + aggregate.name()
                  + " has element group "
                  + aggregate.function().elementGroup());
        }
        groups.add(List.of(VectorLayouts.of(aggregate.argumentType())));
      }
    }
    return groups;
  }

  /** Whether {@code aggregate} keeps out-of-line string state. */
  static boolean stringState(AggregateSpec aggregate) {
    return (aggregate.kind() == AggregateKind.MIN || aggregate.kind() == AggregateKind.MAX)
        && aggregate.argumentType() != null
        && aggregate.argumentType().id() == LogicalTypeId.STRING;
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.AGGREGATE;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public boolean isSink() {
    return true;
  }

  List<LogicalType> keyTypes() {
    return keyTypes;
  }

  /**
   * The scalar key type of each group key, in key order, for a generated key hash stage (change
   * 136); {@code null} when a key is nested, which only the interpreted path hashes.
   */
  List<KeyType> scalarKeyTypes() {
    List<KeyType> scalar = new ArrayList<>();
    for (LogicalType type : keyTypes) {
      KeyShape shape = KeyShape.ofOrNull(type);
      if (shape == null || shape.nested()) {
        return null;
      }
      scalar.add(shape.scalar());
    }
    return scalar;
  }

  List<String> keyNames() {
    return keyNames;
  }

  List<VectorLayout> payloadLayouts() {
    return payloadLayouts;
  }

  AggregateSpec[] aggregates() {
    return aggregates.clone();
  }

  /** Per aggregate, its argument position when a region may compute it fused. */
  List<DataPos> fusableArguments() {
    List<DataPos> reads = new ArrayList<>(keys);
    reads.addAll(payloads);
    return KeyHashSchema.fusable(aggregates, reads, descriptor, inputScope);
  }

  OptionalLong distinctLimit() {
    return distinctLimit;
  }

  /** The admitted shapes of {@code table}'s first {@code count} keys. */
  private static KeyShape[] shapes(HashTable table, int count) {
    KeyShape[] out = new KeyShape[count];
    for (int i = 0; i < out.length; i++) {
      out[i] = table.keyShape(i);
    }
    return out;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    HashTable[] distinct = new HashTable[aggregates.length];
    HashTable main = null;
    try {
      main =
          new HashTable(
              id,
              context,
              keyTypes,
              payloadLayouts,
              elementLayouts(aggregates),
              stateBytes,
              stringState,
              KeyEquality.GROUPING,
              false,
              false,
              HashTable.NO_ROW_LIMIT);
      for (int a = 0; a < aggregates.length; a++) {
        if (!aggregates[a].distinct()) {
          continue;
        }
        List<LogicalType> distinctKeys = new ArrayList<>(keyTypes);
        distinctKeys.add(aggregates[a].argumentType());
        distinct[a] =
            new HashTable(
                id,
                context,
                distinctKeys,
                List.of(VectorLayout.fixedWidth(8, false)),
                List.of(),
                0,
                false,
                KeyEquality.GROUPING,
                false,
                false,
                HashTable.NO_ROW_LIMIT);
      }
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(main, null);
      for (HashTable table : distinct) {
        cleanup = Cleanup.close(table, cleanup);
      }
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    OperatorSpill spill = OperatorSpill.of(context, id, "agg");
    if (spill != null) {
      main.enableSpill(stateWidths(aggregates));
      for (HashTable table : distinct) {
        if (table != null) {
          table.enableSpill(new int[0]);
        }
      }
    }
    return new Tables(id, context, main, distinct, aggregates.length == 0, spill);
  }

  /** The widths of the main table's state columns in entry order. */
  static int[] stateWidths(AggregateSpec[] aggregates) {
    int count = 0;
    for (AggregateSpec aggregate : aggregates) {
      AggregateFunction function = aggregate.function();
      count += function.stateBytes() > function.columnWidth(0) ? 2 : 1;
    }
    int[] widths = new int[count];
    int at = 0;
    for (AggregateSpec aggregate : aggregates) {
      AggregateFunction function = aggregate.function();
      int value = function.columnWidth(0);
      widths[at++] = value;
      if (function.stateBytes() > value) {
        widths[at++] = function.stateBytes() - value;
      }
    }
    return widths;
  }

  /** Grouped aggregates and distincts spill their state. */
  @Override
  public boolean spillable(ExecutionOptions options) {
    return true;
  }

  /**
   * The aggregate's tables: the main table of groups and their state, and one table per {@code
   * DISTINCT} aggregate ({@code null} for the others).
   */
  static final class Tables implements OperatorSharedState {

    private final int operatorId;
    private final ExecutionContext context;
    final HashTable main;
    final HashTable[] distinct;
    // A distinct operator: its main table is its distinct state.
    private final boolean keysOnly;
    // The operator's spill state; null when the execution spills nothing.
    final OperatorSpill spill;

    Tables(
        int operatorId,
        ExecutionContext context,
        HashTable main,
        HashTable[] distinct,
        boolean keysOnly,
        OperatorSpill spill) {
      this.operatorId = operatorId;
      this.context = context;
      this.main = main;
      this.distinct = distinct;
      this.keysOnly = keysOnly;
      this.spill = spill;
    }

    /** Whether an aggregate is DISTINCT: {@link #distinct} holds a table at its position. */
    boolean anyDistinct() {
      for (HashTable table : distinct) {
        if (table != null) {
          return true;
        }
      }
      return false;
    }

    /** The finished workers' runs move to one archive consumer. */
    @Override
    public void passEnded() {
      if (spill != null) {
        spill.archiveFinished();
      }
    }

    /** The table of table index {@code t}: 0 the main table, {@code 1 + a} aggregate a's. */
    HashTable table(int t) {
      return t == 0 ? main : distinct[t - 1];
    }

    @Override
    public void finalizeState() {
      main.finalizeRuns();
      long bytes = main.bytes();
      QueryProfile.DistinctState footprint = QueryProfile.DistinctState.EMPTY;
      boolean anyDistinct = false;
      for (HashTable table : distinct) {
        if (table != null) {
          table.finalizeRuns();
          bytes += table.bytes();
          footprint = footprint.plus(table.footprint());
          anyDistinct = true;
        }
      }
      QueryProfile profile = context.profile();
      profile.add(QueryProfile.Metric.AGGREGATE_STATE_BYTES, operatorId, bytes);
      if (!anyDistinct && keysOnly) {
        footprint = main.footprint();
      }
      if (anyDistinct || keysOnly) {
        profile.recordDistinctState(operatorId, footprint);
      }
    }

    @Override
    public void close() {
      // Runs are dropped first, waiting for a spill in progress, before their chunks close.
      RuntimeException failure = spill == null ? null : spill.dropAll(context.profile(), null);
      failure = Cleanup.close(main, failure);
      for (HashTable table : distinct) {
        failure = Cleanup.close(table, failure);
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return new LocalState(worker, input);
  }

  @Override
  public String describe() {
    List<String> names = new ArrayList<>();
    for (AggregateSpec aggregate : aggregates) {
      names.add(aggregate.describe());
    }
    String description =
        "HashAggregate keys="
            + keyNames
            + " at "
            + PhysicalPlan.positions(keys)
            + (payloads.isEmpty() ? "" : " payloads at " + PhysicalPlan.positions(payloads))
            + " aggregates="
            + names;
    return distinctLimit.isPresent()
        ? description + " distinctLimit=" + distinctLimit.getAsLong()
        : description;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class LocalState implements Sink {

    private final WorkerContext worker;
    private final OperatorLocalState input;
    private final OperatorProfile profile;
    private final Tables tables;
    private final AggregateWorker aggregate;
    private long[] handles = HeapScratch.emptyLongs();
    private final DataChunk[] payloadChunks;
    private final VectorView[] payloadViews;
    private final int[] payloadFlat;
    private final DataChunk unflatKeyChunk;
    private final long cap;
    private final OperatorStageTap tap;
    private HashTable.WorkerPartitions partitions;
    // The worker's spillable consumer while the sink runs; null without spilling.
    private HashTableConsumer consumer;
    // The group handles of a single small-domain key without payloads or DISTINCT aggregates.
    private final KeyDomainHandles domain;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.tap = new OperatorStageTap(worker, id);
      this.input = input;
      this.profile = worker.profile();
      this.tables = (Tables) worker.execution().sharedState(id);
      // Checked before anything is opened, so the failure leaves nothing to release.
      DataChunk unflatKey = null;
      for (DataPos key : keys) {
        if (!flat(key.chunkPosition())) {
          unflatKey = worker.chunk(key.chunkPosition());
        }
      }
      this.unflatKeyChunk = unflatKey;
      this.payloadChunks = new DataChunk[payloads.size()];
      this.payloadViews = new VectorView[payloads.size()];
      this.payloadFlat = new int[payloads.size()];
      for (int c = 0; c < payloadChunks.length; c++) {
        payloadChunks[c] = worker.chunk(payloads.get(c).chunkPosition());
        if (!flat(payloads.get(c).chunkPosition()) && payloadChunks[c] != unflatKey) {
          throw new IllegalStateException(
              "aggregate " + id + " payload " + c + " is unflat outside the key group");
        }
      }
      AggregateWorker created =
          new AggregateWorker(
              id,
              worker,
              descriptor,
              keys,
              shapes(tables.main, keys.size()),
              aggregates,
              inputScope,
              tables.distinct);
      try {
        this.partitions =
            tables.main.openPartitions(
                worker.governor(),
                worker.workerIndex(),
                worker.pipeline().id(),
                created.capacity());
        partitions.openDirectory(worker.execution().options().aggregateDirectorySlots());
        if (tables.spill != null) {
          HashTable.WorkerPartitions[] all =
              new HashTable.WorkerPartitions[1 + tables.distinct.length];
          all[0] = partitions;
          for (int a = 0; a < tables.distinct.length; a++) {
            all[1 + a] = created.distinctPartitions(a);
          }
          HashTableConsumer spilling =
              new HashTableConsumer(
                  "aggregate", tables.spill, worker.workerIndex(), all, created.capacity());
          tables.spill.register(spilling);
          consumer = spilling;
        }
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(partitions, null);
        cleanup = Cleanup.close(created, cleanup);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      this.aggregate = created;
      this.cap = distinctLimit.orElse(Long.MAX_VALUE);
      this.domain =
          keys.size() == 1 && payloads.isEmpty() && !tables.anyDistinct()
              ? KeyDomainHandles.of(tables.main.keyType(0))
              : null;
    }

    private boolean flat(int chunkPosition) {
      ResultSetDescriptor.ChunkDescriptor chunk = descriptor.chunks().get(chunkPosition);
      return chunk.flat() || chunk.singleState();
    }

    @Override
    public void execute() {
      long start = System.nanoTime();
      try {
        while (input.getNextTuple()) {
          worker.checkCancelled(id);
          AggregateStage stage = (AggregateStage) tap.stage();
          long started = tap.start();
          consume(stage);
          tap.end(started);
          profile.add(QueryProfile.Metric.BATCHES, id, 1);
          if (partitions.entriesSinceReset() >= cap) {
            profile.add(QueryProfile.Metric.AGGREGATE_LIMIT_STOPS, id, 1);
            if (worker.completeAt(worker.pipeline().operators().size() - 1)) {
              profile.add(QueryProfile.Metric.EARLY_COMPLETIONS, id, 1);
            }
            break;
          }
        }
      } catch (QueryExecutionException failure) {
        throw failure;
      } catch (RuntimeException failure) {
        throw QueryExecutionException.failed(failure, id, worker.pipeline().id());
      } finally {
        profile.add(QueryProfile.Metric.TIME_NANOS, id, System.nanoTime() - start);
      }
    }

    /** One batch; {@code stage}'s parts hash when bound, else the interpreted path. */
    private void consume(AggregateStage stage) {
      int count = aggregate.prepareTuples();
      if (count == 0) {
        return;
      }
      if (consumer != null) {
        // Preparing reads the keys into worker scratch; the state grows only after this check.
        consumer.checkGrant(count);
      }
      if (stage != null) {
        tap.generated(count);
      }
      profile.add(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, id, aggregate.tupleCount());
      handles = HeapScratch.ensure(handles, count, aggregate.capacity());
      for (int c = 0; c < payloadViews.length; c++) {
        payloadViews[c] = payloadChunks[c].vector(payloads.get(c).vectorPosition()).view();
        payloadFlat[c] =
            payloadChunks[c] == unflatKeyChunk
                ? -1
                : payloadChunks[c].state().selection().lastPosition();
      }
      long resets = partitions.resets();
      if (domain == null
          || !domain.lookUp(
              resets,
              aggregate.keyViews[0],
              aggregate.keyFlat[0],
              aggregate.tuples,
              count,
              handles)) {
        aggregate.hashPrepared(stage == null ? null : stage.groupKeys(), count);
        partitions.findOrAppend(
            aggregate.keyViews,
            aggregate.keyFlat,
            aggregate.groupHashes(),
            payloadViews,
            payloadFlat,
            aggregate.tuples,
            count,
            handles);
        if (domain != null) {
          domain.record(
              resets,
              partitions.resets(),
              aggregate.keyViews[0],
              aggregate.keyFlat[0],
              aggregate.tuples,
              count,
              handles);
        }
      } else {
        profile.add(QueryProfile.Metric.AGGREGATE_KEY_DOMAIN_BATCHES, id, 1);
      }
      partitions.locateAll(handles, count, aggregate.entries);
      aggregate.update(count, stage);
      aggregate.insertDistinct(count, stage);
    }

    @Override
    public void combine() {
      if (consumer != null) {
        // The rest of the worker's state becomes runs; the consumer stays registered until the
        // shared state drops them.
        consumer.finishSink();
        consumer = null;
      }
      partitions.closeDirectory();
      profile.add(QueryProfile.Metric.AGGREGATE_ENTRIES, id, partitions.appendedEntries());
      profile.add(QueryProfile.Metric.AGGREGATE_RESETS, id, partitions.resets());
      tables.main.publish(worker.workerIndex(), partitions);
      partitions = null;
      aggregate.publishDistinct();
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      if (consumer != null) {
        // The sink did not combine: its runs are dropped before its partitions close.
        HashTableConsumer open = consumer;
        consumer = null;
        failure = tables.spill.drop(open, null);
      }
      if (partitions != null) {
        HashTable.WorkerPartitions open = partitions;
        partitions = null;
        failure = Cleanup.close(open, null);
      }
      failure = Cleanup.close(aggregate, failure);
      failure = Cleanup.close(tap, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
