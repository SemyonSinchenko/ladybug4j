package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.column;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.function.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.FunctionKind;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

/**
 * Change 124.9 ("Every fact combination agrees"): every implemented scalar overload with a
 * generated kernel over generatable types, in every operand flatness combination - unflat, unflat
 * and flat, flat and unflat - against the independent row oracle, through the scalar evaluators and
 * the generated stages. The seeded batches cover every selection form, nulls in every operand,
 * tails of 0, 1 and 63 rows, sliced unaligned bases, and values that make fallible kernels fail at
 * selected and at unselected rows; {@link #theSeedsCoverEveryBatchFact} pins that coverage.
 */
@Timeout(1800)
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
    for (FunctionDescriptor function : REGISTRY.descriptors()) {
      if (function.kind() != FunctionKind.SCALAR) {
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
