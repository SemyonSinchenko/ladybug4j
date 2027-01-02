package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The native {@code computeFactorizedSchema} and {@code getGroupsPosToFlatten*} rules of each
 * logical operator. Schema derivation never checks scope or flatness, so a flatten-free plan
 * derives the schema native derives for it; {@link PlanValidator} runs the checks. The flatten
 * rules return only groups that are still unflat, so an operator whose inputs were flattened by the
 * planner sees an empty requirement.
 */
public final class OperatorSchemas {

  private OperatorSchemas() {}

  // Flatten rules.

  static SortedSet<Integer> filterFlattens(Schema child, BoundExpression predicate) {
    return GroupDependencyAnalyzer.flattenAllButOne(child, predicate);
  }

  /** Native {@code appendProjection} flattens one expression at a time with FlattenAllButOne. */
  static SortedSet<Integer> projectionFlattens(Schema child, BoundExpression expression) {
    return GroupDependencyAnalyzer.flattenAllButOne(child, expression);
  }

  static SortedSet<Integer> aggregateFlattens(
      Schema child, List<BoundExpression> keys, List<AggregateFunctionExpression> aggregates) {
    SortedSet<Integer> keyGroups = GroupDependencyAnalyzer.dependentGroups(child, keys);
    SortedSet<Integer> result = GroupDependencyAnalyzer.flattenAllButOne(child, keyGroups);
    int unflatKeyGroup = GroupDependencyAnalyzer.keptUnflat(child, keyGroups);
    if (unflatKeyGroup >= 0) {
      for (AggregateFunctionExpression aggregate : aggregates) {
        if (!aggregate.distinct()) {
          continue;
        }
        for (int pos : GroupDependencyAnalyzer.dependentGroups(child, aggregate)) {
          if (pos != unflatKeyGroup && !child.group(pos).flat()) {
            result.add(pos);
          }
        }
      }
    }
    return result;
  }

  static SortedSet<Integer> distinctFlattens(Schema child, List<BoundExpression> keys) {
    return GroupDependencyAnalyzer.flattenAll(child, keys);
  }

  /** Native: order-by keys may stay unflat only when the input has a single group. */
  static SortedSet<Integer> orderByFlattens(Schema child, List<BoundExpression> keys) {
    if (child.groups().size() > 1) {
      return GroupDependencyAnalyzer.flattenAll(child, keys);
    }
    return new TreeSet<>();
  }

  static SortedSet<Integer> limitFlattens(Schema child) {
    return GroupDependencyAnalyzer.flattenAllButOne(child, child.groupsInScope());
  }

  /** Ladybug4j makes native's implicit flatten of the extension's bound group explicit. */
  /**
   * The degree expression of an extension's {@link PhysicalAlternative.DegreeColumnCandidate}, or
   * {@code null} without one.
   */
  static BoundExpression degreeColumn(List<PhysicalAlternative> alternatives) {
    for (PhysicalAlternative alternative : alternatives) {
      if (alternative instanceof PhysicalAlternative.DegreeColumnCandidate column) {
        return column.degree();
      }
    }
    return null;
  }

  /**
   * Whether an extension's alternatives hold a {@link PhysicalAlternative.ToOneCandidate}: it
   * writes its neighbour and relationship into the bound group.
   */
  public static boolean toOne(List<PhysicalAlternative> alternatives) {
    for (PhysicalAlternative alternative : alternatives) {
      if (alternative instanceof PhysicalAlternative.ToOneCandidate) {
        return true;
      }
    }
    return false;
  }

  /**
   * The groups an extension flattens: its bound group, unless the extension writes degrees into it
   * ({@link PhysicalAlternative.DegreeColumnCandidate}) or its neighbour ({@link
   * PhysicalAlternative.ToOneCandidate}), which read the bound group unflat.
   */
  static SortedSet<Integer> extendFlattens(
      Schema child, NodeExpression boundNode, List<PhysicalAlternative> alternatives) {
    if (degreeColumn(alternatives) != null || toOne(alternatives)) {
      return new TreeSet<>();
    }
    return extendFlattens(child, boundNode);
  }

  static SortedSet<Integer> extendFlattens(Schema child, NodeExpression boundNode) {
    SortedSet<Integer> result = new TreeSet<>();
    int pos = child.groupPos(boundNode.internalId());
    if (pos >= 0 && !child.group(pos).flat()) {
      result.add(pos);
    }
    return result;
  }

  static SortedSet<Integer> hashJoinProbeFlattens(Schema probe, LogicalOperator.HashJoin join) {
    SortedSet<Integer> result = new TreeSet<>();
    if (!requireFlatProbeKeys(join)) {
      return result;
    }
    for (JoinCondition condition : join.conditions()) {
      int pos = probe.groupPos(condition.probeKey());
      if (pos >= 0 && !probe.group(pos).flat()) {
        result.add(pos);
      }
    }
    return result;
  }

  static SortedSet<Integer> hashJoinBuildFlattens(Schema build, LogicalOperator.HashJoin join) {
    SortedSet<Integer> keyGroups = new TreeSet<>();
    for (JoinCondition condition : join.conditions()) {
      keyGroups.add(build.groupPos(condition.buildKey()));
    }
    return GroupDependencyAnalyzer.flattenAllButOne(build, keyGroups);
  }

  /**
   * Native {@code LogicalHashJoin::requireFlatProbeKeys} for node-ID joins: several keys, a left or
   * count join, or a build key that is not the node ID of the scan at the build side's root chain.
   */
  public static boolean requireFlatProbeKeys(LogicalOperator.HashJoin join) {
    return join.joinType() == JoinType.LEFT
        || join.joinType() == JoinType.COUNT
        || join.buildKeysMayRepeat();
  }

  /**
   * Whether a probe key may match several build tuples: several keys, a value key, or a node-ID key
   * that {@link #isUnique} cannot prove unique on the build side; with {@code byMultiplicity} also
   * through extensions over relationships of declared multiplicity {@code ONE} on the bound side.
   */
  public static boolean buildKeysMayRepeat(
      List<JoinCondition> conditions,
      LogicalOperator build,
      List<PropertyExpression> joinNodeIds,
      boolean byMultiplicity) {
    return conditions.size() > 1
        || !conditions.getFirst().isNodeId()
        || joinNodeIds.isEmpty()
        || !isUnique(build, joinNodeIds.getFirst(), byMultiplicity);
  }

  /**
   * Native {@code JoinNodeIDUniquenessAnalyzer::isUnique}; with {@code byMultiplicity}, beyond
   * native, also an extension's neighbour that {@link #reachesEachNeighbourOnce} from unique bound
   * nodes.
   */
  private static boolean isUnique(
      LogicalOperator operator, PropertyExpression nodeId, boolean byMultiplicity) {
    return switch (operator) {
      case LogicalOperator.Filter filter -> isUnique(filter.child(), nodeId, byMultiplicity);
      case LogicalOperator.Flatten flatten -> isUnique(flatten.child(), nodeId, byMultiplicity);
      case LogicalOperator.Limit limit -> isUnique(limit.child(), nodeId, byMultiplicity);
      case LogicalOperator.Projection projection ->
          isUnique(projection.child(), nodeId, byMultiplicity);
      case LogicalOperator.SemiMasker masker -> isUnique(masker.child(), nodeId, byMultiplicity);
      case LogicalOperator.ScanNodeTable scan -> scan.node().internalId().equals(nodeId);
      case LogicalOperator.Extend extend ->
          byMultiplicity
              && extend.nbrNode().internalId().equals(nodeId)
              && reachesEachNeighbourOnce(extend)
              && isUnique(extend.child(), extend.boundNode().internalId(), true);
      case LogicalOperator.Unwind _,
          LogicalOperator.NodeLabelFilter _,
          LogicalOperator.Aggregate _,
          LogicalOperator.Distinct _,
          LogicalOperator.OrderBy _,
          LogicalOperator.MultiplicityReducer _,
          LogicalOperator.HashJoin _,
          LogicalOperator.Intersect _,
          LogicalOperator.Union _,
          LogicalOperator.CrossProduct _,
          LogicalOperator.Accumulate _,
          LogicalOperator.CountRelTable _,
          LogicalOperator.CountExtendChain _,
          LogicalOperator.CountAntiEdgeChain _,
          LogicalOperator.QueryPrimaryKeyLookup _,
          LogicalOperator.RecursiveExtend _,
          LogicalOperator.PathPropertyProbe _,
          LogicalOperator.DummyScan _,
          LogicalOperator.TableFunctionCall _,
          LogicalOperator.ExpressionsScan _,
          LogicalOperator.EmptyResult _ ->
          false;
    };
  }

  // Native RelMultiplicity::ONE (MANY is 0), as decoded into CatalogEntry.RelTableInfo.
  private static final int ONE_MULTIPLICITY = 1;

  /**
   * Whether every neighbour of {@code extend} lies on at most one bound node's list, so unique
   * bound nodes give unique neighbours. That holds for one relationship table whose declared
   * multiplicity is {@code ONE} on the bound side: a {@code MANY_ONE} table extended from its
   * destination, a {@code ONE_MANY} table from its source. The declaration is a native write-time
   * constraint; the hash-join build still verifies the resulting unique-key claim against the data.
   */
  private static boolean reachesEachNeighbourOnce(LogicalOperator.Extend extend) {
    if (extend.direction() == ExtendDirection.BOTH
        || extend.rel().entries().size() != 1
        || !(extend.rel().entries().getFirst().payload()
            instanceof CatalogEntry.RelGroupPayload group)
        || group.relTableInfos().size() != 1) {
      return false;
    }
    CatalogEntry.RelTableInfo info = group.relTableInfos().getFirst();
    int boundSide =
        extend.extendFromSource() ? info.srcMultiplicityCode() : info.dstMultiplicityCode();
    return boundSide == ONE_MULTIPLICITY;
  }

  static SortedSet<Integer> keyGroupFlattens(Schema schema, List<PropertyExpression> keys) {
    SortedSet<Integer> result = new TreeSet<>();
    for (PropertyExpression key : keys) {
      int pos = schema.groupPos(key);
      if (pos >= 0 && !schema.group(pos).flat()) {
        result.add(pos);
      }
    }
    return result;
  }

  // Schema rules.

  public static Schema scan(
      NodeExpression node, List<PropertyExpression> properties, ScanNodeTableType scanType) {
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    schema.insertToGroupAndScope(node.internalId(), pos);
    for (PropertyExpression property : properties) {
      schema.insertToGroupAndScope(property, pos);
    }
    if (scanType == ScanNodeTableType.PRIMARY_KEY_SCAN) {
      schema.setSingleState(pos);
    }
    return schema.build();
  }

  /** The union's columns, each once, in one new unflat group. */
  public static Schema union(List<BoundExpression> expressions) {
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    java.util.Set<String> names = new java.util.HashSet<>();
    for (BoundExpression expression : expressions) {
      if (names.add(expression.uniqueName())) {
        schema.insertToGroupAndScope(expression, pos);
      }
    }
    return schema.build();
  }

  /**
   * Native {@code LogicalUnwind::computeFactorizedSchema}: the child's schema with the unwound
   * variable, and the fields of the node it binds, in a new unflat group.
   */
  public static Schema unwind(
      Schema child,
      BoundExpression.VariableExpression out,
      List<BoundExpression.PropertyExpression> fields) {
    SchemaBuilder schema = new SchemaBuilder(child);
    int pos = schema.createGroup();
    schema.insertToGroupAndScope(out, pos);
    for (BoundExpression.PropertyExpression field : fields) {
      schema.insertToGroupAndScope(field, pos);
    }
    return schema.build();
  }

  /**
   * Native {@code LogicalRecursiveExtend::computeFactorizedSchema}: one new group holding the bound
   * node's internal ID, the neighbour's internal ID and the relationship's path length; a tracked
   * path adds its element IDs, and a weighted shortest path its cost last.
   */
  public static Schema recursiveExtend(
      NodeExpression boundNode, NodeExpression nbrNode, RelExpression rel, boolean trackPath) {
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    schema.insertToGroupAndScope(boundNode.internalId(), pos);
    schema.insertToGroupAndScope(nbrNode.internalId(), pos);
    schema.insertToGroupAndScope(rel.recursive().orElseThrow().length(), pos);
    if (trackPath) {
      schema.insertToGroupAndScope(PathTracking.nodeIds(rel), pos);
      schema.insertToGroupAndScope(PathTracking.relIds(rel), pos);
    }
    if (rel.recursive().orElseThrow().cost().isPresent()) {
      schema.insertToGroupAndScope(rel.recursive().orElseThrow().cost().get(), pos);
    }
    return schema.build();
  }

  /**
   * Native {@code LogicalPathPropertyProbe::computeFactorizedSchema}: the child's schema with the
   * recursive relationship's value in the group of its path element IDs.
   */
  public static Schema pathPropertyProbe(Schema child, RelExpression rel) {
    SchemaBuilder schema = new SchemaBuilder(child);
    int pos = child.groupPos(PathTracking.nodeIds(rel));
    if (pos < 0) {
      throw new PlannerInvariantException(
          "PATH_PROPERTY_PROBE over a child without the path element IDs of " + rel.uniqueName());
    }
    schema.insertToGroupAndScope(rel, pos);
    return schema.build();
  }

  /**
   * Native {@code LogicalExtend::computeFactorizedSchema}. Native flattens the bound group inside
   * this rule; Ladybug4j makes that flatten an explicit operator below, so the rule leaves it
   * alone. A to-one extension ({@link PhysicalAlternative.ToOneCandidate}) puts its neighbour and
   * properties into the bound group instead of a new one.
   */
  public static Schema extend(
      Schema child,
      NodeExpression boundNode,
      NodeExpression nbrNode,
      List<PropertyExpression> properties,
      List<PhysicalAlternative> alternatives) {
    if (child.inScope(nbrNode.internalId())) {
      throw new PlannerInvariantException(
          "EXTEND rebinds " + nbrNode.internalId().uniqueName() + "; cycles close by join");
    }
    SchemaBuilder schema = new SchemaBuilder(child);
    BoundExpression degree = degreeColumn(alternatives);
    if (degree != null) {
      int boundPos = child.groupPos(boundNode.internalId());
      if (boundPos < 0) {
        throw new PlannerInvariantException("EXTEND degree column without its bound node");
      }
      schema.insertToGroupAndScope(degree, boundPos);
    }
    int pos;
    if (toOne(alternatives)) {
      pos = child.groupPos(boundNode.internalId());
      if (pos < 0) {
        throw new PlannerInvariantException("EXTEND to one neighbour without its bound node");
      }
    } else {
      pos = schema.createGroup();
    }
    schema.insertToGroupAndScope(nbrNode.internalId(), pos);
    for (PropertyExpression property : properties) {
      schema.insertToGroupAndScope(property, pos);
    }
    return schema.build();
  }

  /** A flatten of an already-flat group derives an unchanged schema; validation rejects it. */
  public static Schema flatten(Schema child, int groupPos) {
    if (groupPos < 0 || groupPos >= child.groups().size()) {
      throw new PlannerInvariantException("FLATTEN of a missing group " + groupPos);
    }
    if (child.group(groupPos).flat()) {
      return child;
    }
    SchemaBuilder schema = new SchemaBuilder(child);
    schema.flattenGroup(groupPos);
    return schema.build();
  }

  public static Schema filter(Schema child) {
    return child;
  }

  /**
   * Native {@code LogicalProjection::computeFactorizedSchema}: an in-scope expression keeps its
   * group; a dependent-free expression (a constant, or one the child does not produce) gets a new
   * single-state group; otherwise the expression joins its leading dependent group, the lowest
   * unflat one.
   */
  public static Schema projection(Schema child, List<BoundExpression> expressions) {
    SchemaBuilder schema = new SchemaBuilder(child);
    schema.clearScope();
    for (BoundExpression expression : expressions) {
      int childPos = child.groupPos(expression);
      if (childPos >= 0) {
        schema.insertToScopeMayRepeat(expression, childPos);
        continue;
      }
      SortedSet<Integer> dependent = GroupDependencyAnalyzer.dependentGroups(child, expression);
      int pos;
      if (dependent.isEmpty()) {
        pos = schema.createGroup();
        schema.setSingleState(pos);
      } else {
        pos = GroupDependencyAnalyzer.leadingGroup(child, dependent);
      }
      schema.insertToGroupAndScopeMayRepeat(expression, pos);
    }
    return schema.build();
  }

  public static Schema aggregate(
      List<BoundExpression> keys,
      List<BoundExpression> payloads,
      List<AggregateFunctionExpression> aggregates) {
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    for (BoundExpression key : keys) {
      schema.insertToGroupAndScopeMayRepeat(key, pos);
    }
    for (BoundExpression payload : payloads) {
      schema.insertToGroupAndScopeMayRepeat(payload, pos);
    }
    for (AggregateFunctionExpression aggregate : aggregates) {
      schema.insertToGroupAndScopeMayRepeat(aggregate, pos);
    }
    return schema.build();
  }

  /** Native {@code LogicalCountRelTable::computeFactorizedSchema}: one single-state group. */
  public static Schema countRelTable(BoundExpression countExpression) {
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    schema.insertToGroupAndScope(countExpression, pos);
    schema.setSingleState(pos);
    return schema.build();
  }

  public static Schema distinct(List<BoundExpression> keys, List<BoundExpression> payloads) {
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    for (BoundExpression key : keys) {
      schema.insertToGroupAndScopeMayRepeat(key, pos);
    }
    for (BoundExpression payload : payloads) {
      schema.insertToGroupAndScopeMayRepeat(payload, pos);
    }
    return schema.build();
  }

  public static Schema orderBy(Schema child) {
    SchemaBuilder schema = new SchemaBuilder();
    mergeSchema(child, child.expressionsInScope(), schema);
    return schema.build();
  }

  /** Native {@code LogicalAccumulate::computeFactorizedSchema} without a mark. */
  public static Schema accumulate(Schema child) {
    SchemaBuilder schema = new SchemaBuilder();
    mergeSchema(child, child.expressionsInScope(), schema);
    return schema.build();
  }

  /**
   * Native {@code LogicalHashJoin::computeFactorizedSchema}: build expressions in a key group move
   * into the probe's key group, the rest are materialized like a sink's payloads. A key missing on
   * either side maps no group; validation reports it.
   *
   * <p>Beyond native, when {@code batchedMatches} and {@link #batchesFlatMatches} holds, every new
   * build expression goes to one new unflat group instead, so the matches of a flat probe tuple
   * leave the probe several per batch rather than one. When {@code uniqueBuildKey}, every build
   * expression joins the probe key's group, since the key determines it.
   */
  public static Schema hashJoin(
      Schema probe,
      Schema build,
      List<JoinCondition> conditions,
      JoinType joinType,
      BoundExpression mark,
      boolean batchedMatches,
      boolean uniqueBuildKey) {
    if (conditions.isEmpty()) {
      throw new PlannerInvariantException("HASH_JOIN without join keys");
    }
    SchemaBuilder schema = new SchemaBuilder(probe);
    if (joinType == JoinType.MARK) {
      return markJoin(probe, conditions, mark, schema);
    }
    Map<Integer, Integer> buildToProbeKeyGroup = new LinkedHashMap<>();
    for (JoinCondition condition : conditions) {
      int buildPos = build.groupPos(condition.buildKey());
      int probePos = probe.groupPos(condition.probeKey());
      if (buildPos >= 0 && probePos >= 0) {
        buildToProbeKeyGroup.putIfAbsent(buildPos, probePos);
      }
    }
    if (batchedMatches && batchesFlatMatches(probe, build, conditions, joinType)) {
      return batchedFlatMatches(probe, build, buildToProbeKeyGroup, schema);
    }
    Integer uniqueKeyGroup =
        uniqueBuildKey ? buildToProbeKeyGroup.values().stream().findFirst().orElse(null) : null;
    List<BoundExpression> toMaterialize = new ArrayList<>();
    for (int buildPos = 0; buildPos < build.groups().size(); buildPos++) {
      // A unique build key determines every build column, so each joins the probe key's group.
      Integer probePos =
          uniqueKeyGroup != null ? uniqueKeyGroup : buildToProbeKeyGroup.get(buildPos);
      for (BoundExpression expression : build.expressionsInScope(buildPos)) {
        if (probePos != null) {
          schema.insertToGroupAndScopeMayRepeat(expression, probePos);
        } else {
          toMaterialize.add(expression);
        }
      }
    }
    mergeSchema(build, toMaterialize, schema);
    return schema.build();
  }

  /**
   * Whether an inner join's flat probe tuples take their matches in batches: every probe key group
   * is flat, and every new build expression is in a build key group or a flat build group, so each
   * match is one build row whose values all belong to it (an unflat non-key build group would make
   * every match its own list).
   */
  static boolean batchesFlatMatches(
      Schema probe, Schema build, List<JoinCondition> conditions, JoinType joinType) {
    if (joinType != JoinType.INNER) {
      return false;
    }
    Set<Integer> keyGroups = new HashSet<>();
    for (JoinCondition condition : conditions) {
      int probePos = probe.groupPos(condition.probeKey());
      int buildPos = build.groupPos(condition.buildKey());
      if (probePos < 0 || buildPos < 0 || !probe.group(probePos).flat()) {
        return false;
      }
      keyGroups.add(buildPos);
    }
    boolean any = false;
    for (int buildPos = 0; buildPos < build.groups().size(); buildPos++) {
      for (BoundExpression expression : build.expressionsInScope(buildPos)) {
        if (probe.inScope(expression)) {
          continue;
        }
        if (!keyGroups.contains(buildPos) && !build.group(buildPos).flat()) {
          return false;
        }
        any = true;
      }
    }
    return any;
  }

  private static Schema batchedFlatMatches(
      Schema probe,
      Schema build,
      Map<Integer, Integer> buildToProbeKeyGroup,
      SchemaBuilder schema) {
    int matches = schema.createGroup();
    for (int buildPos = 0; buildPos < build.groups().size(); buildPos++) {
      Integer probePos = buildToProbeKeyGroup.get(buildPos);
      for (BoundExpression expression : build.expressionsInScope(buildPos)) {
        if (!probe.inScope(expression)) {
          schema.insertToGroupAndScope(expression, matches);
        } else if (probePos != null) {
          schema.insertToGroupAndScopeMayRepeat(expression, probePos);
        }
      }
    }
    return schema.build();
  }

  /**
   * Native {@code computeFactorizedSchema} of a {@code MARK} join: the probe schema plus the mark
   * in the first probe key's group; the build side adds nothing. That probe keys in several groups
   * are flat is the factorization rule's job ({@link #requireFlatProbeKeys}), checked by the
   * validator. A key missing on the probe side maps no group; validation reports it.
   */
  private static Schema markJoin(
      Schema probe, List<JoinCondition> conditions, BoundExpression mark, SchemaBuilder schema) {
    int markPos = probe.groupPos(conditions.getFirst().probeKey());
    if (markPos >= 0) {
      schema.insertToGroupAndScope(mark, markPos);
    }
    return schema.build();
  }

  public static Schema intersect(
      Schema probe,
      List<Schema> builds,
      PropertyExpression intersectNodeId,
      List<PropertyExpression> keyNodeIds) {
    if (builds.size() != keyNodeIds.size() || builds.isEmpty()) {
      throw new PlannerInvariantException("INTERSECT needs one build per key node");
    }
    if (probe.inScope(intersectNodeId)) {
      throw new PlannerInvariantException("INTERSECT node already bound on the probe side");
    }
    SchemaBuilder schema = new SchemaBuilder(probe);
    int pos = schema.createGroup();
    schema.insertToGroupAndScope(intersectNodeId, pos);
    for (int i = 0; i < builds.size(); i++) {
      for (BoundExpression expression : builds.get(i).expressionsInScope()) {
        if (expression.equals(intersectNodeId) || expression.equals(keyNodeIds.get(i))) {
          continue;
        }
        schema.insertToGroupAndScope(expression, pos);
      }
    }
    return schema.build();
  }

  public static Schema crossProduct(Schema probe, Schema build) {
    SchemaBuilder schema = new SchemaBuilder(probe);
    mergeSchema(build, build.expressionsInScope(), schema);
    return schema.build();
  }

  /**
   * Native {@code LogicalQueryPrimaryKeyLookup::computeFactorizedSchema}: the node ID and the
   * fetched properties join the key's group of the child, keeping what is already in scope.
   */
  public static Schema queryPrimaryKeyLookup(
      Schema child, PropertyExpression key, List<PropertyExpression> properties) {
    int pos = child.groupPos(key);
    if (pos < 0) {
      throw new PlannerInvariantException(
          "QUERY_PRIMARY_KEY_LOOKUP key " + key.uniqueName() + " is not bound by its child");
    }
    SchemaBuilder schema = new SchemaBuilder(child);
    schema.insertToGroupAndScopeMayRepeat(key, pos);
    for (PropertyExpression property : properties) {
      schema.insertToGroupAndScopeMayRepeat(property, pos);
    }
    return schema.build();
  }

  /**
   * The value form of {@link #queryPrimaryKeyLookup}: the looked-up node's internal ID and its
   * properties join the group of the first expression of {@code child} that {@code key} reads.
   */
  public static Schema queryPrimaryKeyValueLookup(
      Schema child,
      BoundExpression key,
      PropertyExpression nodeId,
      List<PropertyExpression> properties) {
    if (child.inScope(nodeId)) {
      throw new PlannerInvariantException(
          "QUERY_PRIMARY_KEY_LOOKUP binds " + nodeId.uniqueName() + " twice");
    }
    if (!child.evaluable(key)) {
      throw new PlannerInvariantException(
          "QUERY_PRIMARY_KEY_LOOKUP key " + key.render() + " is not evaluable over its child");
    }
    List<BoundExpression> reads = GroupDependencyAnalyzer.dependentExpressions(child, key);
    if (reads.isEmpty()) {
      throw new PlannerInvariantException(
          "QUERY_PRIMARY_KEY_LOOKUP key " + key.render() + " reads nothing of its child");
    }
    int pos = child.groupPos(reads.getFirst());
    SchemaBuilder schema = new SchemaBuilder(child);
    schema.insertToGroupAndScope(nodeId, pos);
    for (PropertyExpression property : properties) {
      schema.insertToGroupAndScopeMayRepeat(property, pos);
    }
    return schema.build();
  }

  /** Native {@code FactorizationRewriter}: {@code FlattenAll} over the lookup key. */
  static SortedSet<Integer> queryPrimaryKeyLookupFlattens(Schema child, BoundExpression key) {
    return GroupDependencyAnalyzer.flattenAll(child, List.of(key));
  }

  /** Native {@code LogicalExpressionsScan::computeSchema}: one unflat group of the expressions. */
  public static Schema expressionsScan(List<BoundExpression> expressions) {
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    for (BoundExpression expression : expressions) {
      schema.insertToGroupAndScope(expression, pos);
    }
    return schema.build();
  }

  public static Schema dummyScan() {
    SchemaBuilder schema = new SchemaBuilder();
    schema.createGroup();
    return schema.build();
  }

  /**
   * Native {@code SinkOperatorUtil::mergeSchema}: flat payloads move to one new group (single-state
   * when unflat payloads exist too) and each unflat input group becomes a new group. Native visits
   * the unflat groups in {@code unordered_map} order; Ladybug4j uses ascending input position.
   */
  static void mergeSchema(Schema input, List<BoundExpression> payloads, SchemaBuilder result) {
    List<BoundExpression> flatPayloads = new ArrayList<>();
    TreeMap<Integer, List<BoundExpression>> unflatPerGroup = new TreeMap<>();
    for (BoundExpression payload : payloads) {
      int pos = input.groupPos(payload);
      if (input.group(pos).flat()) {
        flatPayloads.add(payload);
      } else {
        unflatPerGroup.computeIfAbsent(pos, ignored -> new ArrayList<>()).add(payload);
      }
    }
    if (unflatPerGroup.isEmpty()) {
      appendToNewGroup(result, flatPayloads);
      return;
    }
    if (!flatPayloads.isEmpty()) {
      result.setSingleState(appendToNewGroup(result, flatPayloads));
    }
    for (List<BoundExpression> group : unflatPerGroup.values()) {
      appendToNewGroup(result, group);
    }
  }

  private static int appendToNewGroup(SchemaBuilder schema, List<BoundExpression> payloads) {
    int pos = schema.createGroup();
    for (BoundExpression payload : payloads) {
      schema.insertToGroupAndScope(payload, pos);
    }
    return pos;
  }

  /** Whether every property belongs to {@code variableUniqueName} and none is the internal ID. */
  public static void requireOwnProperties(
      String variableUniqueName, List<PropertyExpression> properties, String operator) {
    for (PropertyExpression property : properties) {
      if (!property.variableUniqueName().equals(variableUniqueName)) {
        throw new PlannerInvariantException(
            operator + " reads " + property.uniqueName() + " of another variable");
      }
    }
  }

  public static void requireNotInternalId(List<PropertyExpression> properties, String operator) {
    for (PropertyExpression property : properties) {
      if (property.isInternalId()) {
        throw new PlannerInvariantException(operator + " scans the internal ID as a property");
      }
    }
  }

  /** The rel endpoint opposite {@code node}. */
  public static String otherEndpoint(RelExpression rel, NodeExpression node) {
    return rel.srcNodeName().equals(node.uniqueName()) ? rel.dstNodeName() : rel.srcNodeName();
  }
}
