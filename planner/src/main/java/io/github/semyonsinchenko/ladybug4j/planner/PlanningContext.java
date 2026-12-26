package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.ArrayList;
import java.util.List;

/**
 * The join-order enumeration state of the query graph being planned, after native {@code
 * JoinOrderEnumeratorContext}: the plans recorded for its subgraphs. {@link Planner} replaces it
 * with a fresh context to plan a query-graph collection in a new context and restores it
 * afterwards, so nested planning never adds or removes plans of the enclosing context.
 */
final class PlanningContext {

  /** One plan recorded for one subgraph of the current query graph. */
  record SubgraphPlan(SubqueryGraph subgraph, LogicalOperator plan) {}

  private final List<SubgraphPlan> subgraphPlans = new ArrayList<>();

  /** Native {@code JoinOrderEnumeratorContext::init}: starts planning one query graph. */
  void init() {
    subgraphPlans.clear();
  }

  void addSubgraphPlan(SubqueryGraph subgraph, LogicalOperator plan) {
    subgraphPlans.add(new SubgraphPlan(subgraph, plan));
  }

  /** The recorded plans in recording order. */
  List<SubgraphPlan> subgraphPlans() {
    return List.copyOf(subgraphPlans);
  }
}
