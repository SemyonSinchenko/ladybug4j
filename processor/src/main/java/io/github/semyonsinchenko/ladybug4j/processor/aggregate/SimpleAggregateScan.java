package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * The ungrouped-aggregate result source: native {@code SimpleAggregateScan} ({@code
 * src/processor/operator/aggregate/simple_aggregate_scan.cpp}). It emits exactly one row, the
 * finalized results of its {@link SimpleAggregate} sink, also over empty input: then every {@code
 * COUNT} is 0 and every other aggregate is null.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); one worker emits the row.
 */
public final class SimpleAggregateScan implements PhysicalOperator {

  private final int id;
  private final SimpleAggregate child;
  private final int chunkPosition;
  private final int[] aggregateSlots;
  private final List<VectorLayout> layouts;
  private final int[] outputScope;
  private final int hash;

  public SimpleAggregateScan(
      int id,
      SimpleAggregate child,
      int chunkPosition,
      int[] aggregateSlots,
      List<VectorLayout> layouts,
      int[] outputScope) {
    this.id = id;
    this.child = child;
    this.chunkPosition = chunkPosition;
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

  @Override
  public int maxParallelism(ExecutionOptions options) {
    return 1;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    SimpleAggregate.State state =
        (SimpleAggregate.State) worker.execution().sharedState(child.id());
    DataChunk chunk = worker.chunk(chunkPosition);
    ValueVector[] vectors = VectorLayouts.install(chunk, layouts, worker);
    AggregateSpec[] aggregates = child.aggregates();
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    ListWriter[] listWriters =
        HashAggregateScan.listWriters(aggregates, vectors, aggregateSlots, worker);
    return new StreamingState(id, worker) {
      private boolean emitted;

      @Override
      public void close() {
        RuntimeException failure = null;
        for (ListWriter writer : listWriters) {
          failure = Cleanup.close(writer, failure);
        }
        if (failure != null) {
          throw failure;
        }
      }

      @Override
      public boolean next() {
        if (emitted) {
          worker.morsels().sourceExhausted();
          return false;
        }
        emitted = true;
        worker.morsels().morselClaimed(operatorId, 0, 1, null);
        AggregateEntries result = state.result();
        chunk.reset(1);
        for (int a = 0; a < aggregates.length; a++) {
          ValueVector vector = vectors[aggregateSlots[a]];
          AggregateFunction function = aggregates[a].function();
          if (listWriters[a] != null) {
            listWriters[a].bind(vector);
            function.writeList(result, 0, listWriters[a], 0);
            listWriters[a].finish();
            profile.add(
                QueryProfile.Metric.BYTES_COPIED, operatorId, listWriters[a].takeCopiedBytes());
            continue;
          }
          if (HashAggregate.stringState(aggregates[a])) {
            writeString(function, result, vector);
            continue;
          }
          function.write(result, 0, vector.openWriteView(0, 1), 0);
        }
        profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
        profile.add(QueryProfile.Metric.AGGREGATE_GROUPS, operatorId, 1);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }
    };
  }

  private static void writeString(
      AggregateFunction function, AggregateEntries result, ValueVector vector) {
    boolean isNull = function.isNull(result, 0);
    int length = isNull ? 0 : function.stringLength(result, 0);
    long cursor = vector.reserveUtf8(0, length);
    VectorView out = vector.openWriteView(0, 1);
    out.fillAllValid();
    MemorySegment data = out.data();
    if (isNull) {
      out.setNull(0);
    } else {
      function.copyString(result, 0, data, cursor);
    }
    out.offsets().set(NativeLayouts.LE_INT, ((long) out.base() + 1) << 2, (int) (cursor + length));
    vector.commitUtf8(0, 1);
  }

  @Override
  public String describe() {
    List<String> names = new ArrayList<>();
    for (AggregateSpec aggregate : child.aggregates()) {
      names.add(aggregate.name());
    }
    return "SimpleAggregateScan of #"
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
}
