package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * List evaluators after a failure: the first error is the lowest failing selected row, nothing is
 * published, the same evaluator then evaluates a selection without the failing rows, and denied
 * growth of a list output or of a lambda's child state fails with the managed memory error and
 * leaves no outstanding bytes or leases once the evaluators and chunks close; an interrupted lambda
 * stops between child batches the same way.
 */
@Timeout(120)
class ListFailureCleanupTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final LogicalType INT64_LIST = LogicalType.list(LogicalType.INT64);

  static ExpressionDescription.Reference ref(LogicalType type, int slot, String name) {
    return new ExpressionDescription.Reference(type, new DataPos(0, slot), source(name));
  }

  static ExpressionDescription.Literal literal(long value) {
    return new ExpressionDescription.Literal(LogicalTypeId.INT64, value, source(value + ""));
  }

  static ExpressionDescription.Function call(
      String name, LogicalType result, ExpressionDescription... children) {
    List<LogicalTypeId> ids = new ArrayList<>();
    List<PhysicalTypeId> physical = new ArrayList<>();
    for (ExpressionDescription child : children) {
      ids.add(child.type());
      physical.add(child.type().physicalType());
    }
    FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().matchScalar(ids);
    ScalarImplementation implementation = overload.scalarImplementation();
    KernelDescriptor kernel =
        KernelDescriptors.lookup(
                implementation,
                implementation.isVarLength() ? List.of(PhysicalTypeId.ANY) : physical)
            .orElseThrow();
    return new ExpressionDescription.Function(
        overload, kernel, List.of(children), result, source(name));
  }

  /** {@code list_transform(list, x -> range(1, x))}. */
  private static ExpressionDescription transformToRanges(ExpressionDescription list) {
    FunctionOverload overload =
        REGISTRY
            .lookup("LIST_TRANSFORM")
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.LIST, LogicalTypeId.ANY));
    KernelDescriptor kernel =
        KernelDescriptors.lookup(
                ScalarImplementation.LIST_TRANSFORM,
                List.of(PhysicalTypeId.LIST, PhysicalTypeId.ANY))
            .orElseThrow();
    ExpressionDescription body =
        call(
            "RANGE",
            INT64_LIST,
            literal(1),
            new ExpressionDescription.LambdaVariable(LogicalType.INT64, "_x", source("x")));
    return new ExpressionDescription.ListLambda(
        overload,
        kernel,
        list,
        List.of("_x"),
        body,
        LogicalType.list(INT64_LIST),
        source("transform"));
  }

  /** A chunk of a list column (slot 0) and an INT64 column (slot 1). */
  static int chunk(Batch batch, List<Object> lists, List<Object> ints) {
    int chunk = batch.addChunk(lists.size());
    batch.add(
        chunk,
        NestedTestValues.vector(
            INT64_LIST, lists, batch.chunk(chunk).state(), batch.governor, batch.scope));
    batch.add(
        chunk,
        NestedTestValues.vector(
            LogicalType.INT64, ints, batch.chunk(chunk).state(), batch.governor, batch.scope));
    batch.select(chunk, SelectionForm.ALL, null, lists.size());
    return chunk;
  }

  private static boolean deniedByMemory(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof MemoryLimitExceededException) {
        return true;
      }
    }
    return false;
  }

  @Test
  void theFirstFailingRowWinsAndTheEvaluatorIsReusableAfterwards() {
    List<Object> lists = new ArrayList<>();
    List<Object> indexes = new ArrayList<>();
    for (long row = 0; row < 10; row++) {
      lists.add(NestedTestValues.list(row, row + 1));
      // Rows 3 and 7 index outside their two-element list; row 3 is the first failing row.
      indexes.add(row == 3 ? 5L : row == 7 ? -9L : (row % 2) + 1);
    }
    Batch batch = new Batch();
    int chunk = chunk(batch, lists, indexes);
    ExpressionEvaluator evaluator =
        batch.evaluator(
            call(
                "LIST_EXTRACT",
                LogicalType.INT64,
                ref(INT64_LIST, 0, "l"),
                ref(LogicalType.INT64, 1, "i")));
    ExpressionEvaluationException failure =
        assertThrows(ExpressionEvaluationException.class, evaluator::evaluate);
    assertEquals(
        "Runtime exception: list_extract(list, index): index=5 is out of range.",
        failure.nativeMessage());
    assertEquals(0, evaluator.resultVector().count(), "no partial publication");

    int[] kept = {0, 1, 2, 4, 5, 6, 8, 9};
    batch.select(chunk, SelectionForm.INDEXED, kept, lists.size());
    evaluator.evaluate();
    VectorView result = evaluator.resultVector().view();
    for (int row : kept) {
      assertEquals(row + (long) (row % 2), NestedTestValues.read(result, row), "row " + row);
    }
    batch.close();
    assertEquals(0, batch.governor.outstandingBytes());
  }

  @Test
  void deniedListOutputGrowthFailsManagedAndLeavesNothingBehind() {
    List<Object> lists = new ArrayList<>();
    List<Object> ends = new ArrayList<>();
    for (int row = 0; row < 16; row++) {
      lists.add(NestedTestValues.list((long) row));
      ends.add(row == 9 ? 200_000L : 3L);
    }
    Batch batch = new Batch(1L << 20);
    chunk(batch, lists, ends);
    ExpressionEvaluator evaluator =
        batch.evaluator(call("RANGE", INT64_LIST, literal(1), ref(LogicalType.INT64, 1, "e")));
    RuntimeException failure = assertThrows(RuntimeException.class, evaluator::evaluate);
    assertTrue(deniedByMemory(failure), failure.toString());
    assertEquals(0, evaluator.resultVector().count(), "no partial publication");
    batch.close();
    assertEquals(0, batch.governor.outstandingBytes());
  }

  @Test
  void deniedLambdaChildGrowthFailsManagedAndLeavesNothingBehind() {
    List<Object> lists = new ArrayList<>();
    for (int row = 0; row < 16; row++) {
      lists.add(row == 11 ? NestedTestValues.list(2L, 200_000L) : NestedTestValues.list(2L, 3L));
    }
    Batch batch = new Batch(1L << 20);
    chunk(batch, lists, new ArrayList<>(Arrays.asList(new Object[16])));
    ExpressionEvaluator evaluator = batch.evaluator(transformToRanges(ref(INT64_LIST, 0, "l")));
    RuntimeException failure = assertThrows(RuntimeException.class, evaluator::evaluate);
    assertTrue(deniedByMemory(failure), failure.toString());
    assertEquals(0, evaluator.resultVector().count(), "no partial publication");
    batch.close();
    assertEquals(0, batch.governor.outstandingBytes());
  }

  @Test
  void anInterruptedLambdaStopsBetweenChildBatchesAndLeavesNothingBehind() {
    List<Object> lists = new ArrayList<>();
    List<Object> elements = new ArrayList<>();
    for (long e = 0; e < 3 * ListLambdaEvaluator.CHILD_BATCH; e++) {
      elements.add(1L);
    }
    lists.add(elements);
    Batch batch = new Batch();
    chunk(batch, lists, new ArrayList<>(Arrays.asList(new Object[1])));
    ExpressionEvaluator evaluator = batch.evaluator(transformToRanges(ref(INT64_LIST, 0, "l")));
    Thread.currentThread().interrupt();
    try {
      assertThrows(java.util.concurrent.CancellationException.class, evaluator::evaluate);
    } finally {
      Thread.interrupted();
    }
    assertEquals(0, evaluator.resultVector().count(), "no partial publication");
    evaluator.evaluate();
    assertEquals(
        3 * ListLambdaEvaluator.CHILD_BATCH,
        ((List<?>) NestedTestValues.read(evaluator.resultVector().view(), 0)).size());
    batch.close();
    assertEquals(0, batch.governor.outstandingBytes());
  }
}
