package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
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
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Quantifiers in the list lambda evaluator: per-parent counts over lists that span several child
 * batches, under ALL, INDEXED and BITMASK selections with a captured threshold per parent;
 * unselected parents are not evaluated; an interrupted quantifier stops between child batches
 * without publishing and leaves nothing outstanding.
 */
@Timeout(120)
class QuantifierEvaluatorTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final LogicalType INT64_LIST = LogicalType.list(LogicalType.INT64);
  private static final String[] NAMES = {"ALL", "ANY", "NONE", "SINGLE"};

  /** {@code <quantifier>(x IN l WHERE x > t)} over slots 0 (list) and 1 (threshold). */
  private static ExpressionDescription quantifier(String name) {
    FunctionOverload overload =
        REGISTRY
            .lookup(name)
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.LIST, LogicalTypeId.ANY));
    KernelDescriptor kernel =
        KernelDescriptors.lookup(
                overload.scalarImplementation(), List.of(PhysicalTypeId.LIST, PhysicalTypeId.ANY))
            .orElseThrow();
    ExpressionDescription body =
        ListFailureCleanupTest.call(
            "GREATER_THAN",
            LogicalType.BOOL,
            new ExpressionDescription.LambdaVariable(LogicalType.INT64, "_x", source("x")),
            ListFailureCleanupTest.ref(LogicalType.INT64, 1, "t"));
    return new ExpressionDescription.ListLambda(
        overload,
        kernel,
        ListFailureCleanupTest.ref(INT64_LIST, 0, "l"),
        List.of("_x"),
        body,
        LogicalType.BOOL,
        source(name));
  }

  /**
   * The plain-Java reference, three-valued: a body over a null element or a null threshold is null;
   * {@code ALL} is false on a false body, {@code ANY} true on a true one, {@code NONE} false on a
   * true one, {@code SINGLE} false on two true ones, and each is otherwise null when a body is
   * null.
   */
  private static Boolean expected(int quantifier, List<?> list, Long threshold) {
    if (list == null) {
      return null;
    }
    long trues = 0;
    long nulls = 0;
    for (Object element : list) {
      if (element == null || threshold == null) {
        nulls++;
      } else if ((Long) element > threshold) {
        trues++;
      }
    }
    long falses = list.size() - trues - nulls;
    return switch (quantifier) {
      case 0 -> falses > 0 ? Boolean.FALSE : nulls > 0 ? null : Boolean.TRUE;
      case 1 -> trues > 0 ? Boolean.TRUE : nulls > 0 ? null : Boolean.FALSE;
      case 2 -> trues > 0 ? Boolean.FALSE : nulls > 0 ? null : Boolean.TRUE;
      default -> trues > 1 ? Boolean.FALSE : nulls > 0 ? null : (Boolean) (trues == 1);
    };
  }

  @Test
  void countsSpanChildBatchesUnderEverySelectionForm() {
    int rows = 9;
    List<Object> lists = new ArrayList<>();
    List<Object> thresholds = new ArrayList<>();
    for (int row = 0; row < rows; row++) {
      int size = row == 2 ? 0 : row == 5 ? 3 * ListLambdaEvaluator.CHILD_BATCH + 7 : row * 3;
      List<Object> elements = new ArrayList<>();
      for (int i = 0; i < size; i++) {
        elements.add(i % 5 == 0 ? null : (long) i);
      }
      lists.add(row == 4 ? null : elements);
      thresholds.add(row == 7 ? null : (long) (row == 5 ? size - 3 : row));
    }
    int[] indexed = {1, 4, 5, 8};
    for (SelectionForm form :
        List.of(SelectionForm.ALL, SelectionForm.INDEXED, SelectionForm.BITMASK)) {
      for (int q = 0; q < NAMES.length; q++) {
        Batch batch = new Batch();
        int chunk = ListFailureCleanupTest.chunk(batch, lists, thresholds);
        int[] positions = form == SelectionForm.ALL ? null : indexed;
        batch.select(chunk, form, positions, rows);
        ExpressionEvaluator evaluator = batch.evaluator(quantifier(NAMES[q]));
        evaluator.evaluate();
        VectorView view = evaluator.resultVector().view();
        int[] checked = positions == null ? new int[rows] : positions;
        if (positions == null) {
          for (int i = 0; i < rows; i++) {
            checked[i] = i;
          }
        }
        for (int row : checked) {
          assertEquals(
              expected(q, (List<?>) lists.get(row), (Long) thresholds.get(row)),
              NestedTestValues.read(view, row),
              NAMES[q] + " " + form + " row " + row);
        }
        batch.close();
        assertEquals(0, batch.governor.outstandingBytes(), NAMES[q] + " " + form);
      }
    }
  }

  @Test
  void anInterruptedQuantifierStopsBetweenChildBatches() {
    List<Object> elements = new ArrayList<>();
    for (long i = 0; i < 3L * ListLambdaEvaluator.CHILD_BATCH; i++) {
      elements.add(i);
    }
    Batch batch = new Batch();
    ListFailureCleanupTest.chunk(
        batch, new ArrayList<>(List.of(elements)), new ArrayList<>(Arrays.asList(0L)));
    ExpressionEvaluator evaluator = batch.evaluator(quantifier("ALL"));
    Thread.currentThread().interrupt();
    try {
      assertThrows(CancellationException.class, evaluator::evaluate);
    } finally {
      Thread.interrupted();
    }
    assertEquals(0, evaluator.resultVector().count(), "no partial publication");
    evaluator.evaluate();
    // Element 0 is not above the threshold 0.
    assertEquals(false, NestedTestValues.read(evaluator.resultVector().view(), 0));
    batch.close();
    assertEquals(0, batch.governor.outstandingBytes());
  }

  @Test
  void quantifiersAreListLambdasWithABooleanResult() {
    for (String name : NAMES) {
      FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().overloads().getFirst();
      ScalarImplementation implementation = overload.scalarImplementation();
      assertEquals(true, implementation.isQuantifier(), name);
      assertEquals(true, implementation.isListLambda(), name);
      assertEquals(LogicalTypeId.BOOL, overload.returnType(), name);
    }
  }
}
