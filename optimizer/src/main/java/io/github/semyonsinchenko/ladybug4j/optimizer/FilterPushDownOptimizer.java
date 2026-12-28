package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyLookupCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyWindows;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Native {@code FilterPushDownOptimizer} with the divergences below. Filters are collected through
 * filters and cross products, and, unlike native, through extensions to the lowest operator whose
 * scope evaluates them; any other operator starts a new pushdown in each child. Collected filters
 * are re-applied above the operator where they stop, the one with the lowest estimate first, ties
 * in native order: equalities, then the others, each top-down. Without statistics they are applied
 * in that order, the first lowest. Only error-free conjuncts move ahead of the conjuncts the plan
 * applied before them.
 *
 * <p>At a single-table node scan a primary-key equality with a constant (the planner's lookup
 * candidate) becomes a primary-key scan when the statistics report its index as {@code NATIVE} or
 * {@code REBUILT}; the scan records the mode, the filter and the candidate go. Under {@code SCAN}
 * or without statistics scan and filter stay. Native {@code ColumnPredicateUtil::tryConvert}
 * conjuncts that stay as filters are attached as zone-map hints to the scan's or extension's
 * properties. A remaining equality between a property of each side of a regular cross product, of
 * one scalar key type, turns the cross product into an inner hash join on those values (native
 * converts such cross products too); other remaining filters stay above it. No expression is
 * created: filters move, primary-key scans reuse the bound equality's operands, and hints reuse the
 * bound conjunct.
 */
final class FilterPushDownOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "FilterPushDownOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return push(root, List.of(), context);
  }

  /**
   * The value-keyed condition of an inner hash join replacing {@code crossProduct}, when {@code
   * predicate} equates a key of the probe side with a key of the build side of one scalar key type,
   * or null. A key is a property, or a value its side already computed (a carried {@code WITH}
   * column such as an aggregate). Neither raises errors, so applying the equality as the join keeps
   * the error order of the conjuncts left above it; a null key never matches, as the equality's
   * null drops the row.
   */
  private static JoinCondition valueCondition(
      BoundExpression predicate, CrossProduct crossProduct) {
    if (predicate.expressionType() != ExpressionType.EQUALS || predicate.children().size() != 2) {
      return null;
    }
    BoundExpression left = predicate.children().get(0);
    BoundExpression right = predicate.children().get(1);
    if (!left.type().equals(right.type()) || !scalarJoinKey(left.type())) {
      return null;
    }
    Schema probe = crossProduct.probe().schema();
    Schema build = crossProduct.build().schema();
    if (joinKey(left, probe) && joinKey(right, build) && !build.evaluable(left)) {
      return new JoinCondition(left, right);
    }
    if (joinKey(right, probe) && joinKey(left, build) && !build.evaluable(right)) {
      return new JoinCondition(right, left);
    }
    return null;
  }

  /** Whether {@code side} reads {@code key} without evaluating anything that may raise. */
  private static boolean joinKey(BoundExpression key, Schema side) {
    return key instanceof PropertyExpression ? side.evaluable(key) : side.inScope(key);
  }

  /**
   * Key types a value-keyed hash join compares exactly as the equality does: floating keys (signed
   * zeros, NaN), intervals (normalized comparison), decimals and nested or graph values stay as
   * filters.
   */
  private static boolean scalarJoinKey(LogicalType type) {
    return switch (type.id()) {
      case BOOL,
          INT8,
          INT16,
          INT32,
          INT64,
          INT128,
          UINT8,
          UINT16,
          UINT32,
          UINT64,
          UINT128,
          SERIAL,
          DATE,
          TIMESTAMP,
          TIMESTAMP_NS,
          TIMESTAMP_MS,
          TIMESTAMP_SEC,
          TIMESTAMP_TZ,
          STRING,
          BLOB,
          UUID ->
          true;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          DOUBLE,
          FLOAT,
          INTERVAL,
          DECIMAL,
          INTERNAL_ID,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          JSON ->
          false;
    };
  }

  /** {@code operator} with {@code predicates} (top-down plan order) pushed into it. */
  private static LogicalOperator push(
      LogicalOperator operator, List<BoundExpression> predicates, RuleContext context) {
    return switch (operator) {
      case Filter filter -> {
        List<BoundExpression> collected = new ArrayList<>(predicates);
        collected.add(filter.predicate());
        LogicalOperator pushed = push(filter.child(), collected, context);
        yield predicates.isEmpty() && sameFilterChain(filter, pushed) ? filter : pushed;
      }
      // An optional cross product null-extends its build side, so a predicate above it must stay
      // above it: its children restart with no predicates.
      case CrossProduct crossProduct
          when crossProduct.accumulateType() == AccumulateType.OPTIONAL_ -> {
        List<LogicalOperator> children = new ArrayList<>();
        for (LogicalOperator child : crossProduct.children()) {
          children.add(push(child, new ArrayList<>(), context));
        }
        yield reapply(crossProduct.withChildren(children), predicates, context);
      }
      case CrossProduct crossProduct -> {
        List<BoundExpression> probe = new ArrayList<>();
        List<BoundExpression> build = new ArrayList<>();
        List<BoundExpression> remaining = new ArrayList<>();
        for (BoundExpression predicate : predicates) {
          boolean inProbe = crossProduct.probe().schema().evaluable(predicate);
          boolean inBuild = crossProduct.build().schema().evaluable(predicate);
          if (inProbe && !inBuild) {
            probe.add(predicate);
          } else if (inBuild && !inProbe) {
            build.add(predicate);
          } else {
            remaining.add(predicate);
          }
        }
        // Build keys of several factorization groups would flatten the build side into their
        // product, so only conditions keyed in the first condition's build group join; the others
        // stay filters above the join.
        List<JoinCondition> conditions = new ArrayList<>();
        List<BoundExpression> above = new ArrayList<>();
        Schema buildSchema = crossProduct.build().schema();
        int buildGroup = -1;
        for (BoundExpression predicate : remaining) {
          JoinCondition condition = valueCondition(predicate, crossProduct);
          int group = condition == null ? -1 : buildSchema.groupPos(condition.buildKey());
          if (condition != null && (conditions.isEmpty() || group == buildGroup)) {
            conditions.add(condition);
            buildGroup = group;
          } else {
            above.add(predicate);
          }
        }
        LogicalOperator probeChild = push(crossProduct.probe(), probe, context);
        LogicalOperator buildChild = push(crossProduct.build(), build, context);
        LogicalOperator pushed =
            conditions.isEmpty()
                ? crossProduct.withChildren(List.of(probeChild, buildChild))
                : new HashJoin(
                    List.of(),
                    conditions,
                    JoinType.INNER,
                    null,
                    SipInfo.NONE,
                    probeChild,
                    buildChild,
                    List.of(),
                    null);
        yield reapply(pushed, above, context);
      }
      case Extend extend -> {
        List<BoundExpression> below = new ArrayList<>();
        List<BoundExpression> above = new ArrayList<>();
        for (BoundExpression predicate : predicates) {
          (extend.child().schema().evaluable(predicate) ? below : above).add(predicate);
        }
        LogicalOperator child = push(extend.child(), below, context);
        List<PushedPredicate> hints = hints(extend.properties(), above);
        reportHints(extend, extend.pushedPredicates(), hints, context);
        LogicalOperator pushed =
            hints.equals(extend.pushedPredicates()) && child == extend.child()
                ? extend
                : new Extend(
                    extend.boundNode(),
                    extend.nbrNode(),
                    extend.rel(),
                    extend.direction(),
                    extend.extendFromSource(),
                    extend.properties(),
                    hints,
                    child,
                    extend.alternatives(),
                    null);
        yield reapply(pushed, above, context);
      }
      case ScanNodeTable scan -> scan(scan, predicates, context);
      case NodeLabelFilter _,
          Flatten _,
          Projection _,
          Aggregate _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          Limit _,
          LogicalOperator.Unwind _,
          RecursiveExtend _,
          PathPropertyProbe _,
          HashJoin _,
          LogicalOperator.Union _,
          Intersect _,
          SemiMasker _,
          Accumulate _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          QueryPrimaryKeyLookup _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ -> {
        List<LogicalOperator> children = new ArrayList<>();
        for (LogicalOperator child : operator.children()) {
          children.add(push(child, List.of(), context));
        }
        yield reapply(operator.withChildren(children), predicates, context);
      }
    };
  }

  /**
   * Whether {@code rebuilt} re-applies the predicate objects of the filter chain topped by {@code
   * original} in the same order over the same operator object. Filters are removed and re-applied
   * by every push, so this keeps an unchanged plan's root object (copy-on-write identity) without
   * comparing trees structurally.
   */
  private static boolean sameFilterChain(Filter original, LogicalOperator rebuilt) {
    LogicalOperator left = original;
    LogicalOperator right = rebuilt;
    while (left instanceof Filter leftFilter && right instanceof Filter rightFilter) {
      if (leftFilter.predicate() != rightFilter.predicate()) {
        return false;
      }
      left = leftFilter.child();
      right = rightFilter.child();
    }
    return left == right;
  }

  /** Primary-key scan choice and zone-map hints at a node scan, then the remaining filters. */
  private static LogicalOperator scan(
      ScanNodeTable scan, List<BoundExpression> predicates, RuleContext context) {
    List<BoundExpression> remaining = new ArrayList<>(predicates);
    Optional<PrimaryKeyScan> primaryKey = scan.primaryKeyScan();
    List<PhysicalAlternative> alternatives = new ArrayList<>(scan.alternatives());
    if (primaryKey.isEmpty() && scan.tableIds().size() == 1) {
      for (PhysicalAlternative alternative : scan.alternatives()) {
        if (!(alternative instanceof PrimaryKeyLookupCandidate candidate)) {
          continue;
        }
        BoundExpression conjunct = equality(remaining, candidate);
        if (conjunct == null) {
          continue;
        }
        Optional<IndexAccessMode> mode = indexMode(scan, conjunct, context);
        if (mode.isPresent()) {
          primaryKey =
              Optional.of(new PrimaryKeyScan(candidate.key(), candidate.value(), mode.get()));
          remaining.remove(conjunct);
          alternatives.remove(candidate);
        }
        break;
      }
    }
    if (primaryKey.isEmpty()
        && scan.tableIds().size() > 1
        && scan.scanType() == ScanNodeTableType.SCAN) {
      keyWindows(scan, remaining, alternatives, context);
    }
    if (primaryKey.isEmpty()
        && scan.tableIds().size() == 1
        && scan.scanType() == ScanNodeTableType.SCAN) {
      primaryKey = secondaryIndexScan(scan, remaining, context);
      primaryKey.ifPresent(
          chosen ->
              remaining.removeIf(
                  predicate ->
                      PredicateForms.isEquality(predicate)
                          && equalityOf(predicate, chosen.key(), chosen.value())));
    }
    List<PushedPredicate> hints = hints(scan.properties(), remaining);
    reportHints(scan, scan.pushedPredicates(), hints, context);
    LogicalOperator chosen =
        primaryKey.equals(scan.primaryKeyScan())
                && hints.equals(scan.pushedPredicates())
                && alternatives.equals(scan.alternatives())
            ? scan
            : new ScanNodeTable(
                scan.node(),
                scan.tableIds(),
                scan.properties(),
                primaryKey.map(PrimaryKeyScan::scanType).orElse(scan.scanType()),
                primaryKey,
                hints,
                alternatives,
                null);
    return reapply(chosen, remaining, context);
  }

  /**
   * Native {@code popSecondaryARTEqualityComparison}: the first equality, in written order, between
   * a non-primary-key property of the scanned node and a constant, whose property has a non-primary
   * ART index the statistics report usable; the first such index in catalog order is used. The
   * trace says why a candidate equality stays a filter.
   */
  private static Optional<PrimaryKeyScan> secondaryIndexScan(
      ScanNodeTable scan, List<BoundExpression> predicates, RuleContext context) {
    long tableId = scan.tableIds().getFirst();
    // Native's predicate set holds a scan's conjuncts in written order and pops the first match;
    // the collected list is top-down, written order reversed (EXPLAIN on the index fixture).
    List<BoundExpression> written = new ArrayList<>(predicates);
    java.util.Collections.reverse(written);
    for (BoundExpression predicate : nativeOrder(written)) {
      if (!PredicateForms.isEquality(predicate)) {
        break;
      }
      if (!PredicateForms.isKeyEquality(predicate)) {
        continue;
      }
      List<BoundExpression> children = predicate.children();
      for (int side = 0; side < 2; side++) {
        if (!(children.get(side) instanceof PropertyExpression property)
            || !property.variableUniqueName().equals(scan.node().uniqueName())
            || !PhysicalAlternative.isLookupKey(children.get(1 - side))) {
          continue;
        }
        BoundExpression.PropertyInfo info = null;
        for (BoundExpression.PropertyInfo candidate : property.infos()) {
          if (candidate.tableId() == tableId) {
            info = candidate;
          }
        }
        if (info == null || !info.exists() || info.primaryKey()) {
          continue;
        }
        String what = Describe.operator(scan) + " " + predicate.render();
        if (context.statistics().isEmpty()) {
          context.reason(what + ": filter kept, secondary index mode unknown");
          return Optional.empty();
        }
        NodeTableStatistics table = context.statistics().get().nodeTables().get(tableId);
        if (table == null) {
          continue;
        }
        for (PlannerStatistics.SecondaryIndex index : table.secondaryIndexes()) {
          if (index.propertyId() != info.propertyId()) {
            continue;
          }
          if (index.mode().isEmpty()) {
            context.reason(what + ": filter kept, " + index.name() + " " + index.reason());
            continue;
          }
          context.reason(
              what
                  + ": SECONDARY_INDEX_SCAN index="
                  + index.name()
                  + " mode="
                  + index.mode().get());
          return Optional.of(
              PrimaryKeyScan.secondary(
                  property, children.get(1 - side), index.mode().get(), index.name()));
        }
      }
    }
    return Optional.empty();
  }

  /** Whether {@code predicate} is {@code key = value} in either operand order. */
  private static boolean equalityOf(
      BoundExpression predicate, BoundExpression key, BoundExpression value) {
    List<BoundExpression> children = predicate.children();
    return (children.get(0).equals(key) && children.get(1).equals(value))
        || (children.get(1).equals(key) && children.get(0).equals(value));
  }

  /** The collected conjunct a primary-key lookup candidate stands for, either operand order. */
  private static BoundExpression equality(
      List<BoundExpression> predicates, PrimaryKeyLookupCandidate candidate) {
    for (BoundExpression predicate : predicates) {
      List<BoundExpression> children = predicate.children();
      if (PredicateForms.isEquality(predicate)
          && ((children.get(0).equals(candidate.key()) && children.get(1).equals(candidate.value()))
              || (children.get(1).equals(candidate.key())
                  && children.get(0).equals(candidate.value())))) {
        return predicate;
      }
    }
    return null;
  }

  /**
   * A scan of several tables whose primary-key equality has a filter directly above it reads only
   * the windows of its lookups when every table's primary-key index has the same access mode: the
   * candidate becomes {@link PrimaryKeyWindows} and the equality stays a filter.
   */
  private static void keyWindows(
      ScanNodeTable scan,
      List<BoundExpression> remaining,
      List<PhysicalAlternative> alternatives,
      RuleContext context) {
    for (int i = 0; i < alternatives.size(); i++) {
      if (!(alternatives.get(i) instanceof PrimaryKeyLookupCandidate candidate)) {
        continue;
      }
      BoundExpression conjunct = equality(remaining, candidate);
      if (conjunct == null) {
        continue;
      }
      Optional<IndexAccessMode> mode = Optional.empty();
      for (long tableId : scan.tableIds()) {
        Optional<IndexAccessMode> tableMode = indexMode(scan, tableId, conjunct, context);
        if (tableMode.isEmpty() || mode.isPresent() && !mode.equals(tableMode)) {
          return;
        }
        mode = tableMode;
      }
      alternatives.set(i, new PrimaryKeyWindows(candidate.key(), candidate.value(), mode.get()));
      return;
    }
  }

  /** The index mode a primary-key scan would record, with the reason when none applies. */
  private static Optional<IndexAccessMode> indexMode(
      ScanNodeTable scan, BoundExpression conjunct, RuleContext context) {
    return indexMode(scan, scan.tableIds().getFirst(), conjunct, context);
  }

  private static Optional<IndexAccessMode> indexMode(
      ScanNodeTable scan, long tableId, BoundExpression conjunct, RuleContext context) {
    String what = Describe.operator(scan) + " " + conjunct.render();
    if (context.statistics().isEmpty()) {
      context.reason(
          what + ": scan kept, primary-key index mode unknown (" + context.statisticsState() + ")");
      return Optional.empty();
    }
    NodeTableStatistics table = context.statistics().get().nodeTables().get(tableId);
    if (table == null) {
      context.reason(what + ": scan kept, no statistics for the table");
      return Optional.empty();
    }
    if (table.primaryKey().mode().isEmpty()) {
      context.reason(what + ": scan fallback, " + table.primaryKey().reason());
      return Optional.empty();
    }
    context.reason(what + ": PRIMARY_KEY_SCAN mode=" + table.primaryKey().mode().get());
    return table.primaryKey().mode();
  }

  private static void reportHints(
      LogicalOperator operator,
      List<PushedPredicate> before,
      List<PushedPredicate> after,
      RuleContext context) {
    if (after.equals(before) || after.isEmpty()) {
      return;
    }
    List<String> conjuncts = new ArrayList<>();
    for (PushedPredicate hint : after) {
      conjuncts.add(hint.conjunct().render());
    }
    context.reason(Describe.operator(operator) + ": zone-map hints " + conjuncts);
  }

  /**
   * Native {@code tryConvert} conjuncts per property, in property then {@link #nativeOrder} order.
   */
  private static List<PushedPredicate> hints(
      List<PropertyExpression> properties, List<BoundExpression> predicates) {
    List<PushedPredicate> result = new ArrayList<>();
    List<BoundExpression> ordered = nativeOrder(predicates);
    for (PropertyExpression property : properties) {
      for (BoundExpression predicate : ordered) {
        if (PredicateForms.isColumnPredicate(property, predicate)) {
          result.add(new PushedPredicate(property, predicate));
        }
      }
    }
    return result;
  }

  /**
   * Native {@code PredicateSet::getAllPredicates}: equalities first, then the other predicates,
   * each in collection (top-down plan) order.
   */
  private static List<BoundExpression> nativeOrder(List<BoundExpression> predicates) {
    List<BoundExpression> ordered = new ArrayList<>(predicates.size());
    for (BoundExpression predicate : predicates) {
      if (PredicateForms.isEquality(predicate)) {
        ordered.add(predicate);
      }
    }
    for (BoundExpression predicate : predicates) {
      if (!PredicateForms.isEquality(predicate)) {
        ordered.add(predicate);
      }
    }
    return ordered;
  }

  /**
   * Native {@code appendFiltersStatsAware} restricted by requirement "Only error-free conjuncts
   * move": one filter at a time, the next being, among the conjuncts that may apply next, the one
   * with the lowest estimate over the current root, ties to the first in {@link #nativeOrder};
   * without statistics the first such conjunct in that order. An error-free conjunct may always
   * apply next; a conjunct that may raise only once every conjunct applied before it in the
   * reference order has been applied. The reference order is the order the plan applied the
   * collected filters in, lowest first: the reverse of {@code collected}, which is top-down.
   */
  private static LogicalOperator reapply(
      LogicalOperator operator, List<BoundExpression> collected, RuleContext context) {
    if (collected.isEmpty()) {
      return operator;
    }
    int count = collected.size();
    // Reference rank of each collected conjunct: 0 is applied first.
    List<BoundExpression> ordered = nativeOrder(collected);
    int[] rank = new int[count];
    boolean[] taken = new boolean[count];
    for (int i = 0; i < count; i++) {
      int position = -1;
      for (int j = 0; j < count; j++) {
        if (!taken[j] && collected.get(j) == ordered.get(i)) {
          position = j;
          break;
        }
      }
      taken[position] = true;
      rank[i] = count - 1 - position;
    }
    boolean[] errorFree = new boolean[count];
    for (int i = 0; i < count; i++) {
      errorFree[i] = PredicateForms.errorFree(ordered.get(i));
    }
    boolean[] applied = new boolean[count];
    CardinalityEstimator estimator = context.estimator().orElse(null);
    LogicalOperator result = operator;
    long cardinality = estimator == null ? 0 : estimator.planningCardinality(operator);
    List<String> order = new ArrayList<>();
    for (int step = 0; step < count; step++) {
      int best = -1;
      long bestCardinality = 0;
      for (int i = 0; i < count; i++) {
        if (applied[i] || !mayApplyNext(i, rank, errorFree, applied)) {
          continue;
        }
        if (estimator == null) {
          best = i;
          break;
        }
        long estimate = estimator.filterCardinality(cardinality, ordered.get(i));
        if (best < 0 || estimate < bestCardinality) {
          best = i;
          bestCardinality = estimate;
        }
      }
      applied[best] = true;
      result = new Filter(ordered.get(best), result);
      if (estimator != null) {
        cardinality = bestCardinality;
        order.add(ordered.get(best).render() + " -> " + bestCardinality);
      }
    }
    if (order.size() > 1) {
      context.reason(
          "filters above " + Describe.operator(operator) + " by ascending estimate: " + order);
    }
    return result;
  }

  /**
   * Whether conjunct {@code i} may apply next: it is error-free, or no unapplied conjunct precedes
   * it in the reference order.
   */
  private static boolean mayApplyNext(int i, int[] rank, boolean[] errorFree, boolean[] applied) {
    if (errorFree[i]) {
      return true;
    }
    for (int j = 0; j < rank.length; j++) {
      if (!applied[j] && rank[j] < rank[i]) {
        return false;
      }
    }
    return true;
  }
}
