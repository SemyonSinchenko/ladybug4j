package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExpressionDescriptionTest {

  @Test
  void descriptionsCompareStructurallyWithCachedHashes() {
    ExpressionDescription first =
        call(
            "AND",
            call("EQUALS", ref(LogicalTypeId.INT64, 0, 1), literal(LogicalTypeId.INT64, 3L)),
            call("CONTAINS", ref(LogicalTypeId.STRING, 0, 2), string("ab")));
    ExpressionDescription second =
        call(
            "AND",
            call("EQUALS", ref(LogicalTypeId.INT64, 0, 1), literal(LogicalTypeId.INT64, 3L)),
            call("CONTAINS", ref(LogicalTypeId.STRING, 0, 2), string("ab")));
    ExpressionDescription other =
        call(
            "AND",
            call("EQUALS", ref(LogicalTypeId.INT64, 0, 1), literal(LogicalTypeId.INT64, 4L)),
            call("CONTAINS", ref(LogicalTypeId.STRING, 0, 2), string("ab")));
    assertEquals(first, second);
    assertEquals(first.hashCode(), second.hashCode());
    assertEquals(first.hashCode(), first.hashCode());
    assertNotEquals(first, other);
    assertNotEquals(string("ab"), string("abc"));
    assertEquals(EvaluatorFamily.FUNCTION, first.family());
    assertEquals(LogicalTypeId.BOOL, first.type());
  }

  @Test
  void parametersCompareByTypeAndIndexAndResolvePerExecution() {
    ExpressionDescription.Parameter first =
        new ExpressionDescription.Parameter(LogicalType.INT64, 0, source("$a"));
    assertEquals(first, new ExpressionDescription.Parameter(LogicalType.INT64, 0, source("$a")));
    assertNotEquals(first, new ExpressionDescription.Parameter(LogicalType.INT64, 1, source("$a")));
    assertNotEquals(
        first, new ExpressionDescription.Parameter(LogicalType.STRING, 0, source("$a")));
    assertNotEquals(first, literal(LogicalTypeId.INT64, 3L));
    assertEquals(EvaluatorFamily.LITERAL, first.family());
    assertEquals(3L, first.resolve(ExecutionParameters.of(new Object[] {3L})).value());
    assertEquals(null, first.resolve(ExecutionParameters.of(new Object[] {null})).value());
    // A value of another type, or no value at the index, is a plan that is not the execution's.
    assertThrows(
        IllegalStateException.class,
        () -> first.resolve(ExecutionParameters.of(new Object[] {true})));
    assertThrows(IllegalStateException.class, () -> first.resolve(ExecutionParameters.NONE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ExpressionDescription.Parameter(LogicalType.INT64, -1, source("$a")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ExecutionParameters.of(new Object[] {java.math.BigDecimal.ONE}));
    // Change 122: DOUBLE and FLOAT parameters are Double and Float constants.
    ExecutionParameters.of(new Object[] {1.5, 0.25f});
  }

  @Test
  void invalidDescriptionsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> literal(LogicalTypeId.INT64, "not a long"));
    assertThrows(IllegalArgumentException.class, () -> literal(LogicalTypeId.ANY, 1L));
    // A CASE needs one THEN per WHEN, and BOOL conditions.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ExpressionDescription.Case(
                List.of(literal(LogicalTypeId.BOOL, true)),
                List.of(),
                literal(LogicalTypeId.INT64, 1L),
                io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.INT64,
                source("x")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ExpressionDescription.Case(
                List.of(literal(LogicalTypeId.INT64, 1L)),
                List.of(literal(LogicalTypeId.INT64, 1L)),
                literal(LogicalTypeId.INT64, 1L),
                io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.INT64,
                source("x")));
    ExpressionDescription.Function equals =
        call("EQUALS", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 1));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ExpressionDescription.Function(
                equals.overload(),
                equals.kernel(),
                List.of(ref(LogicalTypeId.INT64, 0, 0)),
                LogicalTypeId.BOOL,
                source("x")));
    ExpressionDescription.Function contains =
        call("CONTAINS", ref(LogicalTypeId.STRING, 0, 0), string("a"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ExpressionDescription.Function(
                equals.overload(),
                KernelDescriptors.forOverload(contains.overload()).orElseThrow(),
                equals.children(),
                LogicalTypeId.BOOL,
                source("x")));
  }

  @Test
  void dataPositionsAndSourcesValidateTheirFields() {
    assertThrows(IllegalArgumentException.class, () -> new DataPos(-1, 0));
    assertThrows(IllegalArgumentException.class, () -> new SourceRef(3, 2, 1, 0, "x"));
    assertEquals(8, EvaluatorFamily.REFERENCE.stableCode());
    assertEquals(0, EvaluatorFamily.CASE_ELSE.stableCode());
  }
}
