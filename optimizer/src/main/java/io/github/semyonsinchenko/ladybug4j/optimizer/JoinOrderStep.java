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
 *
 * <p>With the subplan trace on, the trace also lists every retained subplan of every enumerated
 * query graph with its planning cardinality and cost, for comparing join order with native's.
 */
final class JoinOrderStep implements OptimizerPass {

  private final boolean traceSubplans;

  JoinOrderStep() {
    this(false);
  }

  JoinOrderStep(boolean traceSubplans) {
    this.traceSubplans = traceSubplans;
  }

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
      // Clause by clause: a clause's correlated nodes are estimated with their domains capped by
      // the plan before it, as native planRegularMatch and planOptionalMatch rectify them.
      for (int clause = 0; clause < Planner.clauseCount(context.statement()); clause++) {
        if (clause > 0) {
          rectifyCorrelated(context, estimator, chosen, clause);
        }
        choose(
            context,
            model,
            reference,
            JoinOrderEnumerator.enumerateClause(
                context.statement(), clause, new CostBasedRetention(model), model),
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
   * Native {@code rectifyCardinality} for the correlated nodes of match clause {@code clause}: each
   * node of its query graphs that the plan before binds gets a domain of at most that plan's
   * cardinality, and a correlated optional leg's expressions scan is estimated at it.
   */
  private static void rectifyCorrelated(
      PassContext context,
      CardinalityEstimator estimator,
      List<LogicalOperator> chosen,
      int clause) {
    Set<String> correlated = Planner.correlatedClauseNodeIds(context.statement(), clause);
    List<String> scanned = Planner.correlatedClauseExpressions(context.statement(), clause);
    if (correlated.isEmpty() && scanned.isEmpty()) {
      return;
    }
    long outer = estimator.cardinality(Planner.clausePrefix(context.statement(), chosen, clause));
    for (String nodeId : correlated) {
      estimator.rectifyDomain(nodeId, outer);
    }
    for (String expression : scanned) {
      estimator.rectifyCorrelated(expression, outer);
    }
    context.reason("clause " + clause + ": correlated node domains capped at " + outer);
  }

  /** Appends the cheapest enumerated plan of each graph, numbering graphs after {@code chosen}. */
  private void choose(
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
      if (traceSubplans) {
        traceSubplans(context, model, graph, plans);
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

  private static void traceSubplans(
      PassContext context, NativeCostModel model, int graph, EnumeratedPlans plans) {
    for (EnumeratedPlans.RetainedSubgraph subgraph : plans.retained()) {
      for (LogicalOperator plan : subgraph.plans()) {
        context.reason(
            "graph "
                + graph
                + " subplan level "
                + subgraph.level()
                + " nodes "
                + subgraph.nodes()
                + " rels "
                + subgraph.rels()
                + ": cardinality "
                + model.cardinality(plan)
                + ", cost "
                + model.cost(plan)
                + ", "
                + new LogicalPlan(plan, context.statement().statementResult()).encodeJoin());
      }
    }
  }
}
