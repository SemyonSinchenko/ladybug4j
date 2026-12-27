package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageTap;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSetDescriptor;
import io.github.semyonsinchenko.ladybug4j.processor.Sink;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.sort.PartitionStrings;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The ungrouped-aggregate sink: native {@code SimpleAggregate} with {@code SimpleAggregateFinalize}
 * folded into its shared state ({@code src/processor/operator/aggregate/simple_aggregate.cpp}).
 * Each worker updates one state entry in a fixed region leased when it starts, with no hash table
 * for the non-{@code DISTINCT} aggregates ({@link AggregateWorker} with no key), and stores each
 * {@code DISTINCT} aggregate's arguments in that aggregate's table, partitioned by the argument
 * hash. Finalize, on the coordinating thread, combines the worker states into the first one and
 * then applies each distinct table partition by partition, releasing each partition after it is
 * applied. The {@link SimpleAggregateScan} emits exactly one row.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the worker states and tables are the
 * execution's shared state of this operator.
 */
public final class SimpleAggregate implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final AggregateSpec[] aggregates;
  private final ResultSetDescriptor descriptor;
  private final int[] inputScope;
  private final int stateBytes;
  private final boolean stringState;
  private final List<List<VectorLayout>> elementLayouts;
  private final int hash;

  /** The first capacity of a worker's element store; it grows geometrically. */
  private static final long ELEMENT_STORE_ROWS = 64;

  public SimpleAggregate(
      int id,
      PhysicalOperator child,
      List<AggregateSpec> aggregates,
      ResultSetDescriptor descriptor,
      int[] inputScope) {
    this.id = id;
    this.child = child;
    this.aggregates = aggregates.toArray(AggregateSpec[]::new);
    this.descriptor = descriptor;
    this.inputScope = inputScope.clone();
    int bytes = 0;
    boolean strings = false;
    for (AggregateSpec aggregate : aggregates) {
      bytes += aggregate.function().stateBytes();
      strings |= HashAggregate.stringState(aggregate) || aggregate.kind() == AggregateKind.COLLECT;
    }
    this.stateBytes = bytes;
    this.stringState = strings;
    this.elementLayouts = HashAggregate.elementLayouts(this.aggregates);
    this.hash = 31 * id + PhysicalOperatorType.AGGREGATE.stableCode();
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

  AggregateSpec[] aggregates() {
    return aggregates.clone();
  }

  /** Per aggregate, its argument position when a region may compute it fused. */
  List<DataPos> fusableArguments() {
    return KeyHashSchema.fusable(aggregates, List.of(), descriptor, inputScope);
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    HashTable[] distinct = new HashTable[aggregates.length];
    try {
      for (int a = 0; a < aggregates.length; a++) {
        if (aggregates[a].distinct()) {
          distinct[a] =
              new HashTable(
                  id,
                  context,
                  Collections.singletonList(aggregates[a].argumentType()),
                  List.of(),
                  List.of(),
                  0,
                  false,
                  KeyEquality.GROUPING,
                  false,
                  false,
                  HashTable.NO_ROW_LIMIT);
        }
      }
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = null;
      for (HashTable table : distinct) {
        cleanup = Cleanup.close(table, cleanup);
      }
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    return new State(context, distinct);
  }

  /**
   * One worker's state entry: a fixed region of {@code stateBytes} bytes, its string store, and one
   * element store per {@code COLLECT} over nested values.
   */
  private static final class WorkerState implements AutoCloseable {
    final MemoryScope scope;
    final MemoryOwner owner;
    final BufferLease lease;
    final MemorySegment region;
    final PartitionStrings strings;
    final RowBuffer[] elements;

    WorkerState(
        MemoryScope scope,
        MemoryOwner owner,
        BufferLease lease,
        PartitionStrings strings,
        RowBuffer[] elements) {
      this.scope = scope;
      this.owner = owner;
      this.lease = lease;
      this.region = lease.segment();
      this.strings = strings;
      this.elements = elements;
    }

    /** Points {@code entries[index]} at this state: one row at the region's start. */
    void locate(AggregateEntries entries, int index) {
      entries.set(index, region, 0, 1, 0, strings);
      entries.defineElements(index, elements);
    }

    long elementBytes() {
      long total = 0;
      for (RowBuffer store : elements) {
        total += store.allocatedBytes();
      }
      return total;
    }

    @Override
    public void close() {
      RuntimeException failure = Cleanup.close(strings, null);
      for (RowBuffer store : elements) {
        failure = Cleanup.close(store, failure);
      }
      failure = Cleanup.close(lease, failure);
      failure = Cleanup.close(owner, failure);
      failure = Cleanup.close(scope, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }

  /** The worker states, the {@code DISTINCT} tables, and, after finalize, the result. */
  final class State implements OperatorSharedState {

    private final ExecutionContext context;
    private final HashTable[] distinct;
    private final AtomicReferenceArray<WorkerState> workers;
    private final AggregateEntries result = new AggregateEntries(1);
    private final AggregateEntries source = new AggregateEntries(1);
    private boolean finalized;

    State(ExecutionContext context, HashTable[] distinct) {
      this.context = context;
      this.distinct = distinct;
      this.workers = new AtomicReferenceArray<>(context.workerSlots());
    }

    /** Leases worker {@code index}'s zeroed state entry in its own {@code SINK} scope. */
    WorkerState open(int index) {
      MemoryScope scope =
          context
              .queryScope()
              .createChild("simple-aggregate-" + id + "-worker-" + index, ScopeRole.SINK);
      MemoryOwner owner = null;
      BufferLease lease = null;
      PartitionStrings strings = null;
      RowBuffer[] elements = new RowBuffer[elementLayouts.size()];
      try {
        ScratchBuffers.Allocation state =
            ScratchBuffers.allocate(Math.max(1, stateBytes), context.governor(), scope);
        owner = state.owner();
        lease = state.lease();
        strings = stringState ? new PartitionStrings(context.governor(), scope) : null;
        for (int g = 0; g < elements.length; g++) {
          elements[g] =
              RowBuffer.forHashTable(
                  elementLayouts.get(g), context.governor(), scope, ELEMENT_STORE_ROWS);
        }
        return new WorkerState(scope, owner, lease, strings, elements);
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(strings, null);
        for (RowBuffer store : elements) {
          cleanup = Cleanup.close(store, cleanup);
        }
        cleanup = Cleanup.close(lease, cleanup);
        cleanup = Cleanup.close(owner, cleanup);
        cleanup = Cleanup.close(scope, cleanup);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }

    void publish(int index, WorkerState state) {
      if (finalized || !workers.compareAndSet(index, null, state)) {
        throw new IllegalStateException(
            "worker " + index + " published twice into simple aggregate " + id);
      }
    }

    /**
     * Combines every worker state into the first, then applies each {@code DISTINCT} table's
     * distinct, non-null arguments one partition at a time, releasing each partition after.
     */
    @Override
    public void finalizeState() {
      if (finalized) {
        throw new IllegalStateException("simple aggregate " + id + " finalized twice");
      }
      finalized = true;
      WorkerState first = null;
      for (int w = 0; w < workers.length(); w++) {
        WorkerState state = workers.get(w);
        if (state == null) {
          continue;
        }
        if (first == null) {
          first = state;
          first.locate(result, 0);
          continue;
        }
        state.locate(source, 0);
        for (AggregateSpec aggregate : aggregates) {
          if (!aggregate.distinct()) {
            aggregate.function().combine(result, 0, source, 0);
          }
        }
      }
      source.clear();
      if (first == null) {
        throw new IllegalStateException("simple aggregate " + id + " has no worker state");
      }
      long bytes =
          first.owner.size()
              + (first.strings == null ? 0 : first.strings.allocatedBytes())
              + first.elementBytes();
      MemoryScope merges =
          context.queryScope().createChild("simple-aggregate-" + id + "-merge", ScopeRole.SINK);
      QueryProfile.DistinctState footprint = QueryProfile.DistinctState.EMPTY;
      boolean anyDistinct = false;
      long duplicates = 0;
      try {
        for (int a = 0; a < aggregates.length; a++) {
          HashTable table = distinct[a];
          if (table == null) {
            continue;
          }
          table.finalizeRuns();
          bytes += table.bytes();
          footprint = footprint.plus(table.footprint());
          anyDistinct = true;
          for (int p = 0; p < table.partitionCount(); p++) {
            if (table.partitionRows(p) == 0) {
              continue;
            }
            if (context.isCancelled()) {
              throw QueryExecutionException.cancelled(id, QueryExecutionException.NO_OPERATOR);
            }
            NestedValues[] nested = table.newNestedKeys(context.governor());
            try (AggregateMerge merge =
                new AggregateMerge(
                    table.partitionRows(p), false, nested, context.governor(), merges)) {
              merge.applyDistinct(table, p, 0, aggregates[a].function(), null, null, result);
              duplicates += merge.duplicates();
            } finally {
              RuntimeException failure = HashTable.closeNestedKeys(nested, null);
              if (failure != null) {
                throw failure;
              }
            }
            table.releasePartition(p);
          }
        }
      } finally {
        merges.close();
      }
      context.profile().add(QueryProfile.Metric.AGGREGATE_STATE_BYTES, id, bytes);
      if (anyDistinct) {
        context.profile().recordDistinctState(id, footprint);
        context.profile().add(QueryProfile.Metric.AGGREGATE_DISTINCT_DUPLICATES, id, duplicates);
      }
      long garbage = 0;
      for (int w = 0; w < workers.length(); w++) {
        WorkerState state = workers.get(w);
        if (state != null && state.strings != null) {
          garbage += state.strings.garbageBytes();
        }
      }
      context.profile().add(QueryProfile.Metric.AGGREGATE_STRING_GARBAGE, id, garbage);
    }

    /** The finalized result entry; borrowed by the scan. */
    AggregateEntries result() {
      if (!finalized) {
        throw new IllegalStateException("simple aggregate " + id + " is not finalized");
      }
      return result;
    }

    @Override
    public void close() {
      result.clear();
      source.clear();
      RuntimeException failure = null;
      for (int w = 0; w < workers.length(); w++) {
        failure = Cleanup.close(workers.getAndSet(w, null), failure);
      }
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
    return "SimpleAggregate aggregates=" + names;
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
    private final State state;
    private final AggregateWorker aggregate;
    private final OperatorStageTap tap;
    private WorkerState own;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      this.tap = new OperatorStageTap(worker, id);
      this.state = (State) worker.execution().sharedState(id);
      AggregateWorker created =
          new AggregateWorker(
              id,
              worker,
              descriptor,
              List.<DataPos>of(),
              new KeyShape[0],
              aggregates,
              inputScope,
              state.distinct);
      try {
        this.own = state.open(worker.workerIndex());
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(created, null);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      this.aggregate = created;
      own.locate(aggregate.entries, 0);
    }

    @Override
    public void execute() {
      long start = System.nanoTime();
      try {
        while (input.getNextTuple()) {
          worker.checkCancelled(id);
          AggregateStage stage = (AggregateStage) tap.stage();
          long started = tap.start();
          int count = aggregate.prepare(null);
          if (count > 0) {
            profile.add(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, id, aggregate.tupleCount());
            aggregate.update(count, stage);
            aggregate.insertDistinct(count, stage);
            if (stage != null) {
              tap.generated(count);
            }
          }
          tap.end(started);
          profile.add(QueryProfile.Metric.BATCHES, id, 1);
        }
      } catch (QueryExecutionException failure) {
        throw failure;
      } catch (RuntimeException failure) {
        throw QueryExecutionException.failed(failure, id, worker.pipeline().id());
      } finally {
        profile.add(QueryProfile.Metric.TIME_NANOS, id, System.nanoTime() - start);
      }
    }

    @Override
    public void combine() {
      state.publish(worker.workerIndex(), own);
      own = null;
      aggregate.publishDistinct();
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      if (own != null) {
        WorkerState open = own;
        own = null;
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
