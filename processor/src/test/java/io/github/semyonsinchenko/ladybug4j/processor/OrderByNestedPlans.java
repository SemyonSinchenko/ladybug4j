package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderByScan;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderBySink;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

/**
 * Test-only order-by plans over nested payloads: {@code source (0) -> OrderBySink (1)} then {@code
 * OrderByScan (2) -> top (3)}, shaped as {@link OrderByTestPlans} shapes them, over a source whose
 * columns carry complete {@link LogicalType}s. Values are {@link NestedTestValues} values; scalar
 * order keys are {@code INT64}, {@code DATE}, {@code BOOL} or {@code STRING}.
 *
 * <p>The source builds each scripted batch once per worker into prototype vectors and copies it
 * into its output vectors through the shared nested operations and primitive scalar loops, so its
 * steady-state batches allocate no object per value. The capturing top sink reads every output
 * batch structurally: per output chunk its selected tuples, and the result-set multiplicity, so
 * tests can check that factorized groups reach the scan's consumer intact.
 */
final class OrderByNestedPlans {

  static final int SINK = 1;
  static final int SCAN = 2;
  static final int TOP = 3;

  private OrderByNestedPlans() {}

  /** The columns of one source chunk, flat or not in every batch. */
  record ChunkSpec(boolean flat, List<LogicalType> types) {
    ChunkSpec {
      types = List.copyOf(types);
    }

    static ChunkSpec unflat(LogicalType... types) {
      return new ChunkSpec(false, List.of(types));
    }

    static ChunkSpec flat(LogicalType... types) {
      return new ChunkSpec(true, List.of(types));
    }
  }

  /**
   * One scripted batch: per chunk its rows (one value per column), the position a flat chunk is
   * flat at, the selected positions of an unflat chunk ({@code null} for all), and the result-set
   * multiplicity.
   */
  record Batch(long multiplicity, int[] flatPositions, int[][] selections, Object[][][] chunks) {
    static Batch of(Object[][]... chunks) {
      return new Batch(1, new int[chunks.length], new int[chunks.length][], chunks);
    }

    Batch times(long factor) {
      return new Batch(factor, flatPositions, selections, chunks);
    }

    Batch flatAt(int... positions) {
      return new Batch(multiplicity, positions, selections, chunks);
    }

    Batch selected(int chunk, int... positions) {
      int[][] next = selections.clone();
      next[chunk] = positions;
      return new Batch(multiplicity, flatPositions, next, chunks);
    }
  }

  static Object[] row(Object... values) {
    return values;
  }

  /** One order key: a source column and its direction. */
  record Key(int chunk, int slot, boolean descending) {
    static Key asc(int chunk, int slot) {
      return new Key(chunk, slot, false);
    }

    static Key desc(int chunk, int slot) {
      return new Key(chunk, slot, true);
    }
  }

  /**
   * Emits the scripted batches, one per pull through a shared counter; after the script it repeats
   * it until {@code total} batches were emitted.
   */
  static final class Source implements PhysicalOperator {
    final List<ChunkSpec> chunks;
    final List<Batch> batches;
    final int total;

    Source(List<ChunkSpec> chunks, List<Batch> batches, int total) {
      this.chunks = List.copyOf(chunks);
      this.batches = List.copyOf(batches);
      this.total = total;
      for (Batch batch : batches) {
        for (Object[][] rows : batch.chunks()) {
          if (rows.length == 0) {
            throw new IllegalArgumentException("scripted batches have rows");
          }
        }
      }
    }

    Source(List<ChunkSpec> chunks, List<Batch> batches) {
      this(chunks, batches, batches.size());
    }

    ResultSetDescriptor descriptor() {
      List<ResultSetDescriptor.ChunkDescriptor> descriptors = new ArrayList<>();
      for (ChunkSpec chunk : chunks) {
        descriptors.add(
            new ResultSetDescriptor.ChunkDescriptor(
                false, chunk.flat(), names(chunk.types().size()), ids(chunk.types()), false));
      }
      return new ResultSetDescriptor(descriptors);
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

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new TestPlans.NumberSource.Counter();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      AtomicInteger next =
          ((TestPlans.NumberSource.Counter) worker.execution().sharedState(id())).next;
      int chunkCount = chunks.size();
      DataChunk[] dataChunks = new DataChunk[chunkCount];
      ValueVector[][] vectors = new ValueVector[chunkCount][];
      NestedValues[][] nested = new NestedValues[chunkCount][];
      for (int c = 0; c < chunkCount; c++) {
        dataChunks[c] = worker.chunk(c);
        List<LogicalType> types = chunks.get(c).types();
        vectors[c] = new ValueVector[types.size()];
        nested[c] = new NestedValues[types.size()];
        for (int v = 0; v < types.size(); v++) {
          VectorLayout layout = NestedVectors.layoutOf(types.get(v));
          vectors[c][v] = JoinTestPlans.install(worker, dataChunks[c], v, layout);
          if (layout.isNested()) {
            nested[c][v] = new NestedValues(layout, worker.governor());
          }
        }
      }
      List<DataChunk> prototypes = new ArrayList<>();
      DataChunk[][] byBatch = new DataChunk[batches.size()][chunkCount];
      try {
        for (int b = 0; b < batches.size(); b++) {
          for (int c = 0; c < chunkCount; c++) {
            byBatch[b][c] = prototype(batches.get(b).chunks()[c], c, worker, prototypes);
          }
        }
      } catch (RuntimeException | Error failure) {
        for (DataChunk prototype : prototypes) {
          prototype.close();
        }
        throw failure;
      }
      return new StreamingState(id(), worker) {
        @Override
        public boolean next() {
          int number = next.getAndIncrement();
          if (number >= total) {
            return false;
          }
          int index = number % batches.size();
          Batch batch = batches.get(index);
          for (int c = 0; c < chunkCount; c++) {
            write(batch, c, byBatch[index][c], dataChunks[c], vectors[c], nested[c]);
          }
          worker.resultSet().setMultiplicity(batch.multiplicity());
          return true;
        }

        @Override
        public void close() {
          for (DataChunk prototype : prototypes) {
            prototype.close();
          }
          for (NestedValues[] chunkNested : nested) {
            for (NestedValues values : chunkNested) {
              if (values != null) {
                values.close();
              }
            }
          }
        }
      };
    }

    private DataChunk prototype(
        Object[][] rows, int c, WorkerContext worker, List<DataChunk> prototypes) {
      DataChunk prototype = DataChunk.create(rows.length, worker.governor(), worker.scope());
      prototypes.add(prototype);
      List<LogicalType> types = chunks.get(c).types();
      for (int v = 0; v < types.size(); v++) {
        List<Object> column = new ArrayList<>(rows.length);
        for (Object[] row : rows) {
          column.add(row[v]);
        }
        prototype.setVector(
            v,
            NestedTestValues.vector(
                types.get(v), column, prototype.state(), worker.governor(), worker.scope()));
      }
      prototype.selectAll(rows.length);
      return prototype;
    }

    private void write(
        Batch batch,
        int c,
        DataChunk prototype,
        DataChunk chunk,
        ValueVector[] vectors,
        NestedValues[] nested) {
      int rows = prototype.capacity();
      chunk.reset(rows);
      for (int v = 0; v < vectors.length; v++) {
        VectorView in = prototype.vector(v).view();
        ValueVector vector = vectors[v];
        if (nested[v] != null) {
          nested[v].appendRange(in, 0, rows, vector, 0);
          continue;
        }
        VectorLayout.Form form = vector.layout().form();
        if (form == VectorLayout.Form.UTF8) {
          for (int r = 0; r < rows; r++) {
            long start = in.utf8Start(r);
            vector.appendUtf8(r, in.data(), start, in.utf8End(r) - start);
          }
        }
        VectorView out = vector.openWriteView(0, rows);
        for (int r = 0; r < rows; r++) {
          if (!in.isValid(r)) {
            out.setNull(r);
            continue;
          }
          out.setValid(r);
          if (form == VectorLayout.Form.BOOLEAN) {
            out.setBoolean(r, in.getBoolean(r));
          } else if (form == VectorLayout.Form.FIXED_WIDTH && vector.layout().byteWidth() == 8) {
            out.setLong(r, in.getLong(r));
          } else if (form == VectorLayout.Form.FIXED_WIDTH && vector.layout().byteWidth() == 4) {
            out.setInt(r, in.getInt(r));
          } else if (form != VectorLayout.Form.UTF8) {
            throw new AssertionError("no test copy for " + vector.layout());
          }
        }
      }
      int[] selection = batch.selections()[c];
      if (chunks.get(c).flat()) {
        chunk.setFlatSingleValue(batch.flatPositions()[c]);
      } else if (selection != null) {
        MemorySegment positions = chunk.selectionWriter().beginIndexed(rows, selection.length);
        for (int i = 0; i < selection.length; i++) {
          positions.set(NativeLayouts.LE_INT, (long) i << 2, selection[i]);
        }
        chunk.selectionWriter().publishIndexed(selection.length);
      } else {
        chunk.selectAll(rows);
      }
    }

    @Override
    public String describe() {
      return "nested scripted";
    }
  }

  /** One output batch: per output chunk its selected tuples, and the multiplicity. */
  record OutBatch(long multiplicity, List<List<List<Object>>> chunks) {
    /** The batch's result tuples: the cross product of its chunks, repeated by multiplicity. */
    List<List<Object>> expand() {
      List<List<Object>> tuples = new ArrayList<>();
      tuples.add(List.of());
      for (List<List<Object>> chunk : chunks) {
        List<List<Object>> next = new ArrayList<>();
        for (List<Object> prefix : tuples) {
          for (List<Object> tuple : chunk) {
            List<Object> joined = new ArrayList<>(prefix);
            joined.addAll(tuple);
            next.add(joined);
          }
        }
        tuples = next;
      }
      List<List<Object>> repeated = new ArrayList<>();
      for (long m = 0; m < multiplicity; m++) {
        repeated.addAll(tuples);
      }
      return repeated;
    }
  }

  /**
   * The capturing top sink: records every batch's selected tuples of output chunks {@code [0,
   * chunkCount)}, or, without recording, only counts batches.
   */
  static final class Capture implements PhysicalOperator {
    private final PhysicalOperator child;
    private final int chunkCount;
    private final boolean record;

    Capture(PhysicalOperator child, int chunkCount, boolean record) {
      this.child = child;
      this.chunkCount = chunkCount;
      this.record = record;
    }

    static final class Shared implements OperatorSharedState {
      final List<OutBatch> batches = Collections.synchronizedList(new ArrayList<>());

      @Override
      public void finalizeState() {}
    }

    @Override
    public int id() {
      return TOP;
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
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new Shared();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      Shared shared = (Shared) worker.execution().sharedState(TOP);
      SelectionCursor cursor = new SelectionCursor();
      return new Sink() {
        @Override
        public void execute() {
          while (input.getNextTuple()) {
            if (!record) {
              continue;
            }
            List<List<List<Object>>> out = new ArrayList<>();
            for (int c = 0; c < chunkCount; c++) {
              DataChunk chunk = worker.chunk(c);
              VectorView[] views = new VectorView[chunk.filledSlots()];
              for (int v = 0; v < views.length; v++) {
                views[v] = chunk.vector(v).view();
              }
              List<List<Object>> tuples = new ArrayList<>();
              cursor.reset(chunk.state().selection());
              for (int p = cursor.next(); p >= 0; p = cursor.next()) {
                List<Object> tuple = new ArrayList<>();
                for (VectorView view : views) {
                  tuple.add(NestedTestValues.read(view, p));
                }
                tuples.add(tuple);
              }
              out.add(tuples);
            }
            shared.batches.add(new OutBatch(worker.resultSet().multiplicity(), out));
          }
        }

        @Override
        public void combine() {}

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "capture";
    }
  }

  static PhysicalPlan sort(Source source, Key... keys) {
    return plan(source, List.of(keys), 0, -1, false, true, null, null);
  }

  static PhysicalPlan topK(Source source, long skip, long limit, Key... keys) {
    return plan(source, List.of(keys), skip, limit, true, true, null, null);
  }

  static PhysicalPlan windowed(Source source, long skip, long limit, Key... keys) {
    return plan(source, List.of(keys), skip, limit, false, true, null, null);
  }

  /**
   * The plan, shaped as {@link OrderByTestPlans#plan}: a top-k sink and scan when {@code topK},
   * else a full sort whose scan applies {@code skip} and {@code limit} (-1 for none); {@code
   * record} makes the top sink capture every batch. {@code beforeSink} and {@code afterScan}, when
   * not {@code null}, insert one pass-through operator, with ID 4, between the source and the sink
   * or between the scan and the top sink; at most one is given.
   */
  static PhysicalPlan plan(
      Source source,
      List<Key> keys,
      long skip,
      long limit,
      boolean topK,
      boolean record,
      UnaryOperator<PhysicalOperator> beforeSink,
      UnaryOperator<PhysicalOperator> afterScan) {
    PhysicalOperator sinkInput = beforeSink == null ? source : beforeSink.apply(source);
    List<ChunkSpec> chunks = source.chunks;
    List<Integer> flat = new ArrayList<>();
    List<Integer> unflat = new ArrayList<>();
    for (int c = 0; c < chunks.size(); c++) {
      (chunks.get(c).flat() ? flat : unflat).add(c);
    }
    boolean factorized = !unflat.isEmpty() && (!flat.isEmpty() || unflat.size() > 1);
    List<Integer> flatPart = new ArrayList<>(flat);
    if (!factorized) {
      flatPart = new ArrayList<>();
      for (int c = 0; c < chunks.size(); c++) {
        flatPart.add(c);
      }
    }
    List<DataPos> payloads = new ArrayList<>();
    List<VectorLayout> payloadLayouts = new ArrayList<>();
    List<LogicalType> flatTypes = new ArrayList<>();
    for (int c : flatPart) {
      List<LogicalType> types = chunks.get(c).types();
      for (int v = 0; v < types.size(); v++) {
        payloads.add(new DataPos(c, v));
        payloadLayouts.add(NestedVectors.layoutOf(types.get(v)));
        flatTypes.add(types.get(v));
      }
    }
    List<List<DataPos>> lists = new ArrayList<>();
    List<List<VectorLayout>> listLayouts = new ArrayList<>();
    if (factorized) {
      for (int c : unflat) {
        List<DataPos> positions = new ArrayList<>();
        List<VectorLayout> layouts = new ArrayList<>();
        List<LogicalType> types = chunks.get(c).types();
        for (int v = 0; v < types.size(); v++) {
          positions.add(new DataPos(c, v));
          layouts.add(NestedVectors.layoutOf(types.get(v)));
        }
        lists.add(positions);
        listLayouts.add(layouts);
      }
    }
    int rowChunk = !factorized && !unflat.isEmpty() ? unflat.getFirst() : -1;
    List<ValueForm> kinds = new ArrayList<>();
    List<Boolean> descending = new ArrayList<>();
    List<DataPos> keyPositions = new ArrayList<>();
    int[] keyColumns = new int[keys.size()];
    for (int k = 0; k < keys.size(); k++) {
      Key key = keys.get(k);
      DataPos position = new DataPos(key.chunk(), key.slot());
      kinds.add(OrderKeys.formOf(chunks.get(key.chunk()).types().get(key.slot()).id()));
      descending.add(key.descending());
      keyPositions.add(position);
      keyColumns[k] = payloads.indexOf(position);
      if (keyColumns[k] < 0) {
        throw new IllegalArgumentException("key " + key + " is not in the flat part");
      }
    }
    int[] inputScope = new int[chunks.size()];
    for (int c = 0; c < inputScope.length; c++) {
      inputScope[c] = c;
    }
    OrderBySink sink =
        new OrderBySink(
            SINK,
            topK ? PhysicalOperatorType.TOP_K : PhysicalOperatorType.ORDER_BY,
            sinkInput,
            "keys",
            "payloads",
            new OrderKeys(kinds, descending, keyColumns),
            keyPositions,
            new OrderBySink.Columns(payloads, payloadLayouts, lists, listLayouts, rowChunk),
            inputScope,
            topK ? skip : 0,
            topK ? limit : -1,
            false);
    int[] listChunks = new int[lists.size()];
    for (int g = 0; g < listChunks.length; g++) {
      listChunks[g] = g + 1;
    }
    int[] outputScope = new int[1 + lists.size()];
    for (int c = 0; c < outputScope.length; c++) {
      outputScope[c] = c;
    }
    OrderByScan scan =
        new OrderByScan(
            SCAN,
            topK ? PhysicalOperatorType.TOP_K_SCAN : PhysicalOperatorType.ORDER_BY_SCAN,
            sink,
            0,
            listChunks,
            skip,
            limit < 0 ? Long.MAX_VALUE : limit,
            outputScope);
    List<ResultSetDescriptor.ChunkDescriptor> output = new ArrayList<>();
    output.add(
        new ResultSetDescriptor.ChunkDescriptor(
            factorized, false, names(flatTypes.size()), ids(flatTypes), false));
    if (factorized) {
      for (int c : unflat) {
        List<LogicalType> types = chunks.get(c).types();
        output.add(
            new ResultSetDescriptor.ChunkDescriptor(
                false, false, names(types.size()), ids(types), false));
      }
    }
    ResultSetDescriptor outputDescriptor = new ResultSetDescriptor(output);
    PhysicalOperator topInput = afterScan == null ? scan : afterScan.apply(scan);
    Capture top = new Capture(topInput, output.size(), record);
    List<PhysicalOperator> build = new ArrayList<>(List.of(source));
    if (sinkInput != source) {
      build.add(sinkInput);
    }
    build.add(sink);
    List<PhysicalOperator> probe = new ArrayList<>(List.of(scan));
    if (topInput != scan) {
      probe.add(topInput);
    }
    probe.add(top);
    return JoinTestPlans.twoPipelines(build, source.descriptor(), probe, outputDescriptor);
  }

  private static List<String> names(int count) {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      names.add("o" + i);
    }
    return names;
  }

  private static List<LogicalTypeId> ids(List<LogicalType> types) {
    List<LogicalTypeId> ids = new ArrayList<>();
    for (LogicalType type : types) {
      ids.add(type.id());
    }
    return ids;
  }

  /** The output batches of one execution in result order, and its profile. */
  record Outcome(List<OutBatch> batches, QueryProfile profile) {
    /** Every result tuple in result order. */
    List<List<Object>> tuples() {
      List<List<Object>> tuples = new ArrayList<>();
      for (OutBatch batch : batches) {
        tuples.addAll(batch.expand());
      }
      return tuples;
    }
  }

  /**
   * Executes {@code plan} and checks that every native byte, owner, and lease below the query
   * returned to the governor's baseline, also when the execution fails, whose failure is then
   * rethrown.
   */
  static Outcome run(PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    long baseline = governor.outstandingBytes();
    MemoryMetrics.Snapshot before = governor.metrics().snapshot();
    MemoryScope scope = MemoryScope.create("nested-order-by-test", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options);
    List<OutBatch> batches;
    try {
      try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
        context.start(plan);
        try {
          for (Pipeline pipeline : plan.pipelines()) {
            new Task(plan, pipeline, context).run(scheduler);
          }
          Capture.Shared shared = (Capture.Shared) context.sharedState(TOP);
          batches = List.copyOf(shared.batches);
        } finally {
          for (OperatorSharedState state : context.sharedStates()) {
            if (state != null) {
              state.close();
            }
          }
          JoinTestPlans.assertScopesReleased(scope);
        }
      } finally {
        scope.close();
      }
    } finally {
      MemoryMetrics.Snapshot after = governor.metrics().snapshot();
      if (governor.outstandingBytes() != baseline
          || after.ownersOutstanding() != before.ownersOutstanding()
          || after.leasesRetained() - after.leasesReleased()
              != before.leasesRetained() - before.leasesReleased()) {
        throw new AssertionError(
            "native bytes, owners or leases did not return to the baseline: "
                + governor.outstandingBytes()
                + " != "
                + baseline);
      }
    }
    return new Outcome(batches, context.profile());
  }

  /** A pass-through operator that cancels the execution once {@code after} batches went by. */
  static PhysicalOperator cancelling(int id, PhysicalOperator child, int after) {
    return new PhysicalOperator() {
      @Override
      public int id() {
        return id;
      }

      @Override
      public PhysicalOperatorType type() {
        return PhysicalOperatorType.FILTER;
      }

      @Override
      public List<PhysicalOperator> children() {
        return List.of(child);
      }

      @Override
      public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
        return new StreamingState(id, worker) {
          private int batches;

          @Override
          public boolean next() {
            if (!input.getNextTuple()) {
              if (after == 0) {
                worker.execution().cancel();
              }
              return false;
            }
            if (++batches == after) {
              worker.execution().cancel();
            }
            return true;
          }
        };
      }

      @Override
      public String describe() {
        return "cancels after " + after;
      }
    };
  }
}
