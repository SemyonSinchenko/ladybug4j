package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.planner.SubqueryGraph.QueryGraphContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.DirectCountCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.ExistenceCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The logical planner entry point: plans one bound read-only statement into its unoptimized,
 * native-shaped logical plan.
 *
 * <p>Planning is deterministic and statistics-free. It reads no storage, allocates no native
 * memory, and mutates nothing it was given; each call plans with its own planner state, so
 * concurrent calls share none. The join order is the reference rule of {@link QueryGraphPlanner};
 * the legal alternatives are enumerated separately by {@link JoinOrderEnumerator}, and choosing
 * among them by cost is optimizer scope.
 */
public final class Planner {

  /** Operator types the planner emits; every other type is an unsupported plan. */
  private static final Set<LogicalOperatorType> EMITTED =
      EnumSet.of(
          LogicalOperatorType.SCAN_NODE_TABLE,
          LogicalOperatorType.EXTEND,
          LogicalOperatorType.NODE_LABEL_FILTER,
          LogicalOperatorType.FLATTEN,
          LogicalOperatorType.FILTER,
          LogicalOperatorType.PROJECTION,
          LogicalOperatorType.AGGREGATE,
          LogicalOperatorType.DISTINCT,
          LogicalOperatorType.ORDER_BY,
          LogicalOperatorType.MULTIPLICITY_REDUCER,
          LogicalOperatorType.LIMIT,
          LogicalOperatorType.HASH_JOIN,
          LogicalOperatorType.INTERSECT,
          LogicalOperatorType.CROSS_PRODUCT,
          LogicalOperatorType.DUMMY_SCAN,
          LogicalOperatorType.EMPTY_RESULT,
          LogicalOperatorType.RECURSIVE_EXTEND,
          LogicalOperatorType.PATH_PROPERTY_PROBE,
          LogicalOperatorType.ACCUMULATE,
          LogicalOperatorType.EXPRESSIONS_SCAN,
          LogicalOperatorType.UNWIND,
          LogicalOperatorType.UNION_ALL,
          LogicalOperatorType.TABLE_FUNCTION_CALL);

  /** The chosen plan of every query graph, consumed in planning order. */
  private final List<LogicalOperator> graphPlans;

  private int nextGraphPlan;
  private Map<String, List<PropertyExpression>> properties = Map.of();
  private Set<String> valueNodes = Set.of();

  /** Planning inputs given up front for a prefix plan, or {@code null} to compute them. */
  private final List<MatchPlanning> precomputed;

  /** The statement's shared planning inputs, or {@code null} to compute them per single query. */
  private final StatementPlanning shared;

  /** The planning inputs of the current single query's match clauses, in planning order. */
  private List<MatchPlanning> plannings = List.of();

  private int nextClause;

  private PlanningContext context = new PlanningContext();

  /** A planner that consumes {@code graphPlans}, one per query graph, in planning order. */
  Planner(List<LogicalOperator> graphPlans) {
    this(graphPlans, null, null);
  }

  /** A planner over the shared planning inputs of the statement it plans. */
  Planner(List<LogicalOperator> graphPlans, StatementPlanning shared) {
    this(graphPlans, null, shared);
  }

  /** A planner over precomputed {@code plannings} of the clauses it plans, for prefix plans. */
  private Planner(
      List<LogicalOperator> graphPlans, List<MatchPlanning> plannings, StatementPlanning shared) {
    this.graphPlans = List.copyOf(graphPlans);
    this.precomputed = plannings == null ? null : List.copyOf(plannings);
    this.shared = shared;
  }

  /**
   * Plans {@code statement}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for a
   *     construct listed by {@link UnsupportedPlans}; no plan is returned
   */
  public static LogicalPlan plan(BoundStatement statement) {
    StatementPlanning planning = StatementPlanning.of(statement);
    return assemble(planning, referenceGraphPlans(planning));
  }

  /**
   * The statistics-free reference plan of each query graph of {@code statement}, in planning order:
   * single queries, then their parts, reading clauses, and query graphs. This is the input {@link
   * #plan} passes to {@link #assemble}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for an
   *     unsupported statement shape
   */
  public static List<LogicalOperator> referenceGraphPlans(BoundStatement statement) {
    return referenceGraphPlans(StatementPlanning.of(statement));
  }

  /** {@link #referenceGraphPlans(BoundStatement)} over shared planning inputs. */
  public static List<LogicalOperator> referenceGraphPlans(StatementPlanning planning) {
    List<LogicalOperator> graphPlans = new ArrayList<>();
    for (NormalizedSingleQuery single : planning.query().singleQueries()) {
      Map<String, List<PropertyExpression>> properties = planning.properties(single);
      Set<String> valueNodes = planning.valueNodes(single);
      for (MatchPlanning match : planning.plannings(single)) {
        for (PlanBuilder builder : graphBuilders(match, properties, valueNodes)) {
          graphPlans.add(QueryGraphPlanner.plan(builder));
        }
      }
    }
    return List.copyOf(graphPlans);
  }

  /**
   * Completes {@code statement} from one chosen plan per query graph, in the order of {@link
   * #referenceGraphPlans}, following native {@code planRegularQuery}: every single query plans its
   * parts in order on top of the previous part's plan. Each graph plan is validated against the
   * conjuncts native assigns to its graph, and the result at {@link
   * PlanValidator.Checkpoint#PLANNER_OUTPUT}.
   *
   * @throws PlannerInvariantException for a wrong number of graph plans, or a graph plan that does
   *     not cover its graph or applies other conjuncts
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for an
   *     unsupported statement shape, including a {@code UNION} of several single queries, which is
   *     rejected after every single query has planned
   */
  public static LogicalPlan assemble(BoundStatement statement, List<LogicalOperator> graphPlans) {
    return assemble(StatementPlanning.of(statement), graphPlans);
  }

  /** {@link #assemble(BoundStatement, List)} over shared planning inputs. */
  public static LogicalPlan assemble(StatementPlanning planning, List<LogicalOperator> graphPlans) {
    BoundRegularQuery query = planning.query();
    int expected = 0;
    for (NormalizedSingleQuery single : query.singleQueries()) {
      Map<String, List<PropertyExpression>> properties = planning.properties(single);
      Set<String> valueNodes = planning.valueNodes(single);
      for (MatchPlanning match : planning.plannings(single)) {
        expected += graphBuilders(match, properties, valueNodes).size();
      }
    }
    if (graphPlans.size() != expected) {
      throw new PlannerInvariantException(
          "expected " + expected + " query-graph plans, got " + graphPlans.size());
    }
    return new Planner(graphPlans, planning).planRegularQuery(query, planning);
  }

  /**
   * A group-by property of an aggregating projection that the query reads nowhere else: not in a
   * predicate, another expression, another part, or a whole node value. {@code node} is the match
   * node it belongs to and {@code body} the aggregating projection.
   */
  public record AggregateOnlyKey(
      NodeExpression node, PropertyExpression property, BoundProjectionBody body) {}

  /**
   * The {@link AggregateOnlyKey}s of {@code statement}, in part and key order; empty for a union.
   * Planning the query graphs without these properties and joining them in above the graph plans
   * changes no row.
   */
  public static List<AggregateOnlyKey> aggregateOnlyKeys(BoundStatement statement) {
    BoundRegularQuery query = supportedQuery(statement);
    if (query.singleQueries().size() != 1) {
      return List.of();
    }
    NormalizedSingleQuery single = query.singleQueries().getFirst();
    Set<String> valueNodes = PropertyCollector.valueNodes(single);
    List<AggregateOnlyKey> result = new ArrayList<>();
    for (int part = 0; part < single.queryParts().size(); part++) {
      BoundProjectionBody body = single.queryParts().get(part).projectionBody();
      if (!body.hasAggregates()) {
        continue;
      }
      Set<String> keys = new HashSet<>();
      for (BoundExpression key : body.groupByExpressions()) {
        if (key instanceof PropertyExpression property && !property.isInternalId()) {
          keys.add(property.uniqueName());
        }
      }
      if (keys.isEmpty()) {
        continue;
      }
      Map<String, List<PropertyExpression>> elsewhere =
          PropertyCollector.collectOutsideKeys(single, part, keys);
      Set<String> added = new HashSet<>();
      for (BoundExpression key : body.groupByExpressions()) {
        if (!(key instanceof PropertyExpression property)
            || !keys.contains(property.uniqueName())
            || !added.add(property.uniqueName())
            || valueNodes.contains(property.variableUniqueName())
            || readsProperty(elsewhere, property)) {
          continue;
        }
        NodeExpression node = matchNode(single, part, property.variableUniqueName());
        if (node != null) {
          result.add(new AggregateOnlyKey(node, property, body));
        }
      }
    }
    return List.copyOf(result);
  }

  private static boolean readsProperty(
      Map<String, List<PropertyExpression>> properties, PropertyExpression property) {
    for (PropertyExpression read :
        properties.getOrDefault(property.variableUniqueName(), List.of())) {
      if (read.uniqueName().equals(property.uniqueName())) {
        return true;
      }
    }
    return false;
  }

  /**
   * The node named {@code uniqueName} of a match clause of parts up to {@code lastPart}, or null.
   */
  private static NodeExpression matchNode(
      NormalizedSingleQuery single, int lastPart, String uniqueName) {
    for (int part = 0; part <= lastPart; part++) {
      for (BoundReadingClause reading : single.queryParts().get(part).readingClauses()) {
        if (!(reading instanceof BoundMatchClause match)) {
          continue;
        }
        for (QueryGraph graph : match.collection().graphs()) {
          for (NodeExpression node : graph.nodes()) {
            if (node.uniqueName().equals(uniqueName)) {
              return node;
            }
          }
        }
      }
    }
    return null;
  }

  /** The regular query of {@code statement}. */
  static BoundRegularQuery supportedQuery(BoundStatement statement) {
    return switch (statement) {
      case BoundRegularQuery regular ->
          UnreadCarriedProperties.apply(
              CollectedNodeNarrowing.apply(
                  TimeRespectingRewrite.apply(
                      PassThroughFilterRewrite.apply(UnreadPathRewrite.apply(regular)))));
    };
  }

  /**
   * The internal-ID unique names the plan before part {@code partIndex} of the first single query
   * of {@code statement} projects; see {@link #carriedIds(NormalizedSingleQuery, int)}.
   */
  public static Set<String> carriedIds(BoundStatement statement, int partIndex) {
    return carriedIds(supportedQuery(statement).singleQueries().getFirst(), partIndex);
  }

  /**
   * The internal-ID unique names of the correlated nodes of part {@code partIndex} of the first
   * single query of {@code statement}: nodes of its query graphs whose internal ID the plan before
   * the part projects (native {@code QueryGraphPlanningInfo::corrExprs}).
   */
  public static Set<String> correlatedNodeIds(BoundStatement statement, int partIndex) {
    NormalizedSingleQuery single = supportedQuery(statement).singleQueries().getFirst();
    Set<String> result = new LinkedHashSet<>();
    for (MatchPlanning match : matchPlannings(single)) {
      if (match.partIndex() != partIndex) {
        continue;
      }
      for (QueryGraph graph : match.clause().collection().graphs()) {
        for (NodeExpression node : graph.nodes()) {
          if (match.carried().contains(node.internalId().uniqueName())) {
            result.add(node.internalId().uniqueName());
          }
        }
      }
    }
    return result;
  }

  /** The number of parts of the first single query of {@code statement}. */
  public static int partCount(BoundStatement statement) {
    return supportedQuery(statement).singleQueries().getFirst().queryParts().size();
  }

  /**
   * One match clause in planning order with its part, the internal IDs the plan before the clause
   * binds, for an {@code OPTIONAL MATCH} its analysed leg ({@code null} otherwise), and for a plain
   * {@code MATCH} after other clauses the conjuncts native {@code planRegularMatch} pulls up above
   * the join with the plan before (empty otherwise).
   */
  record MatchPlanning(
      BoundMatchClause clause,
      int partIndex,
      Set<String> carried,
      OptionalLegs.OptionalLeg leg,
      List<BoundExpression> pulledUp,
      List<KeySeed> seeds,
      SeededChains.Chain chain) {
    MatchPlanning {
      pulledUp = List.copyOf(pulledUp);
      seeds = List.copyOf(seeds);
    }
  }

  /**
   * A node of a plain {@code MATCH} bound before the clause's join by a primary-key lookup of its
   * conjunct {@code n.pk = key}, whose {@code key} the plan before the clause evaluates and depends
   * on. The conjunct is consumed by the lookup.
   */
  record KeySeed(
      NodeExpression node, long tableId, BoundExpression key, BoundExpression conjunct) {}

  /**
   * The match clauses of every part of {@code single} with their planning inputs. A clause's inputs
   * depend on the scope of the plan before it, which is the same for every join order, so each is
   * computed over the reference plans of the clauses before it.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for an
   *     optional leg native plans as a primary-key lookup
   */
  static List<MatchPlanning> matchPlannings(NormalizedSingleQuery single) {
    Map<String, List<PropertyExpression>> collected = PropertyCollector.collect(single);
    Set<String> values = PropertyCollector.valueNodes(single);
    List<MatchPlanning> result = new ArrayList<>();
    List<LogicalOperator> referencePlans = new ArrayList<>();
    for (int i = 0; i < single.queryParts().size(); i++) {
      for (BoundReadingClause reading : single.queryParts().get(i).readingClauses()) {
        switch (reading) {
          case BoundMatchClause match -> {
            // The first match clause has a prefix too when an UNWIND or an earlier part precedes
            // it: a conjunct reading their variables is pulled up above the join.
            LogicalOperator prefix =
                new Planner(referencePlans, result, null).planClausePrefix(single, result.size());
            Set<String> carried = prefix == null ? Set.of() : internalIdsInScope(prefix.schema());
            OptionalLegs.OptionalLeg leg =
                match.matchClauseType() == MatchClauseType.OPTIONAL_MATCH
                    ? OptionalLegs.analyze(match, prefix == null ? null : prefix.schema())
                    : null;
            if (leg != null && leg.strategy() == OptionalLegs.Strategy.PRIMARY_KEY_LOOKUP) {
              throw UnsupportedPlans.reject("optional match primary-key lookup");
            }
            List<BoundExpression> pulledUp =
                prefix == null || leg != null
                    ? List.of()
                    : pulledUpConjuncts(match, prefix.schema());
            SeededChains.Chain chain =
                prefix == null || leg != null
                    ? null
                    : SeededChains.analyze(match, conjuncts(match), prefix.schema(), collected);
            List<KeySeed> seeds =
                prefix == null || leg != null || chain != null
                    ? List.of()
                    : singleNodeSeeds(match, keySeeds(match, prefix.schema(), collected));
            if (!seeds.isEmpty()) {
              Set<String> withSeeds = new HashSet<>(carried);
              List<BoundExpression> remaining = new ArrayList<>(pulledUp);
              for (KeySeed seed : seeds) {
                withSeeds.add(seed.node().internalId().uniqueName());
                remaining.remove(seed.conjunct());
              }
              carried = withSeeds;
              pulledUp = remaining;
            }
            MatchPlanning planning =
                new MatchPlanning(match, i, carried, leg, pulledUp, seeds, chain);
            result.add(planning);
            for (PlanBuilder builder : graphBuilders(planning, collected, values)) {
              referencePlans.add(QueryGraphPlanner.plan(builder));
            }
          }
          case BoundUnwindClause _, BoundCallClause _ -> {}
        }
      }
    }
    return List.copyOf(result);
  }

  private static Set<String> internalIdsInScope(Schema schema) {
    Set<String> result = new HashSet<>();
    for (BoundExpression expression : schema.expressionsInScope()) {
      if (expression.type().id() == LogicalTypeId.INTERNAL_ID) {
        result.add(expression.uniqueName());
      }
    }
    return result;
  }

  /**
   * The plan of {@code single} before its match clause number {@code clauseIndex} (in planning
   * order), or {@code null} when that clause opens the query. Earlier parts are complete, with
   * their projection bodies.
   */
  LogicalOperator planClausePrefix(NormalizedSingleQuery single, int clauseIndex) {
    return planThroughClause(single, clauseIndex, false);
  }

  /**
   * The plan of {@code single} before match clause {@code clauseIndex}, or through it when {@code
   * including}.
   */
  private LogicalOperator planThroughClause(
      NormalizedSingleQuery single, int clauseIndex, boolean including) {
    beginSingleQuery(single);
    LogicalOperator plan = null;
    for (NormalizedQueryPart part : single.queryParts()) {
      for (BoundReadingClause clause : part.readingClauses()) {
        // Only a match clause has a planning index; an unwind before it belongs to the prefix.
        boolean target = clause instanceof BoundMatchClause && nextClause == clauseIndex;
        if (target && !including) {
          return plan;
        }
        plan = planReadingClause(clause, plan);
        if (target) {
          return plan;
        }
      }
      plan = planProjectionBody(part.projectionBody(), plan);
      if (part.projectionBodyPredicate().isPresent()) {
        plan = PlanBuilder.filters(plan, List.of(part.projectionBodyPredicate().get()));
      }
    }
    throw new PlannerInvariantException("no match clause " + clauseIndex);
  }

  /** The number of match clauses of the first single query of {@code statement}. */
  public static int clauseCount(BoundStatement statement) {
    return clauseCount(StatementPlanning.of(statement));
  }

  /** {@link #clauseCount(BoundStatement)} over shared planning inputs. */
  public static int clauseCount(StatementPlanning planning) {
    return matchClauses(planning.first()).size();
  }

  /**
   * The plan of the first single query of {@code statement} before its match clause number {@code
   * clauseIndex}, from the chosen plans of the query graphs of the clauses before it, or {@code
   * null} when the clause opens the query. The join-order step estimates it to cap the correlated
   * nodes of that clause.
   */
  public static LogicalOperator clausePrefix(
      BoundStatement statement, List<LogicalOperator> graphPlans, int clauseIndex) {
    return clausePrefix(StatementPlanning.of(statement), graphPlans, clauseIndex);
  }

  /** {@link #clausePrefix(BoundStatement, List, int)} over shared planning inputs. */
  public static LogicalOperator clausePrefix(
      StatementPlanning planning, List<LogicalOperator> graphPlans, int clauseIndex) {
    return new Planner(graphPlans, planning).planClausePrefix(planning.first(), clauseIndex);
  }

  /**
   * The plan of the first single query of {@code planning} through its match clause number {@code
   * clauseIndex}, from the chosen plans of the query graphs of that clause and the clauses before
   * it: the clause's join with the plan before it, under the filters pulled up above that join. The
   * join-order step reads it to predict the SIP direction of that join.
   */
  public static LogicalOperator clausePlan(
      StatementPlanning planning, List<LogicalOperator> graphPlans, int clauseIndex) {
    return new Planner(graphPlans, planning).planThroughClause(planning.first(), clauseIndex, true);
  }

  /**
   * The unique names of the correlated expressions of match clause {@code clauseIndex} of the first
   * single query of {@code statement} when it is a correlated optional leg, whose expressions scan
   * native estimates at the cardinality of the plan before it; empty otherwise.
   */
  public static List<String> correlatedClauseExpressions(
      BoundStatement statement, int clauseIndex) {
    return correlatedClauseExpressions(StatementPlanning.of(statement), clauseIndex);
  }

  /** {@link #correlatedClauseExpressions(BoundStatement, int)} over shared planning inputs. */
  public static List<String> correlatedClauseExpressions(
      StatementPlanning planning, int clauseIndex) {
    MatchPlanning match = planning.plannings(planning.first()).get(clauseIndex);
    List<String> result = new ArrayList<>();
    if (match.leg() != null && match.leg().strategy() == OptionalLegs.Strategy.CORRELATED) {
      for (BoundExpression expression : match.leg().correlatedExpressions()) {
        result.add(expression.uniqueName());
      }
    }
    return result;
  }

  /**
   * The internal-ID unique names of the correlated nodes of match clause {@code clauseIndex} of the
   * first single query of {@code statement}: nodes of its query graphs whose internal ID the plan
   * before the clause binds (native {@code QueryGraphPlanningInfo::corrExprs}).
   */
  public static Set<String> correlatedClauseNodeIds(BoundStatement statement, int clauseIndex) {
    return correlatedClauseNodeIds(StatementPlanning.of(statement), clauseIndex);
  }

  /** {@link #correlatedClauseNodeIds(BoundStatement, int)} over shared planning inputs. */
  public static Set<String> correlatedClauseNodeIds(StatementPlanning planning, int clauseIndex) {
    MatchPlanning match = planning.plannings(planning.first()).get(clauseIndex);
    Set<String> result = new LinkedHashSet<>();
    for (QueryGraph graph : match.clause().collection().graphs()) {
      for (NodeExpression node : graph.nodes()) {
        if (match.carried().contains(node.internalId().uniqueName())) {
          result.add(node.internalId().uniqueName());
        }
      }
    }
    return result;
  }

  /** The match clauses of every part of {@code single}, in planning order. */
  static List<BoundMatchClause> matchClauses(NormalizedSingleQuery single) {
    List<BoundMatchClause> clauses = new ArrayList<>();
    for (NormalizedQueryPart part : single.queryParts()) {
      for (BoundReadingClause reading : part.readingClauses()) {
        switch (reading) {
          case BoundMatchClause match -> clauses.add(match);
          case BoundUnwindClause _, BoundCallClause _ -> {}
        }
      }
    }
    return clauses;
  }

  // Regular query, single query, and query part.

  /**
   * Native {@code planRegularQuery} and {@code createUnionPlan}: every single query plans; several
   * are joined by a union under the first one's columns, with a distinct over them for {@code
   * UNION}.
   */
  private LogicalPlan planRegularQuery(BoundRegularQuery query, StatementPlanning planning) {
    BoundStatement statement = planning.statement();
    List<LogicalOperator> roots = new ArrayList<>();
    for (NormalizedSingleQuery single : query.singleQueries()) {
      roots.add(planSingleQuery(single));
    }
    LogicalOperator root = roots.getFirst();
    if (roots.size() > 1) {
      root = union(roots, statement.statementResult(), query.unionAll());
    }
    LogicalPlan plan = new LogicalPlan(root, statement.statementResult());
    PlanValidator.validate(plan, planning, PlanValidator.Checkpoint.PLANNER_OUTPUT);
    return plan;
  }

  /** The union of {@code roots}, distinct over its columns unless {@code unionAll}. */
  static LogicalOperator union(
      List<LogicalOperator> roots, BoundStatementResult result, boolean unionAll) {
    List<BoundExpression> columns = new ArrayList<>();
    for (BoundStatementResult.Column column : result.columns()) {
      columns.add(column.expression());
    }
    LogicalOperator.Union union = new LogicalOperator.Union(columns, roots);
    return unionAll ? union : distinct(union, union.schema().expressionsInScope(), List.of());
  }

  /**
   * Native {@code planSingleQuery}: collects the properties of every part, resets the planning
   * state, and plans the parts in order, each on top of the previous one's plan.
   */
  private LogicalOperator planSingleQuery(NormalizedSingleQuery single) {
    return planParts(single, single.queryParts().size());
  }

  /** The plan of the first {@code parts} parts of {@code single}, each on the previous one. */
  private LogicalOperator planParts(NormalizedSingleQuery single, int parts) {
    beginSingleQuery(single);
    LogicalOperator plan = null;
    for (int i = 0; i < parts; i++) {
      plan = planQueryPart(single.queryParts().get(i), plan);
    }
    return plan;
  }

  /**
   * The plan of the first {@code parts} parts of the first single query of {@code statement}, from
   * the chosen plans of their query graphs in planning order. The join-order step estimates it to
   * cap the carried nodes of the next part, as native {@code planRegularMatch} passes the left
   * plan's cardinality.
   */
  public static LogicalOperator planPrefix(
      BoundStatement statement, List<LogicalOperator> graphPlans, int parts) {
    return new Planner(graphPlans)
        .planParts(supportedQuery(statement).singleQueries().getFirst(), parts);
  }

  /**
   * The internal-ID unique names the plan before part {@code partIndex} projects: the previous
   * part's projection, whose operator starts a new scope. The first part has none.
   */
  static Set<String> carriedIds(NormalizedSingleQuery single, int partIndex) {
    if (partIndex == 0) {
      return Set.of();
    }
    Set<String> result = new HashSet<>();
    for (BoundExpression expression :
        single.queryParts().get(partIndex - 1).projectionBody().projectionExpressions()) {
      if (expression.type().id() == LogicalTypeId.INTERNAL_ID) {
        result.add(expression.uniqueName());
      }
    }
    return result;
  }

  /**
   * Resets the planning state for {@code single}: its properties, its clauses' planning inputs, and
   * a fresh context.
   */
  void beginSingleQuery(NormalizedSingleQuery single) {
    if (shared != null) {
      properties = shared.properties(single);
      valueNodes = shared.valueNodes(single);
    } else {
      properties = PropertyCollector.collect(single);
      valueNodes = PropertyCollector.valueNodes(single);
    }
    if (precomputed != null) {
      plannings = precomputed;
    } else {
      plannings = shared != null ? shared.plannings(single) : matchPlannings(single);
    }
    nextClause = 0;
    context = new PlanningContext();
  }

  /**
   * Native {@code planQueryPart}: the reading clauses on top of {@code previous}, then the
   * projection body, then a filter for the projection-body predicate.
   */
  LogicalOperator planQueryPart(NormalizedQueryPart part, LogicalOperator previous) {
    LogicalOperator plan = previous;
    for (BoundReadingClause clause : part.readingClauses()) {
      plan = planReadingClause(clause, plan);
    }
    plan = planProjectionBody(part.projectionBody(), plan);
    if (part.projectionBodyPredicate().isPresent()) {
      plan = PlanBuilder.filters(plan, List.of(part.projectionBodyPredicate().get()));
    }
    return plan;
  }

  /** Native {@code planReadingClause}: one case per reading-clause kind. */
  private LogicalOperator planReadingClause(BoundReadingClause clause, LogicalOperator previous) {
    return switch (clause) {
      case BoundMatchClause match -> planMatchClause(match, previous);
      case BoundUnwindClause unwind -> planUnwindClause(unwind, previous);
      case BoundCallClause call -> planCallClause(call, previous);
    };
  }

  /**
   * Native {@code planInQueryCall}: the call's rows as a leaf, joined to the plan of the earlier
   * clauses by a cross product, then the clause's predicate as filters.
   */
  private static LogicalOperator planCallClause(BoundCallClause clause, LogicalOperator previous) {
    LogicalOperator call =
        new LogicalOperator.TableFunctionCall(
            clause.functionName(), clause.columns(), clause.rows());
    LogicalOperator plan =
        previous == null ? call : FlattenRules.flattenChildren(new CrossProduct(previous, call));
    if (clause.predicate().isPresent()) {
      plan = PlanBuilder.filters(plan, PropertyCollector.splitOnAnd(clause.predicate().get()));
    }
    return plan;
  }

  /**
   * Native {@code planUnwindClause} and {@code appendUnwind}: over a dummy scan when the unwind
   * opens the query; the groups the list depends on are flattened first.
   */
  private LogicalOperator planUnwindClause(BoundUnwindClause clause, LogicalOperator previous) {
    LogicalOperator child = previous == null ? new LogicalOperator.DummyScan() : previous;
    List<PropertyExpression> fields = new ArrayList<>();
    List<BoundExpression> values = new ArrayList<>();
    if (clause.node().isPresent()) {
      // The unwound node's internal ID, then each property the query reads, from its fields.
      NodeExpression node = clause.node().get();
      fields.add(node.internalId());
      values.add(unwoundField(clause, PropertyExpression.INTERNAL_ID));
      List<PropertyExpression> read = properties.getOrDefault(node.uniqueName(), List.of());
      boolean whole = valueNodes.contains(node.uniqueName());
      for (PropertyExpression property : node.properties()) {
        if (property.isInternalId()) {
          continue;
        }
        boolean used = whole;
        for (PropertyExpression candidate : read) {
          used |= candidate.uniqueName().equals(property.uniqueName());
        }
        if (used) {
          fields.add(property);
          values.add(unwoundField(clause, property.propertyName()));
        }
      }
    }
    return FlattenRules.flattenChildren(
        new LogicalOperator.Unwind(
            clause.inExpression(), clause.outExpression(), fields, values, child));
  }

  private static BoundExpression unwoundField(BoundUnwindClause clause, String name) {
    if (clause.outExpression().type().extraTypeInfo() instanceof LogicalType.StructTypeInfo info) {
      for (int f = 0; f < info.fields().size(); f++) {
        if (info.fields().get(f).name().equals(name)) {
          return clause.fields().get(f);
        }
      }
    }
    throw new PlannerInvariantException(
        "UNWIND " + clause.outExpression().render() + " has no element field " + name);
  }

  // Reading clause.

  /**
   * Native {@code planMatchClause}: the first clause plans its query-graph collection directly; a
   * clause over a previous plan is a regular match; an optional clause is an optional match.
   */
  private LogicalOperator planMatchClause(BoundMatchClause clause, LogicalOperator previous) {
    MatchPlanning planning = plannings.get(nextClause++);
    if (planning.clause() != clause) {
      throw new PlannerInvariantException("match clauses planned out of order");
    }
    return switch (clause.matchClauseType()) {
      case MATCH ->
          previous == null
              ? planQueryGraphCollection(planning, conjuncts(clause))
              : planRegularMatch(planning, previous);
      case OPTIONAL_MATCH -> planOptionalMatch(planning, previous);
    };
  }

  /**
   * Native {@code planOptionalMatch} without a mark or hint, following the leg's strategy. A
   * primary-key lookup leg was rejected while its inputs were computed.
   */
  private LogicalOperator planOptionalMatch(MatchPlanning planning, LogicalOperator previous) {
    OptionalLegs.OptionalLeg leg = planning.leg();
    return switch (leg.strategy()) {
      case FIRST_CLAUSE ->
          new LogicalOperator.Accumulate(
              AccumulateType.OPTIONAL_, planQueryGraphCollection(planning, leg.legPredicates()));
      case UNCORRELATED ->
          new CrossProduct(
              AccumulateType.OPTIONAL_,
              previous,
              planQueryGraphCollection(planning, leg.legPredicates()));
      case PRIMARY_KEY_LOOKUP -> throw UnsupportedPlans.reject("optional match primary-key lookup");
      case UNNEST_LEFT_JOIN ->
          PlanBuilder.leftJoin(
              previous,
              planQueryGraphCollectionInNewContext(planning, leg.legPredicates()),
              leg.joinNodeIds(),
              leg.valueConditions());
      case CORRELATED -> {
        // Native appendAccumulate(correlatedExprs): their groups are flattened first.
        LogicalOperator outer =
            FlattenRules.flattenChildren(
                new LogicalOperator.Accumulate(
                    AccumulateType.REGULAR, leg.correlatedExpressions(), previous));
        yield PlanBuilder.leftJoin(
            outer,
            planQueryGraphCollectionInNewContext(planning, leg.legPredicates()),
            leg.joinNodeIds(),
            leg.valueConditions());
      }
    };
  }

  /**
   * Native {@code planRegularMatch}. Conjuncts that read only variables of the new query graphs are
   * pushed into their planning; the others are pulled up as filters above the join. The graphs are
   * planned in a new context and joined to {@code previous} by an inner hash join on the node IDs
   * {@code previous} already projects, or by a cross product when there are none.
   *
   * <p>Before the split, a clause with a {@link SeededChains.Chain} is planned as native {@code
   * tryPlanScalarSeededChain}, and each seeded single-node graph binds its node by a primary-key
   * lookup on {@code previous} (native {@code tryPlanQueryPrimaryKeyLookup}). Native's
   * property-seeded chain is not ported.
   */
  private LogicalOperator planRegularMatch(MatchPlanning planning, LogicalOperator previous) {
    BoundMatchClause clause = planning.clause();
    if (planning.chain() != null) {
      return SeededChains.plan(
          planning.chain(),
          clause.collection().graphs().getFirst(),
          conjuncts(clause),
          previous,
          properties,
          valueNodes);
    }
    List<BoundExpression> consumed = new ArrayList<>();
    Set<String> seeded = new HashSet<>();
    for (KeySeed seed : planning.seeds()) {
      previous = seedLookup(seed, previous);
      consumed.add(seed.conjunct());
      seeded.add(seed.node().uniqueName());
    }
    List<BoundExpression> pushedDown = new ArrayList<>();
    List<BoundExpression> pulledUp = new ArrayList<>();
    for (BoundExpression conjunct : conjuncts(clause)) {
      if (consumed.contains(conjunct)) {
        continue;
      }
      Set<String> variables = PlanBuilder.variables(conjunct);
      // A seeded node is bound by the plan before: a conjunct reading it waits for the join.
      if (!variables.isEmpty()
          && belongsTo(clause.collection().graphs(), variables)
          && !planning.pulledUp().contains(conjunct)
          && Collections.disjoint(variables, seeded)) {
        pushedDown.add(conjunct);
      } else {
        pulledUp.add(conjunct);
      }
    }
    // Only planned graphs join: a skipped all-carried graph has no plan to join on (native
    // v0.22.1 still keys on its node and fails with an internal error).
    List<PropertyExpression> joinNodeIds = new ArrayList<>();
    for (PlanBuilder builder : graphBuilders(planning, properties, valueNodes)) {
      for (NodeExpression node : builder.context().graph().nodes()) {
        PropertyExpression id = node.internalId();
        if (previous.schema().inScope(id) && !joinNodeIds.contains(id)) {
          joinNodeIds.add(id);
        }
      }
    }
    if (graphBuilders(planning, properties, valueNodes).isEmpty()) {
      return PlanBuilder.filters(previous, pushedDownThenPulledUp(pushedDown, pulledUp));
    }
    LogicalOperator right = planQueryGraphCollectionInNewContext(planning, pushedDown);
    LogicalOperator plan =
        joinNodeIds.isEmpty()
            ? new CrossProduct(previous, right)
            : PlanBuilder.hashJoin(previous, right, joinNodeIds, List.of());
    return PlanBuilder.filters(plan, pulledUp);
  }

  private static List<BoundExpression> pushedDownThenPulledUp(
      List<BoundExpression> pushedDown, List<BoundExpression> pulledUp) {
    List<BoundExpression> result = new ArrayList<>(pushedDown);
    result.addAll(pulledUp);
    return result;
  }

  /**
   * {@code previous} with {@code seed}'s node bound by a primary-key lookup of its key, the key's
   * groups flattened below it; the lookup fetches the node's collected properties.
   */
  private LogicalOperator seedLookup(KeySeed seed, LogicalOperator previous) {
    LogicalOperator flat =
        FlattenRules.flattens(
            previous, OperatorSchemas.queryPrimaryKeyLookupFlattens(previous.schema(), seed.key()));
    return new LogicalOperator.QueryPrimaryKeyLookup(
        seed.node(),
        seed.tableId(),
        seedProperties(seed.node(), seed.tableId(), properties),
        seed.key(),
        flat);
  }

  /** The collected properties of {@code node} a lookup of table {@code tableId} fetches. */
  static List<PropertyExpression> seedProperties(
      NodeExpression node, long tableId, Map<String, List<PropertyExpression>> collected) {
    List<PropertyExpression> result = new ArrayList<>();
    for (PropertyExpression property : collected.getOrDefault(node.uniqueName(), List.of())) {
      if (!property.isInternalId() && property.existsIn(tableId) && !result.contains(property)) {
        result.add(property);
      }
    }
    return result;
  }

  /**
   * The nodes of plain {@code MATCH} {@code clause} that a conjunct {@code n.pk = key} binds by
   * primary-key lookup before the clause's join, at most one conjunct per node, in conjunct order.
   * {@code n} has one table and is not bound by {@code previous}; {@code pk} is that table's
   * primary key; {@code key} has the key's type and is evaluable over {@code previous}, reading at
   * least one of its expressions (a constant stays with the node scan's primary-key choice); every
   * collected property of {@code n} is a flat value a lookup can copy.
   */
  static List<KeySeed> keySeeds(
      BoundMatchClause clause, Schema previous, Map<String, List<PropertyExpression>> collected) {
    Map<String, NodeExpression> nodes = new HashMap<>();
    for (QueryGraph graph : clause.collection().graphs()) {
      for (NodeExpression node : graph.nodes()) {
        nodes.putIfAbsent(node.uniqueName(), node);
      }
    }
    List<KeySeed> result = new ArrayList<>();
    Set<String> seeded = new HashSet<>();
    for (BoundExpression conjunct : conjuncts(clause)) {
      if (conjunct.expressionType() != ExpressionType.EQUALS || conjunct.children().size() != 2) {
        continue;
      }
      for (int side = 0; side < 2; side++) {
        KeySeed seed =
            keySeed(
                conjunct,
                conjunct.children().get(side),
                conjunct.children().get(1 - side),
                nodes,
                previous,
                collected);
        if (seed != null && seeded.add(seed.node().uniqueName())) {
          result.add(seed);
          break;
        }
      }
    }
    return result;
  }

  /**
   * The seeds whose node is a query graph of its own without relationships: native {@code
   * tryPlanQueryPrimaryKeyLookup}, for every such graph of the clause rather than only a clause of
   * one graph. A node of a graph with relationships is seeded only by a whole {@link SeededChains
   * chain}.
   */
  private static List<KeySeed> singleNodeSeeds(BoundMatchClause clause, List<KeySeed> seeds) {
    List<KeySeed> result = new ArrayList<>();
    for (KeySeed seed : seeds) {
      for (QueryGraph graph : clause.collection().graphs()) {
        if (graph.rels().isEmpty()
            && graph.nodes().size() == 1
            && graph.nodes().getFirst().uniqueName().equals(seed.node().uniqueName())) {
          result.add(seed);
        }
      }
    }
    return result;
  }

  /**
   * The number of conjunct sides of {@code clause} that would seed a lookup, counting every node:
   * native's seeded chain converts exactly one.
   */
  static int seedCandidates(
      BoundMatchClause clause, Schema previous, Map<String, List<PropertyExpression>> collected) {
    Map<String, NodeExpression> nodes = new HashMap<>();
    for (QueryGraph graph : clause.collection().graphs()) {
      for (NodeExpression node : graph.nodes()) {
        nodes.putIfAbsent(node.uniqueName(), node);
      }
    }
    int count = 0;
    for (BoundExpression conjunct : conjuncts(clause)) {
      if (conjunct.expressionType() != ExpressionType.EQUALS || conjunct.children().size() != 2) {
        continue;
      }
      for (int side = 0; side < 2; side++) {
        if (keySeed(
                conjunct,
                conjunct.children().get(side),
                conjunct.children().get(1 - side),
                nodes,
                previous,
                collected)
            != null) {
          count++;
        }
      }
    }
    return count;
  }

  private static KeySeed keySeed(
      BoundExpression conjunct,
      BoundExpression keyProperty,
      BoundExpression key,
      Map<String, NodeExpression> nodes,
      Schema previous,
      Map<String, List<PropertyExpression>> collected) {
    if (!(keyProperty instanceof PropertyExpression property)) {
      return null;
    }
    NodeExpression node = nodes.get(property.variableUniqueName());
    if (node == null || node.entries().size() != 1 || previous.inScope(node.internalId())) {
      return null;
    }
    long tableId = node.entries().getFirst().oid().value();
    boolean primaryKey = false;
    for (BoundExpression.PropertyInfo info : property.infos()) {
      primaryKey |= info.tableId() == tableId && info.exists() && info.primaryKey();
    }
    if (!primaryKey
        || !property.type().equals(key.type())
        || !previous.evaluable(key)
        || GroupDependencyAnalyzer.dependentExpressions(previous, key).isEmpty()) {
      return null;
    }
    for (PropertyExpression fetched : seedProperties(node, tableId, collected)) {
      if (fetched.type().extraTypeInfo() != LogicalType.None.NONE) {
        return null;
      }
    }
    return new KeySeed(node, tableId, key, conjunct);
  }

  /**
   * Native {@code planRegularMatch}'s split: a conjunct that reads an expression the plan before
   * binds ({@code getDependentExprs} over its schema) is pulled up above the join, as is one that
   * reads no variable of the clause's graphs. A property of a carried node is such an expression:
   * the clause scans that node by internal ID only, so the property is in scope only above the
   * join.
   */
  private static List<BoundExpression> pulledUpConjuncts(BoundMatchClause clause, Schema previous) {
    List<BoundExpression> pulledUp = new ArrayList<>();
    for (BoundExpression conjunct : conjuncts(clause)) {
      Set<String> variables = PlanBuilder.variables(conjunct);
      if (variables.isEmpty()
          || !belongsTo(clause.collection().graphs(), variables)
          || !GroupDependencyAnalyzer.dependentExpressions(previous, conjunct).isEmpty()) {
        pulledUp.add(conjunct);
      }
    }
    return pulledUp;
  }

  /**
   * Native {@code planQueryGraphCollectionInNewContext}: plans with a fresh context and restores
   * the enclosing one, whose recorded plans stay exactly as they were.
   */
  LogicalOperator planQueryGraphCollectionInNewContext(
      MatchPlanning planning, List<BoundExpression> predicates) {
    PlanningContext saved = enterNewContext();
    try {
      return planQueryGraphCollection(planning, predicates);
    } finally {
      exitContext(saved);
    }
  }

  /** Native {@code enterNewContext}: installs a fresh context and returns the enclosing one. */
  PlanningContext enterNewContext() {
    PlanningContext saved = context;
    context = new PlanningContext();
    return saved;
  }

  /** Native {@code exitContext}: reinstalls {@code saved}. */
  void exitContext(PlanningContext saved) {
    context = saved;
  }

  /** The current planning context. */
  PlanningContext context() {
    return context;
  }

  /**
   * Native {@code planQueryGraphCollection}: the next chosen plan per query graph, combined by
   * cross products left to right, then the {@code predicates} no graph took as filters. A
   * correlated leg whose graphs bind no correlated node (its correlation is an outer property only)
   * appends a distinct over the expressions scan as the last cross-product input, as native's
   * fallback does when no query graph connects to the correlated expressions.
   */
  private LogicalOperator planQueryGraphCollection(
      MatchPlanning planning, List<BoundExpression> predicates) {
    List<PlanBuilder> builders = graphBuilders(planning, properties, valueNodes);
    LogicalOperator plan = null;
    List<BoundExpression> assigned = new ArrayList<>();
    boolean expressionsScanPlanned = false;
    for (PlanBuilder builder : builders) {
      LogicalOperator graphPlan = graphPlans.get(nextGraphPlan++);
      PlanValidator.validateGraphPlan(graphPlan, builder.context().graph(), builder.conjuncts());
      context.init();
      context.addSubgraphPlan(SubqueryGraph.full(builder.context()), graphPlan);
      plan = plan == null ? graphPlan : new CrossProduct(plan, graphPlan);
      assigned.addAll(builder.conjuncts());
      expressionsScanPlanned |= builder.hasCorrelatedBase();
    }
    OptionalLegs.OptionalLeg leg = planning.leg();
    if (leg != null
        && leg.strategy() == OptionalLegs.Strategy.CORRELATED
        && !expressionsScanPlanned) {
      List<BoundExpression> correlated = leg.correlatedExpressions();
      LogicalOperator scan =
          FlattenRules.flattenChildren(
              new LogicalOperator.Distinct(
                  correlated, List.of(), new LogicalOperator.ExpressionsScan(correlated)));
      plan = plan == null ? scan : new CrossProduct(plan, scan);
    }
    List<BoundExpression> remaining = new ArrayList<>();
    for (BoundExpression conjunct : predicates) {
      if (!assigned.contains(conjunct)) {
        remaining.add(conjunct);
      }
    }
    return PlanBuilder.filters(plan, remaining);
  }

  /**
   * Native {@code planQueryGraphCollectionInNewContext} of a subquery's graphs: the reference plan
   * of every graph, combined by cross products left to right, with the expressions-scan fallback of
   * a correlated leg whose graphs bind no correlated node, then the {@code predicates} no graph
   * took as filters. A subquery's plan depends only on its outer plan's schema, so every enumerated
   * candidate gets the same subplan.
   */
  static LogicalOperator planSubqueryGraphs(
      List<QueryGraph> graphs,
      Set<String> carried,
      List<BoundExpression> predicates,
      Map<String, List<PropertyExpression>> properties,
      Set<String> valueNodes,
      List<BoundExpression> correlatedExpressions) {
    List<PlanBuilder> builders =
        graphBuilders(
            graphs, carried, predicates, properties, valueNodes, correlatedExpressions, Map.of());
    LogicalOperator plan = null;
    List<BoundExpression> assigned = new ArrayList<>();
    boolean expressionsScanPlanned = false;
    for (PlanBuilder builder : builders) {
      LogicalOperator graphPlan = QueryGraphPlanner.plan(builder);
      plan = plan == null ? graphPlan : new CrossProduct(plan, graphPlan);
      assigned.addAll(builder.conjuncts());
      expressionsScanPlanned |= builder.hasCorrelatedBase();
    }
    if (correlatedExpressions != null && !expressionsScanPlanned) {
      LogicalOperator scan =
          FlattenRules.flattenChildren(
              new LogicalOperator.Distinct(
                  correlatedExpressions,
                  List.of(),
                  new LogicalOperator.ExpressionsScan(correlatedExpressions)));
      plan = plan == null ? scan : new CrossProduct(plan, scan);
    }
    List<BoundExpression> remaining = new ArrayList<>();
    for (BoundExpression conjunct : predicates) {
      if (!assigned.contains(conjunct)) {
        remaining.add(conjunct);
      }
    }
    return PlanBuilder.filters(plan, remaining);
  }

  /**
   * Fails for an operator type the planner never emits, naming the construct that would need it.
   */
  public static void requireSupported(LogicalOperatorType type) {
    if (!EMITTED.contains(type)) {
      throw UnsupportedPlans.reject(construct(type));
    }
  }

  static String construct(LogicalOperatorType type) {
    return switch (type) {
      case GROUPED_REACHABLE_COUNT -> "grouped reachable counts";
      case UNWIND, UNWIND_DEDUPLICATE -> "UNWIND";
      case UNION_ALL -> "UNION";
      case TABLE_FUNCTION_CALL -> "table functions";
      case INSERT, DELETE, SET_PROPERTY, MERGE, COPY_FROM, PARTITIONER -> "write plans";
      case CREATE_TABLE,
          CREATE_TYPE,
          CREATE_SEQUENCE,
          CREATE_MACRO,
          CREATE_INDEX,
          CREATE_GRAPH,
          DROP,
          ALTER ->
          "DDL";
      case SEMI_MASKER -> "operator " + type.printName() + " (optimizer rewrites only)";
      case ACCUMULATE,
          AGGREGATE,
          ANALYZE,
          ATTACH_DATABASE,
          COPY_TO,
          COUNT_ANTI_EDGE_CHAIN,
          COUNT_EXTEND_CHAIN,
          COUNT_REL_TABLE,
          CROSS_PRODUCT,
          DETACH_DATABASE,
          DISTINCT,
          DUMMY_SCAN,
          DUMMY_SINK,
          EMPTY_RESULT,
          EXPLAIN,
          EXTEND,
          EXTENSION,
          EXPORT_DATABASE,
          FILTER,
          FLATTEN,
          HASH_JOIN,
          IMPORT_DATABASE,
          INDEX_LOOK_UP,
          INTERSECT,
          LIMIT,
          MULTIPLICITY_REDUCER,
          NODE_LABEL_FILTER,
          NOOP,
          ORDER_BY,
          PACKED_EXTEND,
          PATH_PROPERTY_PROBE,
          PROJECTION,
          QUERY_PRIMARY_KEY_LOOKUP,
          REACHABLE_COUNT,
          RECURSIVE_EXTEND,
          REL_DEGREE_TABLE,
          SCAN_NODE_TABLE,
          STANDALONE_CALL,
          TRANSACTION,
          USE_DATABASE,
          USE_GRAPH,
          EXPRESSIONS_SCAN,
          EXTENSION_CLAUSE ->
          "operator " + type.printName() + " (not emitted by the planner)";
    };
  }

  private static List<BoundExpression> conjuncts(BoundMatchClause clause) {
    return clause.predicate().map(PropertyCollector::splitOnAnd).orElse(List.of());
  }

  /**
   * The plan builders of {@code match}'s query graphs. A plain match correlates the nodes whose IDs
   * the plan before binds. An optional leg follows its strategy: an unnested leg correlates its
   * correlated nodes and plans only the conjuncts that are not join conditions; a correlated leg
   * binds its correlated nodes by an expressions scan; the other legs plan standalone.
   */
  static List<PlanBuilder> graphBuilders(
      MatchPlanning match,
      Map<String, List<PropertyExpression>> properties,
      Set<String> valueNodes) {
    if (match.chain() != null) {
      return List.of();
    }
    OptionalLegs.OptionalLeg leg = match.leg();
    Map<String, TimeRespectingCondition> timeRespecting = new HashMap<>();
    for (TimeRespectingCondition condition : match.clause().timeRespecting()) {
      timeRespecting.put(condition.rel(), condition);
    }
    if (leg == null) {
      List<BoundExpression> pushedDown = new ArrayList<>(conjuncts(match.clause()));
      pushedDown.removeAll(match.pulledUp());
      // A seeded single-node graph is bound by its lookup and never planned.
      List<QueryGraph> graphs = new ArrayList<>(match.clause().collection().graphs());
      for (KeySeed seed : match.seeds()) {
        pushedDown.remove(seed.conjunct());
        graphs.removeIf(graph -> graph.nodes().equals(List.of(seed.node())));
      }
      if (graphs.isEmpty()) {
        return List.of();
      }
      return graphBuilders(
          graphs, match.carried(), pushedDown, properties, valueNodes, null, timeRespecting);
    }
    return switch (leg.strategy()) {
      case FIRST_CLAUSE, UNCORRELATED, PRIMARY_KEY_LOOKUP ->
          graphBuilders(
              match.clause().collection().graphs(),
              Set.of(),
              leg.legPredicates(),
              properties,
              valueNodes,
              null,
              timeRespecting);
      case UNNEST_LEFT_JOIN ->
          graphBuilders(
              match.clause().collection().graphs(),
              leg.correlatedIdNames(),
              leg.legPredicates(),
              properties,
              valueNodes,
              null,
              timeRespecting);
      case CORRELATED ->
          graphBuilders(
              match.clause().collection().graphs(),
              leg.correlatedIdNames(),
              leg.legPredicates(),
              properties,
              valueNodes,
              leg.correlatedExpressions(),
              timeRespecting);
    };
  }

  /**
   * One plan builder per planned query graph in collection order, each with the conjuncts native
   * assigns to it: those with variables, all in that graph, not taken by an earlier graph.
   *
   * <p>A node whose internal ID {@code carried} holds is correlated with the plan before the
   * clause, as in native {@code UNNEST_CORRELATED} planning: it is scanned by ID only, unless a
   * conjunct equates an expression over it with a constant. A graph without relationships whose
   * nodes are all correlated is not planned, unless every graph would be skipped, in which case the
   * first is kept (native {@code planQueryGraphCollection}); its conjuncts then remain for the
   * filters above the graphs.
   */
  static List<PlanBuilder> graphBuilders(
      List<QueryGraph> graphs,
      Set<String> carried,
      List<BoundExpression> conjuncts,
      Map<String, List<PropertyExpression>> properties,
      Set<String> valueNodes,
      List<BoundExpression> correlatedExpressions,
      Map<String, TimeRespectingCondition> timeRespecting) {
    boolean[] skip = new boolean[graphs.size()];
    boolean anyPlanned = false;
    for (int g = 0; g < graphs.size(); g++) {
      QueryGraph graph = graphs.get(g);
      skip[g] = !carried.isEmpty() && graph.rels().isEmpty() && allCorrelated(graph, carried);
      anyPlanned |= !skip[g];
    }
    if (!anyPlanned && skip.length > 0) {
      skip[0] = false;
    }
    boolean[] evaluated = new boolean[conjuncts.size()];
    List<PlanBuilder> result = new ArrayList<>();
    for (int g = 0; g < graphs.size(); g++) {
      if (skip[g]) {
        continue;
      }
      QueryGraph graph = graphs.get(g);
      Set<String> idOnly = new HashSet<>();
      Set<String> scanned = new HashSet<>();
      for (NodeExpression node : graph.nodes()) {
        if (!carried.contains(node.internalId().uniqueName())) {
          continue;
        }
        if (correlatedExpressions != null) {
          scanned.add(node.uniqueName());
        } else if (!hasConstantPredicate(node, conjuncts)) {
          idOnly.add(node.uniqueName());
        }
      }
      List<BoundExpression> assigned = new ArrayList<>();
      for (int i = 0; i < conjuncts.size(); i++) {
        Set<String> variables = PlanBuilder.variables(conjuncts.get(i));
        // A correlated value that is no node of the graph, such as an UNWIND alias, is in scope
        // only where the graph's plan starts from the expressions scan; elsewhere the conjunct
        // waits for the filter above the expressions scan's cross product.
        boolean readsOuterValue =
            correlatedExpressions != null
                && scanned.isEmpty()
                && PlanBuilder.readsAny(conjuncts.get(i), correlatedExpressions);
        if (!evaluated[i]
            && !variables.isEmpty()
            && !readsOuterValue
            && belongsTo(graph, variables)) {
          evaluated[i] = true;
          assigned.add(conjuncts.get(i));
        }
      }
      // A node the expressions scan binds is never trivial: as in native, a complete plan of a
      // correlated leg covers it through the expressions scan, not as a relationship endpoint.
      long trivial = PlanBuilder.trivialNodes(graph.nodes(), properties, valueNodes, idOnly);
      for (int pos = 0; pos < graph.nodes().size(); pos++) {
        if (scanned.contains(graph.nodes().get(pos).uniqueName())) {
          trivial &= ~(1L << pos);
        }
      }
      QueryGraphContext context = new QueryGraphContext(graph, trivial);
      result.add(
          new PlanBuilder(
              context,
              assigned,
              properties,
              valueNodes,
              idOnly,
              scanned.isEmpty() ? List.of() : correlatedExpressions,
              scanned,
              timeRespecting));
    }
    return result;
  }

  private static boolean allCorrelated(QueryGraph graph, Set<String> carried) {
    for (NodeExpression node : graph.nodes()) {
      if (!carried.contains(node.internalId().uniqueName())) {
        return false;
      }
    }
    return true;
  }

  /**
   * Native {@code hasConstantPredicate}: an equality between an expression over {@code node} and an
   * expression that reads no variable.
   */
  private static boolean hasConstantPredicate(
      NodeExpression node, List<BoundExpression> conjuncts) {
    for (BoundExpression conjunct : conjuncts) {
      if (conjunct.expressionType() != ExpressionType.EQUALS) {
        continue;
      }
      Set<String> left = PlanBuilder.variables(conjunct.children().get(0));
      Set<String> right = PlanBuilder.variables(conjunct.children().get(1));
      if (left.isEmpty() == right.isEmpty()) {
        continue;
      }
      if ((left.isEmpty() ? right : left).contains(node.uniqueName())) {
        return true;
      }
    }
    return false;
  }

  /** Whether every variable is a node or rel of one of {@code graphs}. */
  private static boolean belongsTo(List<QueryGraph> graphs, Set<String> variables) {
    for (String variable : variables) {
      boolean found = false;
      for (QueryGraph graph : graphs) {
        found |= belongsTo(graph, Set.of(variable));
      }
      if (!found) {
        return false;
      }
    }
    return true;
  }

  /** Native {@code QueryGraph::canProjectExpression}: every variable is a node or rel of it. */
  static boolean belongsTo(QueryGraph graph, Set<String> variables) {
    for (String variable : variables) {
      boolean found = false;
      for (NodeExpression node : graph.nodes()) {
        found |= node.uniqueName().equals(variable);
      }
      for (RelExpression rel : graph.rels()) {
        found |= rel.uniqueName().equals(variable);
      }
      if (!found) {
        return false;
      }
    }
    return true;
  }

  // Projection body.

  /** Native {@code planProjectionBody}. */
  private LogicalOperator planProjectionBody(BoundProjectionBody body, LogicalOperator input) {
    LogicalOperator plan = input == null ? new DummyScan() : input;
    List<BoundExpression> projection = body.projectionExpressions();
    if (body.hasAggregates()) {
      List<AggregateFunctionExpression> aggregates = new ArrayList<>();
      List<BoundExpression> inputs = new ArrayList<>();
      // A repeated aggregate (RETURN count(p.ID), count(p.ID)) is one value under one unique
      // name: it is computed once, and every item reads it.
      Set<String> aggregateNames = new HashSet<>();
      for (BoundExpression expression : body.aggregateExpressions()) {
        AggregateFunctionExpression aggregate = (AggregateFunctionExpression) expression;
        if (!aggregateNames.add(aggregate.uniqueName())) {
          continue;
        }
        aggregates.add(aggregate);
        if (!aggregate.children().isEmpty()) {
          inputs.add(aggregate.children().getFirst());
        }
      }
      inputs.addAll(body.groupByExpressions());
      plan = projection(plan, inputs);
      ValueKeys grouped = ValueKeys.of(body.groupByExpressions());
      plan =
          FlattenRules.flattenChildren(
              new Aggregate(
                  grouped.keys(),
                  grouped.payloads(),
                  aggregates,
                  plan,
                  aggregateCandidates(body, aggregates, plan)));
    }
    boolean ordered = !body.orderByExpressions().isEmpty();
    if (body.distinct()) {
      ValueKeys distinct = ValueKeys.of(projection);
      if (distinct.payloads().isEmpty()) {
        plan = projection(plan, projection);
        plan = distinct(plan, projection, List.of());
      } else {
        // The keys and payloads are projected, deduplicated, then reduced to the projection.
        List<BoundExpression> inputs = new ArrayList<>(distinct.keys());
        inputs.addAll(distinct.payloads());
        plan = projection(plan, inputs);
        plan = distinct(plan, distinct.keys(), distinct.payloads());
        if (!ordered) {
          plan = projection(plan, projection);
        }
      }
      if (ordered) {
        plan = orderBy(plan, projection, body);
        plan = projection(plan, projection);
      }
    } else if (ordered) {
      plan = orderBy(plan, projection, body);
      plan = projection(plan, projection);
    } else {
      plan = projection(plan, projection);
    }
    if (body.skip().isPresent() || body.limit().isPresent()) {
      plan = new MultiplicityReducer(plan);
      plan = FlattenRules.flattenChildren(new Limit(body.skip(), body.limit(), plan));
    }
    return plan;
  }

  /**
   * Native {@code appendProjection}: the subqueries the expressions contain, then FlattenAllButOne
   * per expression, then the projection.
   */
  private static LogicalOperator projection(
      LogicalOperator plan, List<BoundExpression> expressions) {
    LogicalOperator input = plan;
    for (BoundExpression expression : expressions) {
      input = Subqueries.planIfNecessary(input, expression);
    }
    return FlattenRules.flattenChildren(new Projection(expressions, input));
  }

  private static LogicalOperator distinct(
      LogicalOperator plan, List<BoundExpression> keys, List<BoundExpression> payloads) {
    return FlattenRules.flattenChildren(new Distinct(keys, payloads, plan));
  }

  /**
   * The graph-value case of native {@code AggKeyDependencyOptimizer}, applied at planning because
   * that pass is a placeholder: a node or relationship value key becomes a payload of its
   * internal-ID key, which is kept or added in the value's place. Within a snapshot a value is a
   * function of its internal ID, so the groups are the same. Every other key stays a key.
   */
  record ValueKeys(List<BoundExpression> keys, List<BoundExpression> payloads) {

    static ValueKeys of(List<BoundExpression> expressions) {
      List<BoundExpression> keys = new ArrayList<>();
      List<BoundExpression> payloads = new ArrayList<>();
      // A key is deduplicated only against an internal ID added for a value; repeated plain keys
      // stay repeated, as before.
      List<BoundExpression> valueIds = new ArrayList<>();
      for (BoundExpression expression : expressions) {
        BoundExpression id = valueId(expression);
        if (id == null) {
          if (!contains(valueIds, expression)) {
            keys.add(expression);
          }
          continue;
        }
        payloads.add(expression);
        if (!contains(keys, id)) {
          keys.add(id);
          valueIds.add(id);
        }
      }
      return new ValueKeys(List.copyOf(keys), List.copyOf(payloads));
    }

    private static BoundExpression valueId(BoundExpression expression) {
      if (expression instanceof NodeExpression node) {
        return node.internalId();
      }
      if (expression instanceof RelExpression rel && !rel.isRecursive()) {
        return rel.internalId();
      }
      return null;
    }

    private static boolean contains(List<BoundExpression> expressions, BoundExpression candidate) {
      for (BoundExpression expression : expressions) {
        if (expression.uniqueName().equals(candidate.uniqueName())) {
          return true;
        }
      }
      return false;
    }
  }

  /** Native {@code planOrderBy}: project the order keys missing from the projection, then sort. */
  private static LogicalOperator orderBy(
      LogicalOperator plan, List<BoundExpression> projection, BoundProjectionBody body) {
    List<BoundExpression> beforeOrderBy = new ArrayList<>(projection);
    for (BoundExpression key : body.orderByExpressions()) {
      if (!projection.contains(key)) {
        beforeOrderBy.add(key);
      }
    }
    LogicalOperator projected = projection(plan, beforeOrderBy);
    return FlattenRules.flattenChildren(
        new OrderBy(body.orderByExpressions(), body.ascending(), projected));
  }

  /** Design D7: keyless count candidates for an existence check or a direct count. */
  private static List<PhysicalAlternative> aggregateCandidates(
      BoundProjectionBody body,
      List<AggregateFunctionExpression> aggregates,
      LogicalOperator input) {
    List<PhysicalAlternative> result = new ArrayList<>();
    if (!body.groupByExpressions().isEmpty() || aggregates.size() != 1) {
      return result;
    }
    AggregateFunctionExpression aggregate = aggregates.getFirst();
    String name = aggregate.overload().name();
    if (!name.equals("COUNT") && !name.equals("COUNT_STAR")) {
      return result;
    }
    if (consumedOnlyAsPositive(body, aggregate)) {
      result.add(new ExistenceCandidate());
    }
    boolean countsRows =
        name.equals("COUNT_STAR")
            || (!aggregate.distinct()
                && aggregate.children().getFirst() instanceof PropertyExpression property
                && property.isInternalId());
    if (countsRows && !containsFilter(input)) {
      result.add(new DirectCountCandidate());
    }
    return result;
  }

  /** Whether every use of {@code aggregate} in the projection is {@code aggregate > 0}. */
  private static boolean consumedOnlyAsPositive(
      BoundProjectionBody body, AggregateFunctionExpression aggregate) {
    if (!body.orderByExpressions().isEmpty() || body.projectionExpressions().isEmpty()) {
      return false;
    }
    for (BoundExpression expression : body.projectionExpressions()) {
      if (expression.expressionType() != ExpressionType.GREATER_THAN
          || !expression.children().get(0).equals(aggregate)
          || !(expression.children().get(1) instanceof LiteralExpression literal)
          || !(literal.value() instanceof BoundValue.IntegerValue(var integerType, long value))
          || value != 0) {
        return false;
      }
    }
    return true;
  }

  private static boolean containsFilter(LogicalOperator operator) {
    if (operator instanceof Filter) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (containsFilter(child)) {
        return true;
      }
    }
    return false;
  }
}
