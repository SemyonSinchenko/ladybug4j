package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The planning inputs of one statement that do not depend on a join order, computed once: the
 * supported (rewritten) query and, per single query, its collected properties, value nodes, and
 * match-clause plannings. Every planner and join-order entry point taking a {@code BoundStatement}
 * recomputes them; callers that plan the same statement several times (the join-order step clause
 * by clause, the optimizer's checkpoints) pass one of these instead.
 *
 * <p>Lifetime: confined to one planning or optimization on one thread ({@code WORKER_LOCAL}); it is
 * never cached beyond it.
 */
public final class StatementPlanning {

  private final BoundStatement statement;
  private final BoundRegularQuery query;
  private final List<SingleInputs> singles;

  private static final class SingleInputs {
    Map<String, List<PropertyExpression>> properties;
    Set<String> valueNodes;
    List<Planner.MatchPlanning> plannings;
  }

  private StatementPlanning(BoundStatement statement, BoundRegularQuery query) {
    this.statement = statement;
    this.query = query;
    this.singles = new ArrayList<>(query.singleQueries().size());
    for (int i = 0; i < query.singleQueries().size(); i++) {
      singles.add(new SingleInputs());
    }
  }

  /**
   * The planning inputs of {@code statement}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for an
   *     unsupported statement shape
   */
  public static StatementPlanning of(BoundStatement statement) {
    return new StatementPlanning(statement, Planner.supportedQuery(statement));
  }

  public BoundStatement statement() {
    return statement;
  }

  /** The supported query: the statement after the planner's query rewrites. */
  BoundRegularQuery query() {
    return query;
  }

  NormalizedSingleQuery first() {
    return query.singleQueries().getFirst();
  }

  Map<String, List<PropertyExpression>> properties(NormalizedSingleQuery single) {
    SingleInputs inputs = inputs(single);
    if (inputs == null) {
      return PropertyCollector.collect(single);
    }
    if (inputs.properties == null) {
      inputs.properties = PropertyCollector.collect(single);
    }
    return inputs.properties;
  }

  Set<String> valueNodes(NormalizedSingleQuery single) {
    SingleInputs inputs = inputs(single);
    if (inputs == null) {
      return PropertyCollector.valueNodes(single);
    }
    if (inputs.valueNodes == null) {
      inputs.valueNodes = PropertyCollector.valueNodes(single);
    }
    return inputs.valueNodes;
  }

  /**
   * The match-clause plannings of {@code single}; see {@link
   * Planner#matchPlannings(NormalizedSingleQuery)}.
   */
  List<Planner.MatchPlanning> plannings(NormalizedSingleQuery single) {
    SingleInputs inputs = inputs(single);
    if (inputs == null) {
      return Planner.matchPlannings(single);
    }
    if (inputs.plannings == null) {
      inputs.plannings = Planner.matchPlannings(single);
    }
    return inputs.plannings;
  }

  /** The cached inputs of {@code single} when it is one of this query's single queries. */
  private SingleInputs inputs(NormalizedSingleQuery single) {
    List<NormalizedSingleQuery> all = query.singleQueries();
    for (int i = 0; i < all.size(); i++) {
      if (all.get(i) == single) {
        return singles.get(i);
      }
    }
    return null;
  }
}
