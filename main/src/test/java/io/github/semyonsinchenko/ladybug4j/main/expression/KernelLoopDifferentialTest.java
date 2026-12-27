package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.column;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "Every fact combination agrees": every implemented scalar overload with a generated
 * kernel over generatable types, in every operand flatness combination - unflat, unflat and flat,
 * flat and unflat - against the independent row oracle, through the scalar evaluators and the
 * generated stages. The seeded batches cover every selection form, nulls in every operand, tails of
 * 0, 1 and 63 rows, sliced unaligned bases, and values that make fallible kernels fail at selected
 * and at unselected rows; {@link #theSeedsCoverEveryBatchFact} pins that coverage.
 */
@Timeout(1800)
@Tag("slow")
class KernelLoopDifferentialTest {

  /** Seeds per shape; raise with {@code -Dladybug4j.kernelLoopSeeds=<n>} for maintainer runs. */
  private static final int SEEDS = Integer.getInteger("ladybug4j.kernelLoopSeeds", 64);

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  /** The parameter types {@link RandomBatch} generates without type parameters. */
  private static final Set<LogicalTypeId> GENERATABLE =
      EnumSet.of(
          LogicalTypeId.BOOL,
          LogicalTypeId.INT8,
          LogicalTypeId.INT16,
          LogicalTypeId.INT32,
          LogicalTypeId.INT64,
          LogicalTypeId.UINT8,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT64,
          LogicalTypeId.SERIAL,
          LogicalTypeId.INT128,
          LogicalTypeId.UINT128,
          LogicalTypeId.FLOAT,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ,
          LogicalTypeId.STRING,
          LogicalTypeId.INTERNAL_ID);

  private record Shape(
      String name,
      BoundExpression expression,
      List<PropertyExpression> unflat,
      List<PropertyExpression> flat) {}

  @TestFactory
  Stream<DynamicTest> everyOverloadInEveryFlatnessAgreesWithTheRowOracle() {
    return shapes().stream()
        .map(
            shape ->
                DynamicTest.dynamicTest(
                    shape.name(),
                    () ->
                        Differential.check(
                            shape.expression(),
                            shape.unflat().stream().map(Shapes::generated).toList(),
                            shape.flat().stream().map(Shapes::generated).toList(),
                            false,
                            SEEDS,
                            UnaryOperator.identity())));
  }

  @Test
  void theShapesCoverTheDenseKernels() {
    Set<String> implementations = new LinkedHashSet<>();
    for (Shape shape : shapes()) {
      implementations.add(shape.name().substring(0, shape.name().indexOf('(')));
    }
    for (String expected :
        List.of(
            "EQUALS",
            "LESS_THAN",
            "ADD",
            "SUBTRACT",
            "MULTIPLY",
            "DIVIDE",
            "MODULO",
            "NEGATE",
            "AND",
            "OR",
            "NOT",
            "CAST_TO_INT64",
            "CAST_TO_DOUBLE")) {
      assertTrue(
          implementations.contains(expected), expected + " has no shape: " + implementations);
    }
    assertTrue(shapes().size() > 400, "only " + shapes().size() + " shapes");
  }

  /** The seeds of every shape include each batch fact the kernel loops dispatch on. */
  @Test
  void theSeedsCoverEveryBatchFact() {
    Set<String> facts = new LinkedHashSet<>();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    List<RandomBatch.Column> columns = List.of(new RandomBatch.Column("a", LogicalTypeId.INT64));
    for (long seed = 0; seed < SEEDS; seed++) {
      try (MemoryScope scope = MemoryScope.create("facts", ScopeRole.WORKER);
          RandomBatch batch =
              RandomBatch.generate(seed, columns, columns, false, governor, scope)) {
        facts.add("form " + batch.form());
        facts.add(batch.base() != 0 ? "sliced base" : "zero base");
        if (batch.rowCount() == 0 || batch.rowCount() == 1 || batch.rowCount() == 63) {
          facts.add("tail " + batch.rowCount());
        }
      }
    }
    for (SelectionForm form : SelectionForm.values()) {
      assertTrue(facts.contains("form " + form), facts.toString());
    }
    for (String fact : List.of("sliced base", "zero base", "tail 0", "tail 1", "tail 63")) {
      assertTrue(facts.contains(fact), fact + " missing from " + facts);
    }
  }

  private static List<Shape> shapes() {
    List<Shape> shapes = new ArrayList<>();
    temporalShapes(shapes);
    for (FunctionDescriptor function : REGISTRY.descriptors()) {
      // An internal temporal kernel takes a bound unit or zone, which temporalShapes supplies.
      if (function.kind() != FunctionKind.SCALAR || function.name().startsWith("_")) {
        continue;
      }
      for (FunctionOverload overload : function.overloads()) {
        if (!overload.isImplemented()
            || overload.vectorCapability() == VectorCapability.STRUCTURAL
            || KernelDescriptors.forOverload(overload).isEmpty()
            || !GENERATABLE.containsAll(overload.parameterTypes())
            || !GENERATABLE.contains(overload.returnType())
            || overload.parameterTypes().isEmpty()
            || overload.parameterTypes().size() > 2) {
          continue;
        }
        String name =
            overload.scalarImplementation()
                + overload.parameterTypes().toString().replace('[', '(').replace(']', ')')
                + "->"
                + overload.returnType()
                + " "
                + function.name();
        List<LogicalTypeId> types = overload.parameterTypes();
        if (types.size() == 1) {
          PropertyExpression a = column("u", "a", types.get(0));
          shapes.add(new Shape(name + " U", call(function, overload, a), List.of(a), List.of()));
          continue;
        }
        PropertyExpression a = column("u", "a", types.get(0));
        PropertyExpression b = column("u", "b", types.get(1));
        PropertyExpression fa = column("f", "a", types.get(0));
        PropertyExpression fb = column("f", "b", types.get(1));
        shapes.add(
            new Shape(name + " UU", call(function, overload, a, b), List.of(a, b), List.of()));
        shapes.add(
            new Shape(name + " UF", call(function, overload, a, fb), List.of(a), List.of(fb)));
        shapes.add(
            new Shape(name + " FU", call(function, overload, fa, b), List.of(b), List.of(fa)));
      }
    }
    return shapes;
  }

  /** Every unit and zone of the internal temporal kernels, as bound constants over a column. */
  private static void temporalShapes(List<Shape> shapes) {
    int[] parts = {
      TemporalMath.YEAR, TemporalMath.YEAR_OF_WEEK, TemporalMath.QUARTER, TemporalMath.MONTH,
      TemporalMath.WEEK, TemporalMath.DAY, TemporalMath.DAY_OF_WEEK, TemporalMath.DAY_OF_WEEK_ISO,
      TemporalMath.DAY_OF_YEAR, TemporalMath.WEEKDAY, TemporalMath.HOUR, TemporalMath.MINUTE,
      TemporalMath.SECOND, TemporalMath.DECADE, TemporalMath.CENTURY, TemporalMath.MILLENNIUM
    };
    int[] truncations = {
      TemporalMath.YEAR, TemporalMath.QUARTER, TemporalMath.MONTH, TemporalMath.WEEK,
      TemporalMath.DAY, TemporalMath.HOUR, TemporalMath.MINUTE, TemporalMath.SECOND,
      TemporalMath.MILLISECOND, TemporalMath.MICROSECOND, TemporalMath.DECADE, TemporalMath.CENTURY,
      TemporalMath.MILLENNIUM
    };
    int[] epochs = {
      TemporalMath.EPOCH_SECONDS, TemporalMath.EPOCH_MILLIS, TemporalMath.EPOCH_MICROS
    };
    long[] zones = {
      TimeZones.UTC, TimeZones.resolve("America/New_York"), TimeZones.resolve("Asia/Kolkata")
    };
    for (LogicalTypeId type : List.of(LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP)) {
      for (int unit : parts) {
        shape(shapes, "_TEMPORAL_PART", type, int32(unit));
      }
      for (int unit : truncations) {
        shape(shapes, "_TEMPORAL_TRUNC", type, int32(unit));
      }
      shape(shapes, "_LAST_DAY", type);
      shape(shapes, "_DAY_NAME", type);
      shape(shapes, "_MONTH_NAME", type);
    }
    shape(shapes, "_TEMPORAL_SECOND_PART", LogicalTypeId.TIMESTAMP);
    shape(shapes, "_UNIX_DATE", LogicalTypeId.DATE);
    shape(shapes, "_DATE_FROM_UNIX_DATE", LogicalTypeId.INT64);
    shape(shapes, "_IS_NOT_FINITE", LogicalTypeId.DOUBLE);
    shape(shapes, "_FROM_EPOCH_SECONDS", LogicalTypeId.DOUBLE);
    for (int unit : epochs) {
      shape(shapes, "_FROM_EPOCH", LogicalTypeId.INT64, int32(unit));
      shape(shapes, "_TO_EPOCH", LogicalTypeId.TIMESTAMP_TZ, int32(unit));
    }
    for (int unit :
        new int[] {
          TemporalMath.YEAR,
          TemporalMath.MONTH,
          TemporalMath.DAY,
          TemporalMath.HOUR,
          TemporalMath.MINUTE
        }) {
      shape(shapes, "_INTERVAL_PART", LogicalTypeId.INTERVAL, int32(unit));
    }
    shape(shapes, "_INTERVAL_SECOND_PART", LogicalTypeId.INTERVAL);
    for (int unit :
        new int[] {
          TemporalMath.YEAR, TemporalMath.MONTH, TemporalMath.DAY, TemporalMath.HOUR,
          TemporalMath.MINUTE, TemporalMath.SECOND, TemporalMath.MILLISECOND,
              TemporalMath.MICROSECOND
        }) {
      shape(shapes, "_INTERVAL_OF", LogicalTypeId.INT64, int32(unit));
    }
    for (BoundValue.IntervalValue width :
        List.of(
            new BoundValue.IntervalValue(0, 1, 0),
            new BoundValue.IntervalValue(0, 7, 0),
            new BoundValue.IntervalValue(1, 0, 0),
            new BoundValue.IntervalValue(1, 1, 0),
            new BoundValue.IntervalValue(3, 0, 0))) {
      LiteralExpression literal =
          new LiteralExpression(
              "_lit_width_" + width.render(),
              width,
              LogicalType.of(LogicalTypeId.INTERVAL),
              null,
              new SourceSpan(0, 1, 1, 0));
      shape(shapes, "_TIME_BUCKET", LogicalTypeId.DATE, literal);
      shape(shapes, "_TIME_BUCKET", LogicalTypeId.TIMESTAMP, literal);
      shape(shapes, "_TIME_BUCKET", LogicalTypeId.TIMESTAMP_TZ, literal);
    }
    for (String name : List.of("_INSTANT_ADD_INTERVAL", "_INSTANT_SUBTRACT_INTERVAL")) {
      for (long zone : zones) {
        FunctionDescriptor function = REGISTRY.lookup(name).orElseThrow();
        PropertyExpression instant = Shapes.column("u", "a", LogicalTypeId.TIMESTAMP_TZ);
        PropertyExpression step = Shapes.column("u", "b", LogicalTypeId.INTERVAL);
        shapes.add(
            new Shape(
                name.substring(1) + "(zone " + zone + ")",
                call(function, function.overloads().getFirst(), Shapes.int64(zone), instant, step),
                List.of(instant, step),
                List.of()));
      }
    }
    for (long zone : zones) {
      shape(shapes, "_INSTANT_TO_LOCAL", LogicalTypeId.TIMESTAMP_TZ, Shapes.int64(zone));
      shape(shapes, "_LOCAL_TO_INSTANT", LogicalTypeId.TIMESTAMP, Shapes.int64(zone));
      for (int unit : truncations) {
        shape(
            shapes, "_INSTANT_TRUNC", LogicalTypeId.TIMESTAMP_TZ, int32(unit), Shapes.int64(zone));
      }
    }
  }

  private static LiteralExpression int32(int value) {
    return new LiteralExpression(
        "_lit_i32_" + value,
        new BoundValue.IntegerValue(LogicalTypeId.INT32, value),
        LogicalType.of(LogicalTypeId.INT32),
        null,
        new SourceSpan(0, 1, 1, 0));
  }

  /** One unflat shape: the bound constants, then a generated column of {@code type}. */
  private static void shape(
      List<Shape> shapes, String name, LogicalTypeId type, LiteralExpression... constants) {
    FunctionDescriptor function = REGISTRY.lookup(name).orElseThrow();
    List<LogicalTypeId> parameters = new ArrayList<>();
    for (LiteralExpression constant : constants) {
      parameters.add(constant.type().id());
    }
    parameters.add(type);
    FunctionOverload overload =
        function.overloads().stream()
            .filter(candidate -> candidate.parameterTypes().equals(parameters))
            .findFirst()
            .orElseThrow();
    PropertyExpression column = Shapes.column("u", "a", type);
    List<BoundExpression> children = new ArrayList<>(List.of(constants));
    children.add(column);
    LogicalType result =
        overload.returnType() == LogicalTypeId.DECIMAL
            ? LogicalType.decimal(8, 6)
            : LogicalType.of(overload.returnType());
    StringBuilder label = new StringBuilder(overload.scalarImplementation() + "(" + type);
    for (LiteralExpression constant : constants) {
      label.append(",").append(constant.value().render());
    }
    shapes.add(
        new Shape(
            label + ")",
            new ScalarFunctionExpression(
                ExpressionType.FUNCTION,
                overload,
                children,
                result,
                true,
                null,
                new SourceSpan(0, 1, 1, 0)),
            List.of(column),
            List.of()));
  }

  private static ScalarFunctionExpression call(
      FunctionDescriptor function, FunctionOverload overload, BoundExpression... children) {
    ExpressionType type =
        switch (function.name()) {
          case "EQUALS",
              "NOT_EQUALS",
              "LESS_THAN",
              "LESS_THAN_EQUALS",
              "GREATER_THAN",
              "GREATER_THAN_EQUALS",
              "AND",
              "OR",
              "NOT",
              "IS_NULL",
              "IS_NOT_NULL" ->
              ExpressionType.valueOf(function.name());
          default -> ExpressionType.FUNCTION;
        };
    return new ScalarFunctionExpression(
        type,
        overload,
        List.of(children),
        LogicalType.of(overload.returnType()),
        !function.name().equals("IS_NOT_NULL") && !function.name().equals("IS_NULL"),
        null,
        new SourceSpan(0, 1, 1, 0));
  }
}
