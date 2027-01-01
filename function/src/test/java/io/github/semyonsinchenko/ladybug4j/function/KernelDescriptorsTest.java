package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class KernelDescriptorsTest {

  @Test
  void everyImplementedOverloadHasExactlyOneMatchingDescriptor() {
    Set<KernelDescriptor> used = new HashSet<>();
    int overloads = 0;
    for (FunctionDescriptor function : FunctionRegistry.builtIn().descriptors()) {
      for (FunctionOverload overload : function.overloads()) {
        if (!overload.isImplemented()) {
          continue;
        }
        overloads++;
        if (overload.scalarImplementation().isList()
            || overload.scalarImplementation().isNested()) {
          // List, struct, map and union kernels are chosen by complete operand types: one per
          // element, key, or operand form.
          List<KernelDescriptor> list =
              KernelDescriptors.all().stream()
                  .filter(d -> d.implementation() == overload.scalarImplementation())
                  .filter(
                      d ->
                          overload.scalarImplementation().isVarLength()
                              || (d.inputTypes().size() == overload.parameterTypes().size()
                                  && d.inputTypes().get(0)
                                      == overload.parameterTypes().get(0).physicalType()))
                  .toList();
          assertFalse(list.isEmpty(), "no descriptor for " + overload);
          for (KernelDescriptor descriptor : list) {
            assertEquals(overload.nullRule(), descriptor.nullRule(), overload.toString());
            if (overload.scalarImplementation().choosesKernelByResult()) {
              // One overload covers every element type; it fails when any of its kernels can.
              assertTrue(
                  descriptor.errorBehavior() == ErrorBehavior.NEVER
                      || descriptor.errorBehavior() == overload.errorBehavior(),
                  overload.toString());
            } else {
              assertEquals(
                  overload.errorBehavior(), descriptor.errorBehavior(), overload.toString());
            }
            assertEquals(overload.vectorCapability(), descriptor.capability(), overload.toString());
            assertFalse(descriptor.unfusableReason().isEmpty(), descriptor.toString());
          }
          used.addAll(list);
          continue;
        }
        if (overload.parameterTypes().contains(LogicalTypeId.DECIMAL)
            || overload.returnType() == LogicalTypeId.DECIMAL) {
          // A decimal overload's kernel depends on the precision: one per physical width.
          List<KernelDescriptor> decimal = decimalDescriptors(overload);
          assertFalse(decimal.isEmpty(), overload.toString());
          for (KernelDescriptor descriptor : decimal) {
            assertEquals(overload.nullRule(), descriptor.nullRule(), overload.toString());
            assertEquals(overload.vectorCapability(), descriptor.capability(), overload.toString());
          }
          used.addAll(decimal);
          continue;
        }
        KernelDescriptor descriptor =
            KernelDescriptors.forOverload(overload)
                .orElseThrow(() -> new AssertionError("no descriptor for " + overload));
        // A temporal cast's descriptors of one target share the physical input type; the logical
        // source picks the definition.
        long exact =
            KernelDescriptors.all().stream()
                .filter(d -> d.implementation() == descriptor.implementation())
                .filter(d -> d.inputTypes().equals(descriptor.inputTypes()))
                .filter(
                    d ->
                        !overload.scalarImplementation().isTemporalCast()
                            || d.definition().equals(descriptor.definition()))
                .count();
        assertEquals(1, exact, overload.toString());
        assertEquals(overload.nullRule(), descriptor.nullRule(), overload.toString());
        assertEquals(overload.errorBehavior(), descriptor.errorBehavior(), overload.toString());
        assertEquals(overload.sideEffect(), descriptor.sideEffect(), overload.toString());
        assertEquals(overload.vectorCapability(), descriptor.capability(), overload.toString());
        assertEquals(overload.codegenAbiVersion(), descriptor.kernelAbiVersion());
        // A JSON result is computed by its STRING kernel.
        PhysicalTypeId output = overload.returnType().physicalType();
        assertEquals(
            output == PhysicalTypeId.JSON ? PhysicalTypeId.STRING : output,
            descriptor.outputType());
        used.add(descriptor);
      }
    }
    assertTrue(overloads > 30);
    // LABEL, PATTERN_PACK, PATH_PACK and PROPERTIES_PACK are the internal descriptors: the
    // binder's _LABEL rewrite, the node/rel pattern evaluator, the path evaluator and the binder's
    // one-argument PROPERTIES use them, name lookup never reaches them, so no registered overload
    // names them. Their internal overloads still match them exactly.
    for (FunctionOverload internal :
        List.of(
            FunctionRegistry.LABEL,
            FunctionRegistry.PATTERN_PACK,
            FunctionRegistry.PATH_PACK,
            FunctionRegistry.PROPERTIES_PACK)) {
      KernelDescriptor descriptor =
          KernelDescriptors.lookup(
                  internal.scalarImplementation(),
                  internal.parameterTypes().stream().map(LogicalTypeId::physicalType).toList())
              .orElseThrow();
      assertEquals(internal.nullRule(), descriptor.nullRule(), internal.toString());
      assertEquals(internal.errorBehavior(), descriptor.errorBehavior(), internal.toString());
      assertEquals(internal.vectorCapability(), descriptor.capability(), internal.toString());
    }
    Set<KernelDescriptor> registered = new HashSet<>(KernelDescriptors.all());
    registered.removeIf(
        d ->
            d.implementation() == ScalarImplementation.LABEL
                || d.implementation() == ScalarImplementation.PATTERN_PACK
                || d.implementation() == ScalarImplementation.PATH_PACK
                || d.implementation() == ScalarImplementation.PROPERTIES_PACK);
    List<String> withoutOverload = new ArrayList<>();
    for (KernelDescriptor descriptor : registered) {
      if (!used.contains(descriptor)) {
        withoutOverload.add(
            descriptor.implementation()
                + ""
                + descriptor.inputTypes()
                + "->"
                + descriptor.outputType());
      }
    }
    assertEquals(List.of(), withoutOverload, "descriptors without an overload");
    assertTrue(registered.containsAll(used), "overloads resolved to unregistered descriptors");
  }

  @Test
  void anyTypedDescriptorsMatchEveryPhysicalType() {
    KernelDescriptor isNotNull =
        KernelDescriptors.lookup(ScalarImplementation.IS_NOT_NULL, List.of(PhysicalTypeId.STRING))
            .orElseThrow();
    assertEquals(List.of(PhysicalTypeId.ANY), isNotNull.inputTypes());
    // One equality definition serves both 128-bit types.
    assertEquals(
        "equalsInt128",
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS,
                List.of(PhysicalTypeId.UINT128, PhysicalTypeId.UINT128))
            .orElseThrow()
            .definition()
            .method());
    // "=" over the floating types names the existing equality bodies.
    assertEquals(
        "equalsDouble",
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS, List.of(PhysicalTypeId.DOUBLE, PhysicalTypeId.DOUBLE))
            .orElseThrow()
            .definition()
            .method());
  }

  /**
   * A temporal cast's kernel follows its logical source and target, never only the shared physical
   * {@code INT64}; timestamp comparisons and MIN are the {@code INT64} kernels.
   */
  /** These share the physical inputs of integer {@code SUBTRACT}. */
  @Test
  void dateAndTimestampDifferencesAreNotIntegerSubtraction() {
    KernelDescriptor dates =
        KernelDescriptors.lookup(
                ScalarImplementation.DATE_DIFF, List.of(PhysicalTypeId.INT32, PhysicalTypeId.INT32))
            .orElseThrow();
    assertEquals("subtractDates", dates.definition().method());
    assertEquals("IntervalDefinitions", dates.definition().owner());
    assertEquals(PhysicalTypeId.INT64, dates.outputType());
    assertEquals(ErrorBehavior.NEVER, dates.errorBehavior());
    KernelDescriptor timestamps =
        KernelDescriptors.lookup(
                ScalarImplementation.TIMESTAMP_DIFF,
                List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64))
            .orElseThrow();
    assertEquals("subtractTimestamps", timestamps.definition().method());
    assertEquals(PhysicalTypeId.INTERVAL, timestamps.outputType());
    assertTrue(timestamps.wideOutput());
    assertEquals(ErrorBehavior.NEVER, timestamps.errorBehavior());
    for (PhysicalTypeId width : List.of(PhysicalTypeId.INT32, PhysicalTypeId.INT64)) {
      KernelDescriptor integer =
          KernelDescriptors.lookup(ScalarImplementation.SUBTRACT, List.of(width, width))
              .orElseThrow();
      assertEquals(width, integer.outputType());
      assertEquals("ArithmeticDefinitions", integer.definition().owner());
    }
  }

  /** The {@code (list, ANY)} position kernel would report "not found". */
  @Test
  void anIntervalElementHasItsOwnListAndMapKernels() {
    List<PhysicalTypeId> inputs = List.of(PhysicalTypeId.LIST, PhysicalTypeId.INTERVAL);
    assertEquals(
        "positionInterval",
        KernelDescriptors.lookup(ScalarImplementation.LIST_POSITION, inputs)
            .orElseThrow()
            .definition()
            .method());
    assertEquals(
        "containsInterval",
        KernelDescriptors.lookup(ScalarImplementation.LIST_CONTAINS, inputs)
            .orElseThrow()
            .definition()
            .method());
    assertEquals(
        "mapExtractInterval",
        KernelDescriptors.lookup(ScalarImplementation.MAP_EXTRACT, inputs)
            .orElseThrow()
            .definition()
            .method());
  }

  @Test
  void temporalCastsResolveByLogicalTypes() {
    record Case(LogicalTypeId source, LogicalTypeId target, String definition) {}
    for (Case c :
        List.of(
            new Case(LogicalTypeId.TIMESTAMP_SEC, LogicalTypeId.TIMESTAMP, "castSecondsToMicros"),
            new Case(LogicalTypeId.TIMESTAMP_MS, LogicalTypeId.TIMESTAMP, "castMillisToMicros"),
            new Case(LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP, "castNanosToMicros"),
            new Case(LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP, "castInt64ToInt64"),
            new Case(
                LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP_SEC, "castMicrosToSeconds"),
            new Case(LogicalTypeId.TIMESTAMP, LogicalTypeId.DATE, "castMicrosToDate"),
            new Case(LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP_NS, "castDateToNanos"))) {
      KernelDescriptor descriptor =
          KernelDescriptors.forTypes(
                  FunctionRegistry.temporalCastImplementation(c.target()),
                  List.of(LogicalType.of(c.source())),
                  LogicalType.of(c.target()))
              .orElseThrow();
      assertEquals(c.definition(), descriptor.definition().method(), c.toString());
      assertEquals(List.of(c.source().physicalType()), descriptor.inputTypes());
      assertEquals(c.target().physicalType(), descriptor.outputType());
      assertEquals(
          descriptor, KernelDescriptors.temporalCast(c.source(), c.target()).orElseThrow());
    }
    assertTrue(
        KernelDescriptors.temporalCast(LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP).isEmpty());
    assertTrue(
        KernelDescriptors.temporalCast(LogicalTypeId.TIMESTAMP, LogicalTypeId.INT64).isEmpty());
    FunctionRegistry registry = FunctionRegistry.builtIn();
    KernelDescriptor lessThan =
        KernelDescriptors.forOverload(
                registry
                    .lookup("LESS_THAN")
                    .orElseThrow()
                    .matchScalar(List.of(LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP_NS)))
            .orElseThrow();
    assertEquals("lessThanInt64", lessThan.definition().method());
    KernelDescriptor min =
        KernelDescriptors.forOverload(
                registry
                    .lookup("MIN")
                    .orElseThrow()
                    .matchAggregate(List.of(LogicalTypeId.TIMESTAMP_TZ), false))
            .orElseThrow();
    assertEquals(List.of(PhysicalTypeId.INT64), min.inputTypes());
  }

  @Test
  void eachAggregateResolvesItsOwnDescriptor() {
    FunctionRegistry registry = FunctionRegistry.builtIn();
    KernelDescriptor count =
        KernelDescriptors.forOverload(
                registry
                    .lookup("COUNT")
                    .orElseThrow()
                    .matchAggregate(List.of(LogicalTypeId.INT64), false))
            .orElseThrow();
    KernelDescriptor sum =
        KernelDescriptors.forOverload(
                registry
                    .lookup("SUM")
                    .orElseThrow()
                    .matchAggregate(List.of(LogicalTypeId.INT64), false))
            .orElseThrow();
    assertEquals(ScalarImplementation.COUNT, count.implementation());
    assertEquals(PhysicalTypeId.INT64, count.outputType());
    assertEquals(ScalarImplementation.SUM, sum.implementation());
    assertEquals(PhysicalTypeId.INT128, sum.outputType());
    assertEquals(ErrorBehavior.OVERFLOW, sum.errorBehavior());
    KernelDescriptor minDate =
        KernelDescriptors.forOverload(
                registry
                    .lookup("MIN")
                    .orElseThrow()
                    .matchAggregate(List.of(LogicalTypeId.DATE), true))
            .orElseThrow();
    assertEquals(List.of(PhysicalTypeId.INT32), minDate.inputTypes());
    assertEquals(PhysicalTypeId.INT32, minDate.outputType());
  }

  /**
   * The kernels a decimal overload resolves to through {@link KernelDescriptors#forTypes}: one
   * decimal type of each physical width, every product width of {@code *}, and both scale
   * directions of a cast between decimals.
   */
  private static List<KernelDescriptor> decimalDescriptors(FunctionOverload overload) {
    List<LogicalType> widths =
        List.of(
            LogicalType.decimal(4, 2),
            LogicalType.decimal(9, 3),
            LogicalType.decimal(18, 4),
            LogicalType.decimal(38, 10));
    ScalarImplementation implementation = overload.scalarImplementation();
    List<KernelDescriptor> out = new ArrayList<>();
    List<LogicalTypeId> parameters = overload.parameterTypes();
    if (implementation == ScalarImplementation.MULTIPLY) {
      for (int p1 = 1; p1 <= 38; p1++) {
        for (int p2 = 1; p1 + p2 + 1 <= 38; p2++) {
          LogicalType left = LogicalType.decimal(p1, 0);
          LogicalType right = LogicalType.decimal(p2, 0);
          out.add(
              KernelDescriptors.forTypes(
                      implementation, List.of(left, right), LogicalType.decimal(p1 + p2 + 1, 0))
                  .orElseThrow(() -> new AssertionError(left + " * " + right)));
        }
      }
      // A narrow decimal times an integer operand's DECIMAL(d, 0) past
      // precision 38, capped at 38 and checked, in both operand orders.
      LogicalType capped = LogicalType.decimal(38, 0);
      for (int narrow : new int[] {4, 9, 18}) {
        LogicalType small = LogicalType.decimal(narrow, 0);
        LogicalType wide = LogicalType.decimal(38, 0);
        for (List<LogicalType> inputs : List.of(List.of(small, wide), List.of(wide, small))) {
          KernelDescriptor descriptor =
              KernelDescriptors.forTypes(implementation, inputs, capped)
                  .orElseThrow(() -> new AssertionError(inputs + " capped"));
          assertEquals(ScalarImplementation.DECIMAL_MULTIPLY_CAPPED, descriptor.implementation());
          out.add(descriptor);
        }
      }
      return out;
    }
    if (implementation == ScalarImplementation.DIVIDE) {
      // The binder widens both operands to DECIMAL(38, s); a quotient's precision is at least 8,
      // so its result widths are INT32, INT64 and INT128.
      List<LogicalType> inputs = List.of(LogicalType.decimal(38, 2), LogicalType.decimal(38, 2));
      for (LogicalType result :
          List.of(
              LogicalType.decimal(8, 6), LogicalType.decimal(11, 7), LogicalType.decimal(38, 20))) {
        KernelDescriptor descriptor =
            KernelDescriptors.forTypes(implementation, inputs, result)
                .orElseThrow(() -> new AssertionError("no quotient kernel to " + result));
        assertEquals(ScalarImplementation.DECIMAL_DIVIDE, descriptor.implementation());
        assertEquals(overload.errorBehavior(), descriptor.errorBehavior(), overload.toString());
        out.add(descriptor);
      }
      return out;
    }
    if (implementation == ScalarImplementation.MODULO) {
      // Operands of unequal integer digits are widened to DECIMAL(38, s1) and DECIMAL(38, s2),
      // one remainder kernel per result width; operands of the result type take the integer
      // remainder below.
      for (LogicalType result : widths) {
        List<LogicalType> inputs = List.of(LogicalType.decimal(38, 0), LogicalType.decimal(38, 2));
        KernelDescriptor descriptor =
            KernelDescriptors.forTypes(implementation, inputs, result)
                .orElseThrow(() -> new AssertionError("no remainder kernel to " + result));
        assertEquals(ScalarImplementation.DECIMAL_MODULO, descriptor.implementation());
        assertEquals(overload.errorBehavior(), descriptor.errorBehavior(), overload.toString());
        out.add(descriptor);
      }
    }
    if (implementation.isComparison()
        && !parameters.equals(List.of(LogicalTypeId.DECIMAL, LogicalTypeId.DECIMAL))) {
      // An exact comparison of a decimal with a 128-bit integer, whose
      // decimal operand the binder casts to precision 38; at scale 0 it is the INT128 kernel.
      for (LogicalType decimal : List.of(LogicalType.decimal(38, 0), LogicalType.decimal(38, 10))) {
        List<LogicalType> inputs = new ArrayList<>();
        for (LogicalTypeId parameter : parameters) {
          inputs.add(parameter == LogicalTypeId.DECIMAL ? decimal : LogicalType.of(parameter));
        }
        out.add(
            KernelDescriptors.forTypes(implementation, inputs, LogicalType.BOOL)
                .orElseThrow(() -> new AssertionError("no kernel for " + overload + " " + inputs)));
      }
      return out;
    }
    if (implementation.isComparison()) {
      // Two decimals at different scales compare through the DECIMAL_* kernels.
      out.add(
          KernelDescriptors.forTypes(
                  implementation,
                  List.of(LogicalType.decimal(38, 10), LogicalType.decimal(38, 2)),
                  LogicalType.BOOL)
              .orElseThrow());
    }
    for (LogicalType decimal : widths) {
      if (parameters.stream().allMatch(type -> type == LogicalTypeId.DECIMAL)
          && overload.returnType() == LogicalTypeId.DECIMAL
          && implementation == ScalarImplementation.CAST_TO_DECIMAL) {
        LogicalType unscaled = LogicalType.decimal(precision(decimal), 0);
        for (LogicalType target : widths) {
          // A target scale at least the source's casts up, a smaller one down.
          out.add(
              KernelDescriptors.forTypes(implementation, List.of(unscaled), target).orElseThrow());
          LogicalType integral = LogicalType.decimal(precision(target), 0);
          out.add(
              KernelDescriptors.forTypes(implementation, List.of(decimal), integral).orElseThrow());
        }
        continue;
      }
      List<LogicalType> inputs = new ArrayList<>();
      for (LogicalTypeId parameter : parameters) {
        inputs.add(parameter == LogicalTypeId.DECIMAL ? decimal : LogicalType.of(parameter));
      }
      // A decimal COLLECT returns a list of its argument.
      LogicalType output =
          overload.returnType() == LogicalTypeId.DECIMAL
              ? decimal
              : overload.returnType() == LogicalTypeId.LIST
                  ? LogicalType.list(decimal)
                  : LogicalType.of(overload.returnType());
      out.add(
          KernelDescriptors.forTypes(implementation, inputs, output)
              .orElseThrow(() -> new AssertionError("no kernel for " + overload + " " + inputs)));
    }
    return out;
  }

  private static int precision(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).precision();
  }

  private static int scale(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
  }

  /** A semantic change to a kernel must bump its version here, visibly. */
  /**
   * The decimal kernels that divide by their factor take its reciprocal after their other
   * constants: {@code FLOOR}, {@code CEIL}, downscaling casts and casts from a decimal to an
   * integer, the magic number and shift of a one-word computation and the {@code int128Reciprocal}
   * and shift of a two-word one; casts to a floating type, upscales and casts to a decimal, which
   * do not divide by it, take none.
   */
  @Test
  void factorDividingKernelsTakeTheFactorsReciprocal() {
    int dividing = 0;
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      List<KernelConstant> constants = descriptor.constants();
      boolean wide = constants.contains(KernelConstant.FACTOR_LOW);
      boolean divides =
          switch (descriptor.implementation()) {
            case DECIMAL_FLOOR, DECIMAL_CEIL, DECIMAL_DOWNSCALE -> true;
            case CAST_FROM_DECIMAL ->
                descriptor.outputType() != PhysicalTypeId.DOUBLE
                    && descriptor.outputType() != PhysicalTypeId.FLOAT;
            default -> false;
          };
      List<KernelConstant> reciprocal =
          wide
              ? List.of(KernelConstant.FACTOR_RECIPROCAL, KernelConstant.FACTOR_RECIPROCAL_SHIFT)
              : List.of(KernelConstant.FACTOR_MAGIC, KernelConstant.FACTOR_SHIFT);
      String what = descriptor.implementation() + " " + descriptor.definition().method();
      if (divides) {
        dividing++;
        assertEquals(reciprocal, constants.subList(constants.size() - 2, constants.size()), what);
      } else {
        for (KernelConstant constant :
            List.of(
                KernelConstant.FACTOR_MAGIC,
                KernelConstant.FACTOR_SHIFT,
                KernelConstant.FACTOR_RECIPROCAL,
                KernelConstant.FACTOR_RECIPROCAL_SHIFT)) {
          assertFalse(constants.contains(constant), what);
        }
      }
    }
    // FLOOR and CEIL per width, 16 downscales, 4 sources by 10 integer targets.
    assertEquals(8 + 16 + 40, dividing);
    // DECIMAL(18, 4) to INT32: the magic number of 10^4; DECIMAL(38, 30) downscaled by 10^25, past
    // 2^63, has no reciprocal.
    KernelDescriptor toInt32 =
        KernelDescriptors.all().stream()
            .filter(d -> d.definition().method().equals("castDecimal64ToInt32"))
            .findFirst()
            .orElseThrow();
    assertArrayEquals(
        new long[] {
          10_000L,
          io.github.semyonsinchenko.ladybug4j.function.kernel.DivisorMagic.magic(10_000L),
          io.github.semyonsinchenko.ladybug4j.function.kernel.DivisorMagic.shift(10_000L)
        },
        KernelDescriptors.constants(
            toInt32, List.of(LogicalType.decimal(18, 4)), LogicalType.of(LogicalTypeId.INT32)));
    KernelDescriptor downscale =
        KernelDescriptors.all().stream()
            .filter(d -> d.definition().method().equals("downscaleDecimal128ToDecimal128"))
            .findFirst()
            .orElseThrow();
    long[] values =
        KernelDescriptors.constants(
            downscale, List.of(LogicalType.decimal(38, 30)), LogicalType.decimal(38, 5));
    assertEquals(0L, values[values.length - 2]);
    assertEquals(0L, values[values.length - 1]);
  }

  @Test
  void kernelVersionsArePinned() {
    StringBuilder actual = new StringBuilder();
    StringBuilder temporal = new StringBuilder();
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      // Pinned as one block, with the definition, since several share inputs.
      if (!descriptor.definition().isNone()
          && descriptor.definition().owner().equals("TemporalDefinitions")) {
        temporal
            .append(descriptor.implementation())
            .append(descriptor.inputTypes())
            .append(" -> v")
            .append(descriptor.kernelVersion())
            .append(' ')
            .append(descriptor.definition().method())
            .append('\n');
        continue;
      }
      actual
          .append(descriptor.implementation())
          .append(descriptor.inputTypes())
          .append(" -> v")
          .append(descriptor.kernelVersion());
      // The decimal kernels share inputs and differ in their result width.
      if (!descriptor.definition().isNone()
          && descriptor.definition().owner().equals("DecimalDefinitions")) {
        actual.append(' ').append(descriptor.outputType());
      }
      // The temporal casts of one target, and the casts from and to text, share inputs and differ
      // in their definition.
      if (descriptor.implementation().isTemporalCast()
          || (!descriptor.definition().isNone()
              && descriptor.definition().owner().equals("TextCastDefinitions"))) {
        actual.append(' ').append(descriptor.definition().method());
      }
      actual.append('\n');
    }
    assertEquals(
        """
        ADD[INT32, INT64] -> v1 addDateDays
        ADD[INT64, INT32] -> v1 addDaysDate
        SUBTRACT[INT32, INT64] -> v1 subtractDateDays
        TEMPORAL_PART[INT32, INT32] -> v1 datePart
        TEMPORAL_PART[INT32, INT64] -> v1 timestampPart
        TEMPORAL_SECOND_PART[INT64] -> v1 timestampSeconds
        INTERVAL_PART[INT32, INTERVAL] -> v1 intervalPart
        INTERVAL_SECOND_PART[INTERVAL] -> v1 intervalSeconds
        TEMPORAL_TRUNC[INT32, INT32] -> v1 truncateDate
        TEMPORAL_TRUNC[INT32, INT64] -> v1 truncateTimestamp
        LAST_DAY[INT32] -> v1 lastDayOfDate
        LAST_DAY[INT64] -> v1 lastDayOfTimestamp
        MAKE_DATE[INT64, INT64, INT64] -> v1 makeDate
        FROM_EPOCH[INT32, INT64] -> v1 fromEpoch
        TO_EPOCH[INT32, INT64] -> v1 toEpoch
        UNIX_DATE[INT32] -> v1 dateToEpochDay
        DATE_FROM_UNIX_DATE[INT64] -> v1 dateFromEpochDay
        INTERVAL_OF[INT32, INT64] -> v1 intervalOf
        TIME_BUCKET[INTERVAL, INT64] -> v1 timeBucket
        TIME_BUCKET[INTERVAL, INT32] -> v1 timeBucketDate
        INSTANT_TRUNC[INT32, INT64, INT64] -> v1 truncateInstant
        IS_NOT_FINITE[DOUBLE] -> v1 isNotFinite
        FROM_EPOCH_SECONDS[DOUBLE] -> v1 fromEpochSeconds
        MONTHS_BETWEEN[INT64, INT64, BOOL] -> v1 monthsBetween
        MAKE_TIMESTAMP[INT64, INT64, INT64, INT64, INT64, DOUBLE, INT64] -> v1 makeTimestamp
        NEXT_DAY[INT32, STRING] -> v1 nextDay
        ZONE_HANDLE[STRING] -> v1 zoneHandle
        INSTANT_TO_LOCAL[INT64, INT64] -> v1 instantToLocal
        LOCAL_TO_INSTANT[INT64, INT64] -> v1 localToInstant
        INSTANT_ADD_INTERVAL[INT64, INT64, INTERVAL] -> v1 instantAddInterval
        INSTANT_SUBTRACT_INTERVAL[INT64, INT64, INTERVAL] -> v1 instantSubtractInterval
        DAY_NAME[INT32] -> v1 dayNameDate
        DAY_NAME[INT64] -> v1 dayNameTimestamp
        MONTH_NAME[INT32] -> v1 monthNameDate
        MONTH_NAME[INT64] -> v1 monthNameTimestamp
        INTERVAL_TO_TEXT[INTERVAL] -> v1 intervalToText
        TEXT_TO_INTERVAL[STRING] -> v1 textToInterval
        FORMAT_LOCAL[INT64, INT64, STRING] -> v1 formatLocal
        FORMAT_INSTANT[INT64, INT64, STRING] -> v1 formatInstant
        PARSE_DATE_PATTERN[STRING, STRING, INT64] -> v1 parseDatePattern
        PARSE_INSTANT_PATTERN[STRING, STRING, INT64] -> v1 parseInstantPattern
        PARSE_DATE_DEFAULT[STRING] -> v1 parseDateDefault
        PARSE_INSTANT_DEFAULT[STRING, INT64] -> v1 parseInstantDefault
        PARSE_TIMESTAMP_TEXT[STRING] -> v1 parseTimestampText
        """,
        temporal.toString());
    StringBuilder expected = new StringBuilder();
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (String type : List.of("BOOL", "INT64", "INT32", "STRING", "INTERNAL_ID")) {
        expected.append(comparison).append("[" + type + ", " + type + "] -> v1\n");
      }
    }
    expected
        .append("AND[BOOL, BOOL] -> v1\n")
        .append("OR[BOOL, BOOL] -> v1\n")
        .append("NOT[BOOL] -> v1\n")
        .append("IS_NOT_NULL[ANY] -> v1\n")
        .append("IS_NULL[ANY] -> v1\n")
        // The empty needle is contained.
        .append("CONTAINS[STRING, STRING] -> v2\n")
        .append("TO_DATE[STRING] -> v1\n");
    // The narrow and unsigned comparisons follow the original compared types.
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (String type : List.of("INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
        expected.append(comparison).append("[" + type + ", " + type + "] -> v1\n");
      }
    }
    for (String arithmetic : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "MODULO")) {
      expected.append(arithmetic).append("[INT64, INT64] -> v1\n");
    }
    expected.append("NEGATE[INT64] -> v1\n");
    for (String type : List.of("INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      for (String arithmetic : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "MODULO")) {
        expected.append(arithmetic).append("[" + type + ", " + type + "] -> v1\n");
      }
      // Unsigned negation is checked, version 2.
      expected.append("NEGATE[" + type + "] -> " + (type.startsWith("U") ? "v2" : "v1") + "\n");
    }
    for (String type :
        List.of(
            "INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8", "FLOAT",
            "DOUBLE")) {
      for (String rounding : List.of("ABS", "FLOOR", "CEIL")) {
        expected.append(rounding).append("[" + type + "] -> v1\n");
      }
    }
    for (String type : List.of("INT128", "UINT128")) {
      for (String rounding : List.of("ABS", "FLOOR", "CEIL")) {
        expected.append(rounding).append("[" + type + "] -> v1\n");
      }
    }
    // Decimal FLOOR and CEIL keep the operand's width.
    for (String width : List.of("INT16", "INT32", "INT64", "INT128")) {
      for (String rounding : List.of("DECIMAL_FLOOR", "DECIMAL_CEIL")) {
        expected.append(rounding).append("[" + width + "] -> v1 " + width + "\n");
      }
    }
    expected
        .append("SIGN[INT64] -> v1\n")
        .append("SIGN[DOUBLE] -> v1\n")
        .append("SIGN[FLOAT] -> v1\n");
    for (String unary :
        List.of(
            "SQRT", "CBRT", "LN", "LOG10", "LOG2", "SIN", "COS", "TAN", "COT", "ASIN", "ACOS",
            "ATAN", "DEGREES", "RADIANS", "EVEN", "GAMMA", "LGAMMA")) {
      expected.append(unary).append("[DOUBLE] -> v1\n");
    }
    expected
        .append("PI[] -> v1\n")
        .append("ATAN2[DOUBLE, DOUBLE] -> v2\n")
        .append("ROUND[DOUBLE, INT64] -> v1\n")
        .append("FACTORIAL[INT64] -> v1\n");
    for (String bitwise :
        List.of("BITWISE_AND", "BITWISE_OR", "BITWISE_XOR", "BITSHIFT_LEFT", "BITSHIFT_RIGHT")) {
      expected.append(bitwise).append("[INT64, INT64] -> v1\n");
    }
    expected.append("XOR[BOOL, BOOL] -> v1\n");
    for (String target :
        List.of("INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      for (String source :
          List.of("INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
        expected.append("CAST_TO_" + target + "[" + source + "] -> v1\n");
      }
    }
    expected.append("LIST_CREATION[ANY] -> v1\n").append("ARRAY_VALUE[ANY] -> v1\n");
    for (String operand : List.of("LIST", "ARRAY")) {
      expected
          .append("LIST_SIZE[" + operand + "] -> v1\n")
          .append("LIST_EXTRACT[" + operand + ", INT64] -> v1\n")
          .append("LIST_SLICE[" + operand + ", INT64, INT64] -> v1\n");
    }
    for (String element :
        List.of("BOOL", "INT64", "INT32", "STRING", "INTERNAL_ID", "LIST", "ARRAY", "STRUCT")) {
      expected
          .append("LIST_CONTAINS[LIST, " + element + "] -> v2\n")
          .append("LIST_POSITION[LIST, " + element + "] -> v1\n");
    }
    expected
        .append("LIST_POSITION[LIST, ANY] -> v1\n")
        .append("LIST_CONCAT[LIST, LIST] -> v1\n")
        .append("LIST_APPEND[LIST, ANY] -> v1\n")
        .append("LIST_PREPEND[LIST, ANY] -> v1\n")
        .append("LIST_REVERSE[LIST] -> v1\n")
        .append("RANGE[INT64, INT64] -> v1\n")
        .append("RANGE[INT64, INT64, INT64] -> v1\n");
    for (String type : List.of("INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      expected.append("RANGE[" + type + ", " + type + "] -> v1\n");
      expected.append("RANGE[" + type + ", " + type + ", " + type + "] -> v1\n");
    }
    expected
        .append("LIST_SORT[LIST] -> v1\n")
        .append("LIST_SORT[LIST, STRING] -> v1\n")
        .append("LIST_SORT[LIST, STRING, STRING] -> v1\n")
        .append("LIST_REVERSE_SORT[LIST] -> v1\n")
        .append("LIST_REVERSE_SORT[LIST, STRING] -> v1\n")
        .append("LIST_DISTINCT[LIST] -> v1\n")
        .append("LIST_UNIQUE[LIST] -> v1\n")
        .append("LIST_ANY_VALUE[LIST] -> v1\n")
        .append("LIST_HAS_ALL[LIST, LIST] -> v1\n")
        .append("LIST_HAS_ANY[LIST, LIST] -> v1\n")
        .append("LIST_MIN[LIST] -> v1\n")
        .append("LIST_MAX[LIST] -> v1\n")
        .append("LIST_TO_STRING[STRING, LIST] -> v1\n");
    // One sum and one product per element type, all over a LIST operand.
    for (int type = 0; type < 10; type++) {
      expected.append("LIST_SUM[LIST] -> v1\n").append("LIST_PRODUCT[LIST] -> v1\n");
    }
    expected
        .append("LIST_REDUCE[LIST, ANY] -> v1\n")
        .append("LIST_TRANSFORM[LIST, ANY] -> v1\n")
        .append("LIST_FILTER[LIST, ANY] -> v1\n")
        .append("QUANTIFIER_ALL[LIST, ANY] -> v2\n")
        .append("QUANTIFIER_ANY[LIST, ANY] -> v2\n")
        .append("QUANTIFIER_NONE[LIST, ANY] -> v2\n")
        .append("QUANTIFIER_SINGLE[LIST, ANY] -> v2\n");
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (String operand : List.of("LIST", "ARRAY")) {
        expected.append(comparison).append("[" + operand + ", " + operand + "] -> v1\n");
      }
    }
    expected
        .append("LABEL[INTERNAL_ID, LIST] -> v1\n")
        .append("PATTERN_PACK[ANY] -> v1\n")
        .append("PROPERTIES_PACK[ANY] -> v1\n")
        .append("OFFSET[INTERNAL_ID] -> v1\n")
        .append("STRUCT_PACK[ANY] -> v1\n")
        .append("STRUCT_EXTRACT[STRUCT, STRING] -> v1\n")
        .append("MAP_CREATION[LIST, LIST] -> v1\n")
        .append("MAP_KEYS[LIST] -> v1\n")
        .append("MAP_VALUES[LIST] -> v1\n");
    for (String key :
        List.of("BOOL", "INT64", "INT32", "STRING", "INTERNAL_ID", "LIST", "ARRAY", "STRUCT")) {
      expected.append("MAP_EXTRACT[LIST, " + key + "] -> v1\n");
    }
    expected
        .append("UNION_VALUE[ANY] -> v1\n")
        .append("UNION_TAG[STRUCT] -> v1\n")
        .append("UNION_EXTRACT[STRUCT, STRING] -> v1\n");
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      expected.append(comparison).append("[STRUCT, STRUCT] -> v1\n");
    }
    expected
        .append("PATH_PACK[ANY] -> v1\n")
        .append("PATH_NODES[STRUCT] -> v1\n")
        .append("PATH_RELS[STRUCT] -> v1\n")
        .append("IS_TRAIL[STRUCT] -> v1\n")
        .append("IS_ACYCLIC[STRUCT] -> v1\n")
        .append("PROPERTIES[LIST, STRING] -> v1\n");
    expected
        .append("COUNT[BOOL] -> v1\n")
        .append("COUNT[INT64] -> v1\n")
        .append("COUNT[INT32] -> v1\n")
        .append("COUNT[STRING] -> v1\n")
        .append("COUNT[INTERNAL_ID] -> v1\n")
        .append("COUNT[LIST] -> v1\n")
        .append("COUNT[ARRAY] -> v1\n")
        .append("COUNT[STRUCT] -> v1\n")
        .append("COUNT[] -> v1\n");
    for (String type : List.of("INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      expected.append("COUNT[" + type + "] -> v1\n");
    }
    expected.append("SUM[INT64] -> v1\n").append("AVG[INT64] -> v1\n");
    for (String minOrMax : List.of("MIN", "MAX")) {
      for (String type : List.of("BOOL", "INT64", "INT32", "STRING")) {
        expected.append(minOrMax).append("[" + type + "] -> v1\n");
      }
    }
    for (String type : List.of("INT32", "INT16", "INT8")) {
      expected.append("SUM[" + type + "] -> v1\n");
    }
    for (String type : List.of("INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
      expected.append("AVG[" + type + "] -> v1\n");
    }
    for (String minOrMax : List.of("MIN", "MAX")) {
      for (String type : List.of("INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8")) {
        expected.append(minOrMax).append("[" + type + "] -> v1\n");
      }
    }
    // The floating kernels follow; every earlier line above is unchanged. IEEE < and <= are
    // version 2.
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      String version = comparison.startsWith("LESS_THAN") ? "v2" : "v1";
      for (String type : List.of("FLOAT", "DOUBLE")) {
        expected.append(comparison).append("[" + type + ", " + type + "] -> " + version + "\n");
      }
    }
    for (String type : List.of("FLOAT", "DOUBLE")) {
      for (String arithmetic : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "MODULO")) {
        expected.append(arithmetic).append("[" + type + ", " + type + "] -> v1\n");
      }
      expected.append("NEGATE[" + type + "] -> v1\n");
    }
    expected.append("POWER[DOUBLE, DOUBLE] -> v1\n");
    List<String> integerWidths =
        List.of("INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8");
    for (String target : List.of("FLOAT", "DOUBLE")) {
      for (String source : integerWidths) {
        expected.append("CAST_TO_" + target + "[" + source + "] -> v1\n");
      }
      expected.append("CAST_TO_" + target + "[FLOAT] -> v1\n");
      expected.append("CAST_TO_" + target + "[DOUBLE] -> v1\n");
    }
    // The rounded value is range-checked, version 2.
    for (String target : integerWidths) {
      for (String source : List.of("FLOAT", "DOUBLE")) {
        expected.append("CAST_TO_" + target + "[" + source + "] -> v2\n");
      }
    }
    for (String type : List.of("FLOAT", "DOUBLE")) {
      for (String aggregate : List.of("COUNT", "SUM", "AVG", "MIN", "MAX")) {
        expected.append(aggregate).append("[" + type + "] -> v1\n");
      }
    }
    // The exact numeric kernels follow; every earlier line above is unchanged.
    List<String> wide = List.of("INT128", "UINT128");
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (String type : wide) {
        expected.append(comparison).append("[" + type + ", " + type + "] -> v1\n");
      }
    }
    // INT128_MIN operands and results are exact; UINT128 negation and floating casts to UINT128
    // differ from native: version 2.
    for (String type : wide) {
      for (String arithmetic : List.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "MODULO")) {
        boolean exactMinimum = type.equals("INT128") && !arithmetic.equals("ADD");
        expected
            .append(arithmetic)
            .append("[" + type + ", " + type + "] -> " + (exactMinimum ? "v2" : "v1") + "\n");
      }
      expected.append("NEGATE[" + type + "] -> " + (type.equals("UINT128") ? "v2" : "v1") + "\n");
    }
    List<String> numeric = new ArrayList<>(integerWidths);
    numeric.addAll(List.of("INT128", "UINT128", "FLOAT", "DOUBLE"));
    for (String target : wide) {
      for (String source : numeric) {
        boolean rounds = target.equals("UINT128") && List.of("FLOAT", "DOUBLE").contains(source);
        expected.append(
            "CAST_TO_" + target + "[" + source + "] -> " + (rounds ? "v2" : "v1") + "\n");
      }
    }
    for (String source : wide) {
      for (String target : integerWidths) {
        expected.append("CAST_TO_" + target + "[" + source + "] -> v1\n");
      }
      expected.append("CAST_TO_FLOAT[" + source + "] -> v1\n");
      expected.append("CAST_TO_DOUBLE[" + source + "] -> v1\n");
    }
    List<String> decimalWidths = List.of("INT16", "INT32", "INT64", "INT128");
    for (String arithmetic : List.of("DECIMAL_ADD", "DECIMAL_SUBTRACT")) {
      for (String width : decimalWidths) {
        expected.append(arithmetic).append("[" + width + ", " + width + "] -> v1 " + width + "\n");
      }
    }
    for (String pair :
        List.of(
            "INT16, INT16] -> INT16",
            "INT16, INT16] -> INT32",
            "INT16, INT32] -> INT32",
            "INT16, INT32] -> INT64",
            "INT16, INT64] -> INT64",
            "INT16, INT64] -> INT128",
            "INT16, INT128] -> INT128",
            "INT32, INT16] -> INT32",
            "INT32, INT16] -> INT64",
            "INT32, INT32] -> INT64",
            "INT32, INT32] -> INT128",
            "INT32, INT64] -> INT64",
            "INT32, INT64] -> INT128",
            "INT32, INT128] -> INT128",
            "INT64, INT16] -> INT64",
            "INT64, INT16] -> INT128",
            "INT64, INT32] -> INT64",
            "INT64, INT32] -> INT128",
            "INT64, INT64] -> INT128",
            "INT64, INT128] -> INT128",
            "INT128, INT16] -> INT128",
            "INT128, INT32] -> INT128",
            "INT128, INT64] -> INT128")) {
      expected.append("DECIMAL_MULTIPLY[" + pair.replace("] -> ", "] -> v1 ") + "\n");
    }
    // Quotients of operands widened to 128 bits, one per result width.
    for (String result : List.of("INT32", "INT64", "INT128")) {
      expected.append("DECIMAL_DIVIDE[INT128, INT128] -> v1 " + result + "\n");
    }
    // Remainders of operands widened to 128 bits, one per result width.
    for (String result : decimalWidths) {
      expected.append("DECIMAL_MODULO[INT128, INT128] -> v1 " + result + "\n");
    }
    // Products capped at precision 38, checked.
    for (String narrow : List.of("INT16", "INT32", "INT64")) {
      expected.append("DECIMAL_MULTIPLY_CAPPED[" + narrow + ", INT128] -> v1 INT128\n");
      expected.append("DECIMAL_MULTIPLY_CAPPED[INT128, " + narrow + "] -> v1 INT128\n");
    }
    for (String source : numeric) {
      for (String width : decimalWidths) {
        expected.append("CAST_TO_DECIMAL[" + source + "] -> v1 " + width + "\n");
      }
    }
    for (String rescale : List.of("DECIMAL_UPSCALE", "DECIMAL_DOWNSCALE")) {
      for (String source : decimalWidths) {
        for (String width : decimalWidths) {
          expected.append(rescale + "[" + source + "] -> v1 " + width + "\n");
        }
      }
    }
    for (String source : decimalWidths) {
      for (String target : numeric) {
        // An INT128-backed decimal casts to UINT128, version 2.
        String version = source.equals("INT128") && target.equals("UINT128") ? "v2" : "v1";
        expected.append("CAST_FROM_DECIMAL[" + source + "] -> " + version + " " + target + "\n");
      }
    }
    // The exact comparisons between mismatched exact types.
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      expected
          .append(comparison + "[INT128, UINT128] -> v1\n")
          .append(comparison + "[UINT128, INT128] -> v1\n")
          .append("DECIMAL_" + comparison + "[INT128, INT128] -> v1 BOOL\n");
    }
    for (String type : wide) {
      for (String aggregate : List.of("COUNT", "SUM", "AVG", "MIN", "MAX")) {
        expected.append(aggregate).append("[" + type + "] -> v1\n");
      }
    }
    for (String type :
        List.of(
            "STRUCT",
            "LIST",
            "BOOL",
            "INT8",
            "INT16",
            "INT32",
            "INT64",
            "INT128",
            "UINT8",
            "UINT16",
            "UINT32",
            "UINT64",
            "UINT128",
            "FLOAT",
            "DOUBLE",
            "INTERVAL",
            "STRING")) {
      expected.append("COLLECT[" + type + "] -> v1\n");
    }
    for (String type : List.of("UINT64", "UINT32", "UINT16", "UINT8")) {
      expected.append("SUM[" + type + "] -> v1\n");
    }
    // The temporal casts by source, TIMESTAMP_TZ last; a cast from TIMESTAMP_TZ to
    // another unit is the TIMESTAMP descriptor.
    expected
        .append("CAST_TO_TIMESTAMP[INT32] -> v1 castDateToMicros\n")
        .append("CAST_TO_TIMESTAMP_SEC[INT32] -> v1 castDateToSeconds\n")
        .append("CAST_TO_TIMESTAMP_MS[INT32] -> v1 castDateToMillis\n")
        .append("CAST_TO_TIMESTAMP_NS[INT32] -> v1 castDateToNanos\n")
        .append("CAST_TO_TIMESTAMP_TZ[INT32] -> v1 castDateToMicros\n")
        .append("CAST_TO_DATE[INT64] -> v1 castMicrosToDate\n")
        .append("CAST_TO_TIMESTAMP_SEC[INT64] -> v1 castMicrosToSeconds\n")
        .append("CAST_TO_TIMESTAMP_MS[INT64] -> v1 castMicrosToMillis\n")
        .append("CAST_TO_TIMESTAMP_NS[INT64] -> v1 castMicrosToNanos\n")
        .append("CAST_TO_TIMESTAMP_TZ[INT64] -> v1 castInt64ToInt64\n")
        .append("CAST_TO_DATE[INT64] -> v1 castSecondsToDate\n")
        .append("CAST_TO_TIMESTAMP[INT64] -> v1 castSecondsToMicros\n")
        .append("CAST_TO_TIMESTAMP_MS[INT64] -> v1 castSecondsToMillis\n")
        .append("CAST_TO_TIMESTAMP_NS[INT64] -> v1 castSecondsToNanos\n")
        .append("CAST_TO_TIMESTAMP_TZ[INT64] -> v1 castSecondsToMicros\n")
        .append("CAST_TO_DATE[INT64] -> v1 castMillisToDate\n")
        .append("CAST_TO_TIMESTAMP[INT64] -> v1 castMillisToMicros\n")
        .append("CAST_TO_TIMESTAMP_SEC[INT64] -> v1 castMillisToSeconds\n")
        .append("CAST_TO_TIMESTAMP_NS[INT64] -> v1 castMillisToNanos\n")
        .append("CAST_TO_TIMESTAMP_TZ[INT64] -> v1 castMillisToMicros\n")
        .append("CAST_TO_DATE[INT64] -> v1 castNanosToDate\n")
        .append("CAST_TO_TIMESTAMP[INT64] -> v1 castNanosToMicros\n")
        .append("CAST_TO_TIMESTAMP_SEC[INT64] -> v1 castNanosToSeconds\n")
        .append("CAST_TO_TIMESTAMP_MS[INT64] -> v1 castNanosToMillis\n")
        .append("CAST_TO_TIMESTAMP_TZ[INT64] -> v1 castNanosToMicros\n")
        .append("CAST_TO_TIMESTAMP[INT64] -> v1 castInt64ToInt64\n");
    // The interval comparisons and operators, after every earlier descriptor.
    for (String comparison :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      expected.append(comparison).append("[INTERVAL, INTERVAL] -> v1\n");
    }
    expected
        .append("ADD[INTERVAL, INTERVAL] -> v1\n")
        .append("SUBTRACT[INTERVAL, INTERVAL] -> v1\n")
        .append("MULTIPLY[INTERVAL, INT64] -> v1\n")
        .append("MULTIPLY[INT64, INTERVAL] -> v1\n")
        .append("DIVIDE[INTERVAL, INT64] -> v1\n")
        .append("ADD[INT32, INTERVAL] -> v1\n")
        .append("ADD[INTERVAL, INT32] -> v1\n")
        .append("SUBTRACT[INT32, INTERVAL] -> v1\n")
        .append("ADD[INT64, INTERVAL] -> v1\n")
        .append("ADD[INTERVAL, INT64] -> v1\n")
        .append("SUBTRACT[INT64, INTERVAL] -> v1\n")
        .append("DATE_DIFF[INT32, INT32] -> v1\n")
        .append("TIMESTAMP_DIFF[INT64, INT64] -> v1\n")
        .append("COUNT[INTERVAL] -> v1\n")
        .append("MIN[INTERVAL] -> v1\n")
        .append("MAX[INTERVAL] -> v1\n")
        .append("LIST_CONTAINS[LIST, INTERVAL] -> v2\n")
        .append("LIST_POSITION[LIST, INTERVAL] -> v1\n")
        .append("MAP_EXTRACT[LIST, INTERVAL] -> v1\n");
    // The string functions, after every earlier descriptor.
    expected
        .append("STARTS_WITH[STRING, STRING] -> v1\n")
        .append("ENDS_WITH[STRING, STRING] -> v1\n")
        .append("LOWER[STRING] -> v1\n")
        .append("UPPER[STRING] -> v1\n")
        .append("INITCAP[STRING] -> v1\n")
        .append("TRIM[STRING] -> v1\n")
        .append("LTRIM[STRING] -> v1\n")
        .append("RTRIM[STRING] -> v1\n")
        .append("REPEAT[STRING, INT64] -> v1\n")
        .append("REPLACE[STRING, STRING, STRING] -> v1\n")
        .append("LPAD[STRING, INT64, STRING] -> v1\n")
        .append("RPAD[STRING, INT64, STRING] -> v1\n")
        .append("SUBSTRING[STRING, INT64, INT64] -> v2\n")
        .append("LEFT[STRING, INT64] -> v2\n")
        .append("RIGHT[STRING, INT64] -> v2\n")
        .append("REVERSE[STRING] -> v2\n")
        .append("STRING_EXTRACT[STRING, INT64] -> v2\n")
        .append("STRING_LIST_EXTRACT[STRING, INT64] -> v2\n")
        .append("STRING_SIZE[STRING] -> v2\n")
        .append("SPLIT_PART[STRING, STRING, INT64] -> v1\n")
        // The remaining string functions, after SPLIT_PART.
        .append("CONCAT[ANY] -> v1\n")
        .append("CONCAT_WS[ANY] -> v1\n")
        .append("STRING_SPLIT[STRING, STRING] -> v1\n")
        .append("LEVENSHTEIN[STRING, STRING] -> v1\n")
        .append("BLOB_TO_TEXT[STRING] -> v1\n")
        .append("TEXT_TO_BLOB[STRING] -> v1\n")
        .append("UUID_TO_TEXT[INT128] -> v1\n")
        .append("TEXT_TO_UUID[STRING] -> v1\n")
        .append("COPY_TEXT[STRING] -> v1\n")
        .append("OCTET_LENGTH[STRING] -> v1\n")
        .append("DECODE[STRING] -> v1\n")
        .append("CAST_TO_STRING[INT8] -> v1\n")
        .append("CAST_TO_STRING[INT16] -> v1\n")
        .append("CAST_TO_STRING[INT32] -> v1\n")
        .append("CAST_TO_STRING[INT64] -> v1\n")
        .append("CAST_TO_STRING[UINT8] -> v1\n")
        .append("CAST_TO_STRING[UINT16] -> v1\n")
        .append("CAST_TO_STRING[UINT32] -> v1\n")
        .append("CAST_TO_STRING[UINT64] -> v1\n");

    // The regex functions, after every earlier descriptor.
    expected
        .append("REGEXP_FULL_MATCH[STRING, STRING] -> v2\n")
        .append("REGEXP_MATCHES[STRING, STRING] -> v2\n")
        .append("REGEXP_REPLACE[STRING, STRING, STRING] -> v2\n")
        .append("REGEXP_REPLACE[STRING, STRING, STRING, STRING] -> v2\n")
        .append("REGEXP_EXTRACT[STRING, STRING] -> v2\n")
        .append("REGEXP_EXTRACT[STRING, STRING, INT64] -> v2\n")
        .append("REGEXP_EXTRACT_ALL[STRING, STRING] -> v2\n")
        .append("REGEXP_EXTRACT_ALL[STRING, STRING, INT64] -> v2\n")
        .append("REGEXP_SPLIT_TO_ARRAY[STRING, STRING] -> v2\n");
    // The casts from and to text, after the regex functions.
    expected
        .append("CAST_TO_INT8[STRING] -> v1 castStringToInt8\n")
        .append("CAST_TO_INT16[STRING] -> v1 castStringToInt16\n")
        .append("CAST_TO_INT32[STRING] -> v1 castStringToInt32\n")
        .append("CAST_TO_INT64[STRING] -> v1 castStringToInt64\n")
        .append("CAST_TO_UINT8[STRING] -> v1 castStringToUInt8\n")
        .append("CAST_TO_UINT16[STRING] -> v1 castStringToUInt16\n")
        .append("CAST_TO_UINT32[STRING] -> v1 castStringToUInt32\n")
        .append("CAST_TO_UINT64[STRING] -> v1 castStringToUInt64\n")
        .append("CAST_TO_INT128[STRING] -> v1 castStringToInt128\n")
        .append("CAST_TO_UINT128[STRING] -> v1 castStringToUInt128\n")
        .append("CAST_TO_DOUBLE[STRING] -> v1 castStringToDouble\n")
        .append("CAST_TO_FLOAT[STRING] -> v1 castStringToFloat\n")
        .append("CAST_TO_BOOL[STRING] -> v1 castStringToBool\n")
        .append("CAST_TO_DECIMAL[STRING] -> v1 castStringToDecimal16\n")
        .append("CAST_TO_DECIMAL[STRING] -> v1 castStringToDecimal32\n")
        .append("CAST_TO_DECIMAL[STRING] -> v1 castStringToDecimal64\n")
        .append("CAST_TO_DECIMAL[STRING] -> v1 castStringToDecimal128\n")
        .append("CAST_TO_STRING[BOOL] -> v1 boolToText\n")
        .append("CAST_TO_STRING[FLOAT] -> v1 floatToText\n")
        .append("CAST_TO_STRING[DOUBLE] -> v1 doubleToText\n")
        .append("CAST_TO_STRING[INT128] -> v1 int128ToText\n")
        .append("CAST_TO_STRING[UINT128] -> v1 uint128ToText\n")
        .append("DATE_TO_TEXT[INT32] -> v1 dateToText\n")
        .append("TIMESTAMP_TO_TEXT[INT64] -> v1 timestampToText\n")
        .append("TIMESTAMP_TZ_TO_TEXT[INT64] -> v1 timestampTzToText\n")
        .append("TIMESTAMP_NS_TO_TEXT[INT64] -> v1 timestampNsToText\n")
        .append("TIMESTAMP_MS_TO_TEXT[INT64] -> v1 timestampMsToText\n")
        .append("TIMESTAMP_SEC_TO_TEXT[INT64] -> v1 timestampSecToText\n")
        .append("DECIMAL_TO_TEXT[INT16] -> v1 decimal16ToText\n")
        .append("DECIMAL_TO_TEXT[INT32] -> v1 decimal32ToText\n")
        .append("DECIMAL_TO_TEXT[INT64] -> v1 decimal64ToText\n")
        .append("DECIMAL_TO_TEXT[INT128] -> v1 decimal128ToText\n");
    // The fingerprint also covers the bodies without a descriptor: the grouping equality, the
    // canonical NaN hash, the total-order floating order keys and the aggregate state steps.
    expected.append("bodies=eb411eac2322bea77ef99f3f9014042d8fcfb8e35eb88e82d3a6a0c228b9df49\n");
    actual.append("bodies=").append(KernelBodies.FINGERPRINT).append('\n');
    assertEquals(expected.toString(), actual.toString());
  }

  /** Every named definition exists with its descriptor's parameter list and return type. */
  @Test
  void everyDescriptorNamesAnExistingDefinition() throws Exception {
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (descriptor.definition().isNone()) {
        continue;
      }
      Class<?> owner =
          Class.forName(
              "io.github.semyonsinchenko.ladybug4j.function.kernel."
                  + descriptor.definition().owner());
      if (descriptor.capability() == VectorCapability.STRUCTURAL) {
        // A structural definition takes borrowed accesses and output cursors: it exists once by
        // name, with the parameter types its extracted body records.
        // A two-word result is a Low and High pair; the High method carries the sink.
        String methodName =
            descriptor.definition().method() + (descriptor.wideOutput() ? "High" : "");
        List<Method> named =
            java.util.Arrays.stream(owner.getMethods())
                .filter(m -> m.getName().equals(methodName))
                .filter(m -> Modifier.isStatic(m.getModifiers()))
                .toList();
        assertEquals(1, named.size(), descriptor.toString());
        Method method = named.getFirst();
        assertTrue(Modifier.isStatic(method.getModifiers()), descriptor.toString());
        List<String> types = new ArrayList<>();
        for (Class<?> type : method.getParameterTypes()) {
          types.add(type.getSimpleName());
        }
        assertEquals(
            KernelBodies.body(descriptor.definition().owner(), methodName).parameterTypes(),
            types,
            descriptor.toString());
        continue;
      }
      List<Class<?>> parameters = new ArrayList<>();
      if (descriptor.nullRule() == NullRule.NEVER_NULL_INPUT_SENSITIVE) {
        parameters.add(boolean.class);
      } else {
        for (PhysicalTypeId type : descriptor.inputTypes()) {
          switch (type) {
            case BOOL -> parameters.add(boolean.class);
            case INT64, UINT64 -> parameters.add(long.class);
            case INT32, UINT32 -> parameters.add(int.class);
            case INT16, UINT16 -> parameters.add(short.class);
            case INT8, UINT8 -> parameters.add(byte.class);
            case DOUBLE -> parameters.add(double.class);
            case FLOAT -> parameters.add(float.class);
            case STRING -> {
              parameters.add(MemorySegment.class);
              parameters.add(long.class);
              parameters.add(int.class);
            }
            case INTERNAL_ID -> {
              parameters.add(long.class);
              parameters.add(long.class);
            }
            case INT128, UINT128, INTERVAL -> {
              parameters.add(long.class);
              parameters.add(long.class);
            }
            case ANY -> throw new AssertionError("ANY input outside IS_NOT_NULL: " + descriptor);
            case ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, JSON, LIST, ARRAY, STRUCT, POINTER ->
                throw new AssertionError("unexpected definition input type " + type);
          }
        }
      }
      for (int i = 0; i < descriptor.constants().size(); i++) {
        parameters.add(long.class);
      }
      if (descriptor.carriesLowWord()) {
        // A carrying 128-bit result is one fallible definition returning the high word; its
        // sink carries the low word, and no Low or High definition exists.
        String name = descriptor.definition().method();
        parameters.add(ErrorSink.class);
        Method wide = owner.getMethod(name + "Wide", parameters.toArray(Class<?>[]::new));
        assertEquals(long.class, wide.getReturnType(), descriptor.toString());
        assertTrue(Modifier.isStatic(wide.getModifiers()), descriptor.toString());
        assertTrue(
            java.util.Arrays.stream(owner.getMethods())
                .noneMatch(
                    m -> m.getName().equals(name + "Low") || m.getName().equals(name + "High")),
            descriptor.toString());
        continue;
      }
      if (descriptor.wideOutput()) {
        // A 128-bit result is a pure low-word definition and a high-word one with the sink.
        String name = descriptor.definition().method();
        Method low = owner.getMethod(name + "Low", parameters.toArray(Class<?>[]::new));
        assertEquals(long.class, low.getReturnType(), descriptor.toString());
        if (descriptor.errorBehavior() != ErrorBehavior.NEVER) {
          parameters.add(ErrorSink.class);
        }
        Method high = owner.getMethod(name + "High", parameters.toArray(Class<?>[]::new));
        assertEquals(long.class, high.getReturnType(), descriptor.toString());
        assertTrue(Modifier.isStatic(low.getModifiers()) && Modifier.isStatic(high.getModifiers()));
        continue;
      }
      if (descriptor.errorBehavior() != ErrorBehavior.NEVER) {
        parameters.add(ErrorSink.class);
      }
      Method method =
          owner.getMethod(descriptor.definition().method(), parameters.toArray(Class<?>[]::new));
      assertTrue(Modifier.isStatic(method.getModifiers()), descriptor.toString());
      assertTrue(Modifier.isPublic(method.getModifiers()), descriptor.toString());
      assertEquals(
          switch (descriptor.outputType()) {
            case BOOL -> boolean.class;
            case INT32, UINT32 -> int.class;
            case INT64, UINT64 -> long.class;
            case INT16, UINT16 -> short.class;
            case INT8, UINT8 -> byte.class;
            case DOUBLE -> double.class;
            case FLOAT -> float.class;
            case ANY,
                INT128,
                INTERVAL,
                INTERNAL_ID,
                STRING,
                ALP_EXCEPTION_FLOAT,
                ALP_EXCEPTION_DOUBLE,
                UINT128,
                JSON,
                LIST,
                ARRAY,
                STRUCT,
                POINTER ->
                throw new AssertionError("unexpected definition output type");
          },
          method.getReturnType(),
          descriptor.toString());
    }
  }
}
