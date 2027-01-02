package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.SubgraphPlanRetention.Candidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Native {@code SubgraphPlans::addPlan} with a table-driven cost model. */
class CostBasedRetentionTest {

  private final NodeExpression a = node("_0_a", "a", 0);

  /** Costs by plan identity; records every call. */
  private static final class TableCostModel implements PlanCostModel {
    final Map<LogicalOperator, Long> costs = new IdentityHashMap<>();
    final List<LogicalOperator> calls = new ArrayList<>();

    @Override
    public long cost(LogicalOperator plan) {
      calls.add(plan);
      return costs.get(plan);
    }
  }

  /** A distinct plan per {@code i}: a scan of {@code a} under its own filter. */
  private LogicalOperator plan(int i) {
    ScanNodeTable scan = new ScanNodeTable(a, List.of(0L), List.of(prop(a, "ID")), List.of());
    return new Filter(comparison(ExpressionType.EQUALS, prop(a, "ID"), int64("_9_" + i, i)), scan);
  }

  private static Candidate candidate(LogicalOperator plan, long key) {
    return new Candidate(plan, plan.hashCode(), key);
  }

  @Test
  void strictlyCheaperReplacesAndTiesKeepTheIncumbent() {
    TableCostModel model = new TableCostModel();
    CostBasedRetention retention = new CostBasedRetention(model);
    RetainedPlans retained = new RetainedPlans();
    LogicalOperator first = plan(1);
    LogicalOperator tie = plan(2);
    LogicalOperator cheaper = plan(3);
    model.costs.put(first, 10L);
    model.costs.put(tie, 10L);
    model.costs.put(cheaper, 9L);
    assertTrue(retention.offer(retained, candidate(first, 0b1)));
    assertTrue(retention.offer(retained, candidate(tie, 0b1)));
    assertSame(first, retained.plans().getFirst(), "a tie keeps the first offered plan");
    assertTrue(retention.offer(retained, candidate(cheaper, 0b1)));
    assertEquals(List.of(cheaper), retained.plans());
    assertEquals(9, retained.cost(0));
    assertEquals(List.of(first, tie, cheaper), model.calls, "one model call per candidate");
  }

  @Test
  void aTieOrderKeepsTheSamePlanWhateverTheOfferOrder() {
    LogicalOperator first = plan(1);
    LogicalOperator second = plan(2);
    LogicalOperator dearer = plan(0);
    // Orders by the filter's literal: plan(1) before plan(2).
    Comparator<LogicalOperator> byLiteral = Comparator.comparing(LogicalOperator::toString);
    for (List<LogicalOperator> offers :
        List.of(List.of(first, second, dearer), List.of(dearer, second, first))) {
      TableCostModel model = new TableCostModel();
      model.costs.put(first, 10L);
      model.costs.put(second, 10L);
      model.costs.put(dearer, 11L);
      CostBasedRetention retention = new CostBasedRetention(model, byLiteral);
      RetainedPlans retained = new RetainedPlans();
      for (LogicalOperator offer : offers) {
        assertTrue(retention.offer(retained, candidate(offer, 0b1)));
      }
      assertEquals(List.of(first), retained.plans(), offers.toString());
      assertEquals(10, retained.cost(0));
      assertSame(byLiteral, retention.tieOrder().orElseThrow());
    }
    assertTrue(new CostBasedRetention(new TableCostModel()).tieOrder().isEmpty());
  }

  @Test
  void keyCapRejectsNewKeysButNotACheaperPlanForAKeptKey() {
    TableCostModel model = new TableCostModel();
    CostBasedRetention retention = new CostBasedRetention(model);
    RetainedPlans retained = new RetainedPlans();
    for (int key = 0; key <= CanonicalRetention.MAX_NUM_PLANS; key++) {
      LogicalOperator plan = plan(key);
      model.costs.put(plan, 5L);
      assertTrue(retention.offer(retained, candidate(plan, key)));
    }
    assertEquals(17, retained.size());
    LogicalOperator newKey = plan(100);
    model.costs.put(newKey, 1L);
    assertFalse(retention.offer(retained, candidate(newKey, 100)), "a new key is truncation");
    LogicalOperator cheaperKnownKey = plan(101);
    model.costs.put(cheaperKnownKey, 1L);
    // Native rejects this offer too once more than 16 plans are kept.
    assertTrue(retention.offer(retained, candidate(cheaperKnownKey, 0)));
    assertEquals(17, retained.size());
    assertSame(cheaperKnownKey, retained.plans().get(retained.indexOfKey(0)));
    assertEquals(1, retained.cost(retained.indexOfKey(0)));
    LogicalOperator dearerKnownKey = plan(102);
    model.costs.put(dearerKnownKey, 9L);
    assertTrue(
        retention.offer(retained, candidate(dearerKnownKey, 1)), "a kept key is no truncation");
    assertEquals(17, retained.size());
    assertEquals(20, model.calls.size());
  }
}
