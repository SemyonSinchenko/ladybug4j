package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.ArrayList;
import java.util.List;

/**
 * Ladybug4j step 0 (design D3, D4): native chooses join order inside its statistics-aware planner;
 * the Ladybug4j planner is statistics-free, so the optimizer re-plans. Each query graph is
 * enumerated with cost-aware retention under the native cost model, the cheapest complete plan wins
 * with ties kept in enumeration order, and the statement is assembled through the public planner
 * assembly. Without usable statistics the planner's reference join order stays. A graph that binds
 * no table keeps its empty result, as native {@code appendEmptyResult} does.
 */
final class JoinOrderStep implements OptimizerPass {

  @Override
  public String nativeName() {
    return "JoinOrder";
  }

  @Override
  public boolean isNative() {
    return false;
  }

  @Override
  public Status status() {
    return Status.IMPLEMENTED;
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    if (context.planningEstimator().isEmpty()) {
      context.reason(context.statisticsState() + ": reference join order kept");
      return root;
    }
    CardinalityEstimator estimator = context.planningEstimator().get();
    NativeCostModel model = new NativeCostModel(estimator);
    List<LogicalOperator> reference = Planner.referenceGraphPlans(context.statement());
    List<EnumeratedPlans> enumerated =
        JoinOrderEnumerator.enumerate(context.statement(), new CostBasedRetention(model), model);
    List<LogicalOperator> chosen = new ArrayList<>();
    for (int graph = 0; graph < reference.size(); graph++) {
      if (reference.get(graph) instanceof EmptyResult) {
        context.reason("graph " + graph + " binds no table: empty result kept");
        chosen.add(reference.get(graph));
        continue;
      }
      EnumeratedPlans plans = enumerated.get(graph);
      int best = 0;
      long bestCost = model.cost(plans.plans().getFirst());
      for (int i = 1; i < plans.plans().size(); i++) {
        long cost = model.cost(plans.plans().get(i));
        if (cost < bestCost) {
          best = i;
          bestCost = cost;
        }
      }
      LogicalOperator plan = plans.plans().get(best);
      context.reason(
          "graph "
              + graph
              + ": plan "
              + (best + 1)
              + " of "
              + plans.plans().size()
              + ", cost "
              + bestCost
              + ", "
              + new LogicalPlan(plan, context.statement().statementResult()).encodeJoin());
      if (plans.truncated()) {
        context.reason(
            "graph " + graph + ": enumeration truncated per level " + plans.truncatedPerLevel());
      }
      chosen.add(plan);
    }
    LogicalPlan assembled = Planner.assemble(context.statement(), chosen);
    return assembled.root().equals(root) ? root : assembled.root();
  }
}
