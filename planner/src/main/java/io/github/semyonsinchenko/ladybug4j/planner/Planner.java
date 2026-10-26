package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.DirectCountCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.ExistenceCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.SubqueryGraph.QueryGraphContext;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The logical planner entry point: plans one bound read-only statement into its unoptimized,
 * native-shaped logical plan (design D3).
 *
 * <p>Planning is deterministic and statistics-free. It reads no storage, allocates no native
 * memory, and mutates nothing; concurrent calls share no state. The join order is the reference
 * rule of {@link QueryGraphPlanner}; the legal alternatives are enumerated separately by {@link
 * JoinOrderEnumerator}, and choosing among them by cost is optimizer scope.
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
          LogicalOperatorType.EMPTY_RESULT);

  private Planner() {}

  /**
   * Plans {@code statement}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for a
   *     construct listed by {@link UnsupportedPlans}, before any plan is built
   */
  public static LogicalPlan plan(BoundStatement statement) {
    NormalizedQueryPart part = singlePart(statement);
    Map<String, List<PropertyExpression>> properties = PropertyCollector.collect(part);
    LogicalOperator root = null;
    for (BoundMatchClause clause : part.readingClauses()) {
      root = planMatch(clause, properties);
    }
    root = planProjectionBody(part.projectionBody(), root);
    LogicalPlan plan = new LogicalPlan(root, statement.statementResult());
    PlanValidator.validate(plan, part);
    return plan;
  }

  /**
   * Fails for an operator type the planner never emits, naming the construct that would need it.
   */
  public static void requireSupported(LogicalOperatorType type) {
    if (!EMITTED.contains(type)) {
      throw UnsupportedPlans.reject(construct(type));
    }
  }

  private static String construct(LogicalOperatorType type) {
    return switch (type) {
      case RECURSIVE_EXTEND, PATH_PROPERTY_PROBE -> "recursive and shortest paths";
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
      case EXPRESSIONS_SCAN, ACCUMULATE -> "subqueries";
      default -> "operator " + type.printName() + " (not emitted by the planner)";
    };
  }

  // Statement shape.

  /** The statement's only query part, after rejecting every unsupported statement shape. */
  static NormalizedQueryPart singlePart(BoundStatement statement) {
    BoundRegularQuery query =
        switch (statement) {
          case BoundRegularQuery regular -> regular;
        };
    if (query.singleQueries().size() != 1) {
      throw UnsupportedPlans.reject("UNION");
    }
    NormalizedSingleQuery single = query.singleQueries().getFirst();
    if (single.queryParts().size() != 1) {
      throw UnsupportedPlans.reject("multi-part queries");
    }
    NormalizedQueryPart part = single.queryParts().getFirst();
    if (part.readingClauses().size() > 1) {
      throw UnsupportedPlans.reject("several reading clauses in one query part");
    }
    for (BoundMatchClause clause : part.readingClauses()) {
      if (clause.matchClauseType() == MatchClauseType.OPTIONAL_MATCH) {
        throw UnsupportedPlans.reject("optional match");
      }
    }
    return part;
  }

  // Reading clause.

  /** Native {@code planQueryGraphCollection}: per-graph plans, cross products, leftover filters. */
  private static LogicalOperator planMatch(
      BoundMatchClause clause, Map<String, List<PropertyExpression>> properties) {
    LogicalOperator plan = null;
    List<BoundExpression> assigned = new ArrayList<>();
    for (PlanBuilder builder : graphBuilders(clause, properties)) {
      LogicalOperator graphPlan = QueryGraphPlanner.plan(builder);
      plan = plan == null ? graphPlan : new CrossProduct(plan, graphPlan);
      assigned.addAll(builder.conjuncts());
    }
    List<BoundExpression> remaining = new ArrayList<>();
    for (BoundExpression conjunct : conjuncts(clause)) {
      if (!assigned.contains(conjunct)) {
        remaining.add(conjunct);
      }
    }
    return PlanBuilder.filters(plan, remaining);
  }

  private static List<BoundExpression> conjuncts(BoundMatchClause clause) {
    return clause.predicate().map(PropertyCollector::splitOnAnd).orElse(List.of());
  }

  /**
   * One plan builder per query graph in collection order, each with the conjuncts native assigns to
   * it: those with variables, all in that graph, not taken by an earlier graph.
   */
  static List<PlanBuilder> graphBuilders(
      BoundMatchClause clause, Map<String, List<PropertyExpression>> properties) {
    List<BoundExpression> conjuncts = conjuncts(clause);
    boolean[] evaluated = new boolean[conjuncts.size()];
    List<PlanBuilder> result = new ArrayList<>();
    for (QueryGraph graph : clause.collection().graphs()) {
      List<BoundExpression> assigned = new ArrayList<>();
      for (int i = 0; i < conjuncts.size(); i++) {
        Set<String> variables = PlanBuilder.variables(conjuncts.get(i));
        if (!evaluated[i] && !variables.isEmpty() && belongsTo(graph, variables)) {
          evaluated[i] = true;
          assigned.add(conjuncts.get(i));
        }
      }
      QueryGraphContext context =
          new QueryGraphContext(graph, PlanBuilder.trivialNodes(graph.nodes(), properties));
      result.add(new PlanBuilder(context, assigned, properties));
    }
    return result;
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
  private static LogicalOperator planProjectionBody(
      BoundProjectionBody body, LogicalOperator input) {
    LogicalOperator plan = input == null ? new DummyScan() : input;
    List<BoundExpression> projection = body.projectionExpressions();
    if (body.hasAggregates()) {
      List<AggregateFunctionExpression> aggregates = new ArrayList<>();
      List<BoundExpression> inputs = new ArrayList<>();
      for (BoundExpression expression : body.aggregateExpressions()) {
        AggregateFunctionExpression aggregate = (AggregateFunctionExpression) expression;
        aggregates.add(aggregate);
        if (!aggregate.children().isEmpty()) {
          inputs.add(aggregate.children().getFirst());
        }
      }
      inputs.addAll(body.groupByExpressions());
      plan = projection(plan, inputs);
      plan =
          PlanBuilder.flattens(
              plan,
              OperatorSchemas.aggregateFlattens(
                  plan.schema(), body.groupByExpressions(), aggregates));
      plan =
          new Aggregate(
              body.groupByExpressions(),
              aggregates,
              plan,
              aggregateCandidates(body, aggregates, plan));
    }
    boolean ordered = !body.orderByExpressions().isEmpty();
    if (body.distinct()) {
      plan = projection(plan, projection);
      plan = distinct(plan, projection);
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
      plan = PlanBuilder.flattens(plan, OperatorSchemas.limitFlattens(plan.schema()));
      plan = new Limit(body.skip(), body.limit(), plan);
    }
    return plan;
  }

  /** Native {@code appendProjection}: FlattenAllButOne per expression, then the projection. */
  private static LogicalOperator projection(
      LogicalOperator plan, List<BoundExpression> expressions) {
    LogicalOperator result = plan;
    for (BoundExpression expression : expressions) {
      result =
          PlanBuilder.flattens(
              result, OperatorSchemas.projectionFlattens(result.schema(), expression));
    }
    return new Projection(expressions, result);
  }

  private static LogicalOperator distinct(LogicalOperator plan, List<BoundExpression> keys) {
    LogicalOperator flat =
        PlanBuilder.flattens(plan, OperatorSchemas.distinctFlattens(plan.schema(), keys));
    return new Distinct(keys, flat);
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
    LogicalOperator flat =
        PlanBuilder.flattens(
            projected,
            OperatorSchemas.orderByFlattens(projected.schema(), body.orderByExpressions()));
    return new OrderBy(body.orderByExpressions(), body.ascending(), flat);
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
          || !(literal.value() instanceof BoundValue.Int64Value(long value))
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
