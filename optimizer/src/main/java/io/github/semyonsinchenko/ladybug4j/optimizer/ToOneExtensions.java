package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The built-in rule that lets an extension reaching at most one neighbour per bound node write its
 * neighbour into the bound group ({@link PhysicalAlternative.ToOneCandidate}) instead of flattening
 * the bound group and serving one bound node per batch. Native flattens every extension's bound
 * group, so a foreign-key relationship such as {@code hasCreator} turns each input row into a batch
 * of its own.
 *
 * <p>An extension is to-one ({@link #toOne}) from exact facts only: for every scanned relationship
 * table, the declared multiplicity on the neighbour side is {@code ONE}, or the statistics' maximum
 * degree of its group in the extension's direction is at most one (read from CSR headers; it covers
 * stores that declare {@code MANY_MANY}); and at most one scanned table starts from each bound node
 * table. The scan still checks every bound batch and fails deterministically on a second neighbour.
 * Excluded: undirected extensions, extensions with pushed predicates or degree forms, and
 * relationship properties without a fixed-width, Boolean or internal-ID layout.
 *
 * <p>The rule marks the extensions of the chosen plan; it runs before {@code
 * FactorizationRewriter}, which then adds no flatten below them. It does not change join order;
 * {@link ToOneExtensionCosts} prices to-one extensions in the join-order step.
 */
final class ToOneExtensions implements OptimizerRule {

  // Native RelMultiplicity::ONE (MANY is 0), as decoded into CatalogEntry.RelTableInfo.
  private static final int ONE_MULTIPLICITY = 1;

  @Override
  public String name() {
    return "ToOneExtensions";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("FactorizationRewriter"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, context.statistics(), context);
  }

  private static LogicalOperator mark(
      LogicalOperator operator, Optional<PlannerStatistics> statistics, RuleContext context) {
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(mark(child, statistics, context));
    }
    LogicalOperator rebuilt = operator.withChildren(children);
    if (!(rebuilt instanceof Extend extend) || !markable(extend) || !toOne(extend, statistics)) {
      return rebuilt;
    }
    context.reason(Describe.operator(extend) + ": to one neighbour");
    List<PhysicalAlternative> alternatives = new ArrayList<>(extend.alternatives());
    alternatives.add(new PhysicalAlternative.ToOneCandidate());
    return new Extend(
        extend.boundNode(),
        extend.nbrNode(),
        extend.rel(),
        extend.direction(),
        extend.extendFromSource(),
        extend.properties(),
        extend.pushedPredicates(),
        extend.child(),
        alternatives,
        null);
  }

  /** Whether {@code extend}'s form admits the to-one form, whatever its data. */
  private static boolean markable(Extend extend) {
    if (extend.direction() == ExtendDirection.BOTH || !extend.pushedPredicates().isEmpty()) {
      return false;
    }
    for (PhysicalAlternative alternative : extend.alternatives()) {
      if (alternative instanceof PhysicalAlternative.DegreeCountCandidate
          || alternative instanceof PhysicalAlternative.DegreeColumnCandidate
          || alternative instanceof PhysicalAlternative.ToOneCandidate) {
        return false;
      }
    }
    for (PropertyExpression property : extend.properties()) {
      if (property.isDirection() || !fixedWidth(property)) {
        return false;
      }
    }
    return true;
  }

  /** Whether {@code property} decodes to a fixed-width, Boolean or internal-ID vector. */
  private static boolean fixedWidth(PropertyExpression property) {
    return switch (property.type().physicalType()) {
      case BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          UINT128,
          DOUBLE,
          FLOAT,
          INTERNAL_ID ->
          true;
      case ANY,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          false;
    };
  }

  /**
   * Whether every bound node of {@code extend} has at most one neighbour: at most one scanned
   * relationship table starts from each bound node table, and each scanned table declares {@code
   * ONE} on its neighbour side or its group's maximum degree in the direction is at most one.
   * Undirected extensions are never to-one.
   */
  static boolean toOne(Extend extend, Optional<PlannerStatistics> statistics) {
    if (extend.direction() == ExtendDirection.BOTH) {
      return false;
    }
    boolean forward = extend.direction() == ExtendDirection.FWD;
    Set<Long> bound = tableIds(extend.boundNode().entries());
    Set<Long> neighbour = tableIds(extend.nbrNode().entries());
    Map<Long, Integer> scansPerBoundTable = new HashMap<>();
    for (CatalogEntry entry : extend.rel().entries()) {
      if (!(entry.payload() instanceof CatalogEntry.RelGroupPayload group)) {
        return false;
      }
      boolean groupToOne = maxDegreeAtMostOne(entry.oid().value(), forward, statistics);
      for (CatalogEntry.RelTableInfo info : group.relTableInfos()) {
        long boundTable = forward ? info.srcTableId() : info.dstTableId();
        long neighbourTable = forward ? info.dstTableId() : info.srcTableId();
        if (!bound.contains(boundTable) || !neighbour.contains(neighbourTable)) {
          continue;
        }
        int declared = forward ? info.dstMultiplicityCode() : info.srcMultiplicityCode();
        if (declared != ONE_MULTIPLICITY && !groupToOne) {
          return false;
        }
        if (scansPerBoundTable.merge(boundTable, 1, Integer::sum) > 1) {
          return false;
        }
      }
    }
    return true;
  }

  private static boolean maxDegreeAtMostOne(
      long groupId, boolean forward, Optional<PlannerStatistics> statistics) {
    if (statistics.isEmpty()) {
      return false;
    }
    RelGroupStatistics group = statistics.get().relGroups().get(groupId);
    if (group == null) {
      return false;
    }
    Optional<DirectionStatistics> direction = forward ? group.forward() : group.backward();
    return direction.isPresent() && direction.get().boundKeysUnique();
  }

  private static Set<Long> tableIds(List<CatalogEntry> entries) {
    Set<Long> ids = new HashSet<>();
    for (CatalogEntry entry : entries) {
      ids.add(entry.oid().value());
    }
    return ids;
  }
}
