package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static io.github.semyonsinchenko.ladybug4j.expression.ListFailureCleanupTest.call;
import static io.github.semyonsinchenko.ladybug4j.expression.ListFailureCleanupTest.chunk;
import static io.github.semyonsinchenko.ladybug4j.expression.ListFailureCleanupTest.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.ListFailureCleanupTest.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * List movement and lambda child domains report their element copies as {@code RESULT} copied
 * bytes, once per batch, with hand-computed totals: per appended range of {@code n} elements, the
 * descendant validity ({@code ceil(n / 8)} bytes) and values ({@code 8n} for INT64, {@code ceil(n /
 * 8)} for BOOL); per value a writer copies, its fixed-width bytes. Synthesized range values copy
 * nothing.
 */
class ListCopyAccountingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final LogicalType INT64_LIST = LogicalType.list(LogicalType.INT64);

  // Rows: [1, 2], [3], NULL, []; thresholds 7, 8, 9, NULL.
  private static final List<Object> LISTS =
      Arrays.asList(NestedTestValues.list(1L, 2L), NestedTestValues.list(3L), null, List.of());
  private static final List<Object> INTS = Arrays.asList(7L, 8L, 9L, null);

  private static long resultCopies(ExpressionDescription description) {
    try (Batch batch = new Batch()) {
      chunk(batch, LISTS, INTS);
      ExpressionEvaluator evaluator = batch.evaluator(description);
      long before = batch.governor.metrics().snapshot().resultCopyBytes();
      evaluator.evaluate();
      long once = batch.governor.metrics().snapshot().resultCopyBytes() - before;
      evaluator.evaluate();
      long twice = batch.governor.metrics().snapshot().resultCopyBytes() - before;
      assertEquals(2 * once, twice, "the same batch reports the same copies again");
      return once;
    }
  }

  @Test
  void movementCountsEveryAppendedRange() {
    // Row 0: two ranges of 2 (1 + 16 each); row 1: two ranges of 1 (1 + 8 each); NULL and [] copy
    // nothing.
    assertEquals(
        52,
        resultCopies(
            call("LIST_CONCAT", INT64_LIST, ref(INT64_LIST, 0, "l"), ref(INT64_LIST, 0, "l"))));
  }

  @Test
  void extractionCountsTheCopiedValue() {
    // A flat constant list: construction appends two single values (1 + 8 each), extraction
    // copies one INT64.
    assertEquals(
        18 + 8,
        resultCopies(
            call(
                "LIST_EXTRACT",
                LogicalType.INT64,
                call("LIST_CREATION", INT64_LIST, literal(5), literal(6)),
                literal(2))));
  }

  @Test
  void synthesizedRangesCopyNothing() {
    assertEquals(0, resultCopies(call("RANGE", INT64_LIST, literal(1), literal(40))));
  }

  @Test
  void lambdasCountTheirParameterCapturesAndOutput() {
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
            "EQUALS",
            LogicalType.BOOL,
            new ExpressionDescription.LambdaVariable(LogicalType.INT64, "_x", source("x")),
            ref(LogicalType.INT64, 1, "i"));
    ExpressionDescription transform =
        new ExpressionDescription.ListLambda(
            overload,
            kernel,
            ref(INT64_LIST, 0, "l"),
            List.of("_x"),
            body,
            LogicalType.list(LogicalType.BOOL),
            source("transform"));
    // Three elements: parameter 3 * 8, captured i 3 * 8; output BOOL ranges of 2 and 1, each
    // validity 1 + values 1.
    assertEquals(24 + 24 + 4, resultCopies(transform));
  }
}
