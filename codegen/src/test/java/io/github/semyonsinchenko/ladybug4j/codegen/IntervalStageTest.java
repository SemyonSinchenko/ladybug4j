package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.Determinism;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@code INTERVAL} values in generated stages: every fusable interval kernel compiles and equals
 * the scalar evaluators on both raw words, nulls, selections and the first error, over flat,
 * unflat, sliced and selected inputs. The overloads are not query reachable before the contract
 * flip, so the calls name their kernels directly.
 */
class IntervalStageTest {

  private static final int LEFT_INTERVAL = 0;
  private static final int RIGHT_INTERVAL = 1;
  private static final int LEFT_DATE = 2;
  private static final int RIGHT_DATE = 3;
  private static final int LEFT_TIMESTAMP = 4;
  private static final int RIGHT_TIMESTAMP = 5;
  private static final int FACTOR = 6;
  private static final int OUTPUT = 7;

  private static final LogicalType INTERVAL = LogicalType.of(LogicalTypeId.INTERVAL);

  /** Whether the descriptor is one of the fusable interval or difference kernels. */
  static boolean covers(KernelDescriptor descriptor) {
    if (descriptor.definition().owner().equals("TemporalDefinitions")) {
      return false;
    }
    return descriptor.inputTypes().contains(PhysicalTypeId.INTERVAL)
        || descriptor.outputType() == PhysicalTypeId.INTERVAL
        || descriptor.implementation() == ScalarImplementation.DATE_DIFF
        || descriptor.implementation() == ScalarImplementation.TIMESTAMP_DIFF;
  }

  private static List<KernelDescriptor> fusable() {
    List<KernelDescriptor> out = new ArrayList<>();
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (covers(descriptor)
          && !descriptor.definition().isNone()
          && descriptor.unfusableReason().isEmpty()) {
        out.add(descriptor);
      }
    }
    return out;
  }

  @Test
  void everyIntervalKernelIsFusable() {
    assertEquals(19, fusable().size());
  }

  @Test
  void projectionsEqualScalarOverEverySelectionAndBase() {
    for (KernelDescriptor descriptor : fusable()) {
      LogicalTypeId output = outputType(descriptor);
      List<RegionHarness.ChunkSpec> chunks = chunks(output, List.of(OUTPUT));
      ExpressionDescription call = call(descriptor, 0, 0);
      ExpressionStageRegion region =
          region(Set.of(1), projection(1, computed(call, 0, OUTPUT, false)));
      RegionCompilation compiled = TestStages.compile(region);
      List<DataPos> watched = List.of(new DataPos(0, OUTPUT));
      for (SelectionForm form : SelectionForm.values()) {
        for (int base : new int[] {0, 3}) {
          assertSameRun(
              descriptor + " " + form + " base " + base,
              new RegionHarness.Spec(
                  region, chunks, List.of(safeBatch(chunks, form, base)), watched),
              compiled);
        }
      }
    }
  }

  @Test
  void aFlatRightOperandEqualsScalar() {
    for (KernelDescriptor descriptor : fusable()) {
      LogicalTypeId output = outputType(descriptor);
      List<RegionHarness.ChunkSpec> chunks = chunks(output, List.of(OUTPUT));
      ExpressionStageRegion region =
          region(Set.of(1), projection(1, computed(call(descriptor, 0, 1), 0, OUTPUT, false)));
      assertSameRun(
          descriptor.toString(),
          new RegionHarness.Spec(
              region,
              chunks,
              List.of(safeBatch(chunks, SelectionForm.INDEXED, 0)),
              List.of(new DataPos(0, OUTPUT))),
          TestStages.compile(region));
    }
  }

  @Test
  void filtersOverFlatAndUnflatOperandsEqualScalar() {
    for (KernelDescriptor descriptor : fusable()) {
      LogicalTypeId output = outputType(descriptor);
      for (int chunk = 0; chunk < 2; chunk++) {
        ExpressionDescription predicate = predicate(descriptor, chunk, output);
        ExpressionStageRegion region = region(Set.of(1), filter(1, predicate, chunk == 1 ? -1 : 0));
        List<RegionHarness.ChunkSpec> chunks = chunks(output, List.of());
        assertSameRun(
            descriptor + " chunk " + chunk,
            new RegionHarness.Spec(
                region, chunks, List.of(safeBatch(chunks, SelectionForm.ALL, 0)), List.of()),
            TestStages.compile(region));
      }
    }
  }

  /** The verifying stage compares both raw words, so a spelling difference would fail it. */
  @Test
  void theVerifyingStageAcceptsEveryIntervalOutput() {
    for (KernelDescriptor descriptor : fusable()) {
      LogicalTypeId output = outputType(descriptor);
      List<RegionHarness.ChunkSpec> chunks = chunks(output, List.of(OUTPUT));
      ExpressionStageRegion region =
          region(Set.of(1), projection(1, computed(call(descriptor, 0, 0), 0, OUTPUT, false)));
      RegionHarness.Spec spec =
          new RegionHarness.Spec(
              region,
              chunks,
              List.of(safeBatch(chunks, SelectionForm.BITMASK, 0)),
              List.of(new DataPos(0, OUTPUT)));
      StatementStages stages =
          new CodegenBackend(
                  CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER).withVerify(true))
              .prepare(RegionHarness.plan(spec));
      RegionHarness.Run verified = RegionHarness.run(spec, stages.bindingsForExecution(), 1);
      assertNull(verified.failure(), () -> descriptor + ": " + verified.failure());
      assertEquals(
          RegionHarness.run(spec, StageBindings.NONE, 1).snapshots(),
          verified.snapshots(),
          descriptor.toString());
    }
  }

  @Test
  void theFirstErrorInRowOrderAgrees() {
    KernelDescriptor divide =
        KernelDescriptors.lookup(
                ScalarImplementation.DIVIDE, List.of(PhysicalTypeId.INTERVAL, PhysicalTypeId.INT64))
            .orElseThrow();
    List<RegionHarness.ChunkSpec> chunks = chunks(LogicalTypeId.INTERVAL, List.of(OUTPUT));
    ExpressionStageRegion region =
        region(Set.of(1), projection(1, computed(call(divide, 0, 0), 0, OUTPUT, false)));
    RegionHarness.Batch batch = safeBatch(chunks, SelectionForm.ALL, 0);
    Object[][] values = batch.chunks().getFirst().values();
    for (int row = 0; row < values[0].length; row++) {
      values[LEFT_INTERVAL][row] = interval(1, 2, 3);
      values[FACTOR][row] = 2L;
    }
    values[LEFT_INTERVAL][3] = interval(Integer.MIN_VALUE, 0, 0);
    values[FACTOR][3] = -1L;
    values[FACTOR][5] = 0L;
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, chunks, List.of(batch), List.of(new DataPos(0, OUTPUT)));
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated =
        RegionHarness.run(spec, TestStages.bind(TestStages.compile(region)), 1);
    assertNotNull(scalar.failure());
    assertNotNull(generated.failure());
    assertEquals(scalar.failure().getMessage(), generated.failure().getMessage());
    assertTrue(
        generated.failure().getMessage().contains("is not within INTERVAL range."),
        generated.failure().getMessage());
  }

  @Test
  void aParameterReadsBothWordsFromItsSlot() {
    KernelDescriptor equals =
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS,
                List.of(PhysicalTypeId.INTERVAL, PhysicalTypeId.INTERVAL))
            .orElseThrow();
    ExpressionDescription parameter =
        new ExpressionDescription.Parameter(INTERVAL, 0, source("$p"));
    ExpressionDescription predicate =
        function(
            equals, LogicalTypeId.BOOL, ref(LogicalTypeId.INTERVAL, 0, LEFT_INTERVAL), parameter);
    ExpressionStageRegion region = region(Set.of(1), filter(1, predicate, 0));
    RegionCompilation compiled = TestStages.compile(region);
    assertEquals(StageIR.SlotType.INT128, compiled.ir.slots().getFirst().type());
    List<RegionHarness.ChunkSpec> chunks = chunks(LogicalTypeId.BOOL, List.of());
    RegionHarness.Batch batch = safeBatch(chunks, SelectionForm.ALL, 0);
    Object[] column = batch.chunks().getFirst().values()[LEFT_INTERVAL];
    for (int row = 0; row < column.length; row++) {
      column[row] = row % 2 == 0 ? interval(1, 0, 0) : interval(0, 0, 3);
    }
    RegionHarness.Spec spec = new RegionHarness.Spec(region, chunks, List.of(batch), List.of());
    // One month and its other spelling select the same rows; the sub-day value selects the rest.
    List<String> byMonth = runWith(spec, compiled, interval(0, 30, 0));
    assertEquals(byMonth, runWith(spec, compiled, interval(1, 0, 0)));
    assertNotEquals(byMonth, runWith(spec, compiled, interval(0, 0, 3)));
  }

  private static List<String> runWith(
      RegionHarness.Spec spec, RegionCompilation compiled, Int128 value) {
    ExecutionParameters parameters = ExecutionParameters.of(new Object[] {value});
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1, -1, parameters);
    RegionHarness.Run generated =
        RegionHarness.run(spec, TestStages.bind(compiled), 1, -1, parameters);
    assertNull(scalar.failure(), () -> "scalar: " + scalar.failure());
    assertNull(generated.failure(), () -> "generated: " + generated.failure());
    assertEquals(scalar.snapshots(), generated.snapshots());
    return generated.snapshots();
  }

  @Test
  void aCaseWithAnIntervalResultFallsBackVisibly() {
    KernelDescriptor equals =
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS,
                List.of(PhysicalTypeId.INTERVAL, PhysicalTypeId.INTERVAL))
            .orElseThrow();
    ExpressionDescription left = ref(LogicalTypeId.INTERVAL, 0, LEFT_INTERVAL);
    ExpressionDescription right = ref(LogicalTypeId.INTERVAL, 0, RIGHT_INTERVAL);
    ExpressionDescription caseExpression =
        new ExpressionDescription.Case(
            List.of(function(equals, LogicalTypeId.BOOL, left, right)),
            List.of(left),
            right,
            INTERVAL,
            source("case"));
    ExpressionStageRegion region =
        region(Set.of(1), projection(1, computed(caseExpression, 0, OUTPUT, false)));
    List<RegionHarness.ChunkSpec> chunks = chunks(LogicalTypeId.INTERVAL, List.of(OUTPUT));
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            chunks,
            List.of(safeBatch(chunks, SelectionForm.ALL, 0)),
            List.of(new DataPos(0, OUTPUT)));
    StatementStages stages =
        new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER))
            .prepare(RegionHarness.plan(spec));
    String report = stages.explain();
    assertTrue(report.contains("CASE result is an INTERVAL value"), report);
    assertEquals("UNSUPPORTED_NODE", stages.regionStatus().get(1));
    assertTrue(stages.bindingsForExecution().isEmpty());
    assertNull(RegionHarness.run(spec, StageBindings.NONE, 1).failure());
  }

  private static void assertSameRun(
      String name, RegionHarness.Spec spec, RegionCompilation compiled) {
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
    assertNull(scalar.failure(), () -> name + " scalar: " + scalar.failure());
    assertNull(generated.failure(), () -> name + " generated: " + generated.failure());
    assertEquals(scalar.snapshots(), generated.snapshots(), name);
    assertTrue(
        generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0,
        name + " ran on the scalar evaluators");
  }

  private static LogicalTypeId outputType(KernelDescriptor descriptor) {
    return switch (descriptor.outputType()) {
      case BOOL -> LogicalTypeId.BOOL;
      case INTERVAL -> LogicalTypeId.INTERVAL;
      case INT32 -> LogicalTypeId.DATE;
      case INT64 ->
          descriptor.implementation() == ScalarImplementation.DATE_DIFF
              ? LogicalTypeId.INT64
              : LogicalTypeId.TIMESTAMP;
      default -> throw new IllegalArgumentException(descriptor.toString());
    };
  }

  /** A chunk of the operand columns and one output column, and its flat twin. */
  private static List<RegionHarness.ChunkSpec> chunks(LogicalTypeId output, List<Integer> out) {
    List<LogicalTypeId> types =
        List.of(
            LogicalTypeId.INTERVAL,
            LogicalTypeId.INTERVAL,
            LogicalTypeId.DATE,
            LogicalTypeId.DATE,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.INT64,
            output);
    return List.of(
        new RegionHarness.ChunkSpec(false, types, out, false),
        new RegionHarness.ChunkSpec(true, types, List.of(), false));
  }

  private static ExpressionDescription call(
      KernelDescriptor descriptor, int leftChunk, int rightChunk) {
    return function(
        descriptor,
        outputType(descriptor),
        operand(descriptor, 0, leftChunk),
        operand(descriptor, 1, rightChunk));
  }

  /** The operand column of input {@code index}: a timestamp unless the kernel takes a factor. */
  private static ExpressionDescription operand(KernelDescriptor descriptor, int index, int chunk) {
    return switch (descriptor.inputTypes().get(index)) {
      case INTERVAL ->
          ref(LogicalTypeId.INTERVAL, chunk, index == 0 ? LEFT_INTERVAL : RIGHT_INTERVAL);
      case INT32 -> ref(LogicalTypeId.DATE, chunk, index == 0 ? LEFT_DATE : RIGHT_DATE);
      case INT64 ->
          descriptor.implementation() == ScalarImplementation.MULTIPLY
                  || descriptor.implementation() == ScalarImplementation.DIVIDE
              ? ref(LogicalTypeId.INT64, chunk, FACTOR)
              : ref(LogicalTypeId.TIMESTAMP, chunk, index == 0 ? LEFT_TIMESTAMP : RIGHT_TIMESTAMP);
      default -> throw new IllegalArgumentException(descriptor.toString());
    };
  }

  /** The kernel as a Boolean: itself, or its result compared with zero. */
  private static ExpressionDescription predicate(
      KernelDescriptor descriptor, int chunk, LogicalTypeId output) {
    ExpressionDescription call = call(descriptor, chunk, chunk);
    if (output == LogicalTypeId.BOOL) {
      return call;
    }
    Object zero =
        switch (output) {
          case INTERVAL -> new Int128(0L, 0L);
          case DATE -> 0;
          default -> 0L;
        };
    KernelDescriptor greater =
        KernelDescriptors.lookup(
                ScalarImplementation.GREATER_THAN,
                List.of(output.physicalType(), output.physicalType()))
            .orElseThrow();
    return function(greater, LogicalTypeId.BOOL, call, TestRegions.literal(output, zero));
  }

  /** A call of {@code descriptor}, with the overload the binder will name for it. */
  private static ExpressionDescription function(
      KernelDescriptor descriptor,
      LogicalTypeId result,
      ExpressionDescription left,
      ExpressionDescription right) {
    FunctionOverload overload =
        new FunctionOverload(
            descriptor.implementation().name(),
            List.of(left.type(), right.type()),
            result,
            false,
            descriptor.nullRule(),
            Determinism.DETERMINISTIC,
            SideEffect.NONE,
            descriptor.errorBehavior(),
            descriptor.implementation(),
            descriptor.capability(),
            FunctionOverload.CODEGEN_ABI_VERSION);
    return new ExpressionDescription.Function(
        overload,
        descriptor,
        List.of(left, right),
        LogicalType.of(result),
        source(descriptor.implementation().name()));
  }

  /** Seeded operands on which no kernel fails: equal spellings, mixed signs, small factors. */
  private static RegionHarness.Batch safeBatch(
      List<RegionHarness.ChunkSpec> chunks, SelectionForm form, int base) {
    Random random = new Random(144L + form.ordinal() + base);
    List<RegionHarness.ChunkBatch> out = new ArrayList<>();
    for (RegionHarness.ChunkSpec chunk : chunks) {
      int rows = chunk.flat() ? 8 : 300;
      Object[][] values = new Object[chunk.types().size()][];
      for (int slot = 0; slot < values.length; slot++) {
        values[slot] = new Object[rows];
        if (slot == OUTPUT) {
          continue;
        }
        for (int row = 0; row < rows; row++) {
          if (random.nextInt(100) < 15) {
            continue;
          }
          values[slot][row] =
              switch (slot) {
                case LEFT_INTERVAL, RIGHT_INTERVAL -> safeInterval(random);
                case LEFT_DATE, RIGHT_DATE -> 18000 + random.nextInt(2000) - 1000;
                case LEFT_TIMESTAMP, RIGHT_TIMESTAMP ->
                    1_577_836_800_000_000L + (random.nextInt(2000) - 1000) * 3_600_000_000L + 1;
                default -> (long) (random.nextBoolean() ? 1 : -1) * (1 + random.nextInt(5));
              };
        }
      }
      List<Integer> positions = new ArrayList<>();
      for (int row = 0; row < rows; row++) {
        if (random.nextInt(100) < 60) {
          positions.add(row);
        }
      }
      out.add(
          new RegionHarness.ChunkBatch(
              rows,
              chunk.flat() ? 0 : base,
              form,
              positions.stream().mapToInt(Integer::intValue).toArray(),
              random.nextInt(rows),
              values));
    }
    return new RegionHarness.Batch(out);
  }

  private static Int128 safeInterval(Random random) {
    return switch (random.nextInt(6)) {
      case 0 -> interval(1, 0, 0);
      case 1 -> interval(0, 30, 0);
      case 2 -> interval(0, 0, 720 * 3_600_000_000L);
      default ->
          interval(
              random.nextInt(7) - 3,
              random.nextInt(61) - 30,
              (random.nextInt(9) - 4) * 3_600_000_000L + random.nextInt(3) - 1);
    };
  }

  private static Int128 interval(int months, int days, long micros) {
    return new Int128(IntervalMath.word0(months, days), micros);
  }
}
