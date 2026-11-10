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
