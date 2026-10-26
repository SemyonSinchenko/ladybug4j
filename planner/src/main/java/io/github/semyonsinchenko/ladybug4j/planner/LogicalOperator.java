package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.TreeSet;

/**
 * One node of a logical plan, mirroring the native {@code planner::LogicalOperator} subclasses of
 * Ladybug {@code v0.21.1} that the read-only planner emits.
 *
 * <p>Every record derives its output {@link Schema} from its children with the native factorization
 * rule: the convenience constructors compute it, and the canonical constructor rejects a supplied
 * schema that differs. Construction also checks that every consumed expression is in the input
 * scope and that every group the operator's native rule requires flat is flat, throwing {@link
 * PlannerInvariantException} otherwise, so an operator can never consume a factorization domain it
 * has not declared.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}); safe to share between threads.
 */
public sealed interface LogicalOperator {

  /** The native operator type. */
  LogicalOperatorType type();

  /** Children in native order: probe before build, the only child otherwise. */
  List<LogicalOperator> children();

  /** The output factorization schema. */
  Schema schema();

  /** Native {@code getExpressionsForPrinting}. */
  String printExpressions();

  /** Legal physical forms other than the operator's own, for the optimizer to choose from. */
  default List<PhysicalAlternative> alternatives() {
    return List.of();
  }

  private static Schema checked(Schema supplied, Schema derived, LogicalOperatorType type) {
    if (supplied != null && !supplied.equals(derived)) {
      throw new PlannerInvariantException(type + " schema differs from its native rule");
    }
    return derived;
  }

  /** Native {@code LogicalScanNodeTable}: a node's internal ID plus the scanned properties. */
  record ScanNodeTable(
      NodeExpression node,
      List<Long> tableIds,
      List<PropertyExpression> properties,
      ScanNodeTableType scanType,
      List<PhysicalAlternative> alternatives,
      Schema schema)
      implements LogicalOperator {

    public ScanNodeTable {
      Objects.requireNonNull(node, "node");
      tableIds = List.copyOf(tableIds);
      properties = List.copyOf(properties);
      Objects.requireNonNull(scanType, "scanType");
      alternatives = List.copyOf(alternatives);
      OperatorSchemas.requireOwnProperties(node.uniqueName(), properties, "SCAN_NODE_TABLE");
      OperatorSchemas.requireNotInternalId(properties, "SCAN_NODE_TABLE");
      schema =
          checked(
              schema,
              OperatorSchemas.scan(node, properties, scanType),
              LogicalOperatorType.SCAN_NODE_TABLE);
    }

    public ScanNodeTable(
        NodeExpression node,
        List<Long> tableIds,
        List<PropertyExpression> properties,
        List<PhysicalAlternative> alternatives) {
      this(node, tableIds, properties, ScanNodeTableType.SCAN, alternatives, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.SCAN_NODE_TABLE;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of();
    }

    @Override
    public String printExpressions() {
      return node.internalId().render()
          + " "
          + BoundExpression.renderAll(List.<BoundExpression>copyOf(properties));
    }
  }

  /** Native {@code LogicalExtend}: one non-recursive relationship hop from a bound node. */
  record Extend(
      NodeExpression boundNode,
      NodeExpression nbrNode,
      RelExpression rel,
      ExtendDirection direction,
      boolean extendFromSource,
      List<PropertyExpression> properties,
      LogicalOperator child,
      List<PhysicalAlternative> alternatives,
      Schema schema)
      implements LogicalOperator {

    public Extend {
      Objects.requireNonNull(boundNode, "boundNode");
      Objects.requireNonNull(nbrNode, "nbrNode");
      Objects.requireNonNull(rel, "rel");
      Objects.requireNonNull(direction, "direction");
      properties = List.copyOf(properties);
      Objects.requireNonNull(child, "child");
      alternatives = List.copyOf(alternatives);
      OperatorSchemas.requireOwnProperties(rel.uniqueName(), properties, "EXTEND");
      boolean endpoints =
          (rel.srcNodeName().equals(boundNode.uniqueName())
                  && rel.dstNodeName().equals(nbrNode.uniqueName()))
              || (rel.dstNodeName().equals(boundNode.uniqueName())
                  && rel.srcNodeName().equals(nbrNode.uniqueName()));
      if (!endpoints || extendFromSource != rel.srcNodeName().equals(boundNode.uniqueName())) {
        throw new PlannerInvariantException("EXTEND endpoints do not match " + rel.uniqueName());
      }
      schema =
          checked(
              schema,
              OperatorSchemas.extend(child.schema(), boundNode, nbrNode, properties),
              LogicalOperatorType.EXTEND);
    }

    public Extend(
        NodeExpression boundNode,
        NodeExpression nbrNode,
        RelExpression rel,
        ExtendDirection direction,
        List<PropertyExpression> properties,
        LogicalOperator child,
        List<PhysicalAlternative> alternatives) {
      this(
          boundNode,
          nbrNode,
          rel,
          direction,
          rel.srcNodeName().equals(boundNode.uniqueName()),
          properties,
          child,
          alternatives,
          null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.EXTEND;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    /** Native {@code BaseLogicalExtend::getExpressionsForPrinting}. */
    @Override
    public String printExpressions() {
      String relText = rel.render();
      return switch (direction) {
        case FWD -> boundNode.render() + "-" + relText + "->" + nbrNode.render();
        case BWD -> boundNode.render() + "<-" + relText + "-" + nbrNode.render();
        case BOTH -> boundNode.render() + "<-" + relText + "->" + nbrNode.render();
      };
    }
  }

  /**
   * Native {@code LogicalNodeLabelFilter}: keeps rows whose node belongs to one of {@code tableIds}
   * (sorted), emitted when a multi-table node binds tables a relationship cannot reach.
   */
  record NodeLabelFilter(
      PropertyExpression nodeId, List<Long> tableIds, LogicalOperator child, Schema schema)
      implements LogicalOperator {

    public NodeLabelFilter {
      Objects.requireNonNull(nodeId, "nodeId");
      tableIds = List.copyOf(new TreeSet<>(tableIds));
      Objects.requireNonNull(child, "child");
      OperatorSchemas.requireInScope(child.schema(), nodeId, "NODE_LABEL_FILTER");
      schema = checked(schema, child.schema(), LogicalOperatorType.NODE_LABEL_FILTER);
    }

    public NodeLabelFilter(PropertyExpression nodeId, List<Long> tableIds, LogicalOperator child) {
      this(nodeId, tableIds, child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.NODE_LABEL_FILTER;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public String printExpressions() {
      return nodeId.render();
    }
  }

  /** Native {@code LogicalFlatten}: one factorization group becomes flat. */
  record Flatten(int groupPos, LogicalOperator child, Schema schema) implements LogicalOperator {

    public Flatten {
      Objects.requireNonNull(child, "child");
      schema =
          checked(
              schema,
              OperatorSchemas.flatten(child.schema(), groupPos),
              LogicalOperatorType.FLATTEN);
    }

    public Flatten(int groupPos, LogicalOperator child) {
      this(groupPos, child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.FLATTEN;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public String printExpressions() {
      return "";
    }
  }

  /** Native {@code LogicalFilter}: one {@code BOOL} conjunct. */
  record Filter(BoundExpression predicate, LogicalOperator child, Schema schema)
      implements LogicalOperator {

    public Filter {
      Objects.requireNonNull(predicate, "predicate");
      Objects.requireNonNull(child, "child");
      schema =
          checked(
              schema,
              OperatorSchemas.filter(child.schema(), predicate),
              LogicalOperatorType.FILTER);
    }

    public Filter(BoundExpression predicate, LogicalOperator child) {
      this(predicate, child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.FILTER;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public String printExpressions() {
      return predicate.render();
    }
  }

  /** Native {@code LogicalProjection}: narrows the scope to the projected expressions. */
  record Projection(List<BoundExpression> expressions, LogicalOperator child, Schema schema)
      implements LogicalOperator {

    public Projection {
      expressions = List.copyOf(expressions);
      Objects.requireNonNull(child, "child");
      schema =
          checked(
              schema,
              OperatorSchemas.projection(child.schema(), expressions),
              LogicalOperatorType.PROJECTION);
    }

    public Projection(List<BoundExpression> expressions, LogicalOperator child) {
      this(expressions, child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.PROJECTION;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public String printExpressions() {
      return BoundExpression.renderAll(expressions);
    }
  }

  /** Native {@code LogicalAggregate}: grouping keys and aggregates in one output group. */
  record Aggregate(
      List<BoundExpression> keys,
      List<AggregateFunctionExpression> aggregates,
      LogicalOperator child,
      List<PhysicalAlternative> alternatives,
      Schema schema)
      implements LogicalOperator {

    public Aggregate {
      keys = List.copyOf(keys);
      aggregates = List.copyOf(aggregates);
      Objects.requireNonNull(child, "child");
      alternatives = List.copyOf(alternatives);
      if (aggregates.isEmpty()) {
        throw new PlannerInvariantException("AGGREGATE without aggregates");
      }
      schema =
          checked(
              schema,
              OperatorSchemas.aggregate(child.schema(), keys, aggregates),
              LogicalOperatorType.AGGREGATE);
    }

    public Aggregate(
        List<BoundExpression> keys,
        List<AggregateFunctionExpression> aggregates,
        LogicalOperator child,
        List<PhysicalAlternative> alternatives) {
      this(keys, aggregates, child, alternatives, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.AGGREGATE;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    /** Native {@code LogicalAggregate::getExpressionsForPrinting}, trailing separators included. */
    @Override
    public String printExpressions() {
      StringBuilder out = new StringBuilder("Group By [");
      for (BoundExpression key : keys) {
        out.append(key.render()).append(", ");
      }
      out.append("], Aggregate [");
      for (AggregateFunctionExpression aggregate : aggregates) {
        out.append(aggregate.render()).append(", ");
      }
      return out.append("]").toString();
    }
  }

  /** Native {@code LogicalDistinct} over keys without payloads. */
  record Distinct(List<BoundExpression> keys, LogicalOperator child, Schema schema)
      implements LogicalOperator {

    public Distinct {
      keys = List.copyOf(keys);
      Objects.requireNonNull(child, "child");
      if (keys.isEmpty()) {
        throw new PlannerInvariantException("DISTINCT without keys");
      }
      schema =
          checked(
              schema, OperatorSchemas.distinct(child.schema(), keys), LogicalOperatorType.DISTINCT);
    }

    public Distinct(List<BoundExpression> keys, LogicalOperator child) {
      this(keys, child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.DISTINCT;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public String printExpressions() {
      return BoundExpression.renderAll(keys);
    }
  }

  /** Native {@code LogicalOrderBy} without a fused limit (top-k is an optimizer rewrite). */
  record OrderBy(
      List<BoundExpression> keys, List<Boolean> ascending, LogicalOperator child, Schema schema)
      implements LogicalOperator {

    public OrderBy {
      keys = List.copyOf(keys);
      ascending = List.copyOf(ascending);
      Objects.requireNonNull(child, "child");
      if (keys.isEmpty() || keys.size() != ascending.size()) {
        throw new PlannerInvariantException("ORDER_BY needs one direction per key");
      }
      schema =
          checked(
              schema, OperatorSchemas.orderBy(child.schema(), keys), LogicalOperatorType.ORDER_BY);
    }

    public OrderBy(List<BoundExpression> keys, List<Boolean> ascending, LogicalOperator child) {
      this(keys, ascending, child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.ORDER_BY;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    /** Native prints the keys followed by a space (and a fused skip/limit, never set here). */
    @Override
    public String printExpressions() {
      return BoundExpression.renderAll(keys) + " ";
    }
  }

  /** Native {@code LogicalMultiplicityReducer}: expands multiplicities before a limit. */
  record MultiplicityReducer(LogicalOperator child, Schema schema) implements LogicalOperator {

    public MultiplicityReducer {
      Objects.requireNonNull(child, "child");
      schema = checked(schema, child.schema(), LogicalOperatorType.MULTIPLICITY_REDUCER);
    }

    public MultiplicityReducer(LogicalOperator child) {
      this(child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.MULTIPLICITY_REDUCER;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public String printExpressions() {
      return "";
    }
  }

  /** Native {@code LogicalLimit} with the binder-evaluated row counts. */
  record Limit(OptionalLong skip, OptionalLong limit, LogicalOperator child, Schema schema)
      implements LogicalOperator {

    public Limit {
      Objects.requireNonNull(skip, "skip");
      Objects.requireNonNull(limit, "limit");
      Objects.requireNonNull(child, "child");
      if (skip.isEmpty() && limit.isEmpty()) {
        throw new PlannerInvariantException("LIMIT without skip or limit");
      }
      schema = checked(schema, OperatorSchemas.limit(child.schema()), LogicalOperatorType.LIMIT);
    }

    public Limit(OptionalLong skip, OptionalLong limit, LogicalOperator child) {
      this(skip, limit, child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.LIMIT;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public String printExpressions() {
      StringBuilder out = new StringBuilder();
      if (skip.isPresent()) {
        out.append("SKIP ").append(skip.getAsLong());
      }
      if (limit.isPresent()) {
        out.append(out.isEmpty() ? "" : ",").append("LIMIT ").append(limit.getAsLong());
      }
      return out.toString();
    }
  }

  /**
   * Native {@code LogicalHashJoin} of type {@code INNER} on node internal IDs; probe is the first
   * child. Several keys close a cycle.
   */
  record HashJoin(
      List<PropertyExpression> joinNodeIds,
      JoinType joinType,
      LogicalOperator probe,
      LogicalOperator build,
      List<PhysicalAlternative> alternatives,
      Schema schema)
      implements LogicalOperator {

    public HashJoin {
      joinNodeIds = List.copyOf(joinNodeIds);
      Objects.requireNonNull(joinType, "joinType");
      Objects.requireNonNull(probe, "probe");
      Objects.requireNonNull(build, "build");
      alternatives = List.copyOf(alternatives);
      if (joinType != JoinType.INNER) {
        throw new PlannerInvariantException("only INNER hash joins are planned");
      }
      for (PropertyExpression key : joinNodeIds) {
        if (!key.isInternalId()) {
          throw new PlannerInvariantException("HASH_JOIN keys are internal IDs");
        }
      }
      schema =
          checked(
              schema,
              OperatorSchemas.hashJoin(probe.schema(), build.schema(), joinNodeIds, build),
              LogicalOperatorType.HASH_JOIN);
    }

    public HashJoin(
        List<PropertyExpression> joinNodeIds,
        LogicalOperator probe,
        LogicalOperator build,
        List<PhysicalAlternative> alternatives) {
      this(joinNodeIds, JoinType.INNER, probe, build, alternatives, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.HASH_JOIN;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(probe, build);
    }

    /** Native node-ID-only joins print their ID renderings sorted ({@code toStringOrdered}). */
    @Override
    public String printExpressions() {
      List<String> rendered = new ArrayList<>();
      for (PropertyExpression key : joinNodeIds) {
        rendered.add(key.render());
      }
      rendered.sort(null);
      return String.join(",", rendered);
    }
  }

  /** Native {@code LogicalIntersect}: worst-case optimal join of adjacency lists at one node. */
  record Intersect(
      PropertyExpression intersectNodeId,
      List<PropertyExpression> keyNodeIds,
      LogicalOperator probe,
      List<LogicalOperator> builds,
      Schema schema)
      implements LogicalOperator {

    public Intersect {
      Objects.requireNonNull(intersectNodeId, "intersectNodeId");
      keyNodeIds = List.copyOf(keyNodeIds);
      Objects.requireNonNull(probe, "probe");
      builds = List.copyOf(builds);
      List<Schema> buildSchemas = new ArrayList<>();
      for (LogicalOperator build : builds) {
        buildSchemas.add(build.schema());
      }
      schema =
          checked(
              schema,
              OperatorSchemas.intersect(probe.schema(), buildSchemas, intersectNodeId, keyNodeIds),
              LogicalOperatorType.INTERSECT);
    }

    public Intersect(
        PropertyExpression intersectNodeId,
        List<PropertyExpression> keyNodeIds,
        LogicalOperator probe,
        List<LogicalOperator> builds) {
      this(intersectNodeId, keyNodeIds, probe, builds, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.INTERSECT;
    }

    @Override
    public List<LogicalOperator> children() {
      List<LogicalOperator> result = new ArrayList<>(builds.size() + 1);
      result.add(probe);
      result.addAll(builds);
      return List.copyOf(result);
    }

    @Override
    public String printExpressions() {
      return intersectNodeId.render();
    }
  }

  /** Native {@code LogicalCrossProduct} of two disconnected subplans. */
  record CrossProduct(LogicalOperator probe, LogicalOperator build, Schema schema)
      implements LogicalOperator {

    public CrossProduct {
      Objects.requireNonNull(probe, "probe");
      Objects.requireNonNull(build, "build");
      schema =
          checked(
              schema,
              OperatorSchemas.crossProduct(probe.schema(), build.schema()),
              LogicalOperatorType.CROSS_PRODUCT);
    }

    public CrossProduct(LogicalOperator probe, LogicalOperator build) {
      this(probe, build, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.CROSS_PRODUCT;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(probe, build);
    }

    @Override
    public String printExpressions() {
      return "";
    }
  }

  /** Native {@code LogicalDummyScan}: the single empty row of a statement without a pattern. */
  record DummyScan(Schema schema) implements LogicalOperator {

    public DummyScan {
      schema = checked(schema, OperatorSchemas.dummyScan(), LogicalOperatorType.DUMMY_SCAN);
    }

    public DummyScan() {
      this(null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.DUMMY_SCAN;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of();
    }

    @Override
    public String printExpressions() {
      return "";
    }
  }

  /**
   * Native {@code LogicalEmptyResult}: the leaf replacing the plan of a query graph that binds no
   * table, keeping that plan's schema so consumers still type-check.
   */
  record EmptyResult(Schema schema) implements LogicalOperator {

    public EmptyResult {
      Objects.requireNonNull(schema, "schema");
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.EMPTY_RESULT;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of();
    }

    @Override
    public String printExpressions() {
      return "";
    }
  }
}
