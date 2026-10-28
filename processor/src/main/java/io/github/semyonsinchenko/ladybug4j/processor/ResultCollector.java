package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The materializing sink: native {@code ResultCollector} ({@code
 * src/processor/operator/result_collector.cpp}), at the root of every plan and under a flat-column
 * accumulate. Each worker appends every batch into a worker-local {@link RowBuffer}: the factorized
 * tuple (the cross product of the selected rows of the groups in scope) is expanded, {@code
 * multiplicity} times, into flat rows. This is the only flattening sink of the stage; every
 * expanded row is counted as a flattened row and every byte as a {@code RESULT} copy.
 *
 * <p>{@code combine} hands the worker's table to the shared state by worker index; {@code finalize}
 * fixes the table order (worker order: with one worker, morsel order then batch order). At success
 * the root collector's buffers move to a {@code RESULT} scope inside a {@link CollectedTable}; an
 * accumulate's table stays in the query scope for its dependent scan.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); worker tables live in per-worker
 * {@code SINK} scopes under the query scope.
 */
public final class ResultCollector implements PhysicalOperator {

  private static final int BLOCK = Limits.DEFAULT_VECTOR_CAPACITY;

  private final int id;
  private final PhysicalOperator child;
  private final boolean root;
  private final List<String> names;
  private final List<LogicalTypeId> types;
  private final List<VectorLayout> layouts;
  private final List<DataPos> payloads;
  private final int[] expandedChunks;
  private final ResultSetDescriptor descriptor;
  private final int hash;

  ResultCollector(
      int id,
      PhysicalOperator child,
      boolean root,
      List<String> names,
      List<LogicalTypeId> types,
      List<DataPos> payloads,
      int[] expandedChunks,
      ResultSetDescriptor descriptor) {
    this.id = id;
    this.child = child;
    this.root = root;
    this.names = List.copyOf(names);
    this.types = List.copyOf(types);
    List<VectorLayout> resolved = new ArrayList<>(types.size());
    for (LogicalTypeId type : types) {
      resolved.add(VectorLayouts.of(type));
    }
    this.layouts = List.copyOf(resolved);
    this.payloads = List.copyOf(payloads);
    this.expandedChunks = expandedChunks.clone();
    this.descriptor = descriptor;
    this.hash = 31 * id + PhysicalOperatorType.RESULT_COLLECTOR.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.RESULT_COLLECTOR;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public boolean isSink() {
    return true;
  }

  /** Whether this collector hands its rows to the client rather than to a dependent scan. */
  public boolean isRoot() {
    return root;
  }

  /** The sink's result-set descriptor: one chunk per group of its input schema. */
  public ResultSetDescriptor descriptor() {
    return descriptor;
  }

  List<String> names() {
    return names;
  }

  List<LogicalTypeId> types() {
    return types;
  }

  List<VectorLayout> layouts() {
    return layouts;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new Shared(context.options().maxThreads());
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return new LocalState(worker, input);
  }

  @Override
  public String describe() {
    return (root ? "root" : "accumulate")
        + " columns="
        + names
        + " payloads="
        + PhysicalPlan.positions(payloads)
        + " expand="
        + java.util.Arrays.toString(expandedChunks);
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  /** The worker tables of one execution, by worker index, and their finalized order. */
  final class Shared implements OperatorSharedState {

    private final AtomicReferenceArray<RowBuffer> tables;
    private List<RowBuffer> finalized = List.of();
    private boolean transferred;
    private boolean closed;

    Shared(int workers) {
      this.tables = new AtomicReferenceArray<>(workers);
    }

    void publish(int worker, RowBuffer table) {
      if (!tables.compareAndSet(worker, null, table)) {
        throw new IllegalStateException(
            "worker " + worker + " combined twice into collector " + id);
      }
    }

    @Override
    public void finalizeState() {
      List<RowBuffer> ordered = new ArrayList<>();
      for (int i = 0; i < tables.length(); i++) {
        RowBuffer table = tables.get(i);
        if (table != null) {
          ordered.add(table);
        }
      }
      finalized = List.copyOf(ordered);
    }

    /** The finalized worker tables in worker order. */
    List<RowBuffer> finalized() {
      return finalized;
    }

    /**
     * Moves every finalized table's buffers into a new {@code RESULT} scope and returns them as a
     * client result; all-or-nothing.
     */
    CollectedTable transferResult() {
      MemoryScope resultScope = MemoryScope.create("query-result-" + id, ScopeRole.RESULT);
      List<BufferLease> retains = new ArrayList<>();
      try {
        for (RowBuffer table : finalized) {
          List<BufferLease> moved = table.scope().transferToResult(resultScope);
          retains.addAll(moved);
          Map<Long, BufferLease> byAllocation = new HashMap<>();
          for (BufferLease retain : moved) {
            byAllocation.put(retain.allocationId(), retain);
          }
          table.adoptResultRetains(byAllocation);
          table.scope().close();
        }
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = null;
        for (BufferLease retain : retains) {
          cleanup = Cleanup.close(retain, cleanup);
        }
        cleanup = Cleanup.close(resultScope, cleanup);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      transferred = true;
      return new CollectedTable(names, types, finalized, resultScope, retains);
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
      if (transferred) {
        return;
      }
      RuntimeException failure = null;
      for (int i = 0; i < tables.length(); i++) {
        RowBuffer table = tables.get(i);
        if (table != null) {
          failure = Cleanup.close(table, failure);
          failure = Cleanup.close(table.scope(), failure);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  private final class LocalState implements Sink {

    private final WorkerContext worker;
    private final OperatorLocalState input;
    private final OperatorProfile profile;
    private final Shared shared;
    private final DataChunk[] payloadChunks;
    private final int[] chunkOf;
    private final DataChunk[] expanded;
    private final int[][] selected;
    private final int[] selectedCounts;
    private final int[][] blockPositions;
    private final int[] odometer;
    private final VectorView[] views;
    private final SelectionCursor cursor = new SelectionCursor();
    private final int[] payloadVector;
    private final MemoryScope sinkScope;
    private RowBuffer table;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      this.shared = (Shared) worker.execution().sharedState(id);
      this.expanded = new DataChunk[expandedChunks.length];
      this.selected = new int[expandedChunks.length][];
      this.selectedCounts = new int[expandedChunks.length];
      this.blockPositions = new int[expandedChunks.length][BLOCK];
      this.odometer = new int[expandedChunks.length];
      for (int i = 0; i < expandedChunks.length; i++) {
        expanded[i] = worker.chunk(expandedChunks[i]);
        selected[i] = new int[expanded[i].capacity()];
      }
      this.payloadChunks = new DataChunk[payloads.size()];
      this.chunkOf = new int[payloads.size()];
      this.payloadVector = new int[payloads.size()];
      for (int c = 0; c < payloads.size(); c++) {
        DataPos position = payloads.get(c);
        payloadChunks[c] = worker.chunk(position.chunkPosition());
        payloadVector[c] = position.vectorPosition();
        chunkOf[c] = indexOf(expandedChunks, position.chunkPosition());
        if (chunkOf[c] < 0) {
          throw new IllegalStateException(
              "collector " + id + " payload " + names.get(c) + " is outside the expanded groups");
        }
      }
      this.views = new VectorView[payloads.size()];
      this.sinkScope =
          worker
              .execution()
              .queryScope()
              .createChild("collector-" + id + "-worker-" + worker.workerIndex(), ScopeRole.SINK);
      RowBuffer buffer;
      try {
        buffer = new RowBuffer(layouts, worker.governor(), sinkScope);
      } catch (RuntimeException | Error failure) {
        try {
          sinkScope.close();
        } catch (RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
        throw failure;
      }
      this.table = buffer;
    }

    private static int indexOf(int[] values, int value) {
      for (int i = 0; i < values.length; i++) {
        if (values[i] == value) {
          return i;
        }
      }
      return -1;
    }

    @Override
    public void execute() {
      long start = System.nanoTime();
      try {
        while (input.getNextTuple()) {
          worker.checkCancelled(id);
          append();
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

    private void append() {
      long tuples = 1;
      for (int i = 0; i < expanded.length; i++) {
        DataChunkState state = expanded[i].state();
        if (state.domainState() == DataChunkState.DomainState.FLAT) {
          selected[i][0] = state.selection().lastPosition();
          selectedCounts[i] = 1;
        } else {
          cursor.reset(state.selection());
          int count = 0;
          for (int position = cursor.next(); position >= 0; position = cursor.next()) {
            selected[i][count++] = position;
          }
          selectedCounts[i] = count;
        }
        tuples = MemorySizes.checkedMultiply(tuples, selectedCounts[i]);
      }
      if (tuples == 0) {
        return;
      }
      for (int c = 0; c < views.length; c++) {
        views[c] = payloadChunks[c].vector(payloadVector[c]).view();
      }
      long multiplicity = worker.resultSet().multiplicity();
      long before = table.copiedBytes();
      for (long copy = 0; copy < multiplicity; copy++) {
        appendExpanded(tuples);
      }
      long rows = MemorySizes.checkedMultiply(tuples, multiplicity);
      profile.add(QueryProfile.Metric.OUTPUT_ROWS, id, rows);
      profile.add(QueryProfile.Metric.FLATTENED_ROWS, id, rows);
      profile.add(QueryProfile.Metric.BYTES_COPIED, id, table.copiedBytes() - before);
    }

    /** Appends the cross product of the selected positions in blocks, last group fastest. */
    private void appendExpanded(long tuples) {
      java.util.Arrays.fill(odometer, 0);
      long remaining = tuples;
      while (remaining > 0) {
        int block = (int) Math.min(BLOCK, remaining);
        for (int row = 0; row < block; row++) {
          for (int i = 0; i < expanded.length; i++) {
            blockPositions[i][row] = selected[i][odometer[i]];
          }
          for (int i = expanded.length - 1; i >= 0; i--) {
            if (++odometer[i] < selectedCounts[i]) {
              break;
            }
            odometer[i] = 0;
          }
        }
        table.append(views, chunkOf, blockPositions, block);
        remaining -= block;
      }
    }

    @Override
    public void combine() {
      shared.publish(worker.workerIndex(), table);
      table = null;
    }

    @Override
    public void close() {
      if (table != null) {
        RuntimeException failure = Cleanup.close(table, null);
        table = null;
        failure = Cleanup.close(sinkScope, failure);
        if (failure != null) {
          throw failure;
        }
      }
    }
  }
}
