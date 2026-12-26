package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Type-dependent facts of struct and union kernels belong to the evaluator, never to the generated
 * class: one build-time kernel serves every struct shape of a physical signature, and each
 * evaluator resolves the extracted field by name from its own complete operand type, so structs
 * whose fields differ in order or name, and unions whose members differ, read the right child.
 */
class NestedKernelSpecializationTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static ExpressionDescription.Function extract(LogicalType type, String key) {
    FunctionOverload overload =
        REGISTRY
            .lookup(type.id() == LogicalTypeId.UNION ? "UNION_EXTRACT" : "STRUCT_EXTRACT")
            .orElseThrow()
            .matchScalar(List.of(type.id(), LogicalTypeId.STRING));
    KernelDescriptor kernel =
        KernelDescriptors.lookup(
                overload.scalarImplementation(),
                List.of(PhysicalTypeId.STRUCT, PhysicalTypeId.STRING))
            .orElseThrow();
    return new ExpressionDescription.Function(
        overload,
        kernel,
        List.of(
            new ExpressionDescription.Reference(type, new DataPos(0, 0), source("s")),
            Descriptions.string(key)),
        LogicalType.INT64,
        source("extract"));
  }

  private static Object first(LogicalType type, Object value, String key) {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(1);
      batch.add(
          chunk,
          NestedTestValues.vector(
              type, List.of(value), batch.chunk(chunk).state(), batch.governor, batch.scope));
      batch.select(chunk, SelectionForm.ALL, null, 1);
      ExpressionEvaluator evaluator = batch.evaluator(extract(type, key));
      evaluator.evaluate();
      return NestedTestValues.read(evaluator.resultVector().view(), 0);
    }
  }

  @Test
  void oneKernelServesEveryShapeAndTheEvaluatorPicksTheField() {
    LogicalType ab =
        LogicalType.struct(
            List.of(
                new StructField("a", LogicalType.INT64), new StructField("b", LogicalType.INT64)));
    LogicalType ba =
        LogicalType.struct(
            List.of(
                new StructField("b", LogicalType.INT64), new StructField("a", LogicalType.INT64)));
    assertSame(
        GeneratedKernels.lookup(extract(ab, "a").kernel()).getClass(),
        GeneratedKernels.lookup(extract(ba, "a").kernel()).getClass());
    assertEquals(1L, first(ab, NestedTestValues.struct(1L, 2L), "a"));
    assertEquals(2L, first(ba, NestedTestValues.struct(1L, 2L), "a"));
    assertEquals(2L, first(ab, NestedTestValues.struct(1L, 2L), "B"));

    LogicalType xy =
        LogicalType.union(
            List.of(
                new StructField("x", LogicalType.INT64), new StructField("y", LogicalType.INT64)));
    LogicalType yx =
        LogicalType.union(
            List.of(
                new StructField("y", LogicalType.INT64), new StructField("x", LogicalType.INT64)));
    // The same stored row, tag 1, is member y of one type and member x of the other.
    assertEquals(5L, first(xy, NestedTestValues.union(1, 5L), "y"));
    assertEquals(null, first(xy, NestedTestValues.union(1, 5L), "x"));
    assertEquals(5L, first(yx, NestedTestValues.union(1, 5L), "x"));
  }
}
