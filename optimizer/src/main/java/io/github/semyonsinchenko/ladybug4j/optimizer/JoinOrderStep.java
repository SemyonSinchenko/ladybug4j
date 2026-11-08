package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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
    List<LogicalOperator> chosen = new ArrayList<>();
    if (context.statement() instanceof BoundRegularQuery query
        && query.singleQueries().size() == 1) {
      // Part by part: a later part's correlated nodes are estimated with their domains capped by
      // the plan of the parts before it, as native planRegularMatch rectifies them.
      for (int part = 0; part < Planner.partCount(context.statement()); part++) {
        if (part > 0) {
          rectifyCarried(context, estimator, chosen, part);
        }
        choose(
            context,
            model,
            reference,
            JoinOrderEnumerator.enumeratePart(
                context.statement(), part, new CostBasedRetention(model), model),
            chosen);
      }
    } else {
      choose(
          context,
          model,
          reference,
          JoinOrderEnumerator.enumerate(context.statement(), new CostBasedRetention(model), model),
          chosen);
    }
    LogicalPlan assembled = Planner.assemble(context.statement(), chosen);
    return assembled.root().equals(root) ? root : assembled.root();
  }

  /**
   * Native {@code rectifyCardinality} for the correlated nodes of part {@code part}: each carried
   * node of its query graphs gets a domain of at most the cardinality of the plan before it.
   */
  private static void rectifyCarried(
      PassContext context, CardinalityEstimator estimator, List<LogicalOperator> chosen, int part) {
    Set<String> correlated = Planner.correlatedNodeIds(context.statement(), part);
    if (correlated.isEmpty()) {
      return;
    }
    long outer = estimator.cardinality(Planner.planPrefix(context.statement(), chosen, part));
    for (String nodeId : correlated) {
      estimator.rectifyDomain(nodeId, outer);
    }
    context.reason("part " + part + ": correlated node domains capped at " + outer);
  }

  /** Appends the cheapest enumerated plan of each graph, numbering graphs after {@code chosen}. */
  private static void choose(
      PassContext context,
      NativeCostModel model,
      List<LogicalOperator> reference,
      List<EnumeratedPlans> enumerated,
      List<LogicalOperator> chosen) {
    for (EnumeratedPlans plans : enumerated) {
      int graph = chosen.size();
      if (reference.get(graph) instanceof EmptyResult) {
        context.reason("graph " + graph + " binds no table: empty result kept");
        chosen.add(reference.get(graph));
        continue;
      }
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
  }
}
