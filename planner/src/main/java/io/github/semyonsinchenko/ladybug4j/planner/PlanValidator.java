package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyLookupCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyWindows;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Plan validation at named checkpoints. Operators derive their schemas without checks, so every
 * producer of a plan validates it here: the planner at {@link Checkpoint#PLANNER_OUTPUT}, an
 * optimizer after each phase.
 *
 * <p>Every checkpoint walks each operator (scope, arity, redundant flattens, and the rules of the
 * rewrite-only fields) and runs the whole-plan checks: every relationship of the query graphs is
 * extended exactly once, every node is bound exactly once, every conjunct is applied exactly once,
 * and the final projection produces the result columns in order. A node scanned again on the build
 * side of a join keyed on its internal ID is the same binding, not a second one. The checkpoints
 * differ in whether flatness is checked, whether {@code FLATTEN} may appear, and whether the
 * rewrite-only shapes (SIP, semi maskers, accumulates, chosen index scans, pushed predicates,
 * top-k, distinct caps, relationship counts, estimates) may appear. A relationship count stands for
 * its extension and both endpoints.
 *
 * <p>A violation throws {@link PlannerInvariantException} naming the checkpoint and, for an
 * operator rule, the operator ID. A representable but unsupported kind (a non-inner join, an
 * optional accumulate, a path or node-ID-list mask key, a GDS mask target, a forced build-to-probe
 * SIP) throws the stable unsupported-plan diagnostic first.
 */
public final class PlanValidator {

  /** Where in the native pass order a plan is validated. */
  public enum Checkpoint {
    /** After every {@code FLATTEN} was stripped: flatness is not checked, flattens are rejected. */
    FLATTEN_FREE,
    /** A plan the planner returns: no rewrite-only shape. */
    PLANNER_OUTPUT,
    /** After flattens were re-inserted by factorization reconstruction. */
    FACTORIZED,
    /**
     * Before a physical mapper consumes the plan. It applies the {@link #FACTORIZED} rules: SIP
     * placement and mask targets are resolved at every checkpoint that admits semi maskers.
     */
    PHYSICAL_MAPPING;

    boolean checksFlatness() {
      return this != FLATTEN_FREE;
    }

    boolean allowsRewriteShape() {
      return this != PLANNER_OUTPUT;
    }
  }

  /**
   * Operator types a valid plan may contain: the planner's, including the primary-key lookup join,
   * plus the SIP rewrite operators and the direct relationship count.
   */
  public static final Set<LogicalOperatorType> REPRESENTABLE =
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
          LogicalOperatorType.SEMI_MASKER,
          LogicalOperatorType.ACCUMULATE,
          LogicalOperatorType.EXPRESSIONS_SCAN,
          LogicalOperatorType.COUNT_REL_TABLE,
          LogicalOperatorType.COUNT_EXTEND_CHAIN,
          LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN,
          LogicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP,
          LogicalOperatorType.RECURSIVE_EXTEND,
          LogicalOperatorType.PATH_PROPERTY_PROBE,
          LogicalOperatorType.UNWIND,
          LogicalOperatorType.UNION_ALL,
          LogicalOperatorType.TABLE_FUNCTION_CALL);

  private static final BoundStatementResult NO_RESULT = new BoundStatementResult(List.of());

  private PlanValidator() {}

  /**
   * Validates the complete plan of {@code statement} at {@code checkpoint}.
   *
   * @throws PlannerInvariantException naming the checkpoint (and operator ID) of a violation
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for an
   *     unsupported statement shape or a representable but unsupported plan kind
   */
  public static void validate(LogicalPlan plan, BoundStatement statement, Checkpoint checkpoint) {
    validate(plan, StatementPlanning.of(statement), checkpoint);
  }

  /** {@link #validate(LogicalPlan, BoundStatement, Checkpoint)} over shared planning inputs. */
  public static void validate(LogicalPlan plan, StatementPlanning planning, Checkpoint checkpoint) {
    List<NormalizedSingleQuery> singles = planning.query().singleQueries();
    if (singles.size() == 1) {
      validate(plan, singles.getFirst(), planning, checkpoint);
      return;
    }
    // A union: the operators of the whole plan, then each arm against its single
    // query.
    validateOperators(plan, checkpoint);
    LogicalOperator.Union union = findUnion(plan.root());
    if (union == null || union.children().size() != singles.size()) {
      throw new PlannerInvariantException(
          checkpoint + ": a plan of " + singles.size() + " single queries has no matching union");
    }
    for (int i = 0; i < singles.size(); i++) {
      validate(
          new LogicalPlan(union.children().get(i), singles.get(i).statementResult()),
          singles.get(i),
          planning,
          checkpoint);
    }
  }

  /** The union under the operators a union plan puts above it: a distinct and its flattens. */
  private static LogicalOperator.Union findUnion(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current != null) {
      if (current instanceof LogicalOperator.Union union) {
        return union;
      }
      current = current.children().size() == 1 ? current.children().getFirst() : null;
    }
    return null;
  }

  /** Validates the plan of one single query, over every part. */
  static void validate(
      LogicalPlan plan,
      NormalizedSingleQuery single,
      StatementPlanning planning,
      Checkpoint checkpoint) {
    validateOperators(plan, checkpoint);
    List<EmptyResult> emptyResults = new ArrayList<>();
    collectEmptyResults(plan.root(), emptyResults);
    Map<String, List<PropertyExpression>> properties = planning.properties(single);
    List<BoundExpression> expectedConjuncts = new ArrayList<>();
    List<BoundExpression> replacedConjuncts = new ArrayList<>();
    Set<String> replacedVariables = new HashSet<>();
    List<QueryGraph> graphs = new ArrayList<>();
    boolean rewrite = checkpoint.allowsRewriteShape();
    // An empty result may replace every part up to the last one whose projection-body predicate
    // folds to false or null, or whose limit is 0: that part's filter or limit and its subtree.
    int replacedParts = rewrite && !emptyResults.isEmpty() ? emptyFoldedParts(single) : 0;
    // A graph of a later part than one that folds empty may share an empty result's scope
    // through a carried node; it is planned over that empty result, not replaced by it.
    int firstEmptyPart =
        rewrite && !emptyResults.isEmpty()
            ? firstEmptyFoldedPart(single, planning.plannings(single))
            : Integer.MAX_VALUE;
    try {
      Set<EmptyResult> standing = Collections.newSetFromMap(new IdentityHashMap<>());
      for (Planner.MatchPlanning match : planning.plannings(single)) {
        BoundMatchClause clause = match.clause();
        List<BoundExpression> clauseConjuncts = new ArrayList<>();
        clause.predicate().ifPresent(p -> clauseConjuncts.addAll(PropertyCollector.splitOnAnd(p)));
        if (match.partIndex() < replacedParts) {
          replacedConjuncts.addAll(clauseConjuncts);
          for (PlanBuilder builder :
              Planner.graphBuilders(match, properties, planning.valueNodes(single))) {
            replacedConjuncts.addAll(builder.conjuncts());
            addVariables(builder.context().graph(), replacedVariables);
          }
          continue;
        }
        boolean foldsEmpty = rewrite && foldsEmpty(clauseConjuncts);
        for (PlanBuilder builder :
            Planner.graphBuilders(match, properties, planning.valueNodes(single))) {
          QueryGraph graph = builder.context().graph();
          EmptyResult empty =
              replacingEmptyResult(
                  graph, emptyResults, foldsEmpty, match.partIndex() > firstEmptyPart);
          if (empty != null) {
            standing.add(empty);
            // The empty result stands for the graph's plan, including its own conjuncts.
            clauseConjuncts.removeAll(builder.conjuncts());
            replacedConjuncts.addAll(builder.conjuncts());
            addVariables(graph, replacedVariables);
          } else {
            graphs.add(graph);
          }
        }
        expectedConjuncts.addAll(clauseConjuncts);
      }
      // A CALL clause's predicate is applied as its conjuncts.
      for (int i = 0; i < single.queryParts().size(); i++) {
        for (BoundReadingClause reading : single.queryParts().get(i).readingClauses()) {
          if (reading instanceof BoundCallClause call && call.predicate().isPresent()) {
            (i < replacedParts ? replacedConjuncts : expectedConjuncts)
                .addAll(PropertyCollector.splitOnAnd(call.predicate().get()));
          }
        }
      }
      // The planner applies a WITH predicate whole; a rewrite may split it into its conjuncts
      // (group-key predicate pushdown), so rewrite checkpoints expect the conjuncts and read a
      // whole predicate as all of them.
      Map<String, List<String>> splitPredicates = new HashMap<>();
      for (int i = 0; i < single.queryParts().size(); i++) {
        NormalizedQueryPart part = single.queryParts().get(i);
        if (part.projectionBodyPredicate().isEmpty()) {
          continue;
        }
        BoundExpression predicate = part.projectionBodyPredicate().get();
        // A replaced part's predicate went with it; the last replaced part's predicate only when
        // it folded (a limit-0 part's filter sits above the limit and stays).
        if (i < replacedParts - 1 || (i == replacedParts - 1 && foldsEmpty(List.of(predicate)))) {
          replacedConjuncts.add(predicate);
          continue;
        }
        if (rewrite) {
          List<BoundExpression> conjuncts = PropertyCollector.splitOnAnd(predicate);
          expectedConjuncts.addAll(conjuncts);
          splitPredicates.put(predicate.uniqueName(), uniqueNames(conjuncts));
        } else {
          expectedConjuncts.add(predicate);
        }
      }
      // One more empty result may stand for the replaced parts.
      int forParts = replacedParts > 0 ? 1 : 0;
      if (emptyResults.size() < standing.size()
          || emptyResults.size() > standing.size() + forParts) {
        throw new PlannerInvariantException(
            "an EMPTY_RESULT stands for no query graph of the statement");
      }
      requireCoverage(plan.root(), graphs);
      if (rewrite) {
        requireRewrittenConjuncts(
            plan.root(),
            expectedConjuncts,
            replacedConjuncts,
            !emptyResults.isEmpty(),
            replacedVariables,
            splitPredicates);
      } else {
        requireSameConjuncts(plan.root(), expectedConjuncts);
        requirePredicatesAboveProjections(plan.root(), single);
      }
      requireResultColumns(plan.root(), plan.result());
    } catch (PlannerInvariantException e) {
      throw new PlannerInvariantException(checkpoint + " checkpoint: " + e.getMessage());
    }
  }

  /**
   * Native {@code planQueryPart} appends a part's projection-body predicate as a filter directly
   * above the part's projection body, so the filter's input, below any flatten, is the body's last
   * operator as {@code planProjectionBody} appends it: its projection or distinct, or, when the
   * body has {@code SKIP} or {@code LIMIT}, the limit over them. The predicate then filters the
   * rows the limit kept.
   */
  private static void requirePredicatesAboveProjections(
      LogicalOperator root, NormalizedSingleQuery single) {
    Map<String, BoundProjectionBody> predicates = new HashMap<>();
    for (NormalizedQueryPart part : single.queryParts()) {
      part.projectionBodyPredicate()
          .ifPresent(p -> predicates.put(p.uniqueName(), part.projectionBody()));
    }
    if (predicates.isEmpty()) {
      return;
    }
    List<LogicalOperator> pending = new ArrayList<>(List.of(root));
    while (!pending.isEmpty()) {
      LogicalOperator operator = pending.removeLast();
      if (operator instanceof Filter filter
          && predicates.containsKey(filter.predicate().uniqueName())) {
        if (!endsProjectionBody(filter.child(), predicates.get(filter.predicate().uniqueName()))) {
          throw new PlannerInvariantException(
              "the WITH predicate "
                  + filter.predicate().uniqueName()
                  + " is not applied directly above its part's projection");
        }
      }
      pending.addAll(operator.children());
    }
  }

  /**
   * Whether {@code operator}, below any flatten, is the last operator of {@code body}'s plan: the
   * limit over a multiplicity reducer when the body has {@code SKIP} or {@code LIMIT}, over the
   * distinct when it is {@code DISTINCT} without {@code ORDER BY}, else over its projection.
   */
  private static boolean endsProjectionBody(LogicalOperator operator, BoundProjectionBody body) {
    LogicalOperator input = belowSubqueryJoins(operator);
    if (body.skip().isPresent() || body.limit().isPresent()) {
      if (!(input instanceof Limit limit
          && belowFlattens(limit.child()) instanceof MultiplicityReducer reducer)) {
        return false;
      }
      input = belowFlattens(reducer.child());
    }
    if (body.distinct() && body.orderByExpressions().isEmpty()) {
      return input instanceof Distinct;
    }
    return input instanceof Projection;
  }

  /**
   * {@code operator} below flattens and the joins of the subqueries a predicate contains, which
   * native {@code appendFilter} plans on the predicate's input before the filter: their probe
   * sides, below a correlated subquery's accumulate.
   */
  private static LogicalOperator belowSubqueryJoins(LogicalOperator operator) {
    LogicalOperator input = belowFlattens(operator);
    while (Subqueries.isSubqueryJoin(input)) {
      input = belowFlattens(input.children().getFirst());
      if (input instanceof Accumulate accumulate) {
        input = belowFlattens(accumulate.child());
      }
    }
    return input;
  }

  private static LogicalOperator belowFlattens(LogicalOperator operator) {
    LogicalOperator input = operator;
    while (input instanceof Flatten flatten) {
      input = flatten.child();
    }
    return input;
  }

  /**
   * The planner-output operator rules plus coverage and conjunct placement of one query graph's
   * plan, used for enumerated and assembled graph plans. A graph that binds no table plans to an
   * empty result, which covers nothing.
   */
  static void validateGraphPlan(
      LogicalOperator plan, QueryGraph graph, List<BoundExpression> conjuncts) {
    // A correlated leg's graph plan reads an accumulate of the plan around it.
    validateOperators(new LogicalPlan(plan, NO_RESULT), Checkpoint.PLANNER_OUTPUT, false);
    try {
      List<EmptyResult> emptyResults = new ArrayList<>();
      collectEmptyResults(plan, emptyResults);
      if (!emptyResults.isEmpty()) {
        if (!(plan instanceof EmptyResult) || !replacedByEmptyResult(graph, emptyResults)) {
          throw new PlannerInvariantException(
              "an EMPTY_RESULT may only replace the whole plan of its query graph");
        }
        return;
      }
      requireCoverage(plan, List.of(graph));
      requireSameConjuncts(plan, conjuncts);
    } catch (PlannerInvariantException e) {
      throw new PlannerInvariantException(
          Checkpoint.PLANNER_OUTPUT + " checkpoint: " + e.getMessage());
    }
  }

  // Per-operator rules.

  static void validateOperators(LogicalPlan plan, Checkpoint checkpoint) {
    validateOperators(plan, checkpoint, true);
  }

  private static void validateOperators(
      LogicalPlan plan, Checkpoint checkpoint, boolean completePlan) {
    List<LogicalOperator> operators = plan.operators();
    for (LogicalOperator operator : operators) {
      requireSupportedKind(operator);
    }
    if (completePlan) {
      CorrelatedScans.link(plan.root());
    }
    Set<LogicalOperator> plannerAccumulates = plannerAccumulates(operators);
    if (!checkpoint.allowsRewriteShape() && plan.estimates().isPresent()) {
      throw new PlannerInvariantException(
          checkpoint + " checkpoint: the plan carries estimates, a rewrite-only shape");
    }
    Set<String> filtered = new HashSet<>();
    for (LogicalOperator operator : operators) {
      if (operator instanceof Filter filter) {
        filtered.add(filter.predicate().uniqueName());
      }
    }
    for (int id = 0; id < operators.size(); id++) {
      LogicalOperator operator = operators.get(id);
      try {
        checkOperator(plan, id, operator, checkpoint, filtered, plannerAccumulates);
      } catch (PlannerInvariantException e) {
        throw new PlannerInvariantException(
            checkpoint
                + " checkpoint, operator #"
                + id
                + " "
                + operator.type()
                + ": "
                + e.getMessage());
      }
    }
  }

  /** Representable kinds this prototype cannot execute fail as unsupported features. */
  private static void requireSupportedKind(LogicalOperator operator) {
    if (!REPRESENTABLE.contains(operator.type())) {
      throw UnsupportedPlans.reject(Planner.construct(operator.type()));
    }
    switch (operator) {
      // Every native join type is supported.
      case HashJoin join -> requireSupportedSip(join.sipInfo());
      case Intersect intersect -> requireSupportedSip(intersect.sipInfo());
      // A logical accumulate carries no mark, so the marked accumulates native MERGE plans are
      // unrepresentable; REGULAR and OPTIONAL_ are both supported.
      case Accumulate _ -> {}
      case SemiMasker masker -> {
        if (masker.keyType() != SemiMaskKeyType.NODE) {
          throw UnsupportedPlans.reject(masker.keyType() + " semi-mask key");
        }
        if (masker.targetType() != SemiMaskTargetType.SCAN_NODE
            && masker.targetType() != SemiMaskTargetType.EXTEND_NBR_NODE
            && masker.targetType() != SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE
            && masker.targetType() != SemiMaskTargetType.RECURSIVE_EXTEND_OUTPUT_NODE
            && masker.targetType() != SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE) {
          throw UnsupportedPlans.reject(masker.targetType() + " semi-mask target");
        }
      }
      case ScanNodeTable _ -> {}
      case Extend _,
          RecursiveExtend _,
          PathPropertyProbe _,
          NodeLabelFilter _,
          LogicalOperator.Unwind _,
          Flatten _,
          Filter _,
          Projection _,
          Aggregate _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          Limit _,
          LogicalOperator.Union _,
          CrossProduct _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          QueryPrimaryKeyLookup _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ -> {}
    }
  }

  private static void requireSupportedSip(SipInfo sip) {
    if (sip.direction() == SipDirection.FORCE_BUILD_TO_PROBE) {
      throw UnsupportedPlans.reject("forced build-to-probe SIP");
    }
  }

  /**
   * The accumulates the planner itself emits for optional matches and subqueries: every {@code
   * OPTIONAL_} accumulate, and the {@code REGULAR} accumulate on the probe side of a correlated
   * leg's left, mark or count join, or of an inner join whose build side reads it through an
   * expressions scan (a seeded chain).
   */
  private static Set<LogicalOperator> plannerAccumulates(List<LogicalOperator> operators) {
    Set<LogicalOperator> result = Collections.newSetFromMap(new IdentityHashMap<>());
    for (LogicalOperator operator : operators) {
      if (operator instanceof Accumulate accumulate
          && accumulate.accumulateType() == AccumulateType.OPTIONAL_) {
        result.add(accumulate);
      }
      if (operator instanceof HashJoin join
          && (join.joinType() != JoinType.INNER || readsExpressionsScan(join.build()))
          && CorrelatedScans.outerAccumulate(join) != null) {
        result.add(CorrelatedScans.outerAccumulate(join));
      }
    }
    return result;
  }

  private static boolean readsExpressionsScan(LogicalOperator operator) {
    if (operator instanceof ExpressionsScan) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (readsExpressionsScan(child)) {
        return true;
      }
    }
    return false;
  }

  private static void checkOperator(
      LogicalPlan plan,
      int id,
      LogicalOperator operator,
      Checkpoint checkpoint,
      Set<String> filtered,
      Set<LogicalOperator> plannerAccumulates) {
    if (!checkpoint.allowsRewriteShape()
        && rewriteShape(operator)
        && !plannerAccumulates.contains(operator)) {
      throw new PlannerInvariantException("rewrite-only shape in planner output");
    }
    switch (operator) {
      case ScanNodeTable scan -> {
        scan.primaryKeyScan().ifPresent(primaryKey -> checkPrimaryKeyScan(scan, primaryKey));
        checkPrimaryKeyWindows(scan);
        checkPushedPredicates(scan.pushedPredicates(), scan.properties(), filtered);
      }
      case Extend extend -> {
        requireInScope(extend.child().schema(), extend.boundNode().internalId());
        checkPushedPredicates(extend.pushedPredicates(), extend.properties(), filtered);
      }
      case RecursiveExtend extend -> checkRecursiveExtend(extend);
      case PathPropertyProbe probe -> checkPathPropertyProbe(probe);
      case NodeLabelFilter filter -> requireInScope(filter.child().schema(), filter.nodeId());
      case Flatten flatten -> {
        if (checkpoint == Checkpoint.FLATTEN_FREE) {
          throw new PlannerInvariantException("FLATTEN in a flatten-free plan");
        }
        if (flatten.child().schema().group(flatten.groupPos()).flat()) {
          throw new PlannerInvariantException(
              "FLATTEN of the already flat group " + flatten.groupPos());
        }
      }
      case Filter filter -> requireEvaluable(filter.child().schema(), filter.predicate());
      case LogicalOperator.Unwind unwind -> requireEvaluable(unwind.child().schema(), unwind.in());
      case Projection projection -> {
        for (BoundExpression expression : projection.expressions()) {
          requireEvaluable(projection.child().schema(), expression);
        }
      }
      case Aggregate aggregate -> {
        Schema child = aggregate.child().schema();
        for (BoundExpression key : aggregate.keys()) {
          requireEvaluable(child, key);
        }
        for (BoundExpression payload : aggregate.payloads()) {
          requireEvaluable(child, payload);
        }
        for (AggregateFunctionExpression function : aggregate.aggregates()) {
          for (BoundExpression input : function.children()) {
            requireEvaluable(child, input);
          }
        }
      }
      case Distinct distinct -> {
        for (BoundExpression key : distinct.keys()) {
          requireEvaluable(distinct.child().schema(), key);
        }
        for (BoundExpression payload : distinct.payloads()) {
          requireEvaluable(distinct.child().schema(), payload);
        }
        // Native LimitPushDownOptimizer never caps a distinct with SKIP alone.
        if (distinct.skip().isPresent() && distinct.limit().isEmpty()) {
          throw new PlannerInvariantException("DISTINCT carries SKIP without LIMIT");
        }
      }
      case OrderBy orderBy -> {
        for (BoundExpression key : orderBy.keys()) {
          requireEvaluable(orderBy.child().schema(), key);
        }
        // Native TopKOptimizer folds a skip only together with a limit.
        if (orderBy.skip().isPresent() && orderBy.limit().isEmpty()) {
          throw new PlannerInvariantException("ORDER_BY carries SKIP without LIMIT");
        }
      }
      case Limit limit -> requireNoTopKBelow(limit);
      case HashJoin join -> {
        for (PropertyExpression key : join.joinNodeIds()) {
          requireInScope(join.probe().schema(), key);
          requireInScope(join.build().schema(), key);
        }
        if (!isSolvedCorrelatedLeg(join)) {
          checkSip(join.sipInfo(), join.probe(), List.of(join.build()), false);
        }
      }
      case Intersect intersect -> {
        if (intersect.builds().size() != intersect.keyNodeIds().size()) {
          throw new PlannerInvariantException("INTERSECT needs one build per key node");
        }
        for (int i = 0; i < intersect.builds().size(); i++) {
          PropertyExpression key = intersect.keyNodeIds().get(i);
          Schema build = intersect.builds().get(i).schema();
          requireInScope(intersect.probe().schema(), key);
          requireInScope(build, key);
          requireInScope(build, intersect.intersectNodeId());
        }
        checkSip(intersect.sipInfo(), intersect.probe(), intersect.builds(), true);
      }
      case SemiMasker masker -> {
        requireInScope(masker.child().schema(), masker.key());
        checkMaskTargets(plan, id, masker);
      }
      case QueryPrimaryKeyLookup lookup -> checkQueryPrimaryKeyLookup(lookup);
      case MultiplicityReducer _,
          LogicalOperator.Union _,
          CrossProduct _,
          Accumulate _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ -> {}
    }
    if (checkpoint.checksFlatness()) {
      List<LogicalOperator> children = operator.children();
      for (int i = 0; i < children.size(); i++) {
        SortedSet<Integer> unflat =
            FlattenRules.childFlattens(operator, i, children.get(i).schema());
        if (!unflat.isEmpty()) {
          throw new PlannerInvariantException(
              "child " + i + " requires flat factorization groups " + unflat);
        }
      }
    }
  }

  /** The fields and operators only a rewrite introduces. */
  private static boolean rewriteShape(LogicalOperator operator) {
    return switch (operator) {
      // The node-predicate masker is part of the planner's recursive-extend plan; every other
      // masker is a rewrite.
      case SemiMasker masker ->
          masker.targetType() != SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE;
      case Accumulate ignored -> true;
      case CountRelTable ignored -> true;
      case CountExtendChain ignored -> true;
      case CountAntiEdgeChain ignored -> true;
      case HashJoin join -> !plannerSip(join.sipInfo(), SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD);
      case Intersect intersect -> !plannerSip(intersect.sipInfo(), SemiMaskPosition.PROHIBIT);
      case ScanNodeTable scan ->
          scan.scanType() != ScanNodeTableType.SCAN || !scan.pushedPredicates().isEmpty();
      case Extend extend -> !extend.pushedPredicates().isEmpty();
      case OrderBy orderBy -> orderBy.skip().isPresent() || orderBy.limit().isPresent();
      case Distinct distinct -> distinct.skip().isPresent() || distinct.limit().isPresent();
      case RecursiveExtend extend ->
          extend.limit().isPresent() || extend.inputNodeMasked() || extend.outputNodeMasked();
      case PathPropertyProbe _ -> false;
      case NodeLabelFilter _,
          LogicalOperator.Unwind _,
          Flatten _,
          Filter _,
          Projection _,
          Aggregate _,
          MultiplicityReducer _,
          Limit _,
          LogicalOperator.Union _,
          CrossProduct _,
          QueryPrimaryKeyLookup _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ ->
          false;
    };
  }

  /**
   * Native {@code LogicalRecursiveExtend}: its only child is the node-predicate semi-mask plan,
   * rooted at the {@code RECURSIVE_EXTEND_PATH_NODE} masker over a scan and filter of the recursive
   * node's tables. An applied time-respecting condition replaces path tracking: its extend is a
   * walk without a node predicate that tracks no path.
   */
  private static void checkRecursiveExtend(RecursiveExtend extend) {
    if (extend.timeRespectingApplied()
        && (extend.trackPath()
            || extend.recursive().nodePredicate().isPresent()
            || extend.recursive().semantic()
                != io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic.WALK)) {
      throw new PlannerInvariantException(
          "RECURSIVE_EXTEND with an applied time-respecting condition must be an untracked walk");
    }
    if (extend.nodePredicateChild().isEmpty() != extend.recursive().nodePredicate().isEmpty()) {
      throw new PlannerInvariantException(
          "RECURSIVE_EXTEND has a node-predicate child exactly when its pattern has one");
    }
    if (extend.nodePredicateChild().isEmpty()) {
      return;
    }
    LogicalOperator child = extend.nodePredicateChild().get();
    if (!(child instanceof SemiMasker masker)
        || masker.targetType() != SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE
        || !masker.key().equals(extend.recursive().node().internalId())) {
      throw new PlannerInvariantException(
          "RECURSIVE_EXTEND's child is not its path-node semi masker");
    }
  }

  /**
   * Native {@code LogicalPathPropertyProbe}: its first child is a path-tracking recursive extend of
   * the same relationship, with the element ID columns in scope; a node build side is present
   * exactly when the node value has a property field and keys by the intermediate node's {@code
   * _ID}; a relationship build side exactly when the relationship value has a field beyond its base
   * fields and keys by the relationship's {@code _ID}.
   */
  private static void checkPathPropertyProbe(PathPropertyProbe probe) {
    if (!(probe.child() instanceof RecursiveExtend extend)
        || !extend.trackPath()
        || !extend.rel().uniqueName().equals(probe.rel().uniqueName())) {
      throw new PlannerInvariantException(
          "PATH_PROPERTY_PROBE's child is not the path-tracking extend of "
              + probe.rel().uniqueName());
    }
    requireInScope(probe.child().schema(), probe.pathNodeIds());
    requireInScope(probe.child().schema(), probe.pathRelIds());
    RecursiveInfo info = probe.recursive();
    if (probe.nodeBuild().isPresent() == info.nodeProperties().isEmpty()) {
      throw new PlannerInvariantException(
          "PATH_PROPERTY_PROBE has a node build side exactly when the node value has properties");
    }
    // An undirected pattern's build side also orients each relationship by its stored source.
    if (probe.relBuild().isPresent()
        != (!info.relProperties().isEmpty() || probe.rel().undirected())) {
      throw new PlannerInvariantException(
          "PATH_PROPERTY_PROBE has a relationship build side exactly when the relationship value"
              + " has properties or the pattern is undirected");
    }
    probe.nodeBuild().ifPresent(build -> requireInScope(build.schema(), info.node().internalId()));
    probe.relBuild().ifPresent(build -> requireInScope(build.schema(), info.rel().internalId()));
    if (!probe.pathMaskTables().isEmpty()) {
      Set<Long> targetTables = new TreeSet<>();
      for (ScanNodeTable scan : probe.pathMaskTargets()) {
        targetTables.addAll(scan.tableIds());
      }
      if (!new ArrayList<>(targetTables).equals(probe.pathMaskTables())) {
        throw new PlannerInvariantException(
            "PATH_PROPERTY_PROBE's path mask tables "
                + probe.pathMaskTables()
                + " are not the sorted tables "
                + targetTables
                + " of its build sides' scans of the recursive node");
      }
    }
  }

  /**
   * Native {@code appendHashJoin}/{@code appendIntersect} prohibit SIP when the probe side is much
   * larger than a build side ({@code SIP_RATIO}); that prohibition is planner output.
   */
  private static boolean plannerSip(SipInfo sip, SemiMaskPosition prohibition) {
    return sip.equals(SipInfo.NONE)
        || sip.equals(new SipInfo(prohibition, SipDependency.NONE, SipDirection.NONE));
  }

  /**
   * Whether {@code expression} reads only inputs in {@code schema}. A query parameter reads no
   * input; native's {@code Schema::evaluable}, which placement decisions use, still treats it as
   * unevaluable, so only this check accepts it.
   */
  static boolean evaluable(Schema schema, BoundExpression expression) {
    return schema.evaluableWithParameters(expression);
  }

  private static void requireEvaluable(Schema schema, BoundExpression expression) {
    if (!evaluable(schema, expression)) {
      throw new PlannerInvariantException(
          "consumes " + expression.uniqueName() + " outside its input scope");
    }
  }

  private static void requireInScope(Schema schema, BoundExpression expression) {
    if (!schema.inScope(expression)) {
      throw new PlannerInvariantException(
          "requires " + expression.uniqueName() + " in its input scope");
    }
  }

  /** A top-k order-by already applies the limit that native {@code TopKOptimizer} folded. */
  private static void requireNoTopKBelow(Limit limit) {
    LogicalOperator current = limit.child();
    while (current instanceof MultiplicityReducer || current instanceof Projection) {
      current = current.children().getFirst();
    }
    if (current instanceof OrderBy orderBy && orderBy.topK()) {
      throw new PlannerInvariantException("LIMIT remains above a top-k ORDER_BY");
    }
  }

  /**
   * A correlated optional leg after native {@code CorrelatedSubqueryUnnestSolver}: its SIP orders
   * the pipelines (the build side reads the probe's accumulate) and places no semi masker; its
   * position stays {@code NONE} or the planner's prohibition.
   */
  private static boolean isSolvedCorrelatedLeg(HashJoin join) {
    SipInfo sip = join.sipInfo();
    return CorrelatedScans.outerAccumulate(join) != null
        && sip.dependency() == SipDependency.BUILD_DEPENDS_ON_PROBE
        && sip.direction() == SipDirection.PROBE_TO_BUILD
        && (sip.position() == SemiMaskPosition.NONE
            || sip.position() == SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD);
  }

  /**
   * Native placements: maskers on a build root, or under an accumulated probe root, each possibly
   * below the flattens factorization appends. A hash join has one build; a {@code v0.22.1}
   * intersection marked build-to-probe carries maskers on at least one of its builds.
   */
  private static void checkSip(
      SipInfo sip, LogicalOperator probe, List<LogicalOperator> builds, boolean intersect) {
    switch (sip.position()) {
      case NONE, PROHIBIT, PROHIBIT_PROBE_TO_BUILD -> {
        if (sip.dependency() != SipDependency.NONE || sip.direction() != SipDirection.NONE) {
          throw new PlannerInvariantException("SIP " + sip.render() + " passes no information");
        }
      }
      case ON_BUILD -> {
        if (!sip.equals(SipInfo.BUILD_TO_PROBE)) {
          throw new PlannerInvariantException("SIP " + sip.render() + " is not a native form");
        }
        boolean masked = false;
        for (LogicalOperator build : builds) {
          masked |= SemiMaskTargets.belowFlattens(build) instanceof SemiMasker;
        }
        if (!masked) {
          throw new PlannerInvariantException(
              "SIP ON_BUILD without a semi masker on " + (intersect ? "any build" : "the build"));
        }
      }
      case ON_PROBE -> {
        if (!sip.equals(SipInfo.PROBE_TO_BUILD)) {
          throw new PlannerInvariantException("SIP " + sip.render() + " is not a native form");
        }
        if (!(SemiMaskTargets.belowFlattens(probe) instanceof Accumulate accumulate)
            || !(accumulate.child() instanceof SemiMasker)) {
          throw new PlannerInvariantException(
              "SIP ON_PROBE without an accumulated semi masker on the probe");
        }
      }
    }
  }

  private static void checkMaskTargets(LogicalPlan plan, int maskerId, SemiMasker masker) {
    List<Integer> targets = SemiMaskTargets.resolve(plan, maskerId);
    if (targets.isEmpty()) {
      throw new PlannerInvariantException(
          "SEMI_MASKER on " + masker.key().uniqueName() + " has no " + masker.targetType());
    }
    Set<Long> maskTables = new TreeSet<>(masker.nodeTableIds());
    for (int target : targets) {
      Set<Long> targetTables =
          switch (plan.operator(target)) {
            case ScanNodeTable scan -> new TreeSet<>(scan.tableIds());
            case Extend extend -> new TreeSet<>(PlanBuilder.tableIds(extend.nbrNode().entries()));
            case RecursiveExtend extend -> recursiveExtendTables(extend, masker.targetType());
            case PathPropertyProbe _,
                NodeLabelFilter _,
                LogicalOperator.Unwind _,
                Flatten _,
                Filter _,
                Projection _,
                Aggregate _,
                Distinct _,
                OrderBy _,
                MultiplicityReducer _,
                Limit _,
                HashJoin _,
                Intersect _,
                LogicalOperator.Union _,
                CrossProduct _,
                SemiMasker _,
                Accumulate _,
                CountRelTable _,
                CountExtendChain _,
                CountAntiEdgeChain _,
                QueryPrimaryKeyLookup _,
                DummyScan _,
                TableFunctionCall _,
                ExpressionsScan _,
                EmptyResult _ ->
                throw new PlannerInvariantException("unexpected mask target");
          };
      if (!targetTables.equals(maskTables)) {
        throw new PlannerInvariantException(
            "SEMI_MASKER tables " + maskTables + " differ from target tables " + targetTables);
      }
      if (plan.operator(target) instanceof RecursiveExtend extend) {
        checkRecursiveMaskFlag(masker, extend);
      }
    }
  }

  /** The tables a recursive-extend target contributes for the masker's target type. */
  private static TreeSet<Long> recursiveExtendTables(
      RecursiveExtend extend, SemiMaskTargetType targetType) {
    return switch (targetType) {
      case RECURSIVE_EXTEND_INPUT_NODE ->
          new TreeSet<>(PlanBuilder.tableIds(extend.boundNode().entries()));
      case RECURSIVE_EXTEND_OUTPUT_NODE ->
          new TreeSet<>(PlanBuilder.tableIds(extend.nbrNode().entries()));
      case RECURSIVE_EXTEND_PATH_NODE ->
          new TreeSet<>(PlanBuilder.tableIds(extend.recursive().node().entries()));
      case SCAN_NODE, EXTEND_NBR_NODE, GDS_GRAPH_NODE ->
          throw new PlannerInvariantException("unexpected mask target");
    };
  }

  /** Native sets the extend's mask flag exactly when a masker targets it. */
  private static void checkRecursiveMaskFlag(SemiMasker masker, RecursiveExtend extend) {
    switch (masker.targetType()) {
      case RECURSIVE_EXTEND_INPUT_NODE -> {
        if (!extend.inputNodeMasked()) {
          throw new PlannerInvariantException(
              "RECURSIVE_EXTEND bound node is masked but not marked input-masked");
        }
      }
      case RECURSIVE_EXTEND_OUTPUT_NODE -> {
        if (!extend.outputNodeMasked()) {
          throw new PlannerInvariantException(
              "RECURSIVE_EXTEND neighbour node is masked but not marked output-masked");
        }
      }
      case RECURSIVE_EXTEND_PATH_NODE -> {
        if (extend.nodePredicateChild().isEmpty()) {
          throw new PlannerInvariantException(
              "RECURSIVE_EXTEND path node is masked without a node-predicate child");
        }
      }
      case SCAN_NODE, EXTEND_NBR_NODE, GDS_GRAPH_NODE ->
          throw new PlannerInvariantException("unexpected mask target");
    }
  }

  /**
   * Native {@code tryPlanLookupJoin}: the key is the node's internal ID bound by the outer side,
   * and the lookup fetches only properties of the node's table that the outer side lacks. A value
   * lookup's key is evaluable over the outer side (its schema checks that).
   */
  private static void checkQueryPrimaryKeyLookup(QueryPrimaryKeyLookup lookup) {
    Schema child = lookup.child().schema();
    if (!lookup.bindsNode()) {
      requireInScope(child, lookup.key());
    }
    for (PropertyExpression property : lookup.properties()) {
      if (child.inScope(property)) {
        throw new PlannerInvariantException(
            "fetches " + property.uniqueName() + ", which its outer side already binds");
      }
      if (!property.existsIn(lookup.tableId())) {
        throw new PlannerInvariantException(
            "fetches " + property.uniqueName() + ", not a property of table " + lookup.tableId());
      }
    }
  }

  /** Key windows only on a full scan of several tables whose key is each table's primary key. */
  private static void checkPrimaryKeyWindows(ScanNodeTable scan) {
    for (PhysicalAlternative alternative : scan.alternatives()) {
      if (!(alternative instanceof PrimaryKeyWindows windows)) {
        continue;
      }
      PropertyExpression key = windows.key();
      boolean everyTable = key.infos().size() == scan.tableIds().size();
      for (var info : key.infos()) {
        everyTable &= info.exists() && info.primaryKey();
      }
      if (scan.scanType() != ScanNodeTableType.SCAN
          || scan.tableIds().size() < 2
          || !key.variableUniqueName().equals(scan.node().uniqueName())
          || !everyTable) {
        throw new PlannerInvariantException(
            "PrimaryKeyWindows key " + key.uniqueName() + " is not the primary key of every table");
      }
    }
  }

  /** A single-table primary-key equality with a non-null constant, its candidate consumed. */
  private static void checkPrimaryKeyScan(ScanNodeTable scan, PrimaryKeyScan primaryKey) {
    PropertyExpression key = primaryKey.key();
    if (scan.tableIds().size() != 1) {
      throw new PlannerInvariantException(primaryKey.scanType() + " of a multi-table node");
    }
    if (primaryKey.secondary()) {
      // A secondary index covers a stored non-primary-key property of the node.
      if (!key.variableUniqueName().equals(scan.node().uniqueName())
          || key.infos().isEmpty()
          || key.infos().getFirst().primaryKey()) {
        throw new PlannerInvariantException(
            "SECONDARY_INDEX_SCAN key " + key.uniqueName() + " is not a non-key node property");
      }
      if (!PhysicalAlternative.isLookupKey(primaryKey.value())) {
        throw new PlannerInvariantException(
            "SECONDARY_INDEX_SCAN value " + primaryKey.value().uniqueName() + " is not a constant");
      }
      return;
    }
    if (!key.variableUniqueName().equals(scan.node().uniqueName())
        || key.infos().isEmpty()
        || !key.infos().getFirst().primaryKey()) {
      throw new PlannerInvariantException(
          "PRIMARY_KEY_SCAN key " + key.uniqueName() + " is not the node's primary key");
    }
    if (!PhysicalAlternative.isLookupKey(primaryKey.value())) {
      throw new PlannerInvariantException(
          "PRIMARY_KEY_SCAN value " + primaryKey.value().uniqueName() + " is not a constant");
    }
    for (PhysicalAlternative alternative : scan.alternatives()) {
      if (alternative instanceof PrimaryKeyLookupCandidate) {
        throw new PlannerInvariantException(
            "PRIMARY_KEY_SCAN keeps the primary-key lookup candidate it replaced");
      }
    }
  }

  /** Native {@code ColumnPredicateUtil::tryConvert} forms over the operator's own properties. */
  private static void checkPushedPredicates(
      List<PushedPredicate> pushed, List<PropertyExpression> properties, Set<String> filtered) {
    for (PushedPredicate predicate : pushed) {
      if (!properties.contains(predicate.property())) {
        throw new PlannerInvariantException(
            "pushed predicate on "
                + predicate.property().uniqueName()
                + ", not a scanned property");
      }
      if (!PredicateForms.isColumnPredicate(predicate.property(), predicate.conjunct())) {
        throw new PlannerInvariantException(
            "pushed predicate " + predicate.conjunct().render() + " is not a column predicate");
      }
      if (!filtered.contains(predicate.conjunct().uniqueName())) {
        throw new PlannerInvariantException(
            "pushed predicate " + predicate.conjunct().render() + " is applied by no filter");
      }
    }
  }

  // Whole-plan rules.

  private static void requireCoverage(LogicalOperator root, List<QueryGraph> graphs) {
    Map<String, Integer> extendedRels = new HashMap<>();
    walk(root, extendedRels, new ArrayList<>());
    Set<String> boundNodes = boundNodes(root);
    for (QueryGraph graph : graphs) {
      for (RelExpression rel : graph.rels()) {
        int count = extendedRels.getOrDefault(rel.uniqueName(), 0);
        if (count != 1) {
          throw new PlannerInvariantException(
              "relationship " + rel.uniqueName() + " is extended " + count + " times");
        }
      }
      for (NodeExpression node : graph.nodes()) {
        if (!boundNodes.contains(node.uniqueName())) {
          throw new PlannerInvariantException("node " + node.uniqueName() + " is never bound");
        }
      }
    }
  }

  /**
   * The nodes {@code operator} binds, each exactly once. Join build sides contribute only the nodes
   * that are not join keys, since a key node is re-bound to the probe side's binding.
   */
  private static Set<String> nodeNames(List<NodeExpression> nodes) {
    Set<String> result = new LinkedHashSet<>();
    for (NodeExpression node : nodes) {
      addOnce(result, List.of(node.uniqueName()));
    }
    return result;
  }

  private static Set<String> boundNodes(LogicalOperator operator) {
    return switch (operator) {
      case ScanNodeTable scan -> new LinkedHashSet<>(List.of(scan.node().uniqueName()));
      case CountRelTable count ->
          new LinkedHashSet<>(
              List.of(count.boundNode().uniqueName(), count.nbrNode().uniqueName()));
      case CountExtendChain chain -> nodeNames(chain.nodes());
      case CountAntiEdgeChain chain -> nodeNames(chain.nodes());
      case EmptyResult empty -> {
        // An empty result stands for the bindings of the plan it replaced.
        Set<String> result = new LinkedHashSet<>();
        for (BoundExpression expression : empty.schema().expressionsInScope()) {
          if (expression instanceof PropertyExpression property && property.isInternalId()) {
            result.add(property.variableUniqueName());
          }
        }
        yield result;
      }
      case Extend extend -> {
        Set<String> result = boundNodes(extend.child());
        addOnce(result, List.of(extend.nbrNode().uniqueName()));
        yield result;
      }
      case RecursiveExtend extend -> {
        // The extend is the probe side of a join keyed on its bound node, so it binds both
        // endpoints; the bound node's binding comes from the join build side.
        Set<String> result = new LinkedHashSet<>();
        result.add(extend.boundNode().uniqueName());
        result.add(extend.nbrNode().uniqueName());
        yield result;
      }
      // The build sides bind their own scans, which never reach the probe's output.
      case PathPropertyProbe probe -> boundNodes(probe.child());
      // A subquery's build side binds its own nodes, which never reach the join's output.
      case HashJoin join when Subqueries.isSubqueryJoin(join) -> boundNodes(join.probe());
      case HashJoin join -> {
        Set<String> result = boundNodes(join.probe());
        Set<String> build = boundNodes(join.build());
        for (PropertyExpression key : join.joinNodeIds()) {
          requireKeyBound(build, key, "HASH_JOIN build");
          requireKeyBound(result, key, "HASH_JOIN probe");
          build.remove(key.variableUniqueName());
        }
        addOnce(result, build);
        yield result;
      }
      case Intersect intersect -> {
        Set<String> result = boundNodes(intersect.probe());
        String intersectNode = intersect.intersectNodeId().variableUniqueName();
        for (int i = 0; i < intersect.builds().size(); i++) {
          PropertyExpression key = intersect.keyNodeIds().get(i);
          Set<String> build = boundNodes(intersect.builds().get(i));
          requireKeyBound(build, key, "INTERSECT build");
          requireKeyBound(result, key, "INTERSECT probe");
          requireKeyBound(build, intersect.intersectNodeId(), "INTERSECT build");
          build.remove(key.variableUniqueName());
          build.remove(intersectNode);
          addOnce(result, build);
        }
        addOnce(result, List.of(intersectNode));
        yield result;
      }
      case ExpressionsScan scan -> {
        // A correlated leg rebinds the outer nodes whose internal IDs it reads back.
        Set<String> result = new LinkedHashSet<>();
        for (BoundExpression expression : scan.expressions()) {
          if (expression instanceof PropertyExpression property && property.isInternalId()) {
            result.add(property.variableUniqueName());
          }
        }
        yield result;
      }
      case QueryPrimaryKeyLookup lookup -> {
        Set<String> result = boundNodes(lookup.child());
        if (lookup.bindsNode()) {
          // A value lookup binds its node.
          addOnce(result, List.of(lookup.node().uniqueName()));
        } else {
          // The key node is the outer side's binding; the lookup only fetches its properties.
          requireKeyBound(
              result, lookup.node().internalId(), "QUERY_PRIMARY_KEY_LOOKUP outer side");
        }
        yield result;
      }
      case LogicalOperator.Unwind unwind -> {
        // An unwound collect(n) list binds the query node a later pattern uses.
        Set<String> result = boundNodes(unwind.child());
        if (!unwind.fields().isEmpty()) {
          addOnce(result, List.of(unwind.fields().getFirst().variableUniqueName()));
        }
        yield result;
      }
      case NodeLabelFilter _,
          Flatten _,
          Filter _,
          Projection _,
          Aggregate _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          Limit _,
          LogicalOperator.Union _,
          CrossProduct _,
          SemiMasker _,
          Accumulate _,
          DummyScan _,
          TableFunctionCall _ -> {
        Set<String> result = new LinkedHashSet<>();
        for (LogicalOperator child : Subqueries.statementChildren(operator)) {
          addOnce(result, boundNodes(child));
        }
        yield result;
      }
    };
  }

  private static void addOnce(Set<String> bound, Iterable<String> nodes) {
    for (String node : nodes) {
      if (!bound.add(node)) {
        throw new PlannerInvariantException("node " + node + " is bound more than once");
      }
    }
  }

  private static void requireKeyBound(Set<String> bound, PropertyExpression key, String side) {
    if (!bound.contains(key.variableUniqueName())) {
      throw new PlannerInvariantException(
          side + " does not bind its key node " + key.variableUniqueName());
    }
  }

  /**
   * Filters, chosen primary-key scans and value lookups apply every expected conjunct exactly once.
   * A primary-key scan applies {@code key = value} in either operand order, a value lookup its
   * node's {@code pk = key}; pushed predicates apply nothing.
   */
  private static void requireSameConjuncts(LogicalOperator root, List<BoundExpression> expected) {
    List<BoundExpression> filters = new ArrayList<>();
    List<PrimaryKeyScan> primaryKeyScans = new ArrayList<>();
    walk(root, new HashMap<>(), filters);
    collectPrimaryKeyScans(root, primaryKeyScans);
    List<String> appliedNames = uniqueNames(filters);
    for (PrimaryKeyScan primaryKey : primaryKeyScans) {
      appliedNames.add(primaryKeyConjunct(primaryKey, expected));
    }
    collectJoinConditionConjuncts(root, expected, appliedNames);
    collectValueLookupConjuncts(root, expected, appliedNames);
    List<String> expectedNames = uniqueNames(expected);
    appliedNames.sort(null);
    expectedNames.sort(null);
    if (!appliedNames.equals(expectedNames)) {
      throw new PlannerInvariantException(
          "applied conjuncts " + appliedNames + " differ from the conjuncts " + expectedNames);
    }
  }

  /**
   * The rewrite-checkpoint form of {@link #requireSameConjuncts}: every applied conjunct is an
   * expected one, applied once, and an expected conjunct may be missing only when boolean folding
   * removed it (it folds to true), or when an empty result stands for the plan that applied it (a
   * conjunct of a replaced graph, or one reading only replaced variables).
   */
  private static void requireRewrittenConjuncts(
      LogicalOperator root,
      List<BoundExpression> expected,
      List<BoundExpression> replaced,
      boolean anyEmptyResult,
      Set<String> replacedVariables,
      Map<String, List<String>> splitPredicates) {
    List<BoundExpression> filters = new ArrayList<>();
    List<PrimaryKeyScan> primaryKeyScans = new ArrayList<>();
    walk(root, new HashMap<>(), filters);
    collectPrimaryKeyScans(root, primaryKeyScans);
    List<BoundExpression> all = new ArrayList<>(expected);
    all.addAll(replaced);
    List<String> applied = new ArrayList<>();
    for (String name : uniqueNames(filters)) {
      applied.addAll(splitPredicates.getOrDefault(name, List.of(name)));
    }
    for (PrimaryKeyScan primaryKey : primaryKeyScans) {
      applied.add(primaryKeyConjunct(primaryKey, all));
    }
    collectJoinConditionConjuncts(root, all, applied);
    collectValueLookupConjuncts(root, all, applied);
    List<String> remaining = uniqueNames(all);
    for (String name : applied) {
      if (!remaining.remove(name)) {
        throw new PlannerInvariantException(
            "applied conjunct " + name + " is not a conjunct of the statement or is applied twice");
      }
    }
    for (BoundExpression conjunct : expected) {
      if (!remaining.remove(conjunct.uniqueName())) {
        continue;
      }
      boolean folded = BooleanFolding.fold(conjunct) == BooleanFolding.Value.TRUE;
      boolean absorbed =
          anyEmptyResult && replacedVariables.containsAll(PlanBuilder.variables(conjunct));
      if (!folded && !absorbed) {
        throw new PlannerInvariantException(
            "conjunct " + conjunct.uniqueName() + " is applied by no filter");
      }
    }
  }

  private static String primaryKeyConjunct(
      PrimaryKeyScan primaryKey, List<BoundExpression> expected) {
    for (BoundExpression conjunct : expected) {
      List<BoundExpression> children = conjunct.children();
      if (conjunct.expressionType() == ExpressionType.EQUALS
          && children.size() == 2
          && ((children.get(0).equals(primaryKey.key())
                  && children.get(1).equals(primaryKey.value()))
              || (children.get(1).equals(primaryKey.key())
                  && children.get(0).equals(primaryKey.value())))) {
        return conjunct.uniqueName();
      }
    }
    return primaryKey.render();
  }

  /**
   * The conjuncts that hash joins apply as value conditions: an unnested optional leg or subquery
   * turns {@code outer = inner} into the condition {@code (outer, inner)}, and an inner join
   * replacing a cross product turns {@code probe = build} into {@code (probe, build)}, in either
   * operand order of the conjunct. A self condition {@code (e, e)} of a correlated leg applies no
   * conjunct, and a subquery's mark or count join applies a conjunct of the subquery, not of the
   * statement.
   */
  private static void collectJoinConditionConjuncts(
      LogicalOperator operator, List<BoundExpression> expected, List<String> applied) {
    if (operator instanceof HashJoin join
        && (join.joinType() == JoinType.LEFT || join.joinType() == JoinType.INNER)) {
      for (JoinCondition condition : join.valueConditions()) {
        if (condition.probeKey().equals(condition.buildKey())) {
          continue;
        }
        String name = condition.probeKey().render() + "=" + condition.buildKey().render();
        for (BoundExpression conjunct : expected) {
          List<BoundExpression> children = conjunct.children();
          if (conjunct.expressionType() == ExpressionType.EQUALS
              && children.size() == 2
              && ((children.get(0).equals(condition.probeKey())
                      && children.get(1).equals(condition.buildKey()))
                  || (children.get(1).equals(condition.probeKey())
                      && children.get(0).equals(condition.buildKey())))) {
            name = conjunct.uniqueName();
            break;
          }
        }
        applied.add(name);
      }
    }
    for (LogicalOperator child : Subqueries.statementChildren(operator)) {
      collectJoinConditionConjuncts(child, expected, applied);
    }
  }

  /** The conjunct {@code node.pk = key} of every value lookup, by unique name. */
  private static void collectValueLookupConjuncts(
      LogicalOperator operator, List<BoundExpression> expected, List<String> applied) {
    if (operator instanceof QueryPrimaryKeyLookup lookup && lookup.bindsNode()) {
      String name = "lookup " + lookup.node().uniqueName() + "=" + lookup.key().render();
      for (BoundExpression conjunct : expected) {
        List<BoundExpression> children = conjunct.children();
        if (conjunct.expressionType() != ExpressionType.EQUALS || children.size() != 2) {
          continue;
        }
        for (int side = 0; side < 2; side++) {
          if (children.get(side) instanceof PropertyExpression property
              && property.variableUniqueName().equals(lookup.node().uniqueName())
              && children.get(1 - side).equals(lookup.key())) {
            name = conjunct.uniqueName();
          }
        }
      }
      applied.add(name);
    }
    for (LogicalOperator child : Subqueries.statementChildren(operator)) {
      collectValueLookupConjuncts(child, expected, applied);
    }
  }

  private static void collectPrimaryKeyScans(LogicalOperator operator, List<PrimaryKeyScan> out) {
    if (operator instanceof ScanNodeTable scan) {
      scan.primaryKeyScan().ifPresent(out::add);
    }
    for (LogicalOperator child : Subqueries.statementChildren(operator)) {
      collectPrimaryKeyScans(child, out);
    }
  }

  /**
   * The final projection (or the distinct ending an unordered {@code DISTINCT} body), below only
   * the row-count operators, lists exactly the result columns' expressions in result order.
   */
  static void requireResultColumns(LogicalOperator root, BoundStatementResult result) {
    LogicalOperator current = root;
    while (current instanceof Limit
        || current instanceof MultiplicityReducer
        || current instanceof Flatten) {
      current = current.children().getFirst();
    }
    List<BoundExpression> output =
        switch (current) {
          case Projection projection -> projection.expressions();
          case Distinct distinct -> distinct.keys();
          case ScanNodeTable _,
              Extend _,
              RecursiveExtend _,
              PathPropertyProbe _,
              NodeLabelFilter _,
              LogicalOperator.Unwind _,
              Flatten _,
              Filter _,
              Aggregate _,
              OrderBy _,
              MultiplicityReducer _,
              Limit _,
              HashJoin _,
              Intersect _,
              LogicalOperator.Union _,
              CrossProduct _,
              SemiMasker _,
              Accumulate _,
              CountRelTable _,
              CountExtendChain _,
              CountAntiEdgeChain _,
              QueryPrimaryKeyLookup _,
              DummyScan _,
              TableFunctionCall _,
              ExpressionsScan _,
              EmptyResult _ ->
              throw new PlannerInvariantException(
                  "the plan root is not a final projection or distinct");
        };
    List<String> expected = new ArrayList<>();
    for (BoundStatementResult.Column column : result.columns()) {
      expected.add(column.expression().uniqueName());
    }
    List<String> produced = uniqueNames(output);
    if (!produced.equals(expected)) {
      throw new PlannerInvariantException(
          "final output " + produced + " differs from the result columns " + expected);
    }
  }

  private static void walk(
      LogicalOperator operator, Map<String, Integer> extendedRels, List<BoundExpression> filters) {
    switch (operator) {
      case Extend extend -> extendedRels.merge(extend.rel().uniqueName(), 1, Integer::sum);
      case RecursiveExtend extend -> {
        extendedRels.merge(extend.rel().uniqueName(), 1, Integer::sum);
        // The only child is the comprehension's node-predicate plan, not a clause conjunct.
        return;
      }
      case PathPropertyProbe probe -> {
        // The build sides scan the path's element tables, not clause patterns.
        walk(probe.child(), extendedRels, filters);
        return;
      }
      case CountRelTable count -> extendedRels.merge(count.rel().uniqueName(), 1, Integer::sum);
      case CountExtendChain chain -> {
        for (RelExpression rel : chain.rels()) {
          extendedRels.merge(rel.uniqueName(), 1, Integer::sum);
        }
        // An unequal-ends chain absorbs its end-node inequality.
        filters.addAll(chain.absorbedPredicates());
      }
      case CountAntiEdgeChain chain -> {
        for (RelExpression rel : chain.rels()) {
          extendedRels.merge(rel.uniqueName(), 1, Integer::sum);
        }
        // The rewrite absorbs the negated mark and the internal-ID inequalities.
        filters.addAll(chain.absorbedPredicates());
      }
      case Filter filter -> filters.add(filter.predicate());
      case ScanNodeTable _,
          NodeLabelFilter _,
          LogicalOperator.Unwind _,
          Flatten _,
          Projection _,
          Aggregate _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          Limit _,
          HashJoin _,
          Intersect _,
          LogicalOperator.Union _,
          CrossProduct _,
          SemiMasker _,
          Accumulate _,
          QueryPrimaryKeyLookup _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ -> {}
    }
    filters.addAll(Subqueries.statementBuildFilters(operator));
    for (LogicalOperator child : Subqueries.statementChildren(operator)) {
      walk(child, extendedRels, filters);
    }
  }

  private static void collectEmptyResults(LogicalOperator operator, List<EmptyResult> out) {
    if (operator instanceof EmptyResult empty) {
      out.add(empty);
    }
    for (LogicalOperator child : Subqueries.statementChildren(operator)) {
      collectEmptyResults(child, out);
    }
  }

  /**
   * The one of {@code emptyResults} that replaces the plan of {@code graph}, or {@code null}: its
   * schema holds the graph's first node. Native plans an empty result only for a graph binding no
   * table ({@code QueryGraph::isEmpty}); boolean folding may also replace a subtree of a clause one
   * of whose conjuncts folds to false or null ({@code foldsEmpty}), since that clause matches
   * nothing. Any other replaced graph that binds tables is a violation.
   */
  /**
   * The empty result that replaces {@code graph}, or {@code null}. One may replace it only when its
   * conjuncts fold empty or it binds no table; otherwise the check fails, unless {@code
   * afterEmptyPart}, where a carried node puts the graph in an empty result's scope without the
   * graph being replaced by it.
   */
  private static EmptyResult replacingEmptyResult(
      QueryGraph graph,
      List<EmptyResult> emptyResults,
      boolean foldsEmpty,
      boolean afterEmptyPart) {
    for (EmptyResult empty : emptyResults) {
      if (empty.schema().inScope(graph.nodes().getFirst().internalId())) {
        if (!foldsEmpty && !QueryGraphPlanner.isEmpty(graph)) {
          if (afterEmptyPart) {
            return null;
          }
          throw new PlannerInvariantException(
              "EMPTY_RESULT replaces a query graph that binds tables");
        }
        return empty;
      }
    }
    return null;
  }

  /**
   * The number of leading parts of {@code single} an empty result may replace: through the last
   * part whose projection body folds empty, or none.
   */
  private static int emptyFoldedParts(NormalizedSingleQuery single) {
    int parts = 0;
    for (int i = 0; i < single.queryParts().size(); i++) {
      if (bodyFoldsEmpty(single.queryParts().get(i))) {
        parts = i + 1;
      }
    }
    return parts;
  }

  /**
   * The first part of {@code single} whose projection body folds empty or that has a match clause
   * whose conjuncts fold to false or null; {@link Integer#MAX_VALUE} if none.
   */
  private static int firstEmptyFoldedPart(
      NormalizedSingleQuery single, List<Planner.MatchPlanning> plannings) {
    int first = Integer.MAX_VALUE;
    for (int i = 0; i < single.queryParts().size() && first == Integer.MAX_VALUE; i++) {
      if (bodyFoldsEmpty(single.queryParts().get(i))) {
        first = i;
      }
    }
    for (Planner.MatchPlanning match : plannings) {
      if (match.partIndex() < first
          && match.clause().predicate().isPresent()
          && foldsEmpty(PropertyCollector.splitOnAnd(match.clause().predicate().get()))) {
        first = match.partIndex();
      }
    }
    return first;
  }

  /** Whether {@code part}'s projection-body predicate folds to false or null, or its limit is 0. */
  private static boolean bodyFoldsEmpty(NormalizedQueryPart part) {
    OptionalLong limit = part.projectionBody().limit();
    return (part.projectionBodyPredicate().isPresent()
            && foldsEmpty(List.of(part.projectionBodyPredicate().get())))
        || (limit.isPresent() && limit.getAsLong() == 0);
  }

  private static void addVariables(QueryGraph graph, Set<String> variables) {
    for (NodeExpression node : graph.nodes()) {
      variables.add(node.uniqueName());
    }
    for (RelExpression rel : graph.rels()) {
      variables.add(rel.uniqueName());
    }
  }

  /** Whether a conjunct folds to false or null, so the clause matches no row. */
  private static boolean foldsEmpty(List<BoundExpression> conjuncts) {
    for (BoundExpression conjunct : conjuncts) {
      BooleanFolding.Value value = BooleanFolding.fold(conjunct);
      if (value == BooleanFolding.Value.FALSE || value == BooleanFolding.Value.NULL) {
        return true;
      }
    }
    return false;
  }

  private static boolean replacedByEmptyResult(QueryGraph graph, List<EmptyResult> emptyResults) {
    return replacingEmptyResult(graph, emptyResults, false, false) != null;
  }

  private static List<String> uniqueNames(List<BoundExpression> expressions) {
    List<String> result = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      result.add(expression.uniqueName());
    }
    return result;
  }
}
