package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import org.junit.jupiter.api.Test;

/**
 * Native {@code v0.22.1} narrows zone-map push-down through CAST to statistics-preserving casts;
 * Ladybug4j pushes a CAST of the property only for a widening to a different type, so a cast to the
 * property's own type is none. {@link PredicateForms#isColumnPredicate} is the one gate of filter
 * push-down into storage column predicates and of the plan validator.
 */
class CastPredicatePushDownTest {

  @Test
  void aCastWrappedPropertyComparisonIsNotAColumnPredicate() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person) WHERE p.ID > 600 RETURN p.firstName");
    ScalarFunctionExpression comparison =
        (ScalarFunctionExpression) filter(Planner.plan(statement).root()).predicate();
    PropertyExpression property = (PropertyExpression) comparison.children().get(0);
    assertTrue(PredicateForms.isColumnPredicate(property, comparison));
    assertFalse(
        PredicateForms.isColumnPredicate(property, CastExpressions.castLeftOperand(comparison)));
  }

  private static Filter filter(LogicalOperator operator) {
    if (operator instanceof Filter filter) {
      return filter;
    }
    for (LogicalOperator child : operator.children()) {
      Filter found = filter(child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }
}
