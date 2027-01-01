package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The generated-stage coverage rule: every fusable scalar descriptor compiles as a one-node region,
 * flat and unflat, and equals the scalar evaluators; a stated reason or a missing definition falls
 * back visibly; and the Vector API source pin lists only the kernels a decision record still
 * allows.
 */
class KernelCoverageTest {

  /** Chunk 0 unflat and chunk 1 flat, with every physical type a scalar descriptor takes. */
  static final List<RegionHarness.ChunkSpec> CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false,
              List.of(
                  LogicalTypeId.INT64,
                  LogicalTypeId.STRING,
                  LogicalTypeId.DATE,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.INTERNAL_ID,
                  LogicalTypeId.INT32,
                  LogicalTypeId.INT16,
                  LogicalTypeId.INT8,
                  LogicalTypeId.UINT64,
                  LogicalTypeId.UINT32,
                  LogicalTypeId.UINT16,
                  LogicalTypeId.UINT8,
                  LogicalTypeId.DOUBLE,
                  LogicalTypeId.FLOAT,
                  LogicalTypeId.INT128,
                  LogicalTypeId.UINT128,
                  LogicalTypeId.TIMESTAMP,
                  LogicalTypeId.TIMESTAMP_SEC,
                  LogicalTypeId.TIMESTAMP_MS,
                  LogicalTypeId.TIMESTAMP_NS,
                  LogicalTypeId.TIMESTAMP_TZ,
                  LogicalTypeId.INTERVAL),
              List.of(),
              false),
          new RegionHarness.ChunkSpec(
              true,
              List.of(
                  LogicalTypeId.INT64,
                  LogicalTypeId.STRING,
                  LogicalTypeId.DATE,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.INTERNAL_ID,
                  LogicalTypeId.INT32,
                  LogicalTypeId.INT16,
                  LogicalTypeId.INT8,
                  LogicalTypeId.UINT64,
                  LogicalTypeId.UINT32,
                  LogicalTypeId.UINT16,
                  LogicalTypeId.UINT8,
                  LogicalTypeId.DOUBLE,
                  LogicalTypeId.FLOAT,
                  LogicalTypeId.INT128,
                  LogicalTypeId.UINT128,
                  LogicalTypeId.TIMESTAMP,
                  LogicalTypeId.TIMESTAMP_SEC,
                  LogicalTypeId.TIMESTAMP_MS,
                  LogicalTypeId.TIMESTAMP_NS,
                  LogicalTypeId.TIMESTAMP_TZ,
                  LogicalTypeId.INTERVAL),
              List.of(),
              false));

  private static final List<String> PINNED_VECTOR_API_SOURCES =
      List.of(
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/runtime/"
              + "VectorFlavors.java",
          "common/src/main/java/io/github/semyonsinchenko/ladybug4j/common/support/"
              + "PlatformSupport.java",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/hash/"
              + "VectorIdHash.java",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/kernel/"
              + "VectorArithmetic.java");

  @Test
  void everyFusableDescriptorCompilesFlatAndUnflatAndEqualsScalar() {
    int checked = 0;
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      // List kernels name a fusion boundary; they run through their generated interpreter kernel.
      if (descriptor.definition().isNone()
          || !descriptor.unfusableReason().isEmpty()
          || isDecimal(descriptor)) {
        continue;
      }
      for (boolean flat : new boolean[] {false, true}) {
        ExpressionStageRegion region = filterRegion(descriptor, flat);
        RegionCompilation compiled = TestStages.compile(region);
        RegionHarness.Spec spec =
            new RegionHarness.Spec(region, CHUNKS, List.of(batch(descriptor, flat)), List.of());
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
        RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
        assertNull(scalar.failure(), () -> descriptor + " scalar: " + scalar.failure());
        assertNull(generated.failure(), () -> descriptor + " generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), descriptor.toString());
        assertTrue(
            generated
                    .profile()
                    .get(
                        io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                            .GENERATED_BATCHES,
                        1)
                > 0);
        checked++;
      }
    }
    // The decimal kernels have their own test.
    assertEquals(NON_DECIMAL_FUSABLE * 2, checked);
  }

  /**
   * Every fusable descriptor of two or more inputs whose last input type has a constant slot
   * compiles with a query parameter as that operand, flat and unflat, and equals the scalar
   * evaluators under the same execution values.
   */
  @Test
  void everyFusableDescriptorWithAParameterOperandEqualsScalar() {
    Utf8ConstantPool strings = new Utf8ConstantPool();
    int checked = 0;
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (descriptor.definition().isNone()
          || !descriptor.unfusableReason().isEmpty()
          || isDecimal(descriptor)) {
        continue;
      }
      LogicalTypeId last = parameterType(descriptor);
      Object value =
          last == null
              ? null
              : descriptor.implementation() == ScalarImplementation.NEXT_DAY
                  ? strings.encode("Tue")
                  : parameterValue(last, strings);
      if (value == null) {
        continue;
      }
      ExecutionParameters parameters = ExecutionParameters.of(new Object[] {value});
      for (boolean flat : new boolean[] {false, true}) {
        ExpressionStageRegion region = filterRegion(descriptor, flat, last);
        RegionCompilation compiled = TestStages.compile(region);
        RegionHarness.Spec spec =
            new RegionHarness.Spec(region, CHUNKS, List.of(batch(descriptor, flat)), List.of());
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1, -1, parameters);
        RegionHarness.Run generated =
            RegionHarness.run(spec, TestStages.bind(compiled), 1, -1, parameters);
        assertNull(scalar.failure(), () -> descriptor + " scalar: " + scalar.failure());
        assertNull(generated.failure(), () -> descriptor + " generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), descriptor + " flat " + flat);
        assertTrue(
            generated
                    .profile()
                    .get(
                        io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                            .GENERATED_BATCHES,
                        1)
                > 0,
            descriptor + " flat " + flat);
        checked++;
      }
    }
    assertTrue(checked >= 40, "checked " + checked);
  }

  /**
   * The type of the parameter operand of {@code descriptor}'s parameter region: its last column
   * operand, or {@code null} when it has fewer than two column operands. A parameter as the only
   * input would make the predicate flat; another test covers that. The temporal casts have one
   * input each.
   */
  static LogicalTypeId parameterType(KernelDescriptor descriptor) {
    if (descriptor.inputTypes().size() < 2 || columnOperands(descriptor) < 2) {
      return null;
    }
    return isTemporalFunction(descriptor)
        ? temporalOperands(descriptor.definition().method()).stream()
            .filter(LogicalTypeId.class::isInstance)
            .map(LogicalTypeId.class::cast)
            .reduce((first, second) -> second)
            .orElseThrow()
        : inputLogicals(descriptor).getLast();
  }

  /** A parameter value of {@code type} no kernel fails on, or {@code null} for none. */
  static Object parameterValue(LogicalTypeId type, Utf8ConstantPool strings) {
    return switch (type) {
      case INT64, TIMESTAMP -> 3L;
      case INTERVAL -> new Int128(IntervalMath.word0(1, 2), 3L);
      case DATE, INT32 -> 5;
      case INT16 -> (short) 3;
      case INT8 -> (byte) 3;
      // The unsigned operands are at least 1, so x - 1 never underflows.
      case UINT64 -> 1L;
      case UINT32 -> 1;
      case UINT16 -> (short) 1;
      case UINT8 -> (byte) 1;
      case INT128 -> new Int128(3L, 0L);
      case UINT128 -> new Int128(1L, 0L);
      case BOOL -> true;
      case STRING -> strings.encode("a");
      default -> null;
    };
  }

  /**
   * A CASE of every integer result width compiles, flat and unflat, and equals scalar, including
   * the unsigned widths' values at and above the sign bit, and the floating result types, with NaN,
   * signed zeros and infinities.
   */
  @Test
  void aCaseOfEveryIntegerWidthCompilesFlatAndUnflatAndEqualsScalar() {
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.INT32,
            LogicalTypeId.INT16,
            LogicalTypeId.INT8,
            LogicalTypeId.UINT64,
            LogicalTypeId.UINT32,
            LogicalTypeId.UINT16,
            LogicalTypeId.UINT8,
            LogicalTypeId.DOUBLE,
            LogicalTypeId.FLOAT)) {
      PhysicalTypeId physical = type.physicalType();
      for (boolean flat : new boolean[] {false, true}) {
        int chunk = flat ? 1 : 0;
        ExpressionDescription x = ref(type, chunk, slot(type));
        ExpressionDescription caseExpression =
            new ExpressionDescription.Case(
                List.of(call("GREATER_THAN", x, TestRegions.literal(type, zero(physical)))),
                List.of(x),
                TestRegions.literal(type, zero(physical)),
                io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(type),
                TestRegions.source("case"));
        ExpressionStageRegion region =
            region(
                Set.of(1),
                filter(
                    1,
                    call("GREATER_THAN", caseExpression, TestRegions.literal(type, zero(physical))),
                    flat ? -1 : 0));
        RegionCompilation compiled = TestStages.compile(region);
        RegionHarness.Spec spec =
            new RegionHarness.Spec(
                region,
                CHUNKS,
                List.of(
                    TestStages.batch(new Random(121), CHUNKS, 256, 0, SelectionForm.ALL, 100, 15)),
                List.of());
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
        RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
        assertNull(scalar.failure(), () -> type + " scalar: " + scalar.failure());
        assertNull(generated.failure(), () -> type + " generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), type + " flat " + flat);
      }
    }
  }

  /** The same shape over a signed and an unsigned width is two cached stages. */
  @Test
  void signednessSeparatesCacheKeys() {
    List<RegionCompilation> compiled = new ArrayList<>();
    for (LogicalTypeId type : List.of(LogicalTypeId.INT8, LogicalTypeId.UINT8)) {
      ExpressionDescription x = ref(type, 0, slot(type));
      compiled.add(
          TestStages.compile(
              region(
                  Set.of(1),
                  filter(1, call("GREATER_THAN", x, TestRegions.literal(type, (byte) 100)), 0))));
    }
    assertNotEquals(compiled.get(0).key, compiled.get(1).key);
  }

  /** A fixed-width CASE compiles as a one-node region, flat and unflat, and equals scalar. */
  @Test
  void aFixedWidthCaseCompilesFlatAndUnflatAndEqualsScalar() {
    for (boolean flat : new boolean[] {false, true}) {
      int chunk = flat ? 1 : 0;
      ExpressionDescription x = ref(LogicalTypeId.INT64, chunk, slot(LogicalTypeId.INT64));
      ExpressionDescription caseExpression =
          new ExpressionDescription.Case(
              List.of(call("GREATER_THAN", x, TestRegions.literal(LogicalTypeId.INT64, 0L))),
              List.of(x),
              TestRegions.literal(LogicalTypeId.INT64, 0L),
              io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.INT64,
              TestRegions.source("case"));
      ExpressionStageRegion region =
          region(
              Set.of(1),
              filter(
                  1,
                  call(
                      "GREATER_THAN",
                      caseExpression,
                      TestRegions.literal(LogicalTypeId.INT64, 100L)),
                  flat ? -1 : 0));
      RegionCompilation compiled = TestStages.compile(region);
      RegionHarness.Spec spec =
          new RegionHarness.Spec(
              region,
              CHUNKS,
              List.of(
                  TestStages.batch(new Random(119), CHUNKS, 256, 0, SelectionForm.ALL, 100, 15)),
              List.of());
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
      RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
      assertNull(scalar.failure(), () -> "scalar: " + scalar.failure());
      assertNull(generated.failure(), () -> "generated: " + generated.failure());
      assertEquals(scalar.snapshots(), generated.snapshots(), "flat " + flat);
      assertTrue(
          generated
                  .profile()
                  .get(
                      io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                          .GENERATED_BATCHES,
                      1)
              > 0,
          "flat " + flat);
    }
  }

  /**
   * The fusable scalar descriptors outside the decimal kernels: 246 base kernels, 68 INT128 and
   * UINT128 comparison, arithmetic, negation and cast kernels, 26 casts among {@code DATE} and the
   * timestamp types, 12 exact comparisons between {@code INT128} and {@code UINT128}, 19 interval
   * kernels, {@code STARTS_WITH} and {@code ENDS_WITH}, 57 numeric function kernels, {@code
   * OFFSET}, 13 casts from STRING to the integer, floating and BOOL types, the six {@code ABS},
   * {@code FLOOR} and {@code CEIL} kernels of {@code INT128} and {@code UINT128}, and {@code GAMMA}
   * and {@code LGAMMA}.
   */
  static final int NON_DECIMAL_FUSABLE = 486;

  /** {@code DATE} and the timestamp types, the sources and targets of the temporal casts. */
  private static final List<LogicalTypeId> TEMPORAL =
      List.of(
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  /**
   * The first source and target logical types whose temporal cast the physical mapper resolves to
   * {@code descriptor}; {@code TIMESTAMP} and {@code TIMESTAMP_TZ} share their µs descriptors.
   */
  private static LogicalTypeId[] temporalPair(KernelDescriptor descriptor) {
    for (LogicalTypeId source : TEMPORAL) {
      for (LogicalTypeId target : TEMPORAL) {
        if (KernelDescriptors.temporalCast(source, target).orElse(null) == descriptor) {
          return new LogicalTypeId[] {source, target};
        }
      }
    }
    throw new AssertionError("no temporal types resolve to " + descriptor);
  }

  /** The decimal types whose operations reach every decimal kernel. */
  static final List<LogicalType> DECIMALS =
      List.of(
          LogicalType.decimal(1, 0),
          LogicalType.decimal(4, 2),
          LogicalType.decimal(5, 1),
          LogicalType.decimal(9, 3),
          LogicalType.decimal(10, 2),
          LogicalType.decimal(12, 0),
          LogicalType.decimal(18, 4),
          LogicalType.decimal(19, 2),
          LogicalType.decimal(38, 0),
          LogicalType.decimal(38, 10));

  /** The non-decimal types a decimal casts to and from. */
  private static final List<LogicalTypeId> NUMERICS =
      List.of(
          LogicalTypeId.INT8,
          LogicalTypeId.INT16,
          LogicalTypeId.INT32,
          LogicalTypeId.INT64,
          LogicalTypeId.INT128,
          LogicalTypeId.UINT8,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT128,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.FLOAT);

  /**
   * The decimal kernels, chosen as the physical mapper chooses them from the logical types, compile
   * in projections that write every decimal width, and equal the scalar evaluators over all,
   * indexed and bitmask selections. One region per left decimal holds its {@code +}, {@code -} and
   * {@code *} with every decimal, its {@code /} by three of them, its casts to every decimal and
   * every numeric type, and every numeric type's cast to it; together they reach every decimal
   * descriptor. Flat operands of two-word values are covered by the 128-bit descriptors above;
   * decimal kernels differ from them only in their constants.
   */
  @Test
  void everyDecimalDescriptorCompilesInAProjectionAndEqualsScalar() {
    Set<KernelDescriptor> reached = new java.util.HashSet<>();
    for (DecimalRegion decimal : decimalRegions(reached)) {
      LogicalType left = decimal.left();
      ExpressionStageRegion region = decimal.region();
      RegionCompilation compiled = TestStages.compile(region);
      for (SelectionForm form : SelectionForm.values()) {
        RegionHarness.Spec spec =
            new RegionHarness.Spec(
                region,
                decimal.chunks(),
                List.of(decimalBatch(decimal.slots(), decimal.outputs(), form)),
                decimal.watched());
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
        RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
        assertNull(scalar.failure(), () -> left + " scalar: " + scalar.failure());
        assertNull(generated.failure(), () -> left + " generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), left + " " + form);
        assertTrue(
            generated
                    .profile()
                    .get(
                        io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                            .GENERATED_BATCHES,
                        1)
                > 0,
            left + " " + form);
      }
    }
    Set<KernelDescriptor> decimal = new java.util.HashSet<>();
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (isDecimal(descriptor)) {
        decimal.add(descriptor);
      }
    }
    decimal.removeAll(reached);
    assertEquals(Set.of(), decimal, "decimal descriptors no region reached");
  }

  /**
   * One decimal projection region: its left decimal, the region, its chunks and slot types, its
   * output count and slots.
   */
  record DecimalRegion(
      LogicalType left,
      ExpressionStageRegion region,
      List<RegionHarness.ChunkSpec> chunks,
      List<LogicalTypeId> slots,
      int outputs,
      List<DataPos> watched) {}

  /**
   * Results per decimal projection region: few enough that every region's stage fits the bytecode
   * budget with its dense loops.
   */
  private static final int DECIMAL_RESULTS_PER_REGION = 8;

  /** The projection regions of every left decimal; the kernels they reach go to {@code reached}. */
  static List<DecimalRegion> decimalRegions(Set<KernelDescriptor> reached) {
    List<DecimalRegion> regions = new ArrayList<>();
    for (LogicalType left : DECIMALS) {
      regions.addAll(decimalRegions(left, reached));
    }
    return regions;
  }

  /**
   * The projection regions of decimal {@code left}, {@link #DECIMAL_RESULTS_PER_REGION} results
   * each: chunk 0 holds the decimal operands, then the numeric operands, then one output slot per
   * result of the region. The kernels they reach are added to {@code reached}.
   */
  static List<DecimalRegion> decimalRegions(LogicalType left, Set<KernelDescriptor> reached) {
    List<LogicalTypeId> slots = new ArrayList<>();
    List<ExpressionDescription> operands = new ArrayList<>();
    for (LogicalType decimal : DECIMALS) {
      operands.add(TestRegions.ref(decimal, 0, slots.size()));
      slots.add(physicalId(decimal));
    }
    for (LogicalTypeId numeric : NUMERICS) {
      operands.add(TestRegions.ref(LogicalType.of(numeric), 0, slots.size()));
      slots.add(numeric);
    }
    ExpressionDescription text = TestRegions.ref(LogicalType.STRING, 0, slots.size());
    slots.add(LogicalTypeId.STRING);
    ExpressionDescription x = operands.get(DECIMALS.indexOf(left));
    List<ExpressionDescription> results = new ArrayList<>();
    for (int i = 0; i < DECIMALS.size(); i++) {
      LogicalType right = DECIMALS.get(i);
      ExpressionDescription y = operands.get(i);
      for (String operator : List.of("+", "-")) {
        LogicalType result = additionResult(left, right);
        results.add(
            TestRegions.call(
                operator, result, TestRegions.cast(x, result), TestRegions.cast(y, result)));
      }
      if (precision(left) + precision(right) + 1 <= LogicalType.MAX_DECIMAL_PRECISION) {
        LogicalType result =
            LogicalType.decimal(precision(left) + precision(right) + 1, scale(left) + scale(right));
        results.add(TestRegions.call("*", result, x, y));
      }
      if (!right.equals(left)) {
        results.add(TestRegions.cast(x, right));
      }
    }
    // A narrow decimal times an INT128 operand's DECIMAL(38, 0), capped at
    // precision 38 and checked, in both operand orders.
    if (precision(left) <= 18) {
      ExpressionDescription wideInteger =
          TestRegions.cast(
              operands.get(DECIMALS.size() + NUMERICS.indexOf(LogicalTypeId.INT128)),
              LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, 0));
      LogicalType capped = LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, scale(left));
      results.add(TestRegions.call("*", capped, x, wideInteger));
      results.add(TestRegions.call("*", capped, wideInteger, x));
    }
    // The exact comparisons of the decimal, cast to precision 38 as the
    // binder casts it, with a decimal at another scale and with INT128 and UINT128 operands.
    LogicalType wideLeft = LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, scale(left));
    ExpressionDescription wide = TestRegions.cast(x, wideLeft);
    LogicalType other = null;
    for (LogicalType decimal : DECIMALS) {
      if (other == null && scale(decimal) != scale(left)) {
        other = decimal;
      }
    }
    ExpressionDescription otherWide =
        TestRegions.cast(
            operands.get(DECIMALS.indexOf(other)),
            LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, scale(other)));
    ExpressionDescription int128 =
        operands.get(DECIMALS.size() + NUMERICS.indexOf(LogicalTypeId.INT128));
    ExpressionDescription uint128 =
        operands.get(DECIMALS.size() + NUMERICS.indexOf(LogicalTypeId.UINT128));
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      results.add(TestRegions.call(comparison, LogicalType.BOOL, wide, otherWide));
    }
    // The scaled 128-bit operand of each mixed pair; every operator of these kernels is covered
    // unscaled by the fusable-descriptor test.
    results.add(TestRegions.call("LESS_THAN", LogicalType.BOOL, int128, wide));
    results.add(TestRegions.call("GREATER_THAN_EQUALS", LogicalType.BOOL, wide, uint128));
    results.add(TestRegions.call("EQUALS", LogicalType.BOOL, uint128, wide));
    for (int i = 0; i < NUMERICS.size(); i++) {
      LogicalTypeId numeric = NUMERICS.get(i);
      // A decimal above precision 18 casts to UINT128 too; native fails.
      results.add(TestRegions.cast(x, LogicalType.of(numeric)));
      results.add(TestRegions.cast(operands.get(DECIMALS.size() + i), left));
    }
    results.add(TestRegions.cast(text, left));
    // Quotients over operands widened to DECIMAL(38, s), as the binder widens them, at Spark's
    // quotient type: by DECIMAL(1, 0), by itself and by DECIMAL(38, 10), which together reach the
    // INT32, INT64 and INT128 results.
    for (LogicalType right :
        new java.util.LinkedHashSet<>(
            List.of(LogicalType.decimal(1, 0), left, LogicalType.decimal(38, 10)))) {
      ExpressionDescription y = operands.get(DECIMALS.indexOf(right));
      results.add(
          TestRegions.call(
              "/",
              quotientResult(left, right),
              TestRegions.cast(
                  x, LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, scale(left))),
              TestRegions.cast(
                  y, LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, scale(right)))));
    }
    // Remainders over operands widened to DECIMAL(38, s), as the binder widens operands of
    // unequal integer digits, at native's remainder type: by DECIMAL(1, 0) and by DECIMAL(38,
    // 10), which together reach every result width.
    for (LogicalType right : List.of(LogicalType.decimal(1, 0), LogicalType.decimal(38, 10))) {
      ExpressionDescription y = operands.get(DECIMALS.indexOf(right));
      int remainderScale = Math.max(scale(left), scale(right));
      int remainderPrecision =
          Math.min(
              LogicalType.MAX_DECIMAL_PRECISION,
              Math.min(precision(left) - scale(left), precision(right) - scale(right))
                  + remainderScale);
      results.add(
          TestRegions.call(
              "%",
              LogicalType.decimal(remainderPrecision, remainderScale),
              TestRegions.cast(
                  x, LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, scale(left))),
              TestRegions.cast(
                  y, LogicalType.decimal(LogicalType.MAX_DECIMAL_PRECISION, scale(right)))));
    }
    // Decimal ABS keeps its integer kernel; FLOOR and CEIL give scale 0 at the same precision.
    LogicalType whole = LogicalType.decimal(precision(left), 0);
    results.add(TestRegions.call("FLOOR", whole, x));
    results.add(TestRegions.call("CEIL", whole, x));
    results.add(TestRegions.call("ABS", left, x));
    List<DecimalRegion> regions = new ArrayList<>();
    for (int from = 0; from < results.size(); from += DECIMAL_RESULTS_PER_REGION) {
      List<ExpressionDescription> group =
          results.subList(from, Math.min(results.size(), from + DECIMAL_RESULTS_PER_REGION));
      regions.add(decimalRegion(left, slots, group, reached));
    }
    return regions;
  }

  /** Spark's quotient type with precision loss allowed, as the binder types decimal {@code /}. */
  private static LogicalType quotientResult(LogicalType left, LogicalType right) {
    int integerDigits = precision(left) - scale(left) + scale(right);
    int scale = Math.max(6, scale(left) + precision(right) + 1);
    int limit = LogicalType.MAX_DECIMAL_PRECISION;
    return integerDigits + scale <= limit
        ? LogicalType.decimal(integerDigits + scale, scale)
        : LogicalType.decimal(limit, Math.max(limit - integerDigits, Math.min(scale, 6)));
  }

  /** One projection region of {@code results} over the operand slots {@code operandSlots}. */
  private static DecimalRegion decimalRegion(
      LogicalType left,
      List<LogicalTypeId> operandSlots,
      List<ExpressionDescription> results,
      Set<KernelDescriptor> reached) {
    List<LogicalTypeId> slots = new ArrayList<>(operandSlots);
    List<ExpressionStageRegion.Computed> computed = new ArrayList<>();
    List<DataPos> watched = new ArrayList<>();
    for (ExpressionDescription result : results) {
      collectKernels(result, reached);
      DataPos target = new DataPos(0, slots.size());
      slots.add(physicalId(result.logicalType()));
      computed.add(new ExpressionStageRegion.Computed(result, target, false));
      watched.add(target);
    }
    int outputs = slots.size() - operandSlots.size();
    List<Integer> outputSlots = new ArrayList<>();
    for (int i = 0; i < outputs; i++) {
      outputSlots.add(operandSlots.size() + i);
    }
    List<RegionHarness.ChunkSpec> chunks =
        List.of(new RegionHarness.ChunkSpec(false, slots, outputSlots, false));
    ExpressionStageRegion region =
        region(projection(1, computed.toArray(ExpressionStageRegion.Computed[]::new)));
    return new DecimalRegion(left, region, chunks, slots, outputs, watched);
  }

  /** Whether the descriptor is a decimal kernel, which takes constants from logical types. */
  static boolean isDecimal(KernelDescriptor descriptor) {
    return switch (descriptor.implementation()) {
      case DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          CAST_TO_DECIMAL,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS,
          DECIMAL_FLOOR,
          DECIMAL_CEIL ->
          true;
      default -> false;
    };
  }

  /**
   * One batch of 300 rows: decimal operands hold scaled integers 1 to 3, numeric operands 1 to 3 or
   * 1.5 and 2.5, the STRING operand the text of 1.25 to 3.25, and every seventh row is null, so no
   * result leaves its type's range.
   */
  static RegionHarness.Batch decimalBatch(
      List<LogicalTypeId> slots, int outputs, SelectionForm form) {
    int rows = 300;
    Object[][] values = new Object[slots.size()][rows];
    for (int slot = 0; slot < slots.size() - outputs; slot++) {
      LogicalTypeId type = slots.get(slot);
      for (int row = 0; row < rows; row++) {
        if ((row + slot) % 7 == 0) {
          continue;
        }
        long value = row % 3 + 1;
        values[slot][row] =
            switch (type) {
              case DOUBLE -> value + 0.5;
              case FLOAT -> value + 0.5f;
              // Rounds to every decimal of DECIMALS at its scale.
              case STRING -> " " + value + ".25 ";
              default -> small(type.physicalType(), (int) value - 1);
            };
      }
    }
    int[] positions = new int[rows / 2];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = 2 * i + 1;
    }
    return new RegionHarness.Batch(
        List.of(new RegionHarness.ChunkBatch(rows, 0, form, positions, 0, values)));
  }

  /** The integer type ID whose layout holds a decimal, or the ID itself. */
  private static LogicalTypeId physicalId(LogicalType type) {
    if (type.id() != LogicalTypeId.DECIMAL) {
      return type.id();
    }
    return switch (type.physicalType()) {
      case INT16 -> LogicalTypeId.INT16;
      case INT32 -> LogicalTypeId.INT32;
      case INT64 -> LogicalTypeId.INT64;
      default -> LogicalTypeId.INT128;
    };
  }

  private static void collectKernels(ExpressionDescription description, Set<KernelDescriptor> out) {
    if (description instanceof ExpressionDescription.Function function) {
      out.add(function.kernel());
      for (ExpressionDescription child : function.children()) {
        collectKernels(child, out);
      }
    }
  }

  /** Native resultingParams of decimal {@code +} and {@code -}. */
  private static LogicalType additionResult(LogicalType left, LogicalType right) {
    int p1 = precision(left);
    int s1 = scale(left);
    int p2 = precision(right);
    int s2 = scale(right);
    int precision = Math.min(38, Math.max(s1, s2) + Math.max(p1 - s1, p2 - s2) + 1);
    int scale = Math.min(precision, Math.max(s1, s2));
    if (Math.max(p1 - s1, p2 - s2) < Math.min(38, precision) - scale) {
      scale = Math.min(precision, 38) - Math.max(p1 - s1, p2 - s2);
    }
    return LogicalType.decimal(precision, scale);
  }

  private static int precision(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).precision();
  }

  private static int scale(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
  }

  /** A one-node filter region over the descriptor's physical input types. */
  static ExpressionStageRegion filterRegion(KernelDescriptor descriptor, boolean flat) {
    return filterRegion(descriptor, flat, null);
  }

  /**
   * A one-node filter region over the descriptor's physical input types; with {@code parameter}
   * non-null, the last input is query parameter 0 of that type instead of a column.
   */
  static ExpressionStageRegion filterRegion(
      KernelDescriptor descriptor, boolean flat, LogicalTypeId parameter) {
    if (isTemporalFunction(descriptor)) {
      ExpressionDescription call = temporalCall(descriptor, flat, parameter);
      return region(Set.of(1), filter(1, call("IS_NOT_NULL", call), flat ? -1 : 0));
    }
    if (descriptor.implementation().isTemporalCast()) {
      // A temporal cast's kernel takes its logical types: CAST(x AS target) > 0 over the source.
      LogicalTypeId[] pair = temporalPair(descriptor);
      ExpressionDescription cast =
          TestRegions.cast(ref(pair[0], flat ? 1 : 0, slot(pair[0])), LogicalType.of(pair[1]));
      Object zero = pair[1] == LogicalTypeId.DATE ? (Object) 0 : (Object) 0L;
      ExpressionDescription predicate =
          call("GREATER_THAN", cast, TestRegions.literal(pair[1], zero));
      return region(Set.of(1), filter(1, predicate, flat ? -1 : 0));
    }
    List<ExpressionDescription> children = new ArrayList<>();
    List<LogicalTypeId> inputs = inputLogicals(descriptor);
    for (int i = 0; i < inputs.size(); i++) {
      LogicalTypeId logical = inputs.get(i);
      if (parameter != null && i == inputs.size() - 1) {
        children.add(
            new ExpressionDescription.Parameter(
                io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(logical),
                0,
                TestRegions.source("$p")));
        continue;
      }
      int chunk = flat ? 1 : 0;
      int slot = slot(logical);
      children.add(ref(logical, chunk, slot));
    }
    ExpressionDescription call =
        call(
            functionName(descriptor.implementation()),
            children.toArray(ExpressionDescription[]::new));
    ExpressionDescription predicate =
        descriptor.outputType() == PhysicalTypeId.BOOL
            ? call
            : call(
                "GREATER_THAN",
                call,
                TestRegions.literal(
                    descriptor.implementation() == ScalarImplementation.TO_DATE
                        ? LogicalTypeId.DATE
                        : outputLogical(descriptor),
                    zero(descriptor.outputType())));
    if (flat) {
      return region(Set.of(1), filter(1, predicate, -1));
    }
    return region(Set.of(1), filter(1, predicate, 0));
  }

  /** The operands that are columns: a temporal kernel's unit, zone and width are constants. */
  static long columnOperands(KernelDescriptor descriptor) {
    return isTemporalFunction(descriptor)
        ? temporalOperands(descriptor.definition().method()).stream()
            .filter(LogicalTypeId.class::isInstance)
            .count()
        : descriptor.inputTypes().size();
  }

  /** Whether the descriptor parses STRING text into a number or a BOOL. */
  static boolean parsesText(KernelDescriptor descriptor) {
    return !descriptor.definition().isNone()
        && descriptor.definition().owner().equals("TextCastDefinitions")
        && descriptor.inputTypes().equals(List.of(PhysicalTypeId.STRING));
  }

  static boolean isTemporalFunction(KernelDescriptor descriptor) {
    return !descriptor.definition().isNone()
        && descriptor.definition().owner().equals("TemporalDefinitions");
  }

  /**
   * The operands of a temporal kernel: {@code U} a bound unit, {@code Z} a zone, {@code W} a width.
   */
  static List<Object> temporalOperands(String method) {
    LogicalTypeId date = LogicalTypeId.DATE;
    LogicalTypeId timestamp = LogicalTypeId.TIMESTAMP;
    LogicalTypeId instant = LogicalTypeId.TIMESTAMP_TZ;
    LogicalTypeId interval = LogicalTypeId.INTERVAL;
    LogicalTypeId int64 = LogicalTypeId.INT64;
    LogicalTypeId real = LogicalTypeId.DOUBLE;
    LogicalTypeId text = LogicalTypeId.STRING;
    return switch (method) {
      case "datePart", "truncateDate" -> List.of("U", date);
      case "timestampPart", "truncateTimestamp" -> List.of("U", timestamp);
      case "timestampSeconds", "lastDayOfTimestamp" -> List.of(timestamp);
      case "intervalPart" -> List.of("U", interval);
      case "intervalSeconds" -> List.of(interval);
      case "lastDayOfDate", "dateToEpochDay" -> List.of(date);
      case "makeDate" -> List.of(int64, int64, int64);
      case "fromEpoch", "intervalOf" -> List.of("U", int64);
      case "toEpoch" -> List.of("U", instant);
      case "dateFromEpochDay" -> List.of(int64);
      case "timeBucket" -> List.of("W", timestamp);
      case "timeBucketDate" -> List.of("W", date);
      case "instantToLocal" -> List.of("Z", instant);
      case "localToInstant" -> List.of("Z", timestamp);
      case "instantAddInterval", "instantSubtractInterval" -> List.of("Z", instant, interval);
      case "truncateInstant" -> List.of("U", "Z", instant);
      case "isNotFinite", "fromEpochSeconds" -> List.of(real);
      case "addDateDays", "subtractDateDays" -> List.of(date, int64);
      case "addDaysDate" -> List.of(int64, date);
      case "parseDateDefault", "parseTimestampText" -> List.of(text);
      case "parseInstantDefault" -> List.of(text, "Z");
      case "monthsBetween" -> List.of(timestamp, timestamp, LogicalTypeId.BOOL);
      case "makeTimestamp" -> List.of(int64, int64, int64, int64, int64, real, "Z");
      case "nextDay" -> List.of(date, text);
      case "zoneHandle" -> List.of(text);
      default -> throw new IllegalArgumentException("no operands for " + method);
    };
  }

  /** The kernel's call, with constants in their slots and a parameter as its last column. */
  private static ExpressionDescription temporalCall(
      KernelDescriptor descriptor, boolean flat, LogicalTypeId parameter) {
    List<Object> operands = temporalOperands(descriptor.definition().method());
    List<ExpressionDescription> children = new ArrayList<>();
    List<LogicalTypeId> types = new ArrayList<>();
    for (int i = 0; i < operands.size(); i++) {
      Object operand = operands.get(i);
      if (operand.equals("U")) {
        children.add(TestRegions.literal(LogicalTypeId.INT32, TemporalMath.YEAR));
        types.add(LogicalTypeId.INT32);
      } else if (operand.equals("Z")) {
        children.add(TestRegions.literal(LogicalTypeId.INT64, TimeZones.resolve("Asia/Kolkata")));
        types.add(LogicalTypeId.INT64);
      } else if (operand.equals("W")) {
        children.add(
            TestRegions.literal(LogicalTypeId.INTERVAL, new Int128(IntervalMath.word0(0, 1), 0L)));
        types.add(LogicalTypeId.INTERVAL);
      } else {
        LogicalTypeId logical = (LogicalTypeId) operand;
        types.add(logical);
        boolean asParameter = parameter != null && i == operands.size() - 1;
        children.add(
            asParameter
                ? new ExpressionDescription.Parameter(
                    LogicalType.of(logical), 0, TestRegions.source("$p"))
                : ref(logical, flat ? 1 : 0, slot(logical)));
      }
    }
    String name =
        switch (descriptor.implementation()) {
          case ADD -> "+";
          case SUBTRACT -> "-";
          default -> "_" + descriptor.implementation().name();
        };
    FunctionOverload overload =
        TestRegions.REGISTRY.lookup(name).orElseThrow().overloads().stream()
            .filter(candidate -> candidate.parameterTypes().equals(types))
            .findFirst()
            .orElseThrow();
    LogicalType result =
        overload.returnType() == LogicalTypeId.DECIMAL
            ? LogicalType.decimal(8, 6)
            : LogicalType.of(overload.returnType());
    return new ExpressionDescription.Function(
        overload, descriptor, children, result, TestRegions.source(name));
  }

  /**
   * The logical input types of a descriptor. An interval kernel's physical {@code INT32} is a
   * {@code DATE}, and its physical {@code INT64} a {@code TIMESTAMP} except for the factor and
   * divisor of {@code *} and {@code /}.
   */
  static List<LogicalTypeId> inputLogicals(KernelDescriptor descriptor) {
    List<LogicalTypeId> logicals = new ArrayList<>();
    boolean interval = IntervalStageTest.covers(descriptor);
    boolean factor =
        descriptor.implementation() == ScalarImplementation.MULTIPLY
            || descriptor.implementation() == ScalarImplementation.DIVIDE;
    for (PhysicalTypeId input : descriptor.inputTypes()) {
      PhysicalTypeId type = input == PhysicalTypeId.ANY ? PhysicalTypeId.INT64 : input;
      if (interval && type == PhysicalTypeId.INT32) {
        logicals.add(LogicalTypeId.DATE);
      } else if (interval && type == PhysicalTypeId.INT64 && !factor) {
        logicals.add(LogicalTypeId.TIMESTAMP);
      } else {
        logicals.add(logical(type));
      }
    }
    return logicals;
  }

  /** The logical output type a non-Boolean descriptor's result is compared at. */
  private static LogicalTypeId outputLogical(KernelDescriptor descriptor) {
    if (IntervalStageTest.covers(descriptor)
        && descriptor.implementation() != ScalarImplementation.DATE_DIFF) {
      return switch (descriptor.outputType()) {
        case INT32 -> LogicalTypeId.DATE;
        case INT64 -> LogicalTypeId.TIMESTAMP;
        default -> logical(descriptor.outputType());
      };
    }
    return logical(descriptor.outputType());
  }

  /** Zero in the runtime constant form of an integer width. */
  static Object zero(PhysicalTypeId type) {
    if (type == PhysicalTypeId.DOUBLE) {
      return 0.0;
    }
    if (type == PhysicalTypeId.FLOAT) {
      return 0.0f;
    }
    return switch (type.width()) {
      case 16 -> new Int128(0L, 0L);
      case 8 -> 0L;
      case 4 -> 0;
      case 2 -> (short) 0;
      default -> (byte) 0;
    };
  }

  /** A small non-zero value in the runtime form of an integer width, so no kernel fails. */
  private static Object small(PhysicalTypeId type, int row) {
    long value = row % 9 + 1;
    if (type == PhysicalTypeId.DOUBLE) {
      // Halves exercise the casts' half-even rounding.
      return value + 0.5;
    }
    if (type == PhysicalTypeId.FLOAT) {
      return value + 0.5f;
    }
    return integer(type, value);
  }

  private static Object integer(PhysicalTypeId type, long value) {
    return switch (type.width()) {
      case 16 -> new Int128(value, 0L);
      case 8 -> value;
      case 4 -> (int) value;
      case 2 -> (short) value;
      default -> (byte) value;
    };
  }

  /**
   * Small operands of mixed fields for the interval kernels, so this coverage run never overflows
   * or divides by zero; {@code IntervalStageTest} and the tier differential cover the failures.
   */
  private static RegionHarness.Batch withSafeIntervalOperands(RegionHarness.Batch batch) {
    for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
      Object[] intervals = chunk.values()[slot(LogicalTypeId.INTERVAL)];
      Object[] dates = chunk.values()[slot(LogicalTypeId.DATE)];
      Object[] timestamps = chunk.values()[slot(LogicalTypeId.TIMESTAMP)];
      Object[] factors = chunk.values()[slot(LogicalTypeId.INT64)];
      for (int row = 0; row < intervals.length; row++) {
        if (intervals[row] != null) {
          long word0 = IntervalMath.word0(row % 5 - 2, row % 7 - 3);
          intervals[row] = new Int128(word0, (row % 11 - 5) * 3_600_000_000L);
        }
        if (dates[row] != null) {
          dates[row] = 18_000 + row % 31;
        }
        if (timestamps[row] != null) {
          timestamps[row] = 1_600_000_000_000_000L + row * 1_000_003L;
        }
        if (factors[row] != null) {
          factors[row] = (long) (row % 9 + 1);
        }
      }
    }
    return batch;
  }

  /** Instants, seconds and text that no temporal kernel rejects. */
  private static void withSafeTemporalOperands(RegionHarness.Batch batch) {
    for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
      Object[] instants = chunk.values()[slot(LogicalTypeId.TIMESTAMP_TZ)];
      Object[] reals = chunk.values()[slot(LogicalTypeId.DOUBLE)];
      Object[] strings = chunk.values()[slot(LogicalTypeId.STRING)];
      for (int row = 0; row < instants.length; row++) {
        if (instants[row] != null) {
          instants[row] = 1_600_000_000_000_000L + row * 1_000_003L;
        }
        if (reals[row] != null) {
          reals[row] = row + 0.5;
        }
        if (strings[row] != null) {
          strings[row] = "2010-01-0" + (row % 9 + 1);
        }
      }
    }
  }

  /**
   * Fields every row of which names a valid timestamp, weekday or zone, so the coverage run never
   * fails; the failure paths have their own tests. {@code make_timestamp} reads one INT64 column
   * for all five fields, so its values are valid months, days, hours and minutes alike.
   */
  private static void withValidTemporalFields(
      KernelDescriptor descriptor, RegionHarness.Batch batch) {
    String[] names =
        switch (descriptor.implementation()) {
          case NEXT_DAY -> new String[] {"mo", "Tue", "WEDNESDAY", "th", "fri", "Sat", "SUNDAY"};
          case ZONE_HANDLE -> new String[] {"UTC", "+05:30", "Europe/Amsterdam", "PST", "UTC-8"};
          default -> null;
        };
    for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
      Object[] strings = chunk.values()[slot(LogicalTypeId.STRING)];
      Object[] longs = chunk.values()[slot(LogicalTypeId.INT64)];
      Object[] reals = chunk.values()[slot(LogicalTypeId.DOUBLE)];
      for (int row = 0; row < strings.length; row++) {
        if (names != null && strings[row] != null) {
          strings[row] = names[row % names.length];
        }
        if (descriptor.implementation() == ScalarImplementation.MAKE_TIMESTAMP) {
          if (longs[row] != null) {
            longs[row] = 1L + row % 12;
          }
          if (reals[row] != null) {
            reals[row] = row % 60 + 0.25;
          }
        }
      }
    }
  }

  static RegionHarness.Batch batch(KernelDescriptor descriptor, boolean flat) {
    RegionHarness.Batch batch =
        TestStages.batch(
            new Random(descriptor.implementation().ordinal() * 31L + (flat ? 1 : 0)),
            CHUNKS,
            256,
            0,
            SelectionForm.ALL,
            100,
            15);
    if (IntervalStageTest.covers(descriptor) || isTemporalFunction(descriptor)) {
      withSafeTemporalOperands(batch);
      withValidTemporalFields(descriptor, batch);
      return withSafeIntervalOperands(batch);
    }
    // Arithmetic over one column computes x op x: keep the values non-zero and small, so this
    // coverage run never overflows or divides by zero; the failure paths have their own tests.
    if (descriptor.outputType() == PhysicalTypeId.INT64) {
      for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
        Object[] longs = chunk.values()[0];
        for (int row = 0; row < longs.length; row++) {
          if (longs[row] != null) {
            longs[row] = (long) (row % 97) - 48 == 0 ? 7L : (long) (row % 97) - 48;
          }
        }
      }
    }
    // FACTORIAL fails above 20: read -2..20.
    if (descriptor.implementation() == ScalarImplementation.FACTORIAL) {
      for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
        Object[] longs = chunk.values()[0];
        for (int row = 0; row < longs.length; row++) {
          if (longs[row] != null) {
            longs[row] = (long) (row % 23) - 2;
          }
        }
      }
    }
    // The other integer widths' arithmetic and casts read small positive values, which fit every
    // width, so this coverage run never fails; the failure paths have their own tests.
    if (descriptor.implementation() != ScalarImplementation.TO_DATE
        && descriptor.outputType() != PhysicalTypeId.BOOL) {
      for (PhysicalTypeId input : descriptor.inputTypes()) {
        boolean cast = descriptor.implementation().name().startsWith("CAST_TO_");
        // Unsigned negation fails for every value but 0.
        boolean unsignedNegation =
            descriptor.implementation() == ScalarImplementation.NEGATE
                && (input == PhysicalTypeId.UINT64
                    || input == PhysicalTypeId.UINT32
                    || input == PhysicalTypeId.UINT16
                    || input == PhysicalTypeId.UINT8
                    || input == PhysicalTypeId.UINT128);
        if ((input == PhysicalTypeId.INT64 && !cast)
            || !GeneratedRegionStage.isFixedWidthValue(input)) {
          continue;
        }
        for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
          Object[] values = chunk.values()[slot(logical(input))];
          for (int row = 0; row < values.length; row++) {
            if (values[row] != null) {
              values[row] = unsignedNegation ? integer(input, 0) : small(input, row);
            }
          }
        }
      }
    }
    if (descriptor.implementation().isTemporalCast()) {
      // Small values of both signs with remainders below each unit, so no conversion overflows;
      // the overflow paths have their own tests.
      LogicalTypeId source = temporalPair(descriptor)[0];
      for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
        Object[] values = chunk.values()[slot(source)];
        for (int row = 0; row < values.length; row++) {
          if (values[row] != null) {
            long value = (row % 19 - 9) * 1001L;
            values[row] = source == LogicalTypeId.DATE ? (Object) (int) value : (Object) value;
          }
        }
      }
      return batch;
    }
    if (parsesText(descriptor)) {
      // Text every target parses, padded with the whitespace the parse trims; the failure paths
      // have their own tests.
      for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
        Object[] strings = chunk.values()[slot(LogicalTypeId.STRING)];
        for (int row = 0; row < strings.length; row++) {
          if (strings[row] != null) {
            strings[row] =
                descriptor.outputType() == PhysicalTypeId.BOOL
                    ? (row % 3 == 0 ? " TRUE" : row % 3 == 1 ? "0 " : "f")
                    : " " + (row % 100) + " ";
          }
        }
      }
      return batch;
    }
    if (descriptor.implementation() == ScalarImplementation.TO_DATE) {
      for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
        Object[] strings = chunk.values()[1];
        for (int row = 0; row < strings.length; row++) {
          if (strings[row] != null) {
            strings[row] = "2010-01-0" + (row % 9 + 1);
          }
        }
      }
    }
    return batch;
  }

  private static String functionName(ScalarImplementation implementation) {
    return switch (implementation) {
      case TO_DATE -> "DATE";
      case OFFSET -> "OFFSET";
      case ADD -> "+";
      case SUBTRACT -> "-";
      case MULTIPLY -> "*";
      case DIVIDE -> "/";
      case MODULO -> "%";
      case CAST_TO_INT64 -> "TO_INT64";
      case CAST_TO_INT32 -> "TO_INT32";
      case CAST_TO_INT16 -> "TO_INT16";
      case CAST_TO_INT8 -> "TO_INT8";
      case CAST_TO_UINT64 -> "TO_UINT64";
      case CAST_TO_UINT32 -> "TO_UINT32";
      case CAST_TO_UINT16 -> "TO_UINT16";
      case CAST_TO_UINT8 -> "TO_UINT8";
      case CAST_TO_DOUBLE -> "TO_DOUBLE";
      case CAST_TO_FLOAT -> "TO_FLOAT";
      case CAST_TO_INT128 -> "TO_INT128";
      case CAST_TO_UINT128 -> "TO_UINT128";
      case CAST_TO_BOOL -> "TO_BOOL";
      case DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          CAST_TO_DECIMAL,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS,
          DECIMAL_FLOOR,
          DECIMAL_CEIL ->
          throw new AssertionError(
              "decimal kernels are covered by the decimal cases: " + implementation);
      case DATE_DIFF, TIMESTAMP_DIFF -> "-";
      case CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ ->
          throw new AssertionError(
              "temporal casts are built by their logical types: " + implementation);
      case POWER -> "^";
      case TEMPORAL_PART,
          TEMPORAL_SECOND_PART,
          INTERVAL_PART,
          INTERVAL_SECOND_PART,
          TEMPORAL_TRUNC,
          LAST_DAY,
          MAKE_DATE,
          ZONE_HANDLE,
          MONTHS_BETWEEN,
          NEXT_DAY,
          MAKE_TIMESTAMP,
          FROM_EPOCH,
          TO_EPOCH,
          UNIX_DATE,
          DATE_FROM_UNIX_DATE,
          INTERVAL_OF,
          TIME_BUCKET,
          INSTANT_TO_LOCAL,
          LOCAL_TO_INSTANT,
          INSTANT_ADD_INTERVAL,
          INSTANT_SUBTRACT_INTERVAL,
          INSTANT_TRUNC,
          IS_NOT_FINITE,
          FROM_EPOCH_SECONDS,
          DAY_NAME,
          MONTH_NAME,
          INTERVAL_TO_TEXT,
          TEXT_TO_INTERVAL,
          FORMAT_LOCAL,
          FORMAT_INSTANT,
          PARSE_DATE_PATTERN,
          PARSE_INSTANT_PATTERN,
          PARSE_DATE_DEFAULT,
          PARSE_INSTANT_DEFAULT,
          PARSE_TIMESTAMP_TEXT ->
          "_" + implementation.name();
      case EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          OR,
          NOT,
          IS_NOT_NULL,
          IS_NULL,
          NEGATE,
          CONTAINS,
          STARTS_WITH,
          ENDS_WITH,
          ABS,
          FLOOR,
          CEIL,
          ROUND,
          SIGN,
          SQRT,
          CBRT,
          LN,
          LOG10,
          LOG2,
          SIN,
          COS,
          TAN,
          COT,
          ASIN,
          ACOS,
          ATAN,
          ATAN2,
          DEGREES,
          RADIANS,
          EVEN,
          GAMMA,
          LGAMMA,
          FACTORIAL,
          PI,
          BITWISE_AND,
          BITWISE_OR,
          BITWISE_XOR,
          BITSHIFT_LEFT,
          BITSHIFT_RIGHT,
          XOR ->
          implementation.name();
      case UNIMPLEMENTED,
          PLUGIN,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          COLLECT,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          LIST_SORT,
          LIST_REVERSE_SORT,
          LIST_DISTINCT,
          LIST_UNIQUE,
          LIST_ANY_VALUE,
          LIST_HAS_ALL,
          LIST_HAS_ANY,
          LIST_MIN,
          LIST_MAX,
          LIST_SUM,
          LIST_PRODUCT,
          LIST_TO_STRING,
          LIST_REDUCE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES,
          LOWER,
          UPPER,
          INITCAP,
          TRIM,
          LTRIM,
          RTRIM,
          REPEAT,
          REPLACE,
          LPAD,
          RPAD,
          SUBSTRING,
          LEFT,
          RIGHT,
          REVERSE,
          STRING_EXTRACT,
          STRING_LIST_EXTRACT,
          STRING_SIZE,
          SPLIT_PART,
          BLOB_TO_TEXT,
          TEXT_TO_BLOB,
          UUID_TO_TEXT,
          CAST_TO_STRING,
          DECIMAL_TO_TEXT,
          DATE_TO_TEXT,
          TIMESTAMP_TO_TEXT,
          TIMESTAMP_TZ_TO_TEXT,
          TIMESTAMP_NS_TO_TEXT,
          TIMESTAMP_MS_TO_TEXT,
          TIMESTAMP_SEC_TO_TEXT,
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_EXTRACT,
          REGEXP_EXTRACT_ALL,
          REGEXP_SPLIT_TO_ARRAY,
          CONCAT,
          CONCAT_WS,
          STRING_SPLIT,
          LEVENSHTEIN,
          PROPERTIES_PACK ->
          throw new IllegalArgumentException(implementation + " is not fusable");
    };
  }

  private static LogicalTypeId logical(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> LogicalTypeId.BOOL;
      case INT64 -> LogicalTypeId.INT64;
      // A physical INT32 kernel serves both DATE and INT32 comparisons; INT32 also has arithmetic.
      case INT32 -> LogicalTypeId.INT32;
      case INT16 -> LogicalTypeId.INT16;
      case INT8 -> LogicalTypeId.INT8;
      case UINT64 -> LogicalTypeId.UINT64;
      case UINT32 -> LogicalTypeId.UINT32;
      case UINT16 -> LogicalTypeId.UINT16;
      case UINT8 -> LogicalTypeId.UINT8;
      case DOUBLE -> LogicalTypeId.DOUBLE;
      case FLOAT -> LogicalTypeId.FLOAT;
      case INT128 -> LogicalTypeId.INT128;
      case UINT128 -> LogicalTypeId.UINT128;
      case INTERVAL -> LogicalTypeId.INTERVAL;
      case STRING -> LogicalTypeId.STRING;
      case INTERNAL_ID -> LogicalTypeId.INTERNAL_ID;
      default -> throw new IllegalArgumentException("no logical type for " + type);
    };
  }

  static int slot(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> 0;
      case STRING -> 1;
      case DATE -> 2;
      case BOOL -> 3;
      case INTERNAL_ID -> 4;
      case INT32 -> 5;
      case INT16 -> 6;
      case INT8 -> 7;
      case UINT64 -> 8;
      case UINT32 -> 9;
      case UINT16 -> 10;
      case UINT8 -> 11;
      case DOUBLE -> 12;
      case FLOAT -> 13;
      case INT128 -> 14;
      case UINT128 -> 15;
      case TIMESTAMP -> 16;
      case TIMESTAMP_SEC -> 17;
      case TIMESTAMP_MS -> 18;
      case TIMESTAMP_NS -> 19;
      case TIMESTAMP_TZ -> 20;
      case INTERVAL -> 21;
      default -> throw new IllegalArgumentException("no slot for " + type);
    };
  }

  @Test
  void aStatedReasonFallsBackWithTheReasonInTheExplainReport() {
    ExpressionDescription.Function real =
        call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 0));
    KernelDescriptor unfusable =
        new KernelDescriptor(
            real.kernel().implementation(),
            real.kernel().definition(),
            real.kernel().inputTypes(),
            real.kernel().outputType(),
            real.kernel().nullRule(),
            real.kernel().errorBehavior(),
            real.kernel().sideEffect(),
            real.kernel().capability(),
            real.kernel().costPerRow(),
            real.kernel().kernelVersion(),
            real.kernel().kernelAbiVersion(),
            "measured too slow on this shape",
            real.kernel().nativeSource(),
            List.of());
    ExpressionDescription.Function changed =
        new ExpressionDescription.Function(
            real.overload(), unfusable, real.children(), real.type(), real.source());
    ExpressionStageRegion region = region(filter(1, changed, 0));
    StatementStages stages =
        new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER))
            .prepare(
                RegionHarness.plan(
                    new RegionHarness.Spec(region, CHUNKS, List.of(batchFor(region)), List.of())));
    String report = stages.explain();
    assertTrue(report.contains("measured too slow on this shape"), report);
    assertEquals("UNSUPPORTED_NODE", stages.regionStatus().get(1));
    assertTrue(stages.bindingsForExecution().isEmpty());
  }

  @Test
  void anOperationWithoutADefinitionFallsBackWithNoKernelDefinition() {
    var countOverload =
        io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry.builtIn()
            .lookup("COUNT")
            .orElseThrow()
            .matchAggregate(List.of(LogicalTypeId.INT64), false);
    KernelDescriptor aggregate = KernelDescriptors.forOverload(countOverload).orElseThrow();
    ExpressionDescription.Function noDefinition =
        new ExpressionDescription.Function(
            countOverload,
            aggregate,
            List.of(ref(LogicalTypeId.INT64, 0, 0)),
            LogicalTypeId.INT64,
            source("COUNT(c0.0)"));
    ExpressionStageRegion region =
        region(Set.of(1), projection(1, computed(noDefinition, 0, 5, false)));
    StatementStages stages =
        new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER))
            .prepare(
                RegionHarness.plan(
                    new RegionHarness.Spec(
                        region,
                        CHUNKS,
                        List.of(batchFor(region)),
                        List.of(
                            new io.github.semyonsinchenko.ladybug4j.expression.DataPos(0, 5)))));
    String report = stages.explain();
    assertTrue(report.contains("no kernel definition"), report);
    assertEquals("UNSUPPORTED_NODE", stages.regionStatus().get(1));
  }

  private static RegionHarness.Batch batchFor(ExpressionStageRegion region) {
    return TestStages.batch(new Random(9), CHUNKS, 128, 0, SelectionForm.ALL, 100, 10);
  }

  @Test
  void vectorApiSourcesEqualThePin() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertTrue(
        property != null, "ladybug4j.scanSourceRoots is not set by codegen/build.gradle.kts");
    Path rootDir = Path.of(System.getProperty("ladybug4j.rootDir", ".")).toAbsolutePath();
    SortedSet<String> actual = new TreeSet<>();
    int scanned = 0;
    for (String root : property.split(File.pathSeparator)) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root: " + dir);
      List<Path> sources;
      try (Stream<Path> walk = Files.walk(dir)) {
        sources =
            walk.filter(
                    path -> path.toString().endsWith(".java") && !path.endsWith("module-info.java"))
                .toList();
      }
      for (Path source : sources) {
        scanned++;
        if (Files.readString(source, StandardCharsets.UTF_8).contains("jdk.incubator.vector")) {
          actual.add(rootDir.relativize(source.toAbsolutePath()).toString());
        }
      }
    }
    assertTrue(scanned > 100, "only " + scanned + " production sources scanned");
    assertEquals(new TreeSet<>(PINNED_VECTOR_API_SOURCES), actual, "Vector API source list");
  }
}
