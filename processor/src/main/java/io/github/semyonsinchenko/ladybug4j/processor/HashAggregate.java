package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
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
final class HashAggregate implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final List<String> keyNames;
  private final List<DataPos> keys;
  private final List<LogicalType> keyTypes;
  private final AggregateSpec[] aggregates;
  private final ResultSetDescriptor descriptor;
  private final int[] inputScope;
  private final OptionalLong distinctLimit;
  private final int stateBytes;
  private final boolean stringState;
  private final int hash;

  /**
   * @param keys the group keys' data positions; at most one lies in an unflat group
   * @param aggregates the aggregates, with state offsets assigned in order
   * @param inputScope the chunk positions of the input's groups in scope
   * @param distinctLimit the positive cap of a distinct, empty for no cap and for every aggregate
   */
  HashAggregate(
      int id,
      PhysicalOperator child,
      List<String> keyNames,
      List<DataPos> keys,
      List<LogicalType> keyTypes,
      List<AggregateSpec> aggregates,
      ResultSetDescriptor descriptor,
      int[] inputScope,
      OptionalLong distinctLimit) {
    if (keys.isEmpty()) {
      throw new IllegalArgumentException("a hash aggregate needs a key");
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
    this.aggregates = aggregates.toArray(AggregateSpec[]::new);
    this.descriptor = descriptor;
    this.inputScope = inputScope.clone();
    this.distinctLimit = distinctLimit;
    int bytes = 0;
    boolean strings = false;
    for (AggregateSpec aggregate : aggregates) {
      bytes += aggregate.function().stateBytes();
      strings |= stringState(aggregate);
    }
    this.stateBytes = bytes;
    this.stringState = strings;
    this.hash = 31 * id + PhysicalOperatorType.AGGREGATE.stableCode();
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

  List<String> keyNames() {
    return keyNames;
  }

  AggregateSpec[] aggregates() {
    return aggregates.clone();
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
              List.of(),
              List.of(),
              stateBytes,
              stringState,
              HashTable.NullKeys.EQUAL,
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
                HashTable.NullKeys.EQUAL,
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
    return new Tables(id, context, main, distinct);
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

    Tables(int operatorId, ExecutionContext context, HashTable main, HashTable[] distinct) {
      this.operatorId = operatorId;
      this.context = context;
      this.main = main;
      this.distinct = distinct;
    }

    @Override
    public void finalizeState() {
      main.finalizeRuns();
      long bytes = main.bytes();
      for (HashTable table : distinct) {
        if (table != null) {
          table.finalizeRuns();
          bytes += table.bytes();
        }
      }
      context.profile().add(QueryProfile.Metric.AGGREGATE_STATE_BYTES, operatorId, bytes);
    }

    @Override
    public void close() {
      RuntimeException failure = Cleanup.close(main, null);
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

    private static final VectorView[] NO_PAYLOADS = new VectorView[0];
    private static final int[] NO_FLAT = new int[0];

    private final WorkerContext worker;
    private final OperatorLocalState input;
    private final OperatorProfile profile;
    private final Tables tables;
    private final AggregateWorker aggregate;
    private long[] handles = HeapScratch.emptyLongs();
    private final long cap;
    private HashTable.WorkerPartitions partitions;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      this.tables = (Tables) worker.execution().sharedState(id);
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
    }

    @Override
    public void execute() {
      long start = System.nanoTime();
      try {
        while (input.getNextTuple()) {
          worker.checkCancelled(id);
          consume();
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

    private void consume() {
      int count = aggregate.prepare();
      if (count == 0) {
        return;
      }
      profile.add(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, id, aggregate.tupleCount());
      handles = HeapScratch.ensure(handles, count, aggregate.capacity());
      partitions.findOrAppend(
          aggregate.keyViews,
          aggregate.keyFlat,
          aggregate.groupHashes(),
          NO_PAYLOADS,
          NO_FLAT,
          aggregate.tuples,
          count,
          handles);
      for (int t = 0; t < count; t++) {
        partitions.locate(handles[t], aggregate.entries, t);
      }
      aggregate.update(count);
      aggregate.insertDistinct(count);
    }

    @Override
    public void combine() {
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
      if (partitions != null) {
        HashTable.WorkerPartitions open = partitions;
        partitions = null;
        failure = Cleanup.close(open, null);
      }
      failure = Cleanup.close(aggregate, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
