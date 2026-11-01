package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackends;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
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
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import jdk.incubator.vector.IntVector;

/**
 * Differential checks of the vector evaluators and of stage-21 generated stages against {@link
 * RowReferenceEvaluator}: per seed, a {@link RandomBatch} is evaluated by the scalar evaluator, by
 * the shape's generated filter region, and by its generated projection region, and results,
 * validity, filter selections, and first errors must be identical to the row oracle. The generated
 * regions are compiled under each of the 128-, 256-, and 512-bit species. A failing seed names
 * itself, and a failing generated leg its species, in the assertion message.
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
              ExpressionEvaluators.create(description, batch.chunks(), governor, scope)) {
        long rows = compare(shape, batch, evaluator, "seed " + seed + " " + shape.render());
        compared += Math.max(rows, 0);
        failedSeeds += rows < 0 ? 1 : 0;
      }
      // A generated projection writes its output into the batch, so every species gets the
      // seed's batch afresh.
      for (SpeciesLeg leg : SPECIES_LEGS) {
        if (seed >= leg.seeds(seeds)) {
          continue;
        }
        try (MemoryScope scope = MemoryScope.create("differential", ScopeRole.WORKER);
            RandomBatch batch =
                RandomBatch.generate(seed, unflat, flat, invalidDates, governor, scope)) {
          compareGenerated(
              leg.backend(),
              shape,
              description,
              batch,
              unflat.size(),
              governor,
              scope,
              "seed "
                  + seed
                  + " "
                  + shape.render()
                  + " (generated, "
                  + leg.vectorBits()
                  + "-bit species)");
        }
      }
    }
    return new Stats(compared, failedSeeds);
  }

  /**
   * One species the generated legs compile with; its backend's cache is shared by all seeds. The
   * running JVM's preferred species gets the full seed budget; the others, which may be emulated by
   * the Vector API and therefore slow, get an eighth of it.
   */
  private record SpeciesLeg(int vectorBits, CodegenBackend backend, boolean preferred) {

    int seeds(int budget) {
      return preferred ? budget : Math.max(1, budget / 8);
    }
  }

  private static final List<SpeciesLeg> SPECIES_LEGS = speciesLegs();

  private static List<SpeciesLeg> speciesLegs() {
    int preferred = Math.clamp(IntVector.SPECIES_PREFERRED.vectorBitSize(), 128, 512);
    List<SpeciesLeg> legs = new ArrayList<>();
    for (int bits : new int[] {128, 256, 512}) {
      legs.add(
          new SpeciesLeg(
              bits,
              CodegenBackends.withSpecies(
                  CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER), bits),
              bits == preferred));
    }
    return List.copyOf(legs);
  }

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
      int unflatColumns,
      MemoryGovernor governor,
      MemoryScope scope,
      String context) {
    if (!(description instanceof ExpressionDescription.Function)) {
      return;
    }
    RowReferenceEvaluator.BatchOutcome oracle =
        RowReferenceEvaluator.evaluateBatch(shape, batch.rows());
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
      RegionStage stage = codegen.compile(filter).orElseThrow(() -> new AssertionError(context));
      DataChunk chunk = batch.chunks().get(0);
      SelectionVector before = chunk.state().selection();
      long beforeCount = before.selectedCount();
      WorkerContext worker = RegionHarness.workerOver(batch.chunks(), governor, scope, 3);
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
    if (type != LogicalTypeId.BOOL && type != LogicalTypeId.DATE) {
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
    RegionStage stage = codegen.compile(projection).orElseThrow(() -> new AssertionError(context));
    WorkerContext worker = RegionHarness.workerOver(batch.chunks(), governor, scope, 3);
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
            valueAt(result, flat ? 0 : positions[i], type),
            context + " (projection) row " + positions[i]);
      }
    }
  }

  private static boolean readsChunk(ExpressionDescription description, int chunk) {
    return switch (description) {
      case ExpressionDescription.Reference reference ->
          reference.position().chunkPosition() == chunk;
      case ExpressionDescription.Function function ->
          function.children().stream().anyMatch(child -> readsChunk(child, chunk));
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
      BoundExpression shape, RandomBatch batch, ExpressionEvaluator evaluator, String context) {
    RowReferenceEvaluator.BatchOutcome oracle =
        RowReferenceEvaluator.evaluateBatch(shape, batch.rows());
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
            oracle.values().get(i),
            valueAt(result, position, shape.type().id()),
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

  private static int flatRow(ValueVector result) {
    return result.state().selection().lastPosition();
  }

  private static Object valueAt(ValueVector result, int position, LogicalTypeId type) {
    if (result.isNull(position)) {
      return null;
    }
    return switch (type) {
      case BOOL -> result.getBoolean(position);
      case INT64 -> result.getLong(position);
      case DATE -> new RowReferenceEvaluator.Date(result.getInt(position));
      case STRING ->
          new RowReferenceEvaluator.Str(
              result.utf8Bytes(position).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
      case INTERNAL_ID, NODE, REL -> result.getId(position);
      default -> throw new AssertionError("no differential reading of " + type);
    };
  }
}
