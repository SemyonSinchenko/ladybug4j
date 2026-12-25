package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.processor.testing.ScriptedCapacity;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Snapshot;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs one expression-stage region over scripted batches through a real pipeline: a scripted
 * source, the region's {@link Filter} and {@link Projection} operators built from its steps, and a
 * snapshot sink. With {@link StageBindings} the region runs on a bound stage instead, so tests can
 * compare a backend with the scalar operators on identical input.
 *
 * <p>Each batch fills every chunk's columns at a chosen buffer base (a nonzero base gives sliced,
 * unaligned views), installs a selection of any form, and may make a chunk flat at one position.
 * The sink records, per batch that reaches it, every chunk's selection form and positions and the
 * values and validity of the watched positions at the selected rows.
 *
 * <p>Lifetime: a static test fixture; every run owns its governor, scope, and scheduler.
 */
public final class RegionHarness {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private RegionHarness() {}

  /**
   * One chunk of the pipeline: whether it is flat, and the logical types of its vector slots. Slots
   * the source does not fill (projection targets) are listed in {@code outputSlots}.
   */
  public record ChunkSpec(
      boolean flat, List<LogicalTypeId> types, List<Integer> outputSlots, boolean owned) {

    public ChunkSpec {
      types = List.copyOf(types);
      outputSlots = List.copyOf(outputSlots);
    }
  }

  /**
   * One chunk of one batch: {@code rows} rows at buffer base {@code base}; for an unflat chunk a
   * selection of {@code form} over the given ascending {@code positions} (ignored for {@code ALL}),
   * for a flat chunk the selected {@code flatPosition}; and one value array per filled slot: {@code
   * Long}, {@code Integer} days, {@code Boolean}, {@code String} or its UTF-8 {@code byte[]}, a
   * {@code long[]{table, offset}} internal ID, the {@link Int128} words of a 16-byte value, or
   * {@code null}.
   */
  public record ChunkBatch(
      int rows,
      int base,
      SelectionForm form,
      int[] positions,
      int flatPosition,
      Object[][] values) {}

  /**
   * A null row whose data bytes still hold {@code garbage}, one of the other value kinds: the value
   * is written first and its validity bit cleared after, so a result must not depend on it.
   */
  public record NullOver(Object garbage) {}

  /** One scripted batch: one entry per non-owned chunk. */
  public record Batch(List<ChunkBatch> chunks) {}

  /** The scripted input and what the sink records. */
  public record Spec(
      ExpressionStageRegion region,
      List<ChunkSpec> chunks,
      List<Batch> batches,
      List<DataPos> watched) {}

  /**
   * One run: the sorted batch snapshots, the profile, the failure, the leak state, and the copies
   * other than the source's own UTF-8 growth.
   */
  public record Run(
      List<String> snapshots,
      QueryProfile profile,
      QueryExecutionException failure,
      long outstandingBytes,
      long outstandingLeases,
      long copiedBytes,
      long compactions) {}

  /** Runs {@code spec} with {@code threads} workers on {@code bindings}. */
  public static Run run(Spec spec, StageBindings bindings, int threads) {
    return run(spec, bindings, threads, -1);
  }

  /**
   * Runs {@code spec} and cancels the execution when the source produces batch {@code cancelAt}
   * (none for -1); the next pull of any operator then fails with the cancellation diagnostic.
   */
  public static Run run(Spec spec, StageBindings bindings, int threads, int cancelAt) {
    return run(spec, bindings, threads, cancelAt, ExecutionParameters.NONE);
  }

  /** {@link #run(Spec, StageBindings, int, int)} with the query parameter values {@code values}. */
  public static Run run(
      Spec spec, StageBindings bindings, int threads, int cancelAt, ExecutionParameters values) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    List<String> snapshots = Collections.synchronizedList(new ArrayList<>());
    Source source = new Source(spec);
    source.cancelAt = cancelAt;
    PhysicalPlan plan = plan(spec, source, snapshots);
    Pipeline pipeline = plan.pipelines().getFirst();
    QueryExecutionException failure = null;
    ExecutionContext context;
    try (TaskScheduler scheduler = TaskScheduler.create(threads)) {
      MemoryScope scope = MemoryScope.create("region-harness", ScopeRole.QUERY);
      context =
          ExecutionContext.create(
              noStorage(),
              governor,
              scope,
              new ExecutionOptions(threads, Duration.ofMinutes(2), Duration.ofSeconds(10))
                  .withVectorCapacity(capacity()),
              bindings,
              0,
              values);
      try {
        context.start(plan);
        try {
          new Task(plan, pipeline, context).run(scheduler);
        } finally {
          for (OperatorSharedState state : context.sharedStates()) {
            if (state != null) {
              state.close();
            }
          }
        }
      } catch (QueryExecutionException executionFailure) {
        failure = executionFailure;
      } finally {
        scope.close();
      }
    }
    List<String> sorted = new ArrayList<>(snapshots);
    sorted.sort(null);
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    return new Run(
        sorted,
        context.profile(),
        failure,
        governor.outstandingBytes(),
        metrics.leasesOutstanding(),
        metrics.totalCopiedBytes() - metrics.growCopyBytes(),
        metrics.compactions());
  }

  /**
   * The one-pipeline plan of {@code spec}: the scripted source, the region's filters and
   * projections, and the recording sink. For inspecting a region's plan, such as its code
   * generation report, without running it.
   */
  public static PhysicalPlan plan(Spec spec) {
    return plan(spec, new Source(spec), new ArrayList<>());
  }

  private static PhysicalPlan plan(Spec spec, Source source, List<String> snapshots) {
    ExpressionStageRegion region = spec.region();
    List<PhysicalOperator> chain = new ArrayList<>();
    chain.add(source);
    PhysicalOperator child = source;
    for (ExpressionStageRegion.Step step : region.steps()) {
      child =
          switch (step) {
            case ExpressionStageRegion.FilterStep filter ->
                new Filter(
                    filter.operatorId(), child, filter.predicate(), ints(filter.outputScope()));
            case ExpressionStageRegion.ProjectionStep projection ->
                new Projection(
                    projection.operatorId(),
                    child,
                    List.of("projection"),
                    projection.computed(),
                    ints(projection.discardedGroups()),
                    ints(projection.outputScope()));
          };
      chain.add(child);
    }
    Sink sink = new Sink(chain.size(), child, spec, snapshots);
    chain.add(sink);
    for (int i = 0; i < chain.size(); i++) {
      if (chain.get(i).id() != i) {
        throw new IllegalArgumentException("region operator IDs must be 1.." + (chain.size() - 2));
      }
    }
    Pipeline pipeline = new Pipeline(0, chain, List.of(), descriptor(spec), List.of(region));
    return new PhysicalPlan(sink, List.of(pipeline), chain, List.of("v"));
  }

  /**
   * A single worker over batch {@code batch} of {@code spec}, filled once, for measuring a region
   * state on the calling thread: {@link #input()} reports the same batch on every pull. Close it to
   * release the worker's chunks and scope.
   */
  public static Bench bench(Spec spec, int batch) {
    return new Bench(spec, batch);
  }

  /** See {@link #bench}. */
  public static final class Bench implements AutoCloseable {
    private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    private final MemoryScope queryScope = MemoryScope.create("region-bench", ScopeRole.QUERY);
    private final MemoryScope scope;
    private final ResultSet resultSet = ResultSet.create();
    private final WorkerContext worker;
    private final OperatorLocalState source;

    private final Spec spec;
    private final int batch;

    private Bench(Spec spec, int batch) {
      this.spec = spec;
      this.batch = batch;
      Source sourceOperator = new Source(spec);
      List<PhysicalOperator> chain = new ArrayList<>();
      chain.add(sourceOperator);
      for (ExpressionStageRegion.Step step : spec.region().steps()) {
        chain.add(new Placeholder(step.operatorId()));
      }
      Sink sink = new Sink(chain.size(), chain.getLast(), spec, new ArrayList<>());
      chain.add(sink);
      ResultSetDescriptor descriptor = descriptor(spec);
      Pipeline pipeline = new Pipeline(0, chain, List.of(), descriptor, List.of(spec.region()));
      PhysicalPlan plan = new PhysicalPlan(sink, List.of(pipeline), chain, List.of("v"));
      ExecutionContext context =
          ExecutionContext.create(
              noStorage(),
              governor,
              queryScope,
              ExecutionOptions.withThreads(1).withVectorCapacity(capacity()),
              StageBindings.NONE);
      context.start(plan);
      context.installSharedState(0, sourceOperator.createSharedState(context));
      scope = queryScope.createChild("bench-worker", ScopeRole.WORKER);
      List<DataChunk> chunks = new ArrayList<>();
      for (ResultSetDescriptor.ChunkDescriptor chunk : descriptor.chunks()) {
        if (chunk.operatorOwned()) {
          continue;
        }
        DataChunk created = DataChunk.create(capacity(), governor, scope);
        resultSet.addChunk(created);
        chunks.add(created);
        if (chunk.singleState()) {
          created.setFlatSingleValue(0);
          created.setCount(1);
        }
      }
      worker =
          new WorkerContext(
              context, pipeline, 0, scope, resultSet, chunks, new OperatorProfile(chain.size()));
      OperatorLocalState filled = sourceOperator.createLocalState(worker, null);
      List<ChunkBatch> batchChunks = spec.batches().get(batch).chunks();
      for (int c = 0; c < batchChunks.size(); c++) {
        Source.fill(
            worker.chunk(c),
            sourceOperator.vectorsOf(worker, c),
            batchChunks.get(c),
            spec.chunks().get(c));
      }
      source = filled;
    }

    /** The worker. */
    public WorkerContext worker() {
      return worker;
    }

    /**
     * An input that reports the filled batch on every pull, up to a bound: a region that drops the
     * batch pulls again, and the bound ends such a test instead of letting it spin.
     */
    public OperatorLocalState input() {
      return input(1_000_000);
    }

    /** {@link #input()} with a pull bound of {@code maxPulls}, for benchmarks. */
    public OperatorLocalState input(long maxPulls) {
      return new OperatorLocalState() {
        private long pulls;

        @Override
        public boolean getNextTuple() {
          return ++pulls <= maxPulls;
        }

        @Override
        public void close() {}
      };
    }

    /**
     * The region's scalar operator states over {@link #input()}, created as the task would: one
     * filter or projection instance per step.
     */
    public OperatorLocalState scalarState() {
      return scalarState(input());
    }

    /** {@link #scalarState()} over {@code input}. */
    public OperatorLocalState scalarState(OperatorLocalState input) {
      OperatorLocalState state = input;
      PhysicalOperator child = null;
      for (ExpressionStageRegion.Step step : spec.region().steps()) {
        PhysicalOperator operator =
            switch (step) {
              case ExpressionStageRegion.FilterStep filter ->
                  new Filter(
                      filter.operatorId(), child, filter.predicate(), ints(filter.outputScope()));
              case ExpressionStageRegion.ProjectionStep projection ->
                  new Projection(
                      projection.operatorId(),
                      child,
                      List.of("projection"),
                      projection.computed(),
                      ints(projection.discardedGroups()),
                      ints(projection.outputScope()));
            };
        state = operator.createLocalState(worker, state);
        child = operator;
      }
      return state;
    }

    /** Reinstalls the scripted batch's selections, undoing what a filter refined. */
    public void reselect() {
      List<ChunkBatch> chunks = spec.batches().get(batch).chunks();
      for (int c = 0; c < chunks.size(); c++) {
        if (!spec.chunks().get(c).flat()) {
          Source.select(worker.chunk(c), chunks.get(c));
        }
      }
    }

    /** Claims one morsel for the bench worker, advancing its morsel count. */
    public void claimMorsel() {
      worker.morsels().morselClaimed(0, 0, 0, null);
    }

    /** The bench worker's morsel count. */
    public long morselCount() {
      return worker.morselCount();
    }

    /** The governor's native allocations so far. */
    public long ownersAllocated() {
      return governor.metrics().snapshot().ownersAllocated();
    }

    @Override
    public void close() {
      source.close();
      resultSet.close();
      scope.close();
      queryScope.close();
    }
  }

  /**
   * A worker over existing {@code chunks} (borrowed, never closed here) of an execution with {@code
   * operatorCount} operator IDs, for driving a region state over hand-built batches.
   */
  public static WorkerContext workerOver(
      List<DataChunk> chunks, MemoryGovernor governor, MemoryScope scope, int operatorCount) {
    return workerOver(chunks, governor, scope, operatorCount, ExecutionParameters.NONE);
  }

  /** {@link #workerOver} for an execution whose query parameters have the values {@code values}. */
  public static WorkerContext workerOver(
      List<DataChunk> chunks,
      MemoryGovernor governor,
      MemoryScope scope,
      int operatorCount,
      ExecutionParameters values) {
    List<PhysicalOperator> chain = new ArrayList<>();
    for (int id = 0; id < operatorCount; id++) {
      chain.add(new Placeholder(id));
    }
    Pipeline pipeline =
        new Pipeline(0, chain, List.of(), new ResultSetDescriptor(List.of()), List.of());
    PhysicalPlan plan = new PhysicalPlan(chain.getLast(), List.of(pipeline), chain, List.of("v"));
    ExecutionContext context =
        ExecutionContext.create(
            noStorage(),
            governor,
            scope,
            ExecutionOptions.withThreads(1).withVectorCapacity(capacity()),
            StageBindings.NONE,
            0,
            values);
    context.start(plan);
    return new WorkerContext(
        context,
        pipeline,
        0,
        scope,
        ResultSet.create(),
        chunks,
        new OperatorProfile(operatorCount));
  }

  /** A region operator a bench never creates. */
  private record Placeholder(int id) implements PhysicalOperator {
    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.FILTER;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      throw new IllegalStateException("bench operators are not created");
    }

    @Override
    public String describe() {
      return "bench placeholder";
    }
  }

  private static int[] ints(List<Integer> values) {
    return values.stream().mapToInt(Integer::intValue).toArray();
  }

  private static ResultSetDescriptor descriptor(Spec spec) {
    List<ResultSetDescriptor.ChunkDescriptor> chunks = new ArrayList<>();
    for (int c = 0; c < spec.chunks().size(); c++) {
      ChunkSpec chunk = spec.chunks().get(c);
      List<String> names = new ArrayList<>();
      for (int v = 0; v < chunk.types().size(); v++) {
        names.add("c" + c + "." + v);
      }
      chunks.add(
          new ResultSetDescriptor.ChunkDescriptor(
              chunk.flat() && !chunk.owned(), chunk.flat(), names, chunk.types(), chunk.owned()));
    }
    return new ResultSetDescriptor(chunks);
  }

  private static Transaction noStorage() {
    return new Transaction() {
      @Override
      public Snapshot snapshot() {
        throw new IllegalStateException("harness plans read no storage");
      }

      @Override
      public void close() {}
    };
  }

  static VectorLayout layout(LogicalTypeId type) {
    return switch (type) {
      case BOOL -> VectorLayout.booleanLayout(true);
      case INT64, UINT64, TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ ->
          VectorLayout.fixedWidth(8, true);
      case DATE, INT32, UINT32 -> VectorLayout.fixedWidth(4, true);
      case INT16, UINT16 -> VectorLayout.fixedWidth(2, true);
      case INT8, UINT8 -> VectorLayout.fixedWidth(1, true);
      case DOUBLE -> VectorLayout.fixedWidth(8, true);
      case FLOAT -> VectorLayout.fixedWidth(4, true);
      case INT128, UINT128, INTERVAL -> VectorLayout.fixedWidth(16, true);
      case STRING -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId(true);
      default -> throw new IllegalArgumentException("no harness layout for " + type);
    };
  }

  /** Scripted batches claimed by workers in order. */
  private static final class Source implements PhysicalOperator {
    private final Spec spec;
    int cancelAt = -1;

    Source(Spec spec) {
      this.spec = spec;
    }

    @Override
    public int id() {
      return 0;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    private static final class Claims implements OperatorSharedState {
      final AtomicInteger next = new AtomicInteger();
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new Claims();
    }

    /** The source-filled vectors of chunk {@code c}, as created for {@code worker}. */
    ValueVector[] vectorsOf(WorkerContext worker, int c) {
      ChunkSpec chunkSpec = spec.chunks().get(c);
      DataChunk chunk = worker.chunk(c);
      ValueVector[] filled = new ValueVector[chunkSpec.types().size()];
      for (int slot = 0; slot < filled.length; slot++) {
        if (!chunkSpec.outputSlots().contains(slot)) {
          filled[slot] = chunk.vector(slot);
        }
      }
      return filled;
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      AtomicInteger next = ((Claims) worker.execution().sharedState(0)).next;
      List<ValueVector[]> vectors = new ArrayList<>();
      for (int c = 0; c < spec.chunks().size(); c++) {
        ChunkSpec chunkSpec = spec.chunks().get(c);
        if (chunkSpec.owned()) {
          vectors.add(new ValueVector[0]);
          continue;
        }
        DataChunk chunk = worker.chunk(c);
        ValueVector[] filled = new ValueVector[chunkSpec.types().size()];
        for (int slot = 0; slot < filled.length; slot++) {
          if (chunkSpec.outputSlots().contains(slot)) {
            continue;
          }
          filled[slot] =
              ValueVector.allocate(
                  layout(chunkSpec.types().get(slot)),
                  chunk.capacity(),
                  chunk.state(),
                  worker.governor(),
                  worker.scope());
          chunk.setVector(slot, filled[slot]);
        }
        vectors.add(filled);
      }
      return new StreamingState(0, worker) {
        @Override
        public boolean next() {
          int batch = next.getAndIncrement();
          if (batch >= spec.batches().size()) {
            return false;
          }
          if (cancelAt >= 0 && batch > cancelAt) {
            // A batch after the cancelling one is handed out only once the flag is raised, so a
            // worker that passed its cancellation check earlier holds at most this one batch,
            // however long the cancelling worker is descheduled.
            awaitCancelled(worker.execution());
          }
          List<ChunkBatch> chunks = spec.batches().get(batch).chunks();
          for (int c = 0; c < chunks.size(); c++) {
            fill(worker.chunk(c), vectors.get(c), chunks.get(c), spec.chunks().get(c));
          }
          if (batch == cancelAt) {
            worker.execution().cancel();
          }
          return true;
        }
      };
    }

    private static void awaitCancelled(ExecutionContext execution) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (!execution.isCancelled() && System.nanoTime() < deadline) {
        LockSupport.parkNanos(50_000);
      }
    }

    private static void fill(
        DataChunk chunk, ValueVector[] vectors, ChunkBatch batch, ChunkSpec spec) {
      int rows = batch.rows();
      chunk.reset(rows);
      for (int slot = 0; slot < vectors.length; slot++) {
        ValueVector vector = vectors[slot];
        if (vector == null) {
          continue;
        }
        LogicalTypeId type = spec.types().get(slot);
        Object[] values = batch.values()[slot];
        if (type == LogicalTypeId.STRING) {
          vector.resetForReuse();
          for (int row = 0; row < batch.base(); row++) {
            vector.appendUtf8(row, new byte[0]);
          }
          for (int row = 0; row < rows; row++) {
            Object value = values[row];
            Object written = value instanceof NullOver over ? over.garbage() : value;
            byte[] bytes =
                switch (written) {
                  case null -> new byte[0];
                  case byte[] encoded -> encoded;
                  default -> ((String) written).getBytes(StandardCharsets.UTF_8);
                };
            vector.appendUtf8(batch.base() + row, bytes);
          }
        }
        vector.setBaseAndCount(batch.base(), rows);
        vector.openWriteView(0, rows).fillAllValid();
        for (int row = 0; row < rows; row++) {
          Object value = values[row];
          if (value instanceof NullOver over) {
            write(vector, row, over.garbage());
            vector.setNull(row);
          } else {
            write(vector, row, value);
          }
        }
      }
      if (spec.flat()) {
        chunk.setFlatSingleValue(batch.flatPosition());
        chunk.setCount(1);
        return;
      }
      select(chunk, batch);
    }

    private static void write(ValueVector vector, int row, Object value) {
      switch (value) {
        case null -> vector.setNull(row);
        case byte[] ignored -> {}
        case Long l -> vector.setLong(row, l);
        case Integer i -> vector.setInt(row, i);
        case Short v -> vector.setShort(row, v);
        case Byte v -> vector.setByte(row, v);
        case Double v -> vector.setDouble(row, v);
        case Float v -> vector.setFloat(row, v);
        case Boolean b -> vector.setBoolean(row, b);
        case Int128 words -> vector.setInt128(row, words.low(), words.high());
        case String ignored -> {}
        case long[] id -> vector.openWriteView(row, row + 1).setId(0, id[0], id[1]);
        default -> throw new IllegalArgumentException("no harness value " + value.getClass());
      }
    }

    /** Installs the batch's selection over its rows. */
    static void select(DataChunk chunk, ChunkBatch batch) {
      int rows = batch.rows();
      SelectionWriter writer = chunk.selectionWriter();
      switch (batch.form()) {
        case ALL -> chunk.selectAll(rows);
        case INDEXED -> {
          MemorySegment out = writer.beginIndexed(rows, batch.positions().length);
          for (int i = 0; i < batch.positions().length; i++) {
            out.set(INT_LE, (long) i << 2, batch.positions()[i]);
          }
          writer.publishIndexed(batch.positions().length);
        }
        case BITMASK -> {
          MemorySegment out = writer.beginBitmask(rows);
          for (int position : batch.positions()) {
            long offset = (long) (position >>> 6) << 3;
            out.set(LONG_LE, offset, out.get(LONG_LE, offset) | 1L << position);
          }
          writer.publishBitmask();
        }
      }
    }

    @Override
    public String describe() {
      return "harness source";
    }
  }

  /** Records one snapshot per batch it receives. */
  private static final class Sink implements PhysicalOperator {
    private final int id;
    private final PhysicalOperator child;
    private final Spec spec;
    private final List<String> snapshots;

    Sink(int id, PhysicalOperator child, Spec spec, List<String> snapshots) {
      this.id = id;
      this.child = child;
      this.spec = spec;
      this.snapshots = snapshots;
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

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      SelectionCursor cursor = new SelectionCursor();
      return new io.github.semyonsinchenko.ladybug4j.processor.Sink() {
        @Override
        public void execute() {
          while (input.getNextTuple()) {
            snapshots.add(snapshot(worker, cursor));
          }
        }

        @Override
        public void combine() {}

        @Override
        public void close() {}
      };
    }

    private String snapshot(WorkerContext worker, SelectionCursor cursor) {
      StringBuilder out = new StringBuilder();
      out.append("multiplicity=").append(worker.resultSet().multiplicity());
      List<DataChunk> chunks = worker.chunks();
      for (int c = 0; c < chunks.size(); c++) {
        DataChunk chunk = chunks.get(c);
        out.append(" | c")
            .append(c)
            .append(' ')
            .append(chunk.state().domainState())
            .append('/')
            .append(chunk.state().selection().form())
            .append(positions(chunk, cursor));
      }
      for (DataPos watched : spec.watched()) {
        DataChunk chunk = chunks.get(watched.chunkPosition());
        ValueVector vector = chunk.vector(watched.vectorPosition());
        out.append(" | ")
            .append(watched.chunkPosition())
            .append(':')
            .append(watched.vectorPosition());
        out.append(" [");
        cursor.reset(chunk.state().selection());
        boolean first = true;
        for (int row = cursor.next(); row >= 0; row = cursor.next()) {
          out.append(first ? "" : ",").append(render(vector, row));
          first = false;
        }
        out.append(']');
      }
      return out.toString();
    }

    private static String positions(DataChunk chunk, SelectionCursor cursor) {
      StringBuilder out = new StringBuilder("[");
      cursor.reset(chunk.state().selection());
      boolean first = true;
      for (int row = cursor.next(); row >= 0; row = cursor.next()) {
        out.append(first ? "" : ",").append(row);
        first = false;
      }
      return out.append(']').toString();
    }

    private static String render(ValueVector vector, int row) {
      if (vector.isNull(row)) {
        return "null";
      }
      return switch (vector.layout().form()) {
        case BOOLEAN -> String.valueOf(vector.getBoolean(row));
        case FIXED_WIDTH ->
            switch (vector.layout().byteWidth()) {
              case 1 -> String.valueOf(vector.getByte(row));
              case 2 -> String.valueOf(vector.getShort(row));
              case 4 -> String.valueOf(vector.getInt(row));
              case 16 ->
                  vector.int128High(row) + ":" + Long.toUnsignedString(vector.int128Low(row));
              default -> String.valueOf(vector.getLong(row));
            };
        default -> "?";
      };
    }

    @Override
    public String describe() {
      return "snapshot sink";
    }
  }

  /** The batch capacity of harness chunks and executions: {@link ScriptedCapacity#rows()}. */
  public static int capacity() {
    return ScriptedCapacity.rows();
  }
}
