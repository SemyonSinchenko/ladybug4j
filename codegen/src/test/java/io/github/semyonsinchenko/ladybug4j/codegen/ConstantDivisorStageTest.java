package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.lang.classfile.ClassFile;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * The kernel-emitter scenario "Constant divisors use their reciprocal": a signed division or
 * remainder whose divisor is a stage constant calls the definition's {@code ByMagic} overload with
 * the reciprocal the constants hold; a column divisor and an unsigned division keep the plain
 * overload.
 */
class ConstantDivisorStageTest {

  private static List<String> invoked(ExpressionStageRegion region) {
    return ClassShapes.invoked(ClassShapes.bytes(region));
  }

  private static ExpressionStageRegion remainderBelow(
      LogicalTypeId type, Object divisor, Object bound) {
    return region(
        filter(
            1,
            call(
                "LESS_THAN",
                call("%", ref(type, 0, 0), literal(type, divisor)),
                literal(type, bound)),
            0));
  }

  @Test
  void aConstantSignedDivisorCallsTheReciprocalOverload() {
    List<String> int64 = invoked(remainderBelow(LogicalTypeId.INT64, 97L, 10L));
    assertTrue(int64.contains("ArithmeticDefinitions.moduloByMagic"), int64.toString());
    assertTrue(int64.contains("StageConstants.divisorMagicAt"), int64.toString());
    assertFalse(int64.contains("ArithmeticDefinitions.modulo"), int64.toString());
    List<String> int32 = invoked(remainderBelow(LogicalTypeId.INT32, 7, 3));
    assertTrue(int32.contains("ArithmeticDefinitions.moduloInt32ByMagic"), int32.toString());
    List<String> divide =
        invoked(
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        call(
                            "/",
                            ref(LogicalTypeId.INT64, 0, 0),
                            literal(LogicalTypeId.INT64, -1_000_000_007L)),
                        literal(LogicalTypeId.INT64, 0L)),
                    0)));
    assertTrue(divide.contains("ArithmeticDefinitions.divideByMagic"), divide.toString());
  }

  @Test
  void aColumnDivisorAndAnUnsignedDivisorKeepThePlainOverload() {
    List<String> column =
        invoked(
            region(
                filter(
                    1,
                    call(
                        "LESS_THAN",
                        call("%", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 1)),
                        literal(LogicalTypeId.INT64, 10L)),
                    0)));
    assertTrue(column.contains("ArithmeticDefinitions.modulo"), column.toString());
    assertFalse(column.contains("ArithmeticDefinitions.moduloByMagic"), column.toString());
    List<String> unsigned = invoked(remainderBelow(LogicalTypeId.UINT64, 97L, 10L));
    assertFalse(unsigned.stream().anyMatch(name -> name.endsWith("ByMagic")), unsigned.toString());
  }

  @Test
  void eachMethodLoadsTheReciprocalOnceBeforeItsLoops() {
    byte[] bytes = ClassShapes.bytes(remainderBelow(LogicalTypeId.INT64, 97L, 10L));
    int methodsCallingTheOverload = 0;
    for (MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (method.code().isEmpty()) {
        continue;
      }
      int magicLoads = 0;
      int overloadCalls = 0;
      for (var element : method.code().get()) {
        if (element instanceof InvokeInstruction invoke) {
          String name = invoke.name().stringValue();
          magicLoads += name.equals("divisorMagicAt") ? 1 : 0;
          overloadCalls += name.equals("moduloByMagic") ? 1 : 0;
        }
      }
      if (overloadCalls > 0) {
        methodsCallingTheOverload++;
        assertEquals(1, magicLoads, method.methodName().stringValue());
      }
    }
    assertTrue(methodsCallingTheOverload > 0);
  }

  private static final LogicalType INT128 = LogicalType.of(LogicalTypeId.INT128);

  private static ExpressionStageRegion int128QuotientAndRemainder(Int128 divisor) {
    ExpressionDescription big = TestRegions.ref(INT128, 0, 0);
    ExpressionDescription constant =
        new ExpressionDescription.Literal(INT128, divisor, TestRegions.source("d"));
    return region(
        TestRegions.projection(
            1,
            TestRegions.computed(TestRegions.call("/", INT128, big, constant), 0, 1, false),
            TestRegions.computed(TestRegions.call("%", INT128, big, constant), 0, 2, false)));
  }

  /** An {@code INT128} constant divisor calls the two-word reciprocal overloads. */
  @Test
  void anInt128ConstantDivisorCallsTheReciprocalOverloads() {
    List<String> calls = invoked(int128QuotientAndRemainder(new Int128(1_000_003L, 0L)));
    for (String overload :
        List.of(
            "Int128Definitions.divideInt128ByMagicLow",
            "Int128Definitions.divideInt128ByMagicHigh",
            "Int128Definitions.moduloInt128ByMagicLow",
            "Int128Definitions.moduloInt128ByMagicHigh",
            "StageConstants.divisorMagicAt")) {
      assertTrue(calls.contains(overload), overload + " in " + calls);
    }
    assertFalse(calls.contains("Int128Definitions.divideInt128Low"), calls.toString());
  }

  /**
   * Generated quotients and remainders by an {@code INT128} constant equal the interpreted ones,
   * whose kernel takes the reciprocal per batch over at least 64 selected rows, for divisors with
   * and without a reciprocal and dividends across the whole range; the overflow of {@code
   * INT128_MIN / -1} fails both with the same error.
   */
  @Test
  void int128ConstantDivisorsMatchTheInterpretedKernels() {
    int rows = 160;
    Object[] dividends = new Object[rows];
    long[][] edges = {
      {0, Long.MIN_VALUE},
      {-1L, Long.MAX_VALUE},
      {1, Long.MIN_VALUE},
      {0, 0},
      {1, 0},
      {-1L, -1L},
      {Long.MIN_VALUE, 0},
      {Long.MIN_VALUE, -1L},
      {-1L, 0},
      {0, 1},
      {0, -1L}
    };
    SplittableRandom random = new SplittableRandom(0x083L);
    for (int i = 0; i < rows; i++) {
      if (i < edges.length) {
        dividends[i] = new Int128(edges[i][0], edges[i][1]);
      } else if (i % 17 == 0) {
        dividends[i] = null;
      } else {
        dividends[i] = new Int128(random.nextLong(), random.nextLong() >> random.nextInt(64));
      }
    }
    List<RegionHarness.ChunkSpec> chunks =
        List.of(
            new RegionHarness.ChunkSpec(
                false,
                List.of(LogicalTypeId.INT128, LogicalTypeId.INT128, LogicalTypeId.INT128),
                List.of(1, 2),
                false));
    Int128[] divisors = {
      new Int128(7, 0),
      new Int128(-3L, -1L),
      new Int128(1_000_003L, 0),
      new Int128(-1_000_000_007L, -1L),
      new Int128(Long.MAX_VALUE, 0),
      new Int128(1, 0),
      new Int128(-1L, -1L),
      new Int128(Long.MIN_VALUE, 0),
      new Int128(5, 1)
    };
    for (Int128 divisor : divisors) {
      ExpressionStageRegion region = int128QuotientAndRemainder(divisor);
      for (SelectionForm form : SelectionForm.values()) {
        int[] positions = new int[rows - 8];
        for (int i = 0; i < positions.length; i++) {
          positions[i] = i + 3;
        }
        RegionHarness.Spec spec =
            new RegionHarness.Spec(
                region,
                chunks,
                List.of(
                    new RegionHarness.Batch(
                        List.of(
                            new RegionHarness.ChunkBatch(
                                rows,
                                0,
                                form,
                                positions,
                                0,
                                new Object[][] {dividends, new Object[rows], new Object[rows]})))),
                List.of(new DataPos(0, 1), new DataPos(0, 2)));
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
        RegionHarness.Run generated =
            RegionHarness.run(spec, TestStages.bind(TestStages.compile(region)), 1);
        String what = divisor + " " + form;
        if (scalar.failure() != null) {
          // INT128_MIN / -1 overflows; both evaluators fail with the same error.
          assertEquals(-1L, divisor.low(), () -> what + " scalar: " + scalar.failure());
          assertEquals(
              scalar.failure().getMessage(),
              generated.failure() == null ? null : generated.failure().getMessage(),
              what);
          continue;
        }
        assertNull(generated.failure(), () -> what + " generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), what);
        assertTrue(generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0, what);
      }
    }
  }

  private static ExpressionStageRegion flatGuardedRemainder(long divisor) {
    return region(
        java.util.Set.of(1),
        filter(
            1,
            call(
                "AND",
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 1),
                    literal(LogicalTypeId.INT64, 0L)),
                call(
                    "EQUALS",
                    call(
                        "%", ref(LogicalTypeId.INT64, 1, 0), literal(LogicalTypeId.INT64, divisor)),
                    literal(LogicalTypeId.INT64, 0L))),
            0));
  }

  /**
   * The expression-evaluation scenario "A constant divisor other than 0 and -1 cannot raise": an
   * {@code AND} over such a remainder lowers to a dense call rather than a guarded {@code CASE}, so
   * its region compiles even with the remainder flat, while a zero divisor keeps the {@code CASE}
   * and its scalar region.
   */
  @Test
  void aSafeConstantDivisorKeepsItsAndDense() {
    StageIR dense = StageIRBuilder.build(flatGuardedRemainder(3));
    assertTrue(
        dense.nodes().stream().noneMatch(node -> node.op() == StageIR.Op.CASE), dense.canonical());
    TestStages.compile(flatGuardedRemainder(3));
    StageIR guarded = StageIRBuilder.build(flatGuardedRemainder(0));
    assertTrue(
        guarded.nodes().stream().anyMatch(node -> node.op() == StageIR.Op.CASE),
        guarded.canonical());
  }
}
