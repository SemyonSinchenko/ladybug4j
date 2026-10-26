package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The native {@code computeFactorizedSchema} and {@code getGroupsPosToFlatten*} rules of each
 * logical operator, plus the scope checks every operator runs on construction (design D2, D4). The
 * flatten rules return only groups that are still unflat, so an operator whose inputs were
 * flattened by the planner sees an empty requirement.
 */
final class OperatorSchemas {

  private OperatorSchemas() {}

  // Scope and flatness checks.

  /** Native {@code Schema::evaluable}: literals, in-scope expressions, and their compositions. */
  static boolean evaluable(Schema schema, BoundExpression expression) {
    if (expression instanceof LiteralExpression || schema.inScope(expression)) {
      return true;
    }
    if (expression.children().isEmpty()) {
      return false;
    }
    for (BoundExpression child : expression.children()) {
      if (!evaluable(schema, child)) {
        return false;
      }
    }
    return true;
  }

  static void requireEvaluable(Schema schema, BoundExpression expression, String operator) {
    if (!evaluable(schema, expression)) {
      throw new PlannerInvariantException(
          operator + " consumes " + expression.uniqueName() + " outside its input scope");
    }
  }

  static void requireInScope(Schema schema, BoundExpression expression, String operator) {
    if (!schema.inScope(expression)) {
      throw new PlannerInvariantException(
          operator + " requires " + expression.uniqueName() + " in its input scope");
    }
  }

  static void requireFlattened(SortedSet<Integer> stillUnflat, String operator) {
    if (!stillUnflat.isEmpty()) {
      throw new PlannerInvariantException(
          operator + " requires flat factorization groups " + stillUnflat);
    }
  }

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
  static SortedSet<Integer> extendFlattens(Schema child, NodeExpression boundNode) {
    SortedSet<Integer> result = new TreeSet<>();
    int pos = child.groupPos(boundNode.internalId());
    if (pos >= 0 && !child.group(pos).flat()) {
      result.add(pos);
    }
    return result;
  }

  static SortedSet<Integer> hashJoinProbeFlattens(
      Schema probe, List<PropertyExpression> keys, LogicalOperator build) {
    SortedSet<Integer> result = new TreeSet<>();
    if (!requireFlatProbeKeys(keys, build)) {
      return result;
    }
    for (PropertyExpression key : keys) {
      int pos = probe.groupPos(key);
      if (pos >= 0 && !probe.group(pos).flat()) {
        result.add(pos);
      }
    }
    return result;
  }

  static SortedSet<Integer> hashJoinBuildFlattens(Schema build, List<PropertyExpression> keys) {
    SortedSet<Integer> keyGroups = new TreeSet<>();
    for (PropertyExpression key : keys) {
      keyGroups.add(build.groupPos(key));
    }
    return GroupDependencyAnalyzer.flattenAllButOne(build, keyGroups);
  }

  /**
   * Native {@code LogicalHashJoin::requireFlatProbeKeys} for inner node-ID joins: several keys, or
   * a build key that is not the node ID of the scan at the build side's root chain.
   */
  static boolean requireFlatProbeKeys(List<PropertyExpression> keys, LogicalOperator build) {
    return keys.size() > 1 || !isUnique(build, keys.getFirst());
  }

  /** Native {@code JoinNodeIDUniquenessAnalyzer::isUnique}. */
  private static boolean isUnique(LogicalOperator operator, PropertyExpression nodeId) {
    return switch (operator) {
      case LogicalOperator.Filter filter -> isUnique(filter.child(), nodeId);
      case LogicalOperator.Flatten flatten -> isUnique(flatten.child(), nodeId);
      case LogicalOperator.Limit limit -> isUnique(limit.child(), nodeId);
      case LogicalOperator.Projection projection -> isUnique(projection.child(), nodeId);
      case LogicalOperator.ScanNodeTable scan -> scan.node().internalId().equals(nodeId);
      default -> false;
    };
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

  static Schema scan(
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

  static Schema extend(
      Schema child,
      NodeExpression boundNode,
      NodeExpression nbrNode,
      List<PropertyExpression> properties) {
    requireInScope(child, boundNode.internalId(), "EXTEND");
    requireFlattened(extendFlattens(child, boundNode), "EXTEND");
    if (child.inScope(nbrNode.internalId())) {
      throw new PlannerInvariantException(
          "EXTEND rebinds " + nbrNode.internalId().uniqueName() + "; cycles close by join");
    }
    SchemaBuilder schema = new SchemaBuilder(child);
    int pos = schema.createGroup();
    schema.insertToGroupAndScope(nbrNode.internalId(), pos);
    for (PropertyExpression property : properties) {
      schema.insertToGroupAndScope(property, pos);
    }
    return schema.build();
  }

  static Schema flatten(Schema child, int groupPos) {
    if (groupPos < 0 || groupPos >= child.groups().size() || child.group(groupPos).flat()) {
      throw new PlannerInvariantException("FLATTEN of a flat or missing group " + groupPos);
    }
    SchemaBuilder schema = new SchemaBuilder(child);
    schema.flattenGroup(groupPos);
    return schema.build();
  }

  static Schema filter(Schema child, BoundExpression predicate) {
    requireEvaluable(child, predicate, "FILTER");
    requireFlattened(filterFlattens(child, predicate), "FILTER");
    return child;
  }

  static Schema projection(Schema child, List<BoundExpression> expressions) {
    SchemaBuilder schema = new SchemaBuilder(child);
    schema.clearScope();
    for (BoundExpression expression : expressions) {
      requireEvaluable(child, expression, "PROJECTION");
      int childPos = child.groupPos(expression);
      if (childPos >= 0) {
        schema.insertToScopeMayRepeat(expression, childPos);
        continue;
      }
      SortedSet<Integer> dependent = GroupDependencyAnalyzer.dependentGroups(child, expression);
      GroupDependencyAnalyzer.requireAtMostOneUnflat(child, dependent);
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

  static Schema aggregate(
      Schema child, List<BoundExpression> keys, List<AggregateFunctionExpression> aggregates) {
    for (BoundExpression key : keys) {
      requireEvaluable(child, key, "AGGREGATE");
    }
    for (AggregateFunctionExpression aggregate : aggregates) {
      for (BoundExpression input : aggregate.children()) {
        requireEvaluable(child, input, "AGGREGATE");
      }
    }
    requireFlattened(aggregateFlattens(child, keys, aggregates), "AGGREGATE");
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    for (BoundExpression key : keys) {
      schema.insertToGroupAndScopeMayRepeat(key, pos);
    }
    for (AggregateFunctionExpression aggregate : aggregates) {
      schema.insertToGroupAndScopeMayRepeat(aggregate, pos);
    }
    return schema.build();
  }

  static Schema distinct(Schema child, List<BoundExpression> keys) {
    for (BoundExpression key : keys) {
      requireEvaluable(child, key, "DISTINCT");
    }
    requireFlattened(distinctFlattens(child, keys), "DISTINCT");
    SchemaBuilder schema = new SchemaBuilder();
    int pos = schema.createGroup();
    for (BoundExpression key : keys) {
      schema.insertToGroupAndScopeMayRepeat(key, pos);
    }
    return schema.build();
  }

  static Schema orderBy(Schema child, List<BoundExpression> keys) {
    for (BoundExpression key : keys) {
      requireEvaluable(child, key, "ORDER_BY");
    }
    requireFlattened(orderByFlattens(child, keys), "ORDER_BY");
    SchemaBuilder schema = new SchemaBuilder();
    mergeSchema(child, child.expressionsInScope(), schema);
    return schema.build();
  }

  static Schema limit(Schema child) {
    requireFlattened(limitFlattens(child), "LIMIT");
    return child;
  }

  static Schema hashJoin(
      Schema probe, Schema build, List<PropertyExpression> keys, LogicalOperator buildOperator) {
    if (keys.isEmpty()) {
      throw new PlannerInvariantException("HASH_JOIN without join keys");
    }
    for (PropertyExpression key : keys) {
      requireInScope(probe, key, "HASH_JOIN probe");
      requireInScope(build, key, "HASH_JOIN build");
    }
    requireFlattened(hashJoinProbeFlattens(probe, keys, buildOperator), "HASH_JOIN probe");
    requireFlattened(hashJoinBuildFlattens(build, keys), "HASH_JOIN build");
    SchemaBuilder schema = new SchemaBuilder(probe);
    Map<Integer, Integer> buildToProbeKeyGroup = new LinkedHashMap<>();
    for (PropertyExpression key : keys) {
      buildToProbeKeyGroup.putIfAbsent(build.groupPos(key), probe.groupPos(key));
    }
    List<BoundExpression> toMaterialize = new ArrayList<>();
    for (int buildPos = 0; buildPos < build.groups().size(); buildPos++) {
      Integer probePos = buildToProbeKeyGroup.get(buildPos);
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

  static Schema intersect(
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
    requireFlattened(keyGroupFlattens(probe, keyNodeIds), "INTERSECT probe");
    for (int i = 0; i < builds.size(); i++) {
      requireInScope(probe, keyNodeIds.get(i), "INTERSECT probe");
      requireInScope(builds.get(i), keyNodeIds.get(i), "INTERSECT build");
      requireInScope(builds.get(i), intersectNodeId, "INTERSECT build");
      requireFlattened(
          keyGroupFlattens(builds.get(i), List.of(keyNodeIds.get(i))), "INTERSECT build");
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

  static Schema crossProduct(Schema probe, Schema build) {
    SchemaBuilder schema = new SchemaBuilder(probe);
    mergeSchema(build, build.expressionsInScope(), schema);
    return schema.build();
  }

  static Schema dummyScan() {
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
  static void requireOwnProperties(
      String variableUniqueName, List<PropertyExpression> properties, String operator) {
    for (PropertyExpression property : properties) {
      if (!property.variableUniqueName().equals(variableUniqueName)) {
        throw new PlannerInvariantException(
            operator + " reads " + property.uniqueName() + " of another variable");
      }
    }
  }

  static void requireNotInternalId(List<PropertyExpression> properties, String operator) {
    for (PropertyExpression property : properties) {
      if (property.isInternalId()) {
        throw new PlannerInvariantException(operator + " scans the internal ID as a property");
      }
    }
  }

  /** The rel endpoint opposite {@code node}. */
  static String otherEndpoint(RelExpression rel, NodeExpression node) {
    return rel.srcNodeName().equals(node.uniqueName()) ? rel.dstNodeName() : rel.srcNodeName();
  }
}
