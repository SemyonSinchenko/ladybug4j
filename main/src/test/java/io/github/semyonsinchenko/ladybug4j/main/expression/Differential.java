package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Differential checks of the vector evaluators and of generated stages against {@link
 * RowReferenceEvaluator}: per seed, a {@link RandomBatch} is evaluated by the scalar evaluator, by
 * the shape's generated filter region, and by its generated projection region, and results,
 * validity, filter selections, and first errors must be identical to the row oracle. The generated
 * regions are compiled once per shape, from the same emitter as every other stage. A failing seed
 * names itself and the generated leg in the assertion message.
 */
final class Differential {

  /** Seeds per shape; raise with {@code -Dladybug4j.differentialSeeds=<n>} for maintainer runs. */
  static final int SEEDS = Integer.getInteger("ladybug4j.differentialSeeds", 200);

  private Differential() {}

  /** What a differential run compared: rows and filter rows, and seeds whose batch failed. */
  record Stats(long rows, long failedSeeds) {}

  /**
   * Checks {@code shape} over {@code seeds} generated batches and returns what it compared. Leaves
   * of {@code shape} must be among the unflat and flat columns. {@code tamper} may rewrite the
   * mapped description, so a test can prove that the harness detects a broken kernel.
   */
  static Stats check(
      BoundExpression shape,
      List<RandomBatch.Column> unflat,
      List<RandomBatch.Column> flat,
      boolean invalidDates,
      int seeds,
      UnaryOperator<ExpressionDescription> tamper) {
    return check(
        shape, unflat, flat, invalidDates, seeds, tamper, List.of(), ParameterValues.empty());
  }

  /**
   * {@link #check} for a shape over query parameters: the vector evaluator and the generated legs
   * read {@code values} by the index of each name in {@code names}, and the row oracle reads the
   * same values as row entries under the parameters' unique names.
   */
  static Stats check(
      BoundExpression shape,
      List<RandomBatch.Column> unflat,
      List<RandomBatch.Column> flat,
      boolean invalidDates,
      int seeds,
      UnaryOperator<ExpressionDescription> tamper,
      List<String> names,
      ParameterValues values) {
    ExecutionParameters parameters = ExpressionMapper.executionParameters(names, values);
    Map<String, Object> parameterRow = new HashMap<>();
    for (String name : names) {
      parameterRow.put("$" + name, RowReferenceEvaluator.literal(values.get(name)));
    }
    long compared = 0;
    long failedSeeds = 0;
    ExpressionDescription description =
        tamper.apply(ExpressionMapper.map(shape, name -> resolve(name, unflat, flat)));
    for (long seed = 0; seed < seeds; seed++) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      try (MemoryScope scope = MemoryScope.create("differential", ScopeRole.WORKER);
          RandomBatch batch =
              RandomBatch.generate(seed, unflat, flat, invalidDates, governor, scope);
          ExpressionEvaluator evaluator =
              ExpressionEvaluators.create(
                  description, batch.chunks(), parameters, governor, scope)) {
        long rows =
            compare(shape, batch, parameterRow, evaluator, "seed " + seed + " " + shape.render());
        compared += Math.max(rows, 0);
        failedSeeds += rows < 0 ? 1 : 0;
      }
      // A generated projection writes its output into the batch, so the generated leg gets the
      // seed's batch afresh.
      try (MemoryScope scope = MemoryScope.create("differential", ScopeRole.WORKER);
          RandomBatch batch =
              RandomBatch.generate(seed, unflat, flat, invalidDates, governor, scope)) {
        compareGenerated(
            GENERATED,
            shape,
            description,
            batch,
            parameterRow,
            parameters,
            unflat.size(),
            governor,
            scope,
            "seed " + seed + " " + shape.render() + " (generated)");
      }
    }
    return new Stats(compared, failedSeeds);
  }

  /** The one generated leg; its backend's cache is shared by all seeds and shapes. */
  private static final CodegenBackend GENERATED =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));

  /**
   * The generated leg: the shape as a one-filter region and as a one-projection region, each run
   * through its generated stage over the same batch, against the same row oracle. Shapes whose
   * region falls back (a leaf, or a result type a projection cannot write) have no generated leg.
   */
  private static void compareGenerated(
      CodegenBackend codegen,
      BoundExpression shape,
      ExpressionDescription description,
      RandomBatch batch,
      Map<String, Object> parameterRow,
      ExecutionParameters parameters,
      int unflatColumns,
      MemoryGovernor governor,
      MemoryScope scope,
      String context) {
    if (!(description instanceof ExpressionDescription.Function)
        && !(description instanceof ExpressionDescription.Case)) {
      return;
    }
    RowReferenceEvaluator.BatchOutcome oracle =
        RowReferenceEvaluator.evaluateBatch(shape, rows(batch, parameterRow));
    int[] positions = batch.positions();
    boolean flat = !readsChunk(description, 0);
    Set<Integer> flatChunks = Set.of(1, 2);
    if (shape.type().id() == LogicalTypeId.BOOL) {
      batch.reselect();
      ExpressionStageRegion filter =
          new ExpressionStageRegion(
              List.of(1),
              List.of(),
              List.of(),
              List.of(
                  new ExpressionStageRegion.FilterStep(1, description, flat ? -1 : 0, List.of(0))),
              flatChunks);
      Optional<RegionStage> compiled = codegen.compile(filter);
      if (compiled.isEmpty() && holdsUnfusableKernel(shape)) {
        return;
      }
      RegionStage stage = compiled.orElseThrow(() -> new AssertionError(context));
      DataChunk chunk = batch.chunks().get(0);
      SelectionVector before = chunk.state().selection();
      long beforeCount = before.selectedCount();
      WorkerContext worker =
          RegionHarness.workerOver(batch.chunks(), governor, scope, 3, parameters);
      try (OperatorLocalState state = stage.createLocalState(worker, oneBatch())) {
        boolean passed;
        try {
          passed = state.getNextTuple();
        } catch (QueryExecutionException failure) {
          assertFirstError(oracle, evaluationError(failure), positions, context + " (filter)");
          assertEquals(beforeCount, chunk.state().selection().selectedCount(), context);
          return;
        }
        assertFirstError(oracle, null, positions, context + " (filter)");
        List<Integer> kept = new ArrayList<>();
        for (int i = 0; i < positions.length; i++) {
          if (RowReferenceEvaluator.keeps(oracle.values().get(i))) {
            kept.add(positions[i]);
          }
        }
        if (flat) {
          if (positions.length > 0) {
            assertEquals(!kept.isEmpty(), passed, context + " (flat filter)");
          }
        } else {
          assertEquals(!kept.isEmpty(), passed, context + " (filter)");
          if (passed) {
            assertArrayEquals(
                kept.stream().mapToInt(Integer::intValue).toArray(),
                TestVectors.positions(chunk.state().selection()),
                context + " (filter)");
          }
        }
      }
    }
    LogicalTypeId type = shape.type().id();
    if (type != LogicalTypeId.BOOL
        && type != LogicalTypeId.DATE
        && !TimestampText.isTimestamp(type)
        && type != LogicalTypeId.INT128
        && type != LogicalTypeId.UINT128
        && type != LogicalTypeId.DECIMAL
        && type != LogicalTypeId.INTERVAL
        && !FunctionRegistry.isKernelInteger(type)) {
      return;
    }
    batch.reselect();
    DataPos target = flat ? new DataPos(2, 0) : new DataPos(0, unflatColumns);
    if (flat && batch.chunks().size() < 2) {
      return;
    }
    ExpressionStageRegion projection =
        new ExpressionStageRegion(
            List.of(1),
            List.of(),
            List.of(target),
            List.of(
                new ExpressionStageRegion.ProjectionStep(
                    1,
                    List.of(new ExpressionStageRegion.Computed(description, target, flat)),
                    List.of(),
                    List.of(0))),
            flatChunks);
    Optional<RegionStage> compiled = codegen.compile(projection);
    if (compiled.isEmpty() && holdsUnfusableKernel(shape)) {
      return;
    }
    RegionStage stage = compiled.orElseThrow(() -> new AssertionError(context));
    WorkerContext worker = RegionHarness.workerOver(batch.chunks(), governor, scope, 3, parameters);
    try (OperatorLocalState state = stage.createLocalState(worker, oneBatch())) {
      try {
        state.getNextTuple();
      } catch (QueryExecutionException failure) {
        assertFirstError(oracle, evaluationError(failure), positions, context + " (projection)");
        return;
      }
      assertFirstError(oracle, null, positions, context + " (projection)");
      ValueVector result = worker.chunk(target.chunkPosition()).vector(target.vectorPosition());
      for (int i = 0; i < positions.length; i++) {
        assertEquals(
            oracle.values().get(i),
            valueAt(result, flat ? 0 : positions[i], shape.type()),
            context + " (projection) row " + positions[i]);
      }
    }
  }

  /**
   * Whether a function of {@code expression} runs on a kernel the fused stage cannot hold, such as
   * a cast to {@code STRING}: its region falls back to the interpreted evaluators, which the scalar
   * leg already compared.
   */
  private static boolean holdsUnfusableKernel(BoundExpression expression) {
    if (expression instanceof BoundExpression.ScalarFunctionExpression function) {
      List<LogicalType> inputs = new ArrayList<>();
      for (BoundExpression child : function.children()) {
        inputs.add(child.type());
      }
      Optional<KernelDescriptor> descriptor =
          KernelDescriptors.forTypes(
              function.overload().scalarImplementation(), inputs, function.type());
      if (descriptor.isPresent() && !descriptor.get().unfusableReason().isEmpty()) {
        return true;
      }
    }
    for (BoundExpression child : expression.children()) {
      if (holdsUnfusableKernel(child)) {
        return true;
      }
    }
    return false;
  }

  private static boolean readsChunk(ExpressionDescription description, int chunk) {
    return switch (description) {
      case ExpressionDescription.Reference reference ->
          reference.position().chunkPosition() == chunk;
      case ExpressionDescription.Function function ->
          function.children().stream().anyMatch(child -> readsChunk(child, chunk));
      case ExpressionDescription.Case caseExpression ->
          caseExpression.children().stream().anyMatch(child -> readsChunk(child, chunk));
      default -> false;
    };
  }

  private static ExpressionEvaluationException evaluationError(QueryExecutionException failure) {
    if (failure.getCause() instanceof ExpressionEvaluationException evaluation) {
      return evaluation;
    }
    throw new AssertionError("generated stage failed without an evaluation error", failure);
  }

  /** An input that reports the batch already in the chunks once. */
  private static OperatorLocalState oneBatch() {
    return new OperatorLocalState() {
      private boolean pulled;

      @Override
      public boolean getNextTuple() {
        boolean first = !pulled;
        pulled = true;
        return first;
      }

      @Override
      public void close() {}
    };
  }

  /** The batch's rows, each also holding the query parameters under their unique names. */
  private static List<Map<String, Object>> rows(
      RandomBatch batch, Map<String, Object> parameterRow) {
    if (parameterRow.isEmpty()) {
      return batch.rows();
    }
    List<Map<String, Object>> rows = new ArrayList<>(batch.rows().size());
    for (Map<String, Object> row : batch.rows()) {
      Map<String, Object> extended = new HashMap<>(row);
      extended.putAll(parameterRow);
      rows.add(extended);
    }
    return rows;
  }

  private static Optional<DataPos> resolve(
      String name, List<RandomBatch.Column> unflat, List<RandomBatch.Column> flat) {
    for (int i = 0; i < unflat.size(); i++) {
      if (unflat.get(i).uniqueName().equals(name)) {
        return Optional.of(new DataPos(0, i));
      }
    }
    for (int i = 0; i < flat.size(); i++) {
      if (flat.get(i).uniqueName().equals(name)) {
        return Optional.of(new DataPos(1, i));
      }
    }
    return Optional.empty();
  }

  /** The number of compared rows, or {@code -1} when the batch failed as the oracle did. */
  private static long compare(
      BoundExpression shape,
      RandomBatch batch,
      Map<String, Object> parameterRow,
      ExpressionEvaluator evaluator,
      String context) {
    RowReferenceEvaluator.BatchOutcome oracle =
        RowReferenceEvaluator.evaluateBatch(shape, rows(batch, parameterRow));
    int[] positions = batch.positions();
    long compared = 0;
    ExpressionEvaluationException failure = null;
    try {
      evaluator.evaluate();
    } catch (ExpressionEvaluationException e) {
      failure = e;
    }
    assertFirstError(oracle, failure, positions, context + " (evaluate)");
    if (failure == null) {
      ValueVector result = evaluator.resultVector();
      for (int i = 0; i < positions.length; i++) {
        int position = evaluator.isResultFlat() ? flatRow(result) : positions[i];
        assertEquals(
            exactly(oracle.values().get(i)),
            exactly(valueAt(result, position, shape.type())),
            context + " row " + positions[i]);
        compared++;
      }
    }
    if (shape.type().id() == LogicalTypeId.BOOL) {
      compared += compareFilter(oracle, batch, evaluator, context + " (filter)");
    }
    return failure != null ? -1 : compared;
  }

  private static long compareFilter(
      RowReferenceEvaluator.BatchOutcome oracle,
      RandomBatch batch,
      ExpressionEvaluator evaluator,
      String context) {
    batch.reselect();
    DataChunk chunk = batch.chunks().get(0);
    SelectionVector before = chunk.state().selection();
    int[] positions = batch.positions();
    boolean passed;
    try {
      passed = evaluator.select(chunk);
    } catch (ExpressionEvaluationException e) {
      assertFirstError(oracle, e, positions, context);
      assertSame(before, chunk.state().selection(), context + ": selection replaced");
      assertArrayEquals(positions, TestVectors.positions(chunk.state().selection()), context);
      return 0;
    }
    assertFirstError(oracle, null, positions, context);
    List<Integer> kept = new ArrayList<>();
    for (int i = 0; i < positions.length; i++) {
      if (RowReferenceEvaluator.keeps(oracle.values().get(i))) {
        kept.add(positions[i]);
      }
    }
    if (evaluator.isResultFlat()) {
      // Every row reads the same flat tuple; the selection is left alone.
      assertSame(before, chunk.state().selection(), context);
      if (positions.length > 0) {
        assertEquals(!kept.isEmpty(), passed, context);
      }
    } else {
      assertArrayEquals(
          kept.stream().mapToInt(Integer::intValue).toArray(),
          TestVectors.positions(chunk.state().selection()),
          context);
      assertEquals(!kept.isEmpty(), passed, context);
    }
    return positions.length;
  }

  private static void assertFirstError(
      RowReferenceEvaluator.BatchOutcome oracle,
      ExpressionEvaluationException failure,
      int[] positions,
      String context) {
    if (!oracle.failed()) {
      if (failure != null) {
        throw new AssertionError(context + ": unexpected " + failure.nativeMessage(), failure);
      }
      return;
    }
    if (failure == null) {
      throw new AssertionError(context + ": expected " + oracle.failure().nativeMessage());
    }
    assertEquals(oracle.failure().nativeMessage(), failure.nativeMessage(), context);
    assertEquals(positions[oracle.failedRow()], failure.row(), context + ": failing row");
  }

  /** Floating values compare by raw bits, so NaN payloads and signed zeros must agree. */
  private static Object exactly(Object value) {
    if (value instanceof Double d) {
      return String.format("DOUBLE %016x", Double.doubleToRawLongBits(d));
    }
    if (value instanceof Float f) {
      return String.format("FLOAT %08x", Float.floatToRawIntBits(f));
    }
    return value;
  }

  /** The two's complement value of a 16-byte row. */
  private static java.math.BigInteger words(ValueVector result, int position) {
    return java.math.BigInteger.valueOf(result.int128High(position))
        .shiftLeft(64)
        .add(new java.math.BigInteger(Long.toUnsignedString(result.int128Low(position))));
  }

  private static int flatRow(ValueVector result) {
    return result.state().selection().lastPosition();
  }

  private static Object valueAt(ValueVector result, int position, LogicalType logical) {
    if (result.isNull(position)) {
      return null;
    }
    LogicalTypeId type = logical.id();
    return switch (type) {
      // 128-bit values as their exact value, decimals at their scale.
      case INT128, UINT128 -> {
        java.math.BigInteger words = words(result, position);
        yield new RowReferenceEvaluator.Int(
            type,
            type == LogicalTypeId.UINT128 && words.signum() < 0
                ? words.add(java.math.BigInteger.ONE.shiftLeft(128))
                : words);
      }
      case DECIMAL -> {
        java.math.BigInteger unscaled =
            switch (logical.physicalType().width()) {
              case 16 -> words(result, position);
              case 8 -> java.math.BigInteger.valueOf(result.getLong(position));
              case 4 -> java.math.BigInteger.valueOf(result.getInt(position));
              default -> java.math.BigInteger.valueOf(result.getShort(position));
            };
        yield new java.math.BigDecimal(
            unscaled, ((LogicalType.DecimalTypeInfo) logical.extraTypeInfo()).scale());
      }
      // The three raw fields, so a spelling difference fails.
      case INTERVAL -> {
        long word0 = result.view().int128Low(position);
        yield new RowReferenceEvaluator.Interval(
            IntervalMath.months(word0),
            IntervalMath.days(word0),
            result.view().int128High(position));
      }
      case BOOL -> result.getBoolean(position);
      case INT64 -> result.getLong(position);
      case INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, SERIAL -> {
        boolean unsigned = type.name().startsWith("UINT");
        long value =
            switch (type.physicalType().width()) {
              case 8 -> result.getLong(position);
              case 4 ->
                  unsigned
                      ? Integer.toUnsignedLong(result.getInt(position))
                      : result.getInt(position);
              case 2 ->
                  unsigned
                      ? Short.toUnsignedLong(result.getShort(position))
                      : result.getShort(position);
              default ->
                  unsigned
                      ? Byte.toUnsignedLong(result.getByte(position))
                      : result.getByte(position);
            };
        yield RowReferenceEvaluator.Int.of(type, value);
      }
      case DOUBLE -> result.getDouble(position);
      case FLOAT -> result.getFloat(position);
      case DATE -> new RowReferenceEvaluator.Date(result.getInt(position));
      case TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ ->
          new RowReferenceEvaluator.Timestamp(type, result.getLong(position));
      case STRING ->
          new RowReferenceEvaluator.Str(
              result.utf8Bytes(position).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
      case INTERNAL_ID, NODE, REL -> result.getId(position);
      default -> throw new AssertionError("no differential reading of " + type);
    };
  }
}
