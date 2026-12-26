package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Logical-query requirement "Whole-value property collection": a node whose value is used is never
 * trivial. A catalog node always declares a primary key, so the value collects a non-ID property
 * and is non-trivial through it too; only a collected-property map without non-ID properties shows
 * that the value alone keeps the node non-trivial.
 */
class TrivialNodesTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);

  @Test
  void aNodeWithOnlyItsInternalIdIsTrivialUnlessItsValueIsUsed() {
    Map<String, List<PropertyExpression>> idsOnly =
        Map.of(a.uniqueName(), List.of(a.internalId()), b.uniqueName(), List.of(b.internalId()));
    assertEquals(0b11, PlanBuilder.trivialNodes(List.of(a, b), idsOnly, Set.of(), Set.of()));
    assertEquals(
        0b01, PlanBuilder.trivialNodes(List.of(a, b), idsOnly, Set.of(b.uniqueName()), Set.of()));
    assertEquals(
        0b10, PlanBuilder.trivialNodes(List.of(a, b), Map.of(), Set.of(a.uniqueName()), Set.of()));
    assertEquals(
        0b00,
        PlanBuilder.trivialNodes(
            List.of(a, b), Map.of(), Set.of(a.uniqueName(), b.uniqueName()), Set.of()));
  }

  @Test
  void aCollectedNonIdPropertyKeepsTheNodeNonTrivialWithoutAValue() {
    Map<String, List<PropertyExpression>> properties =
        Map.of(a.uniqueName(), List.of(a.internalId(), prop(a, "name")));
    assertEquals(0b10, PlanBuilder.trivialNodes(List.of(a, b), properties, Set.of(), Set.of()));
  }

  @Test
  void aCorrelatedIdOnlyNodeIsTrivialEvenWithPropertiesOrAValue() {
    Map<String, List<PropertyExpression>> properties =
        Map.of(a.uniqueName(), List.of(a.internalId(), prop(a, "name")));
    assertEquals(
        0b11,
        PlanBuilder.trivialNodes(
            List.of(a, b), properties, Set.of(a.uniqueName()), Set.of(a.uniqueName())));
  }
}
