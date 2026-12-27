package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateSpec;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.HashAggregate;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.HashAggregateScan;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.SimpleAggregate;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.SimpleAggregateScan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.ScriptedCapacity;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test-only aggregate plans: a scripted source of factorized batches, the two-pipeline plan {@code
 * source -> HashAggregate | SimpleAggregate} then {@code scan -> root collector}, and an executor
 * returning sorted rendered rows with the profile.
 *
 * <p>Values are Java objects: {@code Long} for {@code INT64} and the timestamp types, {@code
 * Integer} days for {@code DATE}, {@code Boolean}, {@code String}, and {@code long[] {tableId,
 * offset}} for internal IDs; {@code null} is a null value.
 */
final class AggregateTestPlans {

  private static final MemorySegment EMPTY = MemorySegment.ofArray(new byte[0]);

  private AggregateTestPlans() {}

  static VectorLayout layout(LogicalTypeId type) {
    return switch (type) {
      case INT64,
          UINT64,
          SERIAL,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ ->
          VectorLayout.fixedWidth(8, true);
      case INTERVAL -> VectorLayout.fixedWidth(16, true);
      case DOUBLE -> VectorLayout.fixedWidth(8, true);
      case FLOAT -> VectorLayout.fixedWidth(4, true);
      case DATE, INT32, UINT32 -> VectorLayout.fixedWidth(4, true);
      case INT16, UINT16 -> VectorLayout.fixedWidth(2, true);
      case INT8, UINT8 -> VectorLayout.fixedWidth(1, true);
      case BOOL -> VectorLayout.booleanLayout(true);
      case STRING -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId(true);
      default -> throw new IllegalArgumentException("no test layout for " + type);
    };
  }

  /** The columns of one source chunk, flat or not in every batch. */
  record ChunkSpec(boolean flat, List<LogicalTypeId> types) {
    static ChunkSpec unflat(LogicalTypeId... types) {
      return new ChunkSpec(false, List.of(types));
    }

    static ChunkSpec flat(LogicalTypeId... types) {
      return new ChunkSpec(true, List.of(types));
    }
  }

  /**
   * One scripted batch: per chunk, its rows (one value per column) and, for a flat chunk, the
   * position it is flat at; the result set's multiplicity.
   */
  record Batch(long multiplicity, int[] flatPositions, Object[][][] chunks) {
    static Batch of(Object[][]... chunks) {
      return new Batch(1, new int[chunks.length], chunks);
    }

    Batch times(long factor) {
      return new Batch(factor, flatPositions, chunks);
    }

    Batch flatAt(int... positions) {
      return new Batch(multiplicity, positions, chunks);
    }
  }

  /** One row: its values. */
  static Object[] row(Object... values) {
    return values;
  }

  /**
   * Emits the scripted batches, one per pull through a shared counter, so several workers split
   * them; after the script it repeats it until {@code total} batches were emitted. String values
   * are encoded once, so a batch allocates no heap object per row.
   */
  static final class Source implements PhysicalOperator {
    final int id;
    final List<ChunkSpec> chunks;
    final List<Batch> batches;
    final int total;
    private final MemorySegment[][][] strings;
    // Repetition r of the batches adds (r % int64Period) * int64Stride to every INT64 value.
    private long int64Stride;
    private int int64Period = 1;
    // Whether each batch is a morsel of its own, as a storage scan reports it.
    private boolean morselPerBatch;

    Source(int id, List<ChunkSpec> chunks, List<Batch> batches, int total) {
      this.id = id;
      this.chunks = List.copyOf(chunks);
      this.batches = List.copyOf(batches);
      this.total = total;
      this.strings = new MemorySegment[batches.size()][chunks.size()][];
      for (int b = 0; b < batches.size(); b++) {
        for (int c = 0; c < chunks.size(); c++) {
          Object[][] rows = batches.get(b).chunks()[c];
          strings[b][c] = new MemorySegment[rows.length * chunks.get(c).types().size()];
          for (int r = 0; r < rows.length; r++) {
            for (int v = 0; v < rows[r].length; v++) {
              if (rows[r][v] instanceof String text) {
                strings[b][c][r * rows[r].length + v] =
                    MemorySegment.ofArray(text.getBytes(StandardCharsets.UTF_8));
              }
            }
          }
        }
      }
    }

    Source(int id, List<ChunkSpec> chunks, List<Batch> batches) {
      this(id, chunks, batches, batches.size());
    }

    /**
     * Shifts the {@code INT64} values of repetition {@code r} of the batches by {@code (r % period)
     * * stride}, so a few scripted batches yield many distinct keys without a row object each.
     */
    Source shiftingInt64(long stride, int period) {
      this.int64Stride = stride;
      this.int64Period = period;
      return this;
    }

    /** Reports every batch as a morsel of its own, so workers see morsel boundaries. */
    Source morselPerBatch() {
      this.morselPerBatch = true;
      return this;
    }

    ResultSetDescriptor descriptor() {
      List<ResultSetDescriptor.ChunkDescriptor> descriptors = new ArrayList<>();
      for (ChunkSpec chunk : chunks) {
        List<String> names = new ArrayList<>();
        for (int v = 0; v < chunk.types().size(); v++) {
          names.add("c" + descriptors.size() + "." + v);
        }
        descriptors.add(
            new ResultSetDescriptor.ChunkDescriptor(
                false, chunk.flat(), names, chunk.types(), false));
      }
      return new ResultSetDescriptor(descriptors);
    }

    @Override
    public int id() {
      return id;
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

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new TestPlans.NumberSource.Counter();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      AtomicInteger next =
          ((TestPlans.NumberSource.Counter) worker.execution().sharedState(id)).next;
      DataChunk[] dataChunks = new DataChunk[chunks.size()];
      ValueVector[][] vectors = new ValueVector[chunks.size()][];
      for (int c = 0; c < dataChunks.length; c++) {
        dataChunks[c] = worker.chunk(c);
        List<LogicalTypeId> types = chunks.get(c).types();
        vectors[c] = new ValueVector[types.size()];
        for (int v = 0; v < types.size(); v++) {
          vectors[c][v] = JoinTestPlans.install(worker, dataChunks[c], v, layout(types.get(v)));
        }
      }
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          int number = next.getAndIncrement();
          if (number >= total) {
            if (morselPerBatch) {
              worker.morsels().sourceExhausted();
            }
            return false;
          }
          if (morselPerBatch) {
            worker.morsels().morselClaimed(id, number, number + 1L, null);
          }
          int index = number % batches.size();
          Batch batch = batches.get(index);
          long shift = (long) (number / batches.size() % int64Period) * int64Stride;
          for (int c = 0; c < dataChunks.length; c++) {
            write(index, c, batch, dataChunks[c], vectors[c], shift);
          }
          worker.resultSet().setMultiplicity(batch.multiplicity());
          return true;
        }
      };
    }

    private void write(
        int index, int c, Batch batch, DataChunk chunk, ValueVector[] vectors, long shift) {
      Object[][] rows = batch.chunks()[c];
      List<LogicalTypeId> types = chunks.get(c).types();
      chunk.reset(rows.length);
      for (int v = 0; v < vectors.length; v++) {
        ValueVector vector = vectors[v];
        if (types.get(v) == LogicalTypeId.STRING) {
          for (int r = 0; r < rows.length; r++) {
            MemorySegment bytes = strings[index][c][r * types.size() + v];
            if (bytes == null) {
              vector.appendUtf8(r, EMPTY, 0, 0);
            } else {
              vector.appendUtf8(r, bytes, 0, bytes.byteSize());
            }
          }
        }
        VectorView view = vector.openWriteView(0, rows.length);
        for (int r = 0; r < rows.length; r++) {
          Object value = rows[r][v];
          if (value == null) {
            view.setNull(r);
            continue;
          }
          view.setValid(r);
          switch (types.get(v)) {
            case INT64 -> view.setLong(r, (Long) value + shift);
            case UINT64,
                SERIAL,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ ->
                view.setLong(r, (Long) value);
            case DATE -> view.setInt(r, (Integer) value);
            case INTERVAL -> view.setInt128(r, ((long[]) value)[0], ((long[]) value)[1]);
            case DOUBLE -> view.setDouble(r, (Double) value);
            case FLOAT -> view.setFloat(r, (Float) value);
            // Integer widths take a Long whose low bits are stored, so unsigned values keep theirs.
            case INT32, UINT32 -> view.setInt(r, (int) (long) (Long) value);
            case INT16, UINT16 -> view.setShort(r, (short) (long) (Long) value);
            case INT8, UINT8 -> view.setByte(r, (byte) (long) (Long) value);
            case BOOL -> view.setBoolean(r, (Boolean) value);
            case STRING -> {}
            case INTERNAL_ID -> view.setId(r, ((long[]) value)[0], ((long[]) value)[1]);
            default -> throw new AssertionError(types.get(v));
          }
        }
      }
      if (chunks.get(c).flat()) {
        chunk.setFlatSingleValue(batch.flatPositions()[c]);
      } else {
        chunk.selectAll(rows.length);
      }
    }

    @Override
    public String describe() {
      return "scripted";
    }
  }

  /** One aggregate of a test plan; {@code argument} is {@code null} for {@code COUNT_STAR}. */
  record Agg(AggregateKind kind, boolean distinct, DataPos argument, LogicalTypeId type) {
    static Agg countStar() {
      return new Agg(AggregateKind.COUNT_STAR, false, null, null);
    }

    static Agg of(AggregateKind kind, int chunk, int slot, LogicalTypeId type) {
      return new Agg(kind, false, new DataPos(chunk, slot), type);
    }

    static Agg distinct(AggregateKind kind, int chunk, int slot, LogicalTypeId type) {
      return new Agg(kind, true, new DataPos(chunk, slot), type);
    }

    LogicalTypeId resultType() {
      return switch (kind) {
        case COUNT_STAR, COUNT -> LogicalTypeId.INT64;
        case SUM -> LogicalTypeId.INT128;
        case AVG -> LogicalTypeId.DOUBLE;
        case MIN, MAX -> type;
        case PLUGIN, COLLECT -> throw new IllegalStateException("no " + kind + " aggregate here");
      };
    }
  }

  /** The specs of {@code aggregates} over {@code source}, with native multiplicity chunks. */
  static List<AggregateSpec> specs(Source source, List<DataPos> keys, List<Agg> aggregates) {
    List<Integer> keyChunks = new ArrayList<>();
    for (DataPos key : keys) {
      keyChunks.add(key.chunkPosition());
    }
    List<AggregateSpec> specs = new ArrayList<>();
    int offset = 0;
    for (Agg aggregate : aggregates) {
      AggregateFunction function =
          new AggregateFunction(
              aggregate.kind(),
              aggregate.type() == null ? null : aggregate.type().physicalType(),
              offset);
      offset += function.stateBytes();
      List<Integer> multiplicity = new ArrayList<>();
      for (int c = 0; c < source.chunks.size(); c++) {
        boolean argumentChunk =
            aggregate.argument() != null && aggregate.argument().chunkPosition() == c;
        if (!source.chunks.get(c).flat() && !keyChunks.contains(c) && !argumentChunk) {
          multiplicity.add(c);
        }
      }
      specs.add(
          new AggregateSpec(
              aggregate.kind() + (aggregate.distinct() ? "(DISTINCT)" : ""),
              function,
              aggregate.distinct(),
              aggregate.type() == null ? null : LogicalType.of(aggregate.type()),
              aggregate.argument(),
              multiplicity.stream().mapToInt(Integer::intValue).toArray(),
              aggregate.resultType()));
    }
    return specs;
  }

  /**
   * The plan {@code source (0) -> aggregate sink (1)} then {@code scan (2) -> top (3)}: a hash
   * aggregate over {@code keys}, or a simple aggregate when there is none. The output chunk holds
   * the keys, then the results; {@code top} is a root collector unless given.
   */
  static PhysicalPlan plan(
      Source source, List<DataPos> keys, List<Agg> aggregates, JoinTestPlans.TopFactory top) {
    return plan(source, null, keys, aggregates, top);
  }

  /**
   * {@link #plan(Source, List, List, JoinTestPlans.TopFactory)} with {@code middle(source)}, ID 1,
   * between the source and the sink, which then takes ID 2 and the scan ID 3.
   */
  static PhysicalPlan plan(
      Source source,
      java.util.function.UnaryOperator<PhysicalOperator> middle,
      List<DataPos> keys,
      List<Agg> aggregates,
      JoinTestPlans.TopFactory top) {
    return plan(source, middle, keys, aggregates, top, OptionalLong.empty());
  }

  /**
   * The distinct plan: a hash aggregate over {@code keys} without aggregates, capped at {@code cap}
   * entries per worker when one is given.
   */
  static PhysicalPlan distinct(Source source, List<DataPos> keys, OptionalLong cap) {
    if (keys.isEmpty()) {
      throw new IllegalArgumentException("a distinct needs a key");
    }
    return plan(source, null, keys, List.of(), null, cap);
  }

  /**
   * {@link #plan(Source, java.util.function.UnaryOperator, List, List, JoinTestPlans.TopFactory)}
   * with a distinct's cap.
   */
  static PhysicalPlan plan(
      Source source,
      java.util.function.UnaryOperator<PhysicalOperator> middle,
      List<DataPos> keys,
      List<Agg> aggregates,
      JoinTestPlans.TopFactory top,
      OptionalLong cap) {
    return plan(source, middle, keys, List.of(), aggregates, top, cap);
  }

  /**
   * The distinct plan over {@code keys} with {@code payloads}: source columns stored once per group
   * at its first insert and emitted after the keys.
   */
  static PhysicalPlan distinctWithPayloads(
      Source source, List<DataPos> keys, List<DataPos> payloads) {
    return plan(source, null, keys, payloads, List.of(), null, OptionalLong.empty());
  }

  /**
   * {@link #plan(Source, java.util.function.UnaryOperator, List, List, JoinTestPlans.TopFactory,
   * OptionalLong)} with hash-aggregate {@code payloads}; the output chunk holds the keys, the
   * payloads, then the results.
   */
  private static PhysicalPlan plan(
      Source source,
      java.util.function.UnaryOperator<PhysicalOperator> middle,
      List<DataPos> keys,
      List<DataPos> payloads,
      List<Agg> aggregates,
      JoinTestPlans.TopFactory top,
      OptionalLong cap) {
    PhysicalOperator input = middle == null ? source : middle.apply(source);
    int sinkId = input.id() + 1;
    ResultSetDescriptor descriptor = source.descriptor();
    int[] inputScope = new int[source.chunks.size()];
    for (int c = 0; c < inputScope.length; c++) {
      inputScope[c] = c;
    }
    List<AggregateSpec> specs = specs(source, keys, aggregates);
    List<LogicalTypeId> keyTypes = new ArrayList<>();
    List<LogicalType> completeKeyTypes = new ArrayList<>();
    List<String> keyNames = new ArrayList<>();
    for (DataPos key : keys) {
      keyTypes.add(source.chunks.get(key.chunkPosition()).types().get(key.vectorPosition()));
      completeKeyTypes.add(LogicalType.of(keyTypes.getLast()));
      keyNames.add("k" + keyNames.size());
    }
    List<LogicalTypeId> outputTypes = new ArrayList<>(keyTypes);
    List<VectorLayout> payloadLayouts = new ArrayList<>();
    for (DataPos payload : payloads) {
      LogicalTypeId type =
          source.chunks.get(payload.chunkPosition()).types().get(payload.vectorPosition());
      outputTypes.add(type);
      payloadLayouts.add(layout(type));
    }
    for (Agg aggregate : aggregates) {
      outputTypes.add(aggregate.resultType());
    }
    List<VectorLayout> layouts = new ArrayList<>();
    List<DataPos> outputs = new ArrayList<>();
    for (int i = 0; i < outputTypes.size(); i++) {
      layouts.add(VectorLayouts.of(outputTypes.get(i)));
      outputs.add(new DataPos(0, i));
    }
    int[] keySlots = new int[keys.size()];
    for (int k = 0; k < keySlots.length; k++) {
      keySlots[k] = k;
    }
    int[] payloadSlots = new int[payloads.size()];
    for (int c = 0; c < payloadSlots.length; c++) {
      payloadSlots[c] = keys.size() + c;
    }
    int[] aggregateSlots = new int[aggregates.size()];
    for (int a = 0; a < aggregateSlots.length; a++) {
      aggregateSlots[a] = keys.size() + payloads.size() + a;
    }
    ResultSetDescriptor output =
        new ResultSetDescriptor(
            List.of(
                new ResultSetDescriptor.ChunkDescriptor(
                    false, false, names(outputTypes.size()), outputTypes, false)));
    PhysicalOperator scan;
    PhysicalOperator sink;
    if (keys.isEmpty()) {
      SimpleAggregate simple = new SimpleAggregate(sinkId, input, specs, descriptor, inputScope);
      sink = simple;
      scan = new SimpleAggregateScan(sinkId + 1, simple, 0, aggregateSlots, layouts, new int[] {0});
    } else {
      HashAggregate hash =
          new HashAggregate(
              sinkId,
              input,
              keyNames,
              keys,
              completeKeyTypes,
              payloads,
              payloadLayouts,
              specs,
              descriptor,
              inputScope,
              cap);
      sink = hash;
      scan =
          new HashAggregateScan(
              sinkId + 1, hash, 0, keySlots, payloadSlots, aggregateSlots, layouts, new int[] {0});
    }
    PhysicalOperator end =
        (top == null ? JoinTestPlans.collector() : top)
            .create(scan, sinkId + 2, outputTypes, outputs, output);
    List<PhysicalOperator> scanChain = new ArrayList<>();
    scanChain.add(scan);
    List<PhysicalOperator> above = new ArrayList<>();
    for (PhysicalOperator operator = end;
        operator != scan;
        operator = operator.children().getFirst()) {
      above.addFirst(operator);
    }
    scanChain.addAll(above);
    List<PhysicalOperator> sinkChain = new ArrayList<>();
    sinkChain.add(source);
    if (input != source) {
      sinkChain.add(input);
    }
    sinkChain.add(sink);
    return JoinTestPlans.twoPipelines(sinkChain, descriptor, scanChain, output);
  }

  static PhysicalPlan plan(Source source, List<DataPos> keys, List<Agg> aggregates) {
    return plan(source, keys, aggregates, null);
  }

  private static List<String> names(int count) {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      names.add("o" + i);
    }
    return names;
  }

  /** The sorted rendered rows of one execution and its profile. */
  record Outcome(List<String> rows, QueryProfile profile) {}

  /**
   * Executes {@code plan}, renders every row as {@code v0|v1|...}, sorts them, and checks that
   * every native byte and every scope below the query returned.
   */
  static Outcome run(PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    return run(plan, options, governor, StageBindings.NONE);
  }

  /** {@link #run(PhysicalPlan, ExecutionOptions, MemoryGovernor)} with stage bindings. */
  static Outcome run(
      PhysicalPlan plan,
      ExecutionOptions options,
      MemoryGovernor governor,
      StageBindings bindings) {
    long baseline = governor.outstandingBytes();
    long owners = governor.metrics().snapshot().ownersOutstanding();
    MemoryScope scope = MemoryScope.create("aggregate-test", ScopeRole.QUERY);
    ExecutionContext context =
        ExecutionContext.create(
            TestPlans.noStorage(), governor, scope, ScriptedCapacity.fit(options), bindings);
    List<String> rows = new ArrayList<>();
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
        JoinTestPlans.assertScopesReleased(scope);
      } finally {
        scope.close();
      }
      try (table) {
        for (long row = 0; row < table.rowCount(); row++) {
          List<String> values = new ArrayList<>();
          for (int column = 0; column < table.columnCount(); column++) {
            values.add(render(table, row, column));
          }
          rows.add(String.join("|", values));
        }
      }
    }
    if (governor.outstandingBytes() != baseline
        || governor.metrics().snapshot().ownersOutstanding() != owners) {
      throw new AssertionError(
          "native bytes or owners did not return to the baseline: "
              + governor.outstandingBytes()
              + " != "
              + baseline);
    }
    rows.sort(null);
    return new Outcome(rows, context.profile());
  }

  /**
   * A floating cell: {@code NaN} only for the canonical NaN (a {@code FLOAT} widens to the
   * canonical {@code DOUBLE} NaN), any other NaN with its bits, so a test sees which NaN came out.
   */
  private static String floating(double value) {
    long bits = Double.doubleToRawLongBits(value);
    return Double.isNaN(value) && bits != Double.doubleToLongBits(Double.NaN)
        ? "NaN(" + Long.toHexString(bits) + ")"
        : Double.toString(value);
  }

  static String render(ResultBatches.Drained table, long row, int column) {
    if (table.isNull(row, column)) {
      return "null";
    }
    return switch (table.columnType(column)) {
      case INTERNAL_ID -> {
        InternalId id = table.getInternalId(row, column);
        yield id.tableId() + ":" + id.offset();
      }
      case STRING -> table.getString(row, column);
      case BOOL -> Boolean.toString(table.getBoolean(row, column));
      case DOUBLE, FLOAT -> floating(table.getDouble(row, column));
      case INT128 -> table.getBigInteger(row, column).toString();
      case INTERVAL -> {
        java.math.BigInteger words = table.getBigInteger(row, column);
        long word0 = words.longValue();
        yield (int) word0 + "," + (int) (word0 >> 32) + "," + words.shiftRight(64).longValue();
      }
      case UINT64 -> Long.toUnsignedString(table.getLong(row, column));
      default -> Long.toString(table.getLong(row, column));
    };
  }
}
