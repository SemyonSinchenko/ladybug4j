package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionTimeoutException;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSetDescriptor;
import io.github.semyonsinchenko.ladybug4j.processor.Sink;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.AccumulateConsumer;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.AccumulateRun;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.AccumulatedTables;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTable;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultWriter;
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
 * <p>The root collector streams: each worker expands its rows in blocks through one writer of the
 * execution's {@link ResultFormat} (the built-in {@link ArrowResultFormat} fills {@link
 * ResultBatch}es reserved by the execution's {@link ResultHolder}) and publishes the writer's unit
 * to the stream's hand-off when the writer reports it full, after a block, and when the worker's
 * morsels run out. When the hand-off is full, the worker keeps the full unit and the expansion's
 * position and parks; it resumes there. Before a unit is handed off, the worker validates the
 * database file's checkpoint fingerprint, after every read that contributed to the unit; a unit
 * validated once is never validated again when it is re-offered after a park, and a unit whose
 * validation fails is never published.
 *
 * <p>An accumulate's {@code combine} hands the worker's table to the shared state by worker index;
 * {@code finalize} fixes the table order (worker order: with one worker, morsel order then batch
 * order), and the tables stay in the query scope for the dependent scan.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); accumulate tables live in per-worker
 * {@code SINK} scopes under the query scope, result batches in the result's {@code RESULT} scope.
 */
public final class ResultCollector implements PhysicalOperator, RowBufferSource {

  /** The maximum rows of a result batch. */
  public static final int RESULT_BATCH_ROWS = 16_384;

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

  /** An accumulate's table shape; every payload a flat column unless several groups are stored. */
  private final FactorizedTable.Shape shape;

  /** Whether this collects one arm of a union, whose rows it expands and counts. */
  private final boolean unionArm;

  private final int hash;

  /**
   * A collector of scalar columns of {@code types}; a nested ID has no complete type and fails
   * here.
   *
   * @throws IllegalArgumentException for a nested or decimal type ID, which needs its complete type
   */
  public ResultCollector(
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
        new boolean[types.size()],
        FactorizedTable.Shape.flat(types.size()),
        false);
  }

  /**
   * A collector of columns of the complete logical types {@code types}. A nested column's layout is
   * the structural layout of its complete type ({@link NestedVectors#layoutOf}); the collector
   * gathers its selected rows once into canonical base-zero result storage through the shared
   * nested operations, counting every descendant byte as a {@code RESULT} copy.
   */
  public static ResultCollector withTypes(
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
   * optional match's null extension reaches an accumulate or the result.
   */
  public static ResultCollector withTypes(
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
        nullableIds,
        FactorizedTable.Shape.flat(payloads.size()),
        false);
  }

  /**
   * The collector of one arm of a union: every row of the arm, its groups expanded into flat rows
   * and counted as flattened rows, as the root collector does.
   */
  public static ResultCollector unionArm(
      int id,
      PhysicalOperator child,
      List<String> names,
      List<LogicalType> types,
      List<DataPos> payloads,
      int[] expandedChunks,
      ResultSetDescriptor descriptor,
      boolean[] nullableIds) {
    return new ResultCollector(
        id,
        child,
        false,
        names,
        types.toArray(new LogicalType[0]),
        payloads,
        expandedChunks,
        descriptor,
        nullableIds,
        FactorizedTable.Shape.flat(payloads.size()),
        true);
  }

  /**
   * An accumulate's collector, as {@link #withTypes}, storing its payloads in tables of {@code
   * shape}: one tuple per input batch when the shape has list groups.
   */
  public static ResultCollector accumulate(
      int id,
      PhysicalOperator child,
      List<String> names,
      List<LogicalType> types,
      List<DataPos> payloads,
      int[] expandedChunks,
      ResultSetDescriptor descriptor,
      boolean[] nullableIds,
      FactorizedTable.Shape shape) {
    return new ResultCollector(
        id,
        child,
        false,
        names,
        types.toArray(new LogicalType[0]),
        payloads,
        expandedChunks,
        descriptor,
        nullableIds,
        shape,
        false);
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
      boolean[] nullableIds,
      FactorizedTable.Shape shape,
      boolean unionArm) {
    if (root && shape.listGroups() > 0) {
      throw new IllegalArgumentException("the root collector expands every tuple");
    }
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
    this.shape = shape;
    this.unionArm = unionArm;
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
  public static VectorLayout layoutOf(LogicalType type) {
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
  public List<LogicalTypeId> types() {
    return typeIds;
  }

  @Override
  public PhysicalOperator producer() {
    return this;
  }

  /** The complete result column types. */
  public List<LogicalType> logicalTypes() {
    return types;
  }

  @Override
  public List<VectorLayout> layouts() {
    return layouts;
  }

  /** An accumulate's table shape. */
  public FactorizedTable.Shape shape() {
    return shape;
  }

  @Override
  public List<VectorLayout> tableLayouts() {
    return shape.tupleLayouts(layouts);
  }

  @Override
  public List<String> tableNames() {
    return shape.tupleNames(names);
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return root ? new RootShared(context) : new Shared(context);
  }

  /**
   * An accumulate's table spills when the execution spills; a union arm's tables are read by a
   * union scan, which reads resident tables only.
   */
  @Override
  public boolean spillable(ExecutionOptions options) {
    return !root && !unionArm;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return root ? new RootSink(worker, input) : new LocalState(worker, input);
  }

  @Override
  public String describe() {
    return (root ? "root" : unionArm ? "union arm" : "accumulate")
        + " columns="
        + names
        + " payloads="
        + PhysicalPlan.positions(payloads)
        + (shape.listGroups() > 0
            ? " factorized " + shape
            : " expand=" + java.util.Arrays.toString(expandedChunks));
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  /**
   * The root collector's shared state: the execution's result holder, the stream's hand-off and the
   * execution's result format.
   */
  final class RootShared implements OperatorSharedState {

    private final ResultHolder results;
    private final ResultHandOff<?> handOff;
    private final ResultFormat format;

    RootShared(ExecutionContext context) {
      this.results = context.results();
      this.handOff = context.handOff();
      this.format = context.resultFormat();
    }
  }

  /**
   * An accumulate's worker tables of one execution, by worker index, and their finalized order.
   * When the execution spills, each worker's table is the runs of its consumer instead, published
   * at combine; the finished consumers' runs move to one archive consumer when a pass or the
   * pipeline ends, so they stay spillable while later pipelines run, until this state closes.
   */
  final class Shared implements OperatorSharedState, RowBufferSource {

    private final ExecutionContext context;
    // The accumulate's spill state; null when the execution spills nothing or for a union arm.
    final OperatorSpill spill;
    private final AtomicReferenceArray<FactorizedTable> tables;
    private final AtomicReferenceArray<List<AccumulateRun>> runs;
    private AccumulatedTables accumulated = AccumulatedTables.resident(List.of(), List.of());
    private boolean closed;

    Shared(ExecutionContext context) {
      this.context = context;
      this.spill =
          spillable(context.options()) ? OperatorSpill.of(context, id, "accumulate") : null;
      this.tables = new AtomicReferenceArray<>(context.workerSlots());
      this.runs = new AtomicReferenceArray<>(context.workerSlots());
    }

    void publish(int worker, FactorizedTable table) {
      if (!tables.compareAndSet(worker, null, table)) {
        throw new IllegalStateException(
            "worker " + worker + " combined twice into collector " + id);
      }
    }

    void publishRuns(int worker, List<AccumulateRun> workerRuns) {
      if (!runs.compareAndSet(worker, null, workerRuns)) {
        throw new IllegalStateException(
            "worker " + worker + " combined twice into collector " + id);
      }
    }

    @Override
    public void passEnded() {
      if (spill != null) {
        spill.archiveFinished();
      }
    }

    @Override
    public void finalizeState() {
      if (spill != null) {
        List<AccumulateRun> ordered = new ArrayList<>();
        for (int i = 0; i < runs.length(); i++) {
          List<AccumulateRun> workerRuns = runs.get(i);
          if (workerRuns != null) {
            ordered.addAll(workerRuns);
          }
        }
        accumulated = AccumulatedTables.spillable(ordered);
        spill.archiveFinished();
        return;
      }
      List<FactorizedTable> ordered = new ArrayList<>();
      List<RowBuffer> tupleBuffers = new ArrayList<>();
      for (int i = 0; i < tables.length(); i++) {
        FactorizedTable table = tables.get(i);
        if (table != null) {
          ordered.add(table);
          tupleBuffers.add(table.tuples());
        }
      }
      accumulated = AccumulatedTables.resident(tupleBuffers, ordered);
    }

    /** The worker tables in worker order: resident factorized tables, or spillable runs. */
    @Override
    public AccumulatedTables accumulated() {
      return accumulated;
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
      RuntimeException failure = spill == null ? null : spill.dropAll(context.profile(), null);
      for (int i = 0; i < tables.length(); i++) {
        FactorizedTable table = tables.get(i);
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
    // The rows of one appended block: the execution's vector capacity.
    private final int blockRows;
    private long tuples;
    private long copiesLeft;
    private long remaining;

    Expansion(WorkerContext worker) {
      this.worker = worker;
      this.profile = worker.profile();
      this.blockRows = worker.vectorCapacity();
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
     * the batch's output rows, and its flattened rows when {@code flattening}: the root collector
     * expands a cross product, an accumulate of one group only copies that group's rows.
     */
    void start(boolean flattening) {
      long count = select();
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
      if (flattening) {
        profile.add(QueryProfile.Metric.FLATTENED_ROWS, id, rows);
      }
    }

    /**
     * Reads the selected positions of every expanded group of the worker's current batch into
     * {@link #selected} and returns their product, the batch's tuple count without multiplicity.
     */
    long select() {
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
      return count;
    }

    /** The rows of the next {@link #appendBlock} without a smaller limit. */
    int nextBlockRows() {
      return (int) Math.min(blockRows, remaining);
    }

    /**
     * Fills {@link #blockPositions} with the next block of at most {@code limit} rows of the cross
     * product of the selected positions, last group fastest, and returns its row count.
     */
    private int nextBlock(int limit) {
      int block = (int) Math.min(Math.min(blockRows, remaining), limit);
      for (int i = 0; i < expanded.length; i++) {
        blockPositions[i] = HeapScratch.ensure(blockPositions[i], block, blockRows);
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
      return block;
    }

    /** Counts {@code block} appended rows: the next copy starts once the tuples ran out. */
    private void advance(int block) {
      remaining -= block;
      if (remaining == 0 && copiesLeft > 0) {
        copiesLeft--;
        remaining = tuples;
        java.util.Arrays.fill(odometer, 0);
      }
    }

    /** Appends the next block, at most {@code limit} rows, into {@code table}. */
    void appendBlock(RowBuffer table, int limit) {
      int block = nextBlock(limit);
      long before = table.copiedBytes();
      table.append(views, chunkOf, blockPositions, block);
      profile.add(QueryProfile.Metric.BYTES_COPIED, id, table.copiedBytes() - before);
      advance(block);
    }

    /** Appends the next block, at most the writer's room, through a result format's writer. */
    void appendBlock(ResultWriter writer) {
      int block = nextBlock(writer.room());
      long before = writer.copiedBytes();
      writer.append(views, chunkOf, blockPositions, block);
      profile.add(QueryProfile.Metric.BYTES_COPIED, id, writer.copiedBytes() - before);
      advance(block);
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
    private final TupleAppend tupleAppend;
    private FactorizedTable table;
    // The worker's spillable table when the execution spills, else null and table holds it.
    private AccumulateConsumer consumer;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      this.shared = (Shared) worker.execution().sharedState(id);
      this.expansion = new Expansion(worker);
      if (shared.spill != null) {
        this.sinkScope = null;
        this.consumer = spillingConsumer();
        this.tupleAppend = shape.listGroups() > 0 ? appender(consumer) : null;
        return;
      }
      this.sinkScope =
          worker
              .execution()
              .queryScope()
              .createChild("collector-" + id + "-worker-" + worker.workerIndex(), ScopeRole.SINK);
      FactorizedTable created = null;
      TupleAppend appender = null;
      try {
        created =
            FactorizedTable.create(
                shape, layouts, worker.governor(), sinkScope, worker.vectorCapacity());
        appender = shape.listGroups() > 0 ? new TupleAppend(worker, expansion) : null;
      } catch (RuntimeException | Error failure) {
        RuntimeException closeFailure = created == null ? null : Cleanup.close(created, null);
        closeFailure = Cleanup.close(sinkScope, closeFailure);
        if (closeFailure != null) {
          failure.addSuppressed(closeFailure);
        }
        throw failure;
      }
      this.table = created;
      this.tupleAppend = appender;
    }

    private AccumulateConsumer spillingConsumer() {
      OperatorSpill spill = shared.spill;
      int index = worker.workerIndex();
      AccumulateConsumer created =
          new AccumulateConsumer(
              new AccumulateRun.Home(spill, spill.label(index, 0), shape, layouts),
              id,
              index,
              worker.governor(),
              worker.execution().queryScope(),
              worker.vectorCapacity());
      try {
        spill.register(created);
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(created, null);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
      return created;
    }

    private TupleAppend appender(AccumulateConsumer created) {
      try {
        return new TupleAppend(worker, expansion);
      } catch (RuntimeException | Error failure) {
        RuntimeException cleanup = Cleanup.close(created, null);
        if (cleanup != null) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }

    /**
     * The table the next block goes to: with spilling, after the consumer's grant check, which may
     * seal the open table into a run and start a new one. {@code rows} bounds the rows the block
     * adds to any one buffer of the table, so the check may skip measuring while the blocks since
     * the last measurement stay within the consumer's covered rows.
     */
    FactorizedTable checkedTable(int rows) {
      if (consumer == null) {
        return table;
      }
      consumer.checkGrant(rows);
      return consumer.table();
    }

    /** Whether {@link #checkedTable(int)} may move to a new table between two blocks. */
    boolean spilling() {
      return consumer != null;
    }

    @Override
    public void execute() {
      long start = System.nanoTime();
      try {
        while (input.getNextTuple()) {
          worker.checkCancelled(id);
          if (tupleAppend != null) {
            tupleAppend.append(this);
          } else {
            expansion.start(unionArm);
            while (expansion.pending()) {
              int rows = expansion.nextBlockRows();
              expansion.appendBlock(checkedTable(rows).tuples(), rows);
            }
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
      if (consumer != null) {
        shared.publishRuns(worker.workerIndex(), consumer.finishSink());
        consumer = null;
        return;
      }
      table.flushCopies();
      shared.publish(worker.workerIndex(), table);
      table = null;
    }

    @Override
    public void close() {
      RuntimeException failure = tupleAppend == null ? null : Cleanup.close(tupleAppend, null);
      if (consumer != null) {
        // The sealed runs are the spill state's; they are dropped when the shared state closes.
        failure = Cleanup.close(consumer, failure);
        consumer = null;
      }
      if (table != null) {
        failure = Cleanup.close(table, failure);
        table = null;
        failure = Cleanup.close(sinkScope, failure);
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  /**
   * Appends each input batch of a factorized accumulate as one stored tuple: every list group's
   * selected rows once into its list buffer, then the tuple row with the flat payloads and the list
   * references, repeated for the batch's multiplicity and for the selected count of every expanded
   * group that carries no payload. A batch with an empty group stores nothing. The list references
   * go through a one-row scratch chunk, so the tuple row is an ordinary row append.
   */
  private final class TupleAppend implements AutoCloseable {

    private final WorkerContext worker;
    private final OperatorProfile profile;
    private final Expansion selection;
    private final int blockRows;

    /** Per expanded group: its list group, or -1. */
    private final int[] listGroupOf;

    /** Per expanded group: whether flat payloads are read from it. */
    private final boolean[] flatGroup;

    /** Per list group: its expanded group, its payloads, and its append arguments. */
    private final int[] listExpanded;

    private final int[][] listPayloads;
    private final VectorView[][] listViews;
    private final int[][] listChunkOf;
    private final int[][][] listPositions;

    /** The tuple row's views and positions: one array per flat expanded group, then the zeros. */
    private final VectorView[] tupleViews;

    private final int[] tupleChunkOf;
    private final int[][] tuplePositions;
    private final DataChunk references;

    TupleAppend(WorkerContext worker, Expansion selection) {
      this.worker = worker;
      this.profile = worker.profile();
      this.selection = selection;
      this.blockRows = worker.vectorCapacity();
      int groups = shape.listGroups();
      int expandedCount = expandedChunks.length;
      this.listGroupOf = new int[expandedCount];
      java.util.Arrays.fill(listGroupOf, -1);
      this.flatGroup = new boolean[expandedCount];
      this.listExpanded = new int[groups];
      this.listPayloads = new int[groups][];
      this.listViews = new VectorView[groups][];
      this.listChunkOf = new int[groups][];
      this.listPositions = new int[groups][1][];
      for (int g = 0; g < groups; g++) {
        listPayloads[g] = shape.listPayloads(g);
        int group = selection.chunkOf[listPayloads[g][0]];
        for (int payload : listPayloads[g]) {
          if (selection.chunkOf[payload] != group || listGroupOf[group] >= 0) {
            throw new IllegalStateException(
                "collector " + id + " list group " + g + " is not one input group alone");
          }
        }
        listGroupOf[group] = g;
        listExpanded[g] = group;
        listViews[g] = new VectorView[listPayloads[g].length];
        listChunkOf[g] = new int[listPayloads[g].length];
      }
      int flats = shape.flatColumns();
      this.tupleViews = new VectorView[flats + 2 * groups];
      this.tupleChunkOf = new int[tupleViews.length];
      this.tuplePositions = new int[expandedCount + 1][];
      for (int c = 0; c < flats; c++) {
        int group = selection.chunkOf[shape.flatPayload(c)];
        if (listGroupOf[group] >= 0) {
          throw new IllegalStateException(
              "collector " + id + " flat payload " + c + " lies in a list group");
        }
        flatGroup[group] = true;
        tupleChunkOf[c] = group;
        if (tuplePositions[group] == null) {
          tuplePositions[group] = new int[blockRows];
        }
      }
      for (int k = flats; k < tupleViews.length; k++) {
        tupleChunkOf[k] = expandedCount;
      }
      tuplePositions[expandedCount] = new int[blockRows];
      this.references = referenceChunk(2 * groups, worker);
    }

    private static DataChunk referenceChunk(int vectors, WorkerContext worker) {
      DataChunk chunk = DataChunk.create(1, worker.governor(), worker.scope());
      try {
        for (int k = 0; k < vectors; k++) {
          chunk.setVector(
              k,
              io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector.allocate(
                  FactorizedTable.LIST_REFERENCE,
                  1,
                  chunk.state(),
                  worker.governor(),
                  worker.scope()));
        }
        return chunk;
      } catch (RuntimeException | Error failure) {
        chunk.close();
        throw failure;
      }
    }

    /**
     * Appends the worker's current batch as one stored tuple, repeated, or nothing if empty, to the
     * tables {@code state} hands out; a seal between two blocks of repeated tuple rows appends the
     * lists again to the new table, so every table holds whole tuples with their lists.
     */
    void append(LocalState state) {
      long count = selection.select();
      if (count == 0) {
        return;
      }
      long multiplicity = worker.resultSet().multiplicity();
      long repeats = multiplicity;
      int[] counts = selection.selectedCounts;
      for (int group = 0; group < counts.length; group++) {
        if (listGroupOf[group] >= 0) {
          continue;
        }
        if (flatGroup[group]) {
          if (counts[group] != 1) {
            throw new IllegalStateException(
                "collector " + id + " reads flat payloads from a group of " + counts[group]);
          }
        } else {
          repeats = MemorySizes.checkedMultiply(repeats, counts[group]);
        }
      }
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS, id, MemorySizes.checkedMultiply(count, multiplicity));
      // A check covers the lists appended again after a seal and the next block of tuple rows.
      int listRows = 0;
      for (int g = 0; g < listPayloads.length; g++) {
        listRows = Math.max(listRows, selection.selectedCounts[listExpanded[g]]);
      }
      FactorizedTable table =
          state.checkedTable(Math.max(listRows, (int) Math.min(repeats, blockRows)));
      long before = table.copiedBytes();
      appendLists(table);
      int flats = shape.flatColumns();
      for (int c = 0; c < flats; c++) {
        int payload = shape.flatPayload(c);
        tupleViews[c] =
            selection.payloadChunks[payload].vector(selection.payloadVector[payload]).view();
      }
      while (repeats > 0) {
        int block = (int) Math.min(repeats, blockRows);
        appendTupleRows(table, block);
        repeats -= block;
        if (repeats > 0 && state.spilling()) {
          FactorizedTable next =
              state.checkedTable(Math.max(listRows, (int) Math.min(repeats, blockRows)));
          if (next != table) {
            profile.add(QueryProfile.Metric.BYTES_COPIED, id, table.copiedBytes() - before);
            table = next;
            before = table.copiedBytes();
            appendLists(table);
          }
        }
      }
      profile.add(QueryProfile.Metric.BYTES_COPIED, id, table.copiedBytes() - before);
    }

    private void appendLists(FactorizedTable table) {
      references.reset(1);
      for (int g = 0; g < listPayloads.length; g++) {
        int group = listExpanded[g];
        RowBuffer list = table.list(g);
        long start = list.rows();
        int rows = selection.selectedCounts[group];
        for (int k = 0; k < listPayloads[g].length; k++) {
          int payload = listPayloads[g][k];
          listViews[g][k] =
              selection.payloadChunks[payload].vector(selection.payloadVector[payload]).view();
        }
        listPositions[g][0] = selection.selected[group];
        list.append(listViews[g], listChunkOf[g], listPositions[g], rows);
        references.vector(2 * g).openWriteView(0, 1).setLong(0, start);
        references.vector(2 * g + 1).openWriteView(0, 1).setLong(0, rows);
      }
    }

    /** Appends {@code block} tuple rows referencing the lists {@link #appendLists} just wrote. */
    private void appendTupleRows(FactorizedTable table, int block) {
      int flats = shape.flatColumns();
      for (int k = flats; k < tupleViews.length; k++) {
        tupleViews[k] = references.vector(k - flats).view();
      }
      for (int group = 0; group < flatGroup.length; group++) {
        if (flatGroup[group]) {
          java.util.Arrays.fill(tuplePositions[group], 0, block, selection.selected[group][0]);
        }
      }
      table.tuples().append(tupleViews, tupleChunkOf, tuplePositions, block);
    }

    @Override
    public void close() {
      references.close();
    }
  }

  /**
   * A root worker: appends the expanded rows through its writer of the execution's result format
   * and hands the writer's full units to the stream's hand-off. {@link #run()} returns {@code
   * false} when the hand-off is full; the worker then keeps the full unit and its position in the
   * current input batch, and the next {@link #run()} offers the held unit first and continues where
   * it stopped.
   */
  public final class RootSink implements OperatorLocalState {

    private final WorkerContext worker;
    private final OperatorLocalState input;
    private final OperatorProfile profile;
    private final ResultHandOff<?> handOff;
    private final Expansion expansion;
    private final ResultWriter writer;
    private ResultUnit held;
    private boolean exhausted;

    RootSink(WorkerContext worker, OperatorLocalState input) {
      this.worker = worker;
      this.input = input;
      this.profile = worker.profile();
      RootShared shared = (RootShared) worker.execution().sharedState(id);
      this.handOff = shared.handOff;
      this.expansion = new Expansion(worker);
      this.writer =
          shared.format.open(
              new RootResultContext(
                  names,
                  types,
                  layouts,
                  shared.results,
                  worker.governor(),
                  worker.vectorCapacity()));
    }

    /**
     * Pulls the pipeline and hands units over until it is exhausted and its last unit is handed
     * over ({@code true}), or until a full unit does not fit the hand-off ({@code false}).
     */
    public boolean run() {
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
        while (true) {
          while (expansion.pending()) {
            expansion.appendBlock(writer);
            if (writer.full() && !publish()) {
              return false;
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
          expansion.start(true);
        }
        exhausted = true;
        return writer.rowCount() == 0 || publish();
      } catch (QueryExecutionException failure) {
        throw failure;
      } catch (RuntimeException failure) {
        throw QueryExecutionException.failed(failure, id, worker.pipeline().id());
      } finally {
        profile.add(QueryProfile.Metric.TIME_NANOS, id, System.nanoTime() - start);
      }
    }

    /**
     * Takes the writer's unit and hands it to the hand-off, or holds it when the hand-off is full.
     * Returns whether the unit was handed off.
     */
    private boolean publish() {
      held = writer.take();
      if (!handOff.offer(held)) {
        return false;
      }
      held = null;
      return true;
    }

    /** The root collector streams; it is run, never pulled. */
    @Override
    public boolean getNextTuple() {
      throw new IllegalStateException("the root result collector is run, not pulled");
    }

    /** Closes a held unit and the writer with its open unit; neither was delivered. */
    @Override
    public void close() {
      RuntimeException failure = Cleanup.close(held, null);
      held = null;
      failure = Cleanup.close(writer, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
