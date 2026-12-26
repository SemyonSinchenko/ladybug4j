package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Optimizer "Timestamp zone-map hints" over the benchmark catalog: a timestamp property compared
 * with a folded timestamp constant is hinted on its extension or scan, and the filter still applies
 * it; a {@code DATE} property compared with a {@code TIMESTAMP} constant is cast to {@code
 * TIMESTAMP} and gets no hint.
 */
class TimestampHintsTest {

  private static LogicalPlan optimize(String query) {
    BoundStatement statement = PlannerFixtures.bind(query);
    return Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT).plan();
  }

  private static <T extends LogicalOperator> List<T> all(LogicalOperator root, Class<T> type) {
    List<T> out = new ArrayList<>();
    collect(root, type, out);
    return out;
  }

  private static <T extends LogicalOperator> void collect(
      LogicalOperator operator, Class<T> type, List<T> out) {
    if (type.isInstance(operator)) {
      out.add(type.cast(operator));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, type, out);
    }
  }

  private static void assertStillFiltered(LogicalPlan plan, PushedPredicate hint) {
    assertTrue(
        all(plan.root(), Filter.class).stream()
            .anyMatch(filter -> filter.predicate().equals(hint.conjunct())),
        "the filter still applies " + hint.conjunct().render() + "\n" + plan.explain());
  }

  /** Scenario "Window on an extension", over {@code knows.creationDate}. */
  @Test
  void aTimestampWindowOnAnExtensionCarriesBothPushedPredicates() {
    LogicalPlan plan =
        optimize(
            "MATCH (a:Person)-[k:knows]->(b:Person) WHERE k.creationDate >="
                + " timestamp('2024-06-01 00:00:00') AND k.creationDate <"
                + " timestamp('2024-06-02 00:00:00') RETURN count(*)");
    List<PushedPredicate> hints = new ArrayList<>();
    for (Extend extend : all(plan.root(), Extend.class)) {
      hints.addAll(extend.pushedPredicates());
    }
    assertEquals(2, hints.size(), plan.explain());
    List<Long> constants = new ArrayList<>();
    for (PushedPredicate hint : hints) {
      assertEquals("k.creationDate", hint.property().render());
      LiteralExpression constant =
          (LiteralExpression)
              (hint.conjunct().children().get(0) instanceof LiteralExpression literal
                  ? literal
                  : hint.conjunct().children().get(1));
      BoundValue.TimestampValue value = (BoundValue.TimestampValue) constant.value();
      assertEquals(LogicalTypeId.TIMESTAMP, value.type());
      constants.add(value.value());
      assertStillFiltered(plan, hint);
    }
    constants.sort(null);
    assertEquals(List.of(1717200000000000L, 1717286400000000L), constants);
  }

  /** A timestamp node property compared with a folded constant is hinted on its scan. */
  @Test
  void aTimestampNodePropertyComparisonIsHintedOnItsScan() {
    LogicalPlan plan =
        optimize(
            "MATCH (p:Person) WHERE p.creationDate < timestamp('2010-01-01') RETURN"
                + " p.firstName");
    List<PushedPredicate> hints = new ArrayList<>();
    for (ScanNodeTable scan : all(plan.root(), ScanNodeTable.class)) {
      hints.addAll(scan.pushedPredicates());
    }
    assertEquals(1, hints.size(), plan.explain());
    assertEquals("p.creationDate", hints.getFirst().property().render());
    assertStillFiltered(plan, hints.getFirst());
  }

  /** Scenario "Cast property side": {@code p.birthday} is a DATE cast to TIMESTAMP. */
  @Test
  void aDatePropertyComparedWithATimestampConstantGetsNoHint() {
    LogicalPlan plan =
        optimize(
            "MATCH (p:Person) WHERE p.birthday >= timestamp('1990-01-01 12:00:00') RETURN"
                + " p.firstName");
    for (ScanNodeTable scan : all(plan.root(), ScanNodeTable.class)) {
      assertEquals(List.of(), scan.pushedPredicates(), plan.explain());
    }
    List<Filter> filters = all(plan.root(), Filter.class);
    assertEquals(1, filters.size(), plan.explain());
    assertTrue(
        filters.getFirst().predicate().render().contains("CAST(p.birthday, TIMESTAMP)"),
        filters.getFirst().predicate().render());
  }
}
