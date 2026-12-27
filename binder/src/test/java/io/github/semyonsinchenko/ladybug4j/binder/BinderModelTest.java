package io.github.semyonsinchenko.ladybug4j.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Bound-model identity and scope rules (tasks 5.1 and 5.2). */
class BinderModelTest {

  private static final SourceSpan A = new SourceSpan(0, 1, 1, 0);
  private static final SourceSpan B = new SourceSpan(5, 6, 1, 5);

  private static PropertyExpression property(String alias, SourceSpan span) {
    return new PropertyExpression(
        "ID",
        "_0_c",
        "c",
        LogicalType.INT64,
        List.of(new PropertyInfo(0, true, true, 0)),
        alias,
        span);
  }

  @Test
  void expressionsCompareAndHashByUniqueName() {
    PropertyExpression first = property(null, A);
    PropertyExpression second = property("id", B);
    assertEquals("_0_c.ID", first.uniqueName());
    assertEquals(first, second);
    assertEquals(first.hashCode(), second.hashCode());
    assertEquals("c.ID", first.render());
    assertEquals("id", second.render());
    LiteralExpression literal =
        new LiteralExpression(
            "_0_c.ID", BoundValue.IntegerValue.int64(1), LogicalType.INT64, null, A);
    assertEquals(first, literal, "native ExpressionEquality compares unique names only");
  }

  @Test
  void valuesRenderAsNative() {
    assertEquals("", new BoundValue.NullValue().render());
    assertEquals("True", new BoundValue.BooleanValue(true).render());
    assertEquals("False", new BoundValue.BooleanValue(false).render());
    assertEquals("-5", BoundValue.IntegerValue.int64(-5).render());
    assertEquals("1990-01-01", new BoundValue.DateValue(7305).render());
  }

  @Test
  void scopeIsCaseInsensitiveAndKeepsTheFirstBinding() {
    BinderScope scope = new BinderScope();
    PropertyExpression first = property(null, A);
    LiteralExpression second =
        new LiteralExpression("_1_2", BoundValue.IntegerValue.int64(2), LogicalType.INT64, null, B);
    scope.add("p", first);
    scope.add("P", second);
    assertTrue(scope.contains("P"));
    assertSame(first, scope.get("p"));
    assertSame(first, scope.get("P"));
    assertFalse(scope.contains("q"));
    PropertyExpression refreshed = first.withAlias("x");
    scope.refresh(refreshed);
    assertSame(refreshed, scope.get("p"));
    scope.clear();
    assertFalse(scope.contains("p"));
  }

  private static LiteralExpression literal(String uniqueName, long value) {
    return new LiteralExpression(
        uniqueName, BoundValue.IntegerValue.int64(value), LogicalType.INT64, null, A);
  }

  @Test
  void restoringASavedScopeDropsLaterVariables() {
    BindingState state =
        new BindingState(
            null,
            FunctionRegistry.builtIn(),
            TableFunctionRegistry.builtIn(),
            (constant, pool) -> {
              throw new AssertionError("no list constants here");
            },
            List.of(),
            ParameterValues.empty());
    QueryBinder binder = new QueryBinder(state);
    ExpressionBinder expressions = new ExpressionBinder(state);
    PropertyExpression p = property(null, A);
    state.scope.add("p", p);
    BinderScope saved = binder.saveScope();
    state.scope.add("q", literal("_1_q", 1));
    assertEquals("_1_q", expressions.bind(new ParsedVariableExpression("q", "q", B)).uniqueName());
    binder.restoreScope(saved);
    assertSame(p, expressions.bind(new ParsedVariableExpression("p", "p", A)));
    BinderException missing =
        assertThrows(
            BinderException.class,
            () -> expressions.bind(new ParsedVariableExpression("q", "q", B)));
    assertTrue(missing.getMessage().endsWith("Variable q is not in scope."), missing.getMessage());
  }

  @Test
  void aSavedScopeIsIndependentOfTheLiveScope() {
    BindingState state =
        new BindingState(
            null,
            FunctionRegistry.builtIn(),
            TableFunctionRegistry.builtIn(),
            (constant, pool) -> {
              throw new AssertionError("no list constants here");
            },
            List.of(),
            ParameterValues.empty());
    QueryBinder binder = new QueryBinder(state);
    LiteralExpression a = literal("_0_a", 1);
    LiteralExpression b = literal("_1_b", 2);
    state.scope.add("a", a);
    state.scope.add("b", b);
    BinderScope saved = binder.saveScope();
    state.scope.clear();
    state.scope.add("c", literal("_2_c", 3));
    state.scope.add("a", literal("_3_a", 4));
    assertEquals(List.of(a, b), saved.expressions(), "the saved copy is untouched");
    binder.restoreScope(saved);
    assertEquals(List.of(a, b), state.scope.expressions());
    assertSame(a, state.scope.get("A"));
    assertFalse(state.scope.contains("c"));
    state.scope.add("d", literal("_4_d", 5));
    assertEquals(List.of(a, b), saved.expressions(), "restoring does not alias the saved copy");
  }

  @Test
  void projectionBodiesAndRelsValidateTheirShape() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new BoundProjectionBody(
                false,
                List.of(),
                List.of(),
                List.of(),
                List.of(property(null, A)),
                List.of(),
                OptionalLong.empty(),
                OptionalLong.empty()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new BoundExpression.RelExpression(
                "_0_e",
                "e",
                List.of(),
                "_1_a",
                "_2_b",
                "_1_a",
                "_2_b",
                true,
                null,
                List.of(),
                property(null, A),
                LogicalType.REL,
                new BoundExpression.LiteralExpression(
                    "", new BoundValue.NullValue(), LogicalType.STRING, null, A),
                java.util.Optional.empty(),
                null,
                A));
  }
}
