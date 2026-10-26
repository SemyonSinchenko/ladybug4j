package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.count;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class GroupDependencyAnalyzerTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final NodeExpression c = node("_4_c", "c", 2);

  /** Group 0 holds a (flat), group 1 holds b (unflat), group 2 holds c (unflat). */
  private Schema threeGroups() {
    SchemaBuilder builder = new SchemaBuilder();
    for (NodeExpression node : List.of(a, b, c)) {
      int pos = builder.createGroup();
      builder.insertToGroupAndScope(node.internalId(), pos);
      builder.insertToGroupAndScope(prop(node, "name"), pos);
    }
    builder.flattenGroup(0);
    return builder.build();
  }

  @Test
  void dependenciesFollowPropertiesFunctionsAndAggregates() {
    Schema schema = threeGroups();
    assertEquals(Set.of(1), GroupDependencyAnalyzer.dependentGroups(schema, prop(b, "name")));
    var equals = comparison(ExpressionType.EQUALS, prop(c, "name"), prop(a, "name"));
    assertEquals(Set.of(0, 2), GroupDependencyAnalyzer.dependentGroups(schema, equals));
    assertEquals(
        Set.of(1), GroupDependencyAnalyzer.dependentGroups(schema, count(b.internalId(), true)));
    assertEquals(Set.of(), GroupDependencyAnalyzer.dependentGroups(schema, int64("_9_1", 1)));
  }

  @Test
  void nodePatternDependsOnItsPropertiesAndInternalId() {
    assertEquals(Set.of(2), GroupDependencyAnalyzer.dependentGroups(threeGroups(), c));
  }

  @Test
  void outOfScopePropertyHasNoDependency() {
    assertEquals(Set.of(), GroupDependencyAnalyzer.dependentGroups(threeGroups(), prop(a, "ID")));
  }

  @Test
  void flattenAllButOneKeepsTheLowestUnflatGroup() {
    Schema schema = threeGroups();
    TreeSet<Integer> all = new TreeSet<>(Set.of(0, 1, 2));
    assertEquals(Set.of(2), GroupDependencyAnalyzer.flattenAllButOne(schema, all));
    assertEquals(1, GroupDependencyAnalyzer.keptUnflat(schema, all));
    assertEquals(Set.of(1, 2), GroupDependencyAnalyzer.flattenAll(schema, all));
    assertEquals(
        Set.of(), GroupDependencyAnalyzer.flattenAllButOne(schema, new TreeSet<>(Set.of(0))));
    assertEquals(-1, GroupDependencyAnalyzer.keptUnflat(schema, new TreeSet<>(Set.of(0))));
  }

  @Test
  void leadingGroupPrefersTheUnflatGroup() {
    Schema schema = threeGroups();
    assertEquals(1, GroupDependencyAnalyzer.leadingGroup(schema, new TreeSet<>(Set.of(0, 1))));
    assertEquals(0, GroupDependencyAnalyzer.leadingGroup(schema, new TreeSet<>(Set.of(0))));
    assertThrows(
        PlannerInvariantException.class,
        () -> GroupDependencyAnalyzer.requireAtMostOneUnflat(schema, new TreeSet<>(Set.of(1, 2))));
  }

  @Test
  void schemaLooksUpGroupsThroughScopeOnly() {
    SchemaBuilder builder = new SchemaBuilder(threeGroups());
    builder.clearScope();
    builder.insertToScope(prop(b, "name"), 1);
    Schema narrowed = builder.build();
    assertEquals(3, narrowed.groups().size());
    assertEquals(1, narrowed.groupPos(prop(b, "name")));
    assertEquals(-1, narrowed.groupPos(a.internalId()));
    assertEquals(Set.of(1), narrowed.groupsInScope());
  }
}
