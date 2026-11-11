package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.ReadSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The materializing sink: native {@code ResultCollector} ({@code
 * src/processor/operator/result_collector.cpp}), at the root of every plan and under a flat-column
 * accumulate. Each worker appends every batch into a worker-local {@link RowBuffer}: the factorized
 * tuple (the cross product of the selected rows of the groups in scope) is expanded, {@code
 * multiplicity} times, into flat rows. This is the only flattening sink of the stage; every
 * expanded row is counted as a flattened row and every byte as a {@code RESULT} copy.
 *
 * <p>The root collector streams: each worker fills a {@link ResultBatch} reserved by the
 * execution's {@link ResultHolder} and publishes it to the stream's hand-off when it reaches {@link
 * #RESULT_BATCH_ROWS} rows, when a string column passes {@link #RESULT_BATCH_STRING_BYTES} bytes,
 * and when the worker's morsels run out. The checks run at block boundaries of the expansion, so a
 * string column can pass the byte bound by at most one block. A new batch starts at the previous
 * batch's capacity, so only a worker's first batch grows its fixed-width columns. When the hand-off
 * is full, the worker keeps the full batch and the expansion's position and parks; it resumes
 * there. Before a batch is handed off, the worker validates the database file's checkpoint
 * fingerprint, after every read that contributed to the batch; a batch validated once is never
 * validated again when it is re-offered after a park, and a batch whose validation fails is never
 * published.
 *
 * <p>An accumulate's {@code combine} hands the worker's table to the shared state by worker index;
 * {@code finalize} fixes the table order (worker order: with one worker, morsel order then batch
 * order), and the tables stay in the query scope for the dependent scan.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); accumulate tables live in per-worker
 * {@code SINK} scopes under the query scope, result batches in the result's {@code RESULT} scope.
 */
public final class ResultCollector implements PhysicalOperator, RowBufferSource {

  private static final int BLOCK = Limits.DEFAULT_VECTOR_CAPACITY;

  /** The maximum rows of a result batch. */
  static final int RESULT_BATCH_ROWS = 16_384;

  /** The string bytes of one column after which a result batch is published. */
  static final long RESULT_BATCH_STRING_BYTES = 8L << 20;

  private final int id;
  private final PhysicalOperator child;
  private final boolean root;
  private final List<String> names;
  private final List<LogicalType> types;
  private final List<LogicalTypeId> typeIds;
  private final List<VectorLayout> layouts;
  private final List<DataPos> payloads;
  private final int[] expandedChunks;
  private final ResultSetDescriptor descriptor;
  private final int hash;

  /**
   * A collector of scalar columns of {@code types}; a nested ID has no complete type and fails
   * here.
   *
   * @throws IllegalArgumentException for a nested or decimal type ID, which needs its complete type
   */
  ResultCollector(
      int id,
      PhysicalOperator child,
      boolean root,
      List<String> names,
      List<LogicalTypeId> types,
      List<DataPos> payloads,
      int[] expandedChunks,
      ResultSetDescriptor descriptor) {
    this(
        id,
        child,
        root,
        names,
        scalarTypes(types),
        payloads,
        expandedChunks,
        descriptor,
        new boolean[types.size()]);
  }

  /**
   * A collector of columns of the complete logical types {@code types}. A nested column's layout is
   * the structural layout of its complete type ({@link NestedVectors#layoutOf}); the collector
   * gathers its selected rows once into canonical base-zero result storage through the shared
   * nested operations, counting every descendant byte as a {@code RESULT} copy.
   */
  static ResultCollector withTypes(
      int id,
      PhysicalOperator child,
      boolean root,
      List<String> names,
      List<LogicalType> types,
      List<DataPos> payloads,
      int[] expandedChunks,
      ResultSetDescriptor descriptor) {
    return withTypes(
        id,
        child,
        root,
        names,
        types,
        payloads,
        expandedChunks,
        descriptor,
        new boolean[types.size()]);
  }

  /**
   * {@link #withTypes} whose internal-ID columns are nullable where {@code nullableIds} says so: an
   * optional match's null extension reaches an accumulate or the result (change 116).
   */
  static ResultCollector withTypes(
      int id,
      PhysicalOperator child,
      boolean root,
      List<String> names,
      List<LogicalType> types,
      List<DataPos> payloads,
      int[] expandedChunks,
      ResultSetDescriptor descriptor,
      boolean[] nullableIds) {
    return new ResultCollector(
        id,
        child,
        root,
        names,
        types.toArray(new LogicalType[0]),
        payloads,
        expandedChunks,
        descriptor,
        nullableIds);
  }

  private ResultCollector(
      int id,
      PhysicalOperator child,
      boolean root,
      List<String> names,
      LogicalType[] types,
      List<DataPos> payloads,
      int[] expandedChunks,
      ResultSetDescriptor descriptor,
      boolean[] nullableIds) {
    this.id = id;
    this.child = child;
    this.root = root;
    this.names = List.copyOf(names);
    this.types = List.of(types);
    List<LogicalTypeId> ids = new ArrayList<>(types.length);
    List<VectorLayout> resolved = new ArrayList<>(types.length);
    for (int i = 0; i < types.length; i++) {
      ids.add(types[i].id());
      VectorLayout layout = layoutOf(types[i]);
      resolved.add(
          nullableIds[i] && layout.form() == VectorLayout.Form.INTERNAL_ID
              ? VectorLayout.internalId(true)
              : layout);
    }
    this.typeIds = List.copyOf(ids);
    this.layouts = List.copyOf(resolved);
    this.payloads = List.copyOf(payloads);
    this.expandedChunks = expandedChunks.clone();
    this.descriptor = descriptor;
    this.hash = 31 * id + PhysicalOperatorType.RESULT_COLLECTOR.stableCode();
  }

  private static LogicalType[] scalarTypes(List<LogicalTypeId> types) {
    LogicalType[] complete = new LogicalType[types.size()];
    for (int c = 0; c < complete.length; c++) {
      complete[c] = LogicalType.of(types.get(c));
    }
    return complete;
  }

  /** The scalar layout of the type's ID, as the storage decoders produce, or the nested layout. */
  static VectorLayout layoutOf(LogicalType type) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> NestedVectors.layoutOf(type);
      case LogicalType.ArrayTypeInfo array -> NestedVectors.layoutOf(type);
      case LogicalType.StructTypeInfo struct ->
          type.id() == LogicalTypeId.STRUCT
                  || type.id() == LogicalTypeId.UNION
                  || type.id() == LogicalTypeId.NODE
                  || type.id() == LogicalTypeId.REL
                  || type.id() == LogicalTypeId.RECURSIVE_REL
              ? NestedVectors.layoutOf(type)
              : VectorLayouts.of(type.id());
      case LogicalType.DecimalTypeInfo decimal -> VectorLayout.forPhysicalType(type.physicalType());
      case LogicalType.None none -> VectorLayouts.of(type.id());
    };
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

  @Override
  public List<String> names() {
    return names;
  }

  /** The output column type IDs. */
  List<LogicalTypeId> types() {
    return typeIds;
  }

  @Override
  public PhysicalOperator producer() {
    return this;
  }

  /** The complete result column types. */
  List<LogicalType> logicalTypes() {
    return types;
  }

  @Override
  public List<VectorLayout> layouts() {
    return layouts;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return root ? new RootShared(context) : new Shared(context.options().maxThreads());
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return root ? new RootSink(worker, input) : new LocalState(worker, input);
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

  /** The root collector's shared state: the execution's result holder and the stream's hand-off. */
  final class RootShared implements OperatorSharedState {

    private final ResultHolder results;
    private final ResultHandOff<?> handOff;

    RootShared(ExecutionContext context) {
      this.results = context.results();
      this.handOff = context.handOff();
    }
  }

  /** An accumulate's worker tables of one execution, by worker index, and their finalized order. */
  final class Shared implements OperatorSharedState, RowBufferSource {

    private final AtomicReferenceArray<RowBuffer> tables;
    private List<RowBuffer> finalized = List.of();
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
    @Override
    public List<RowBuffer> finalized() {
      return finalized;
    }

    @Override
    public PhysicalOperator producer() {
      return ResultCollector.this;
    }

    @Override
    public List<VectorLayout> layouts() {
      return ResultCollector.this.layouts();
    }

    @Override
    public List<String> names() {
      return ResultCollector.this.names();
    }

    @Override
    public void close() {
      if (closed) {
        return;
      }
      closed = true;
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

  /**
   * Validates the checkpoint fingerprint of {@code snapshot}'s file into the reused {@code
   * headerScratch} and counts the validation, and a mismatch that this validation detected, under
   * {@code collectorId}.
   */
  static void validateFingerprint(
      ReadSnapshot snapshot, byte[] headerScratch, OperatorProfile profile, int collectorId) {
    profile.add(QueryProfile.Metric.FINGERPRINT_VALIDATIONS, collectorId, 1);
    try {
      snapshot.requireUnchanged(headerScratch);
    } catch (DatabaseChangedException changed) {
      if (changed.firstDetection()) {
        profile.add(QueryProfile.Metric.FINGERPRINT_MISMATCHES, collectorId, 1);
      }
      throw changed;
    }
  }

  /**
   * The resumable expansion of one input batch into flat rows: the selected positions of every
   * expanded group, the cross-product odometer, the copy of the multiplicity being appended, and
   * the rows left in that copy. It appends at most a given number of rows at a time, so the root
   * collector can cut a result batch, and park, at any block boundary.
   */
  private final class Expansion {

    private final WorkerContext worker;
    private final OperatorProfile profile;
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
    private long tuples;
    private long copiesLeft;
    private long remaining;

    Expansion(WorkerContext worker) {
      this.worker = worker;
      this.profile = worker.profile();
      this.expanded = new DataChunk[expandedChunks.length];
      this.selected = new int[expandedChunks.length][];
      this.selectedCounts = new int[expandedChunks.length];
      // Position scratch grows once per batch (selected) or per block (blockPositions).
      this.blockPositions = new int[expandedChunks.length][];
      this.odometer = new int[expandedChunks.length];
      for (int i = 0; i < expandedChunks.length; i++) {
        expanded[i] = worker.chunk(expandedChunks[i]);
        selected[i] = HeapScratch.emptyInts();
        blockPositions[i] = HeapScratch.emptyInts();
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
    }

    private static int indexOf(int[] values, int value) {
      for (int i = 0; i < values.length; i++) {
        if (values[i] == value) {
          return i;
        }
      }
      return -1;
    }

    /** Whether rows of the current input batch are still to be appended. */
    boolean pending() {
      return remaining > 0;
    }

    /**
     * Starts expanding the worker's current batch: its tuples, {@code multiplicity} times. Counts
     * the batch's output and flattened rows.
     */
    void start() {
      long count = 1;
      for (int i = 0; i < expanded.length; i++) {
        DataChunkState state = expanded[i].state();
        if (state.domainState() == DataChunkState.DomainState.FLAT) {
          selected[i] = HeapScratch.ensure(selected[i], 1, expanded[i].capacity());
          selected[i][0] = state.selection().lastPosition();
          selectedCounts[i] = 1;
        } else {
          selected[i] =
              HeapScratch.ensure(
                  selected[i], (int) state.selection().selectedCount(), expanded[i].capacity());
          cursor.reset(state.selection());
          int positions = 0;
          for (int position = cursor.next(); position >= 0; position = cursor.next()) {
            selected[i][positions++] = position;
          }
          selectedCounts[i] = positions;
        }
        count = MemorySizes.checkedMultiply(count, selectedCounts[i]);
      }
      long multiplicity = worker.resultSet().multiplicity();
      if (count == 0 || multiplicity == 0) {
        tuples = 0;
        copiesLeft = 0;
        remaining = 0;
        return;
      }
      for (int c = 0; c < views.length; c++) {
        views[c] = payloadChunks[c].vector(payloadVector[c]).view();
      }
      tuples = count;
      copiesLeft = multiplicity - 1;
      remaining = count;
      java.util.Arrays.fill(odometer, 0);
      long rows = MemorySizes.checkedMultiply(count, multiplicity);
      profile.add(QueryProfile.Metric.OUTPUT_ROWS, id, rows);
      profile.add(QueryProfile.Metric.FLATTENED_ROWS, id, rows);
    }

    /**
     * Appends at most {@code limit} rows, one block, of the cross product of the selected
     * positions, last group fastest, into {@code table}.
     */
    void appendBlock(RowBuffer table, int limit) {
      int block = (int) Math.min(Math.min(BLOCK, remaining), limit);
      for (int i = 0; i < expanded.length; i++) {
        blockPositions[i] = HeapScratch.ensure(blockPositions[i], block, BLOCK);
      }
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
      long before = table.copiedBytes();
      table.append(views, chunkOf, blockPositions, block);
      profile.add(QueryProfile.Metric.BYTES_COPIED, id, table.copiedBytes() - before);
      remaining -= block;
      if (remaining == 0 && copiesLeft > 0) {
        copiesLeft--;
        remaining = tuples;
        java.util.Arrays.fill(odometer, 0);
      }
    }
  }

  /** An accumulate's worker: appends every batch into one worker table in its sink scope. */
  private final class LocalState implements Sink {

    private final WorkerContext worker;
    private final OperatorLocalState input;
    private final OperatorProfile profile;
    private final Shared shared;
    private final Expansion expansion;
    private final MemoryScope sinkScope;
    private RowBuffer table;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      this.shared = (Shared) worker.execution().sharedState(id);
      this.expansion = new Expansion(worker);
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

    @Override
    public void execute() {
      long start = System.nanoTime();
      try {
        while (input.getNextTuple()) {
          worker.checkCancelled(id);
          expansion.start();
          while (expansion.pending()) {
            expansion.appendBlock(table, BLOCK);
          }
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

  /**
   * A root worker: fills result batches and publishes them to the stream's hand-off. {@link #run()}
   * returns {@code false} when the hand-off is full; the worker then keeps the full batch and its
   * position in the current input batch, and the next {@link #run()} publishes the held batch first
   * and continues where it stopped.
   */
  final class RootSink implements OperatorLocalState {

    private final WorkerContext worker;
    private final OperatorLocalState input;
    private final OperatorProfile profile;
    private final ResultHolder results;
    private final ResultHandOff<?> handOff;
    private final Expansion expansion;
    private final ReadSnapshot snapshot;
    private final byte[] headerScratch = new byte[NativeFormat.PAGE_SIZE];
    private ResultBatch batch;
    private ResultBatch held;
    private long nextRows = RowBuffer.INITIAL_ROWS;
    private long nextStringBytes = RowBuffer.INITIAL_STRING_BYTES;
    private boolean exhausted;
    // Per column, the worker-local nested operations its result batches borrow (null when flat).
    private final NestedValues[] nested;

    RootSink(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      RootShared shared = (RootShared) worker.execution().sharedState(id);
      this.results = shared.results;
      this.handOff = shared.handOff;
      this.expansion = new Expansion(worker);
      this.snapshot = worker.execution().snapshot();
      this.nested = new NestedValues[layouts.size()];
      for (int c = 0; c < nested.length; c++) {
        if (layouts.get(c).isNested()) {
          nested[c] = new NestedValues(layouts.get(c), worker.governor());
        }
      }
    }

    /**
     * Pulls the pipeline and publishes result batches until it is exhausted and its last batch is
     * published ({@code true}), or until a full batch does not fit the hand-off ({@code false}).
     */
    boolean run() {
      long start = System.nanoTime();
      try {
        if (held != null) {
          if (!handOff.offer(held)) {
            return false;
          }
          held = null;
        }
        if (exhausted) {
          return true;
        }
        if (batch == null) {
          batch =
              ResultBatch.start(
                  names,
                  types,
                  layouts,
                  results,
                  worker.governor().metrics(),
                  nextRows,
                  nextStringBytes,
                  nested);
        }
        while (true) {
          while (expansion.pending()) {
            RowBuffer rows = batch.rows();
            expansion.appendBlock(rows, RESULT_BATCH_ROWS - (int) rows.rows());
            if (rows.rows() == RESULT_BATCH_ROWS
                || rows.maxStringBytes() >= RESULT_BATCH_STRING_BYTES) {
              if (!publish(true)) {
                return false;
              }
            }
          }
          if (!input.getNextTuple()) {
            break;
          }
          worker.checkCancelled(id);
          if (worker.execution().remainingNanos() <= 0) {
            throw new ExecutionTimeoutException(
                "the query deadline",
                worker.execution().options().queryTimeout(),
                worker.pipeline().id());
          }
          profile.add(QueryProfile.Metric.BATCHES, id, 1);
          expansion.start();
        }
        exhausted = true;
        if (batch.rowCount() == 0) {
          RuntimeException failure = Cleanup.close(batch, null);
          batch = null;
          if (failure != null) {
            throw failure;
          }
          return true;
        }
        return publish(false);
      } catch (QueryExecutionException failure) {
        throw failure;
      } catch (RuntimeException failure) {
        throw QueryExecutionException.failed(failure, id, worker.pipeline().id());
      } finally {
        profile.add(QueryProfile.Metric.TIME_NANOS, id, System.nanoTime() - start);
      }
    }

    /**
     * Validates the database file's fingerprint, then hands the current batch to the hand-off, or
     * holds it when the hand-off is full, and starts the next batch at the current one's capacity
     * when {@code more} rows follow. Returns whether the batch was handed off. A failed validation
     * leaves the batch in place, so the worker's close releases it.
     */
    private boolean publish(boolean more) {
      validateFingerprint(snapshot, headerScratch, profile, id);
      RowBuffer rows = batch.rows();
      nextRows = Math.max(RowBuffer.INITIAL_ROWS, rows.capacity());
      nextStringBytes = Math.max(RowBuffer.INITIAL_STRING_BYTES, rows.stringCapacity());
      rows.returnLentNested();
      held = batch;
      batch = null;
      if (!handOff.offer(held)) {
        return false;
      }
      held = null;
      if (more) {
        batch =
            ResultBatch.start(
                names,
                types,
                layouts,
                results,
                worker.governor().metrics(),
                nextRows,
                nextStringBytes,
                nested);
      }
      return true;
    }

    /** The root collector streams; it is run, never pulled. */
    @Override
    public boolean getNextTuple() {
      throw new IllegalStateException("the root result collector is run, not pulled");
    }

    /** Closes the batch being filled, a held one (neither was delivered) and the nested scratch. */
    @Override
    public void close() {
      RuntimeException failure = Cleanup.close(batch, null);
      batch = null;
      failure = Cleanup.close(held, failure);
      held = null;
      for (NestedValues values : nested) {
        failure = Cleanup.close(values, failure);
      }
      if (failure != null) {
        throw failure;
      }
    }
  }
}
