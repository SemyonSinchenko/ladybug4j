package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class ExpressionMapperTest {

  private static final String QUERY =
      "MATCH (p:Person) WHERE p.ID = 5 AND p.firstName CONTAINS 'An' "
          + "AND p.birthday < date('2000-01-01') RETURN p.firstName, count(*)";

  @Test
  void anExpressionResolvableAsAnInputBecomesAReference() {
    BoundExpression predicate = predicate();
    ExpressionDescription mapped =
        ExpressionMapper.map(
            predicate,
            name ->
                name.equals(predicate.uniqueName())
                    ? Optional.of(new DataPos(1, 2))
                    : Optional.empty());
    ExpressionDescription.Reference reference =
        assertInstanceOf(ExpressionDescription.Reference.class, mapped);
    assertEquals(new DataPos(1, 2), reference.position());
    assertEquals(LogicalTypeId.BOOL, reference.type());
    assertEquals(predicate.render(), reference.source().renderedText());
  }

  @Test
  void functionsMapWithTheirKernelsLiteralsAndInputReferences() {
    BoundExpression predicate = predicate();
    Map<String, BoundExpression> leaves = BoundQueries.leaves(predicate);
    List<String> names = List.copyOf(leaves.keySet());
    Function<String, Optional<DataPos>> inputs =
        name ->
            names.contains(name)
                ? Optional.of(new DataPos(0, names.indexOf(name)))
                : Optional.empty();
    ExpressionDescription.Function and =
        assertInstanceOf(
            ExpressionDescription.Function.class, ExpressionMapper.map(predicate, inputs));
    assertEquals(ScalarImplementation.AND, and.kernel().implementation());
    assertEquals(predicate.spanStartOffset(), and.source().startOffset());
    int functions = 0;
    for (ExpressionDescription node : flatten(and)) {
      if (node instanceof ExpressionDescription.Function function) {
        functions++;
        switch (function.kernel().implementation()) {
          case EQUALS ->
              assertEquals(
                  List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64),
                  function.kernel().inputTypes());
          case CONTAINS -> {
            assertEquals(
                List.of(PhysicalTypeId.STRING, PhysicalTypeId.STRING),
                function.kernel().inputTypes());
            ExpressionDescription.Literal needle =
                assertInstanceOf(ExpressionDescription.Literal.class, function.children().get(1));
            assertInstanceOf(Utf8Constant.class, needle.value());
          }
          case LESS_THAN -> {
            assertEquals(
                List.of(PhysicalTypeId.INT32, PhysicalTypeId.INT32),
                function.kernel().inputTypes());
            ExpressionDescription.Literal date =
                assertInstanceOf(ExpressionDescription.Literal.class, function.children().get(1));
            assertEquals(10957, date.value());
          }
          case AND -> {}
          default -> throw new AssertionError(function);
        }
      }
      if (node instanceof ExpressionDescription.Reference reference) {
        assertTrue(names.contains(nameAt(names, reference.position())));
      }
    }
    assertEquals(5, functions);
  }

  @Test
  void anUnresolvablePropertyFailsNamingItsRendering() {
    PlannerInvariantException failure =
        assertThrows(
            PlannerInvariantException.class,
            () -> ExpressionMapper.map(predicate(), name -> Optional.empty()));
    assertTrue(failure.getMessage().contains("p.ID"), failure.getMessage());
  }

  @Test
  void anAggregateIsASinkInputNotAScalarExpression() {
    BoundQueries.Expressions expressions = BoundQueries.expressions(BoundQueries.bind(QUERY));
    PlannerInvariantException failure =
        assertThrows(
            PlannerInvariantException.class,
            () -> ExpressionMapper.map(expressions.aggregates().get(0), name -> Optional.empty()));
    assertTrue(failure.getMessage().contains("COUNT_STAR"), failure.getMessage());
  }

  @Test
  void anOverloadWithoutAScalarKernelFailsWithTheStableDiagnostic() {
    // A string-to-interval conversion is registered for native's overload list, with no kernel.
    FunctionOverload fromString =
        FunctionRegistry.builtIn()
            .lookup("TO_INTERVAL")
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.STRING));
    SourceSpan span = new SourceSpan(0, 3, 1, 0);
    PropertyExpression score =
        new PropertyExpression(
            "score", "_0_n", "n", LogicalType.of(LogicalTypeId.STRING), List.of(), null, span);
    BoundExpression equals =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            fromString,
            List.of(score),
            LogicalType.of(LogicalTypeId.INTERVAL),
            true,
            null,
            span);
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                ExpressionMapper.map(
                    equals,
                    name ->
                        Optional.of(new DataPos(0, 0))
                            .filter(ignored -> name.equals("_0_n.score"))));
    assertEquals("LBJ-function-unsupported-builtin", failure.diagnosticId());
    assertTrue(
        failure.getMessage().contains("TO_INTERVAL(STRING) -> INTERVAL"), failure.getMessage());
  }

  @Test
  void aCaseMapsItsBranchesInOrderWithATypedElse() {
    BoundExpression projection =
        BoundQueries.expressions(
                BoundQueries.bind(
                    "MATCH (p:Person) RETURN CASE WHEN p.ID > 1 THEN p.ID WHEN p.ID < 0 THEN 0"
                        + " END"))
            .projections()
            .get(0);
    Map<String, BoundExpression> leaves = BoundQueries.leaves(projection);
    List<String> names = List.copyOf(leaves.keySet());
    ExpressionDescription.Case mapped =
        assertInstanceOf(
            ExpressionDescription.Case.class,
            ExpressionMapper.map(
                projection,
                name ->
                    names.contains(name)
                        ? Optional.of(new DataPos(0, names.indexOf(name)))
                        : Optional.empty()));
    assertEquals(2, mapped.whens().size());
    assertEquals(LogicalTypeId.BOOL, mapped.whens().get(0).type());
    assertEquals(LogicalTypeId.INT64, mapped.type());
    ExpressionDescription.Literal otherwise =
        assertInstanceOf(ExpressionDescription.Literal.class, mapped.elseExpression());
    assertEquals(LogicalTypeId.INT64, otherwise.type());
    assertEquals(null, otherwise.value());
  }

  private static BoundExpression predicate() {
    return BoundQueries.expressions(BoundQueries.bind(QUERY)).filters().get(0);
  }

  private static String nameAt(List<String> names, DataPos position) {
    return names.get(position.vectorPosition());
  }

  private static List<ExpressionDescription> flatten(ExpressionDescription root) {
    List<ExpressionDescription> out = new java.util.ArrayList<>();
    out.add(root);
    if (root instanceof ExpressionDescription.Function function) {
      for (ExpressionDescription child : function.children()) {
        out.addAll(flatten(child));
      }
    }
    return out;
  }
}
