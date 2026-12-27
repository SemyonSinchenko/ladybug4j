package io.github.semyonsinchenko.ladybug4j.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The bind rules of the length-changing list functions over {@code ARRAY} arguments. Query binding
 * rejects an {@code ARRAY} operand of these functions afterwards as an unsupported runtime cast, so
 * the rule is pinned here directly.
 */
class ListFunctionBinderTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final SourceSpan SPAN = new SourceSpan(0, 1, 1, 0);
  private static final LogicalType ARRAY_3 = LogicalType.array(LogicalType.INT64, 3);
  private static final LogicalType INT64_LIST = LogicalType.list(LogicalType.INT64);

  /** A non-empty constant of {@code type}: a typed null, which no rule treats as an empty list. */
  private static BoundExpression value(LogicalType type) {
    return new LiteralExpression("_0_" + type, new BoundValue.NullValue(), type, null, SPAN);
  }

  private static FunctionOverload overload(String name) {
    return REGISTRY.lookup(name).orElseThrow().overloads().getFirst();
  }

  private static ListFunctionBinder.Binding bind(String name, BoundExpression... children) {
    return ListFunctionBinder.bind(overload(name), List.of(children), SPAN);
  }

  @Test
  void lengthChangingFunctionsOverAnArrayReturnAList() {
    ListFunctionBinder.Binding append =
        bind("LIST_APPEND", value(ARRAY_3), value(LogicalType.INT64));
    assertEquals(List.of(ARRAY_3, LogicalType.INT64), append.parameters());
    assertEquals(INT64_LIST, append.result());
    assertEquals(
        INT64_LIST, bind("LIST_PREPEND", value(ARRAY_3), value(LogicalType.INT64)).result());
    ListFunctionBinder.Binding concat = bind("LIST_CONCAT", value(ARRAY_3), value(ARRAY_3));
    assertEquals(List.of(ARRAY_3, ARRAY_3), concat.parameters());
    assertEquals(INT64_LIST, concat.result());
    // A LIST argument keeps its type, and a length-keeping function keeps the ARRAY.
    assertEquals(
        INT64_LIST, bind("LIST_APPEND", value(INT64_LIST), value(LogicalType.INT64)).result());
    assertEquals(INT64_LIST, bind("LIST_CONCAT", value(INT64_LIST), value(INT64_LIST)).result());
    assertEquals(ARRAY_3, bind("LIST_REVERSE", value(ARRAY_3)).result());
  }

  @Test
  void aMismatchNamesTheBoundFunction() {
    assertEquals(
        "Binder exception: Cannot bind LIST_PREPEND with parameter type INT64[3] and STRING.",
        assertThrows(
                BinderException.class,
                () -> bind("LIST_PREPEND", value(ARRAY_3), value(LogicalType.STRING)))
            .getMessage());
    assertEquals(
        "Binder exception: Cannot bind LIST_APPEND with parameter type INT64[3] and STRING.",
        assertThrows(
                BinderException.class,
                () -> bind("LIST_APPEND", value(ARRAY_3), value(LogicalType.STRING)))
            .getMessage());
  }
}
