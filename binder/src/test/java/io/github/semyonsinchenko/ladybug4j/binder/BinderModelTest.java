package io.github.semyonsinchenko.ladybug4j.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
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
        new LiteralExpression("_0_c.ID", new BoundValue.Int64Value(1), LogicalType.INT64, null, A);
    assertEquals(first, literal, "native ExpressionEquality compares unique names only");
  }

  @Test
  void valuesRenderAsNative() {
    assertEquals("", new BoundValue.NullValue().render());
    assertEquals("True", new BoundValue.BooleanValue(true).render());
    assertEquals("False", new BoundValue.BooleanValue(false).render());
    assertEquals("-5", new BoundValue.Int64Value(-5).render());
    assertEquals("1990-01-01", new BoundValue.DateValue(7305).render());
  }

  @Test
  void scopeIsCaseInsensitiveAndKeepsTheFirstBinding() {
    BinderScope scope = new BinderScope();
    PropertyExpression first = property(null, A);
    LiteralExpression second =
        new LiteralExpression("_1_2", new BoundValue.Int64Value(2), LogicalType.INT64, null, B);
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
                null,
                A));
  }
}
