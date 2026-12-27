package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.SemiMaskCandidate;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The built-in opt-in rule that groups by a node's internal ID instead of its properties: an
 * aggregate keyed by properties of a single-table node first aggregates by the node's internal ID,
 * then joins the node table for the key properties, once per group, and aggregates again by the
 * original keys with merge functions ({@code SUM} of counts and sums, {@code MIN} of minima, {@code
 * MAX} of maxima). The second aggregate is needed because a property is not a key of the node: two
 * nodes may share a name. When every replaced key is its node's primary key, the ID makes the same
 * groups, the join only reads the keys, no second aggregate runs, and any aggregate qualifies. The
 * input carries no property for the key any more, so projection pruning drops it from the scans and
 * joins below, and the join that only fetched it disappears.
 *
 * <p>A key qualifies when it is a {@code STRING} property, whose copies through joins and whose
 * hashing the rewrite saves, and no primary-key lookup of the input already fetches it per row; on
 * LDBC SF1, grouping by the ID lost for fixed-width keys and for looked-up keys. The node's
 * internal ID must be in scope below the projection and never null (not bound by an optional
 * match), and the aggregate has no payloads. Without a primary key, its aggregates are {@code
 * COUNT_STAR}, non-distinct {@code COUNT}, non-distinct {@code SUM} over integers, {@code MIN} or
 * {@code MAX}. Counts are summed as 128-bit integers and cast back to {@code INT64} under their
 * original name; the sum of a group's partial counts is its count, so the cast cannot overflow.
 * Floating sums are excluded because re-associating them changes their bits.
 */
final class AggregateKeysByNodeId implements OptimizerRule {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  @Override
  public String name() {
    return "AggregateKeysByNodeId";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("RemoveUnnecessaryJoinOptimizer"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator ->
            operator instanceof Aggregate aggregate ? rewrite(aggregate, context) : operator);
  }

  private static LogicalOperator rewrite(Aggregate aggregate, RuleContext context) {
    if (!aggregate.payloads().isEmpty()
        || aggregate.keys().isEmpty()
        || !(aggregate.child() instanceof Projection projection)) {
      return aggregate;
    }
    LogicalOperator input = projection.child();
    // Node unique name -> the node and the key properties it supplies, in key order.
    Map<String, NodeExpression> nodes = new LinkedHashMap<>();
    Map<String, List<PropertyExpression>> properties = new LinkedHashMap<>();
    for (BoundExpression key : aggregate.keys()) {
      if (!(key instanceof PropertyExpression property) || property.isInternalId()) {
        continue;
      }
      NodeExpression node = node(input, property.variableUniqueName());
      if (node == null || !groupable(node, property, input)) {
        continue;
      }
      nodes.putIfAbsent(node.uniqueName(), node);
      properties.computeIfAbsent(node.uniqueName(), ignored -> new ArrayList<>()).add(property);
    }
    if (nodes.isEmpty()) {
      return aggregate;
    }
    // A primary key is a function of the internal ID and the ID of the key, so grouping by the ID
    // makes the same groups and the aggregates need no merge.
    boolean sameGroups = true;
    for (List<PropertyExpression> keyProperties : properties.values()) {
      for (PropertyExpression property : keyProperties) {
        sameGroups &= property.infos().getFirst().primaryKey();
      }
    }
    if (!sameGroups) {
      for (AggregateFunctionExpression function : aggregate.aggregates()) {
        if (!mergeable(function)) {
          return aggregate;
        }
      }
    }
    List<BoundExpression> firstKeys = new ArrayList<>();
    for (BoundExpression key : aggregate.keys()) {
      BoundExpression replaced = key;
      if (key instanceof PropertyExpression property
          && properties.containsKey(property.variableUniqueName())
          && properties.get(property.variableUniqueName()).contains(property)) {
        replaced = nodes.get(property.variableUniqueName()).internalId();
      }
      if (!containsName(firstKeys, replaced)) {
        firstKeys.add(replaced);
      }
    }
    List<BoundExpression> projected = new ArrayList<>(firstKeys);
    List<AggregateFunctionExpression> partials = new ArrayList<>();
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      for (BoundExpression argument : function.children()) {
        if (!containsName(projected, argument)) {
          projected.add(argument);
        }
      }
      partials.add(
          sameGroups
              ? function
              : function.rebound(
                  function.uniqueName() + "#partial", function.overload(), function.children()));
    }
    Projection firstInput = new Projection(projected, input);
    LogicalOperator plan =
        new Aggregate(firstKeys, List.of(), partials, pruned(firstInput, context), List.of(), null);
    for (NodeExpression node : nodes.values()) {
      List<PropertyExpression> keyProperties = properties.get(node.uniqueName());
      ScanNodeTable scan =
          new ScanNodeTable(
              node,
              List.of(keyProperties.getFirst().infos().getFirst().tableId()),
              keyProperties,
              List.of());
      plan =
          new HashJoin(
              List.of(node.internalId()),
              plan,
              scan,
              List.of(new SemiMaskCandidate(node.internalId())));
    }
    List<BoundExpression> outputs = new ArrayList<>(aggregate.keys());
    if (sameGroups) {
      outputs.addAll(aggregate.aggregates());
      context.reason(
          Describe.operator(aggregate)
              + ": grouped by the internal IDs of "
              + nodes.keySet()
              + ", whose primary keys it read");
      return new Projection(outputs, plan);
    }
    List<AggregateFunctionExpression> merges = new ArrayList<>();
    for (int i = 0; i < aggregate.aggregates().size(); i++) {
      AggregateFunctionExpression function = aggregate.aggregates().get(i);
      AggregateFunctionExpression partial = partials.get(i);
      AggregateKind kind = AggregateKind.of(function.overload());
      boolean count = kind == AggregateKind.COUNT_STAR || kind == AggregateKind.COUNT;
      String mergeName = count ? function.uniqueName() + "#merge" : function.uniqueName();
      AggregateFunctionExpression merge =
          function.rebound(mergeName, mergeOverload(kind, partial.type().id()), List.of(partial));
      merges.add(merge);
      outputs.add(
          count
              ? ScalarFunctionExpression.castOf(
                  merge,
                  REGISTRY.integerCast(merge.type().id(), LogicalTypeId.INT64).orElseThrow(),
                  LogicalType.of(LogicalTypeId.INT64),
                  function.uniqueName())
              : merge);
    }
    LogicalOperator merged =
        new Aggregate(aggregate.keys(), List.of(), merges, plan, List.of(), null);
    context.reason(
        Describe.operator(aggregate) + ": grouped by the internal IDs of " + nodes.keySet());
    return new Projection(outputs, merged);
  }

  /**
   * The keys this rule will replace that the query reads only as aggregate keys, per node: the
   * join-order step plans without them, so join order is chosen for the internal IDs the rule
   * groups by, and fetches them above its chosen plan until this rule moves the fetch above the
   * aggregate. The conditions are the rule's own, read from the bound projection; a primary-key
   * lookup cannot supply such a key, because no scan reads it during join order.
   */
  static Map<NodeExpression, List<PropertyExpression>> withheldKeys(BoundStatement statement) {
    Map<BoundProjectionBody, List<Planner.AggregateOnlyKey>> byBody = new IdentityHashMap<>();
    List<BoundProjectionBody> bodies = new ArrayList<>();
    for (Planner.AggregateOnlyKey key : Planner.aggregateOnlyKeys(statement)) {
      if (!key.node().optional()
          && !key.property().optionalVariable()
          && key.property().infos().size() == 1
          && key.property().infos().getFirst().exists()
          && key.property().type().id() == LogicalTypeId.STRING) {
        if (!byBody.containsKey(key.body())) {
          bodies.add(key.body());
        }
        byBody.computeIfAbsent(key.body(), ignored -> new ArrayList<>()).add(key);
      }
    }
    Map<NodeExpression, List<PropertyExpression>> result = new LinkedHashMap<>();
    for (BoundProjectionBody body : bodies) {
      List<Planner.AggregateOnlyKey> keys = byBody.get(body);
      boolean sameGroups = true;
      for (Planner.AggregateOnlyKey key : keys) {
        sameGroups &= key.property().infos().getFirst().primaryKey();
      }
      boolean mergeable = true;
      for (BoundExpression aggregate : body.aggregateExpressions()) {
        mergeable &=
            aggregate instanceof AggregateFunctionExpression function && mergeable(function);
      }
      if (!sameGroups && !mergeable) {
        continue;
      }
      for (Planner.AggregateOnlyKey key : keys) {
        result.computeIfAbsent(key.node(), ignored -> new ArrayList<>()).add(key.property());
      }
    }
    return result;
  }

  /** The aggregates whose partial results merge without changing the result. */
  private static boolean mergeable(AggregateFunctionExpression function) {
    FunctionOverload overload = function.overload();
    if (overload.distinct()) {
      return false;
    }
    return switch (AggregateKind.of(overload)) {
      case COUNT_STAR, COUNT, MIN, MAX -> true;
      case SUM ->
          function.type().id() == LogicalTypeId.INT128
              || function.type().id() == LogicalTypeId.UINT128;
      // A plugin's partial result is its finished value, not its state; partial COLLECT lists
      // would need a list concatenation aggregate.
      case AVG, PLUGIN, COLLECT -> false;
    };
  }

  /**
   * The non-distinct aggregate of {@code kind}'s merge over a partial result of type {@code type}.
   */
  private static FunctionOverload mergeOverload(AggregateKind kind, LogicalTypeId type) {
    String name =
        switch (kind) {
          case COUNT_STAR, COUNT, SUM -> "SUM";
          case MIN -> "MIN";
          case MAX -> "MAX";
          case AVG, PLUGIN, COLLECT -> throw new IllegalArgumentException(kind + " has no merge");
        };
    for (FunctionOverload overload : REGISTRY.lookup(name).orElseThrow().overloads()) {
      if (!overload.distinct() && overload.parameterTypes().equals(List.of(type))) {
        return overload;
      }
    }
    throw new IllegalArgumentException("no " + name + " overload over " + type);
  }

  /**
   * Whether grouping by {@code node}'s internal ID and joining its table for {@code property} keeps
   * the groups: one table, a flat property that exists in it, and an ID that is never null.
   */
  private static boolean groupable(
      NodeExpression node, PropertyExpression property, LogicalOperator input) {
    // One property info means the node binds one table.
    return !node.optional()
        && !property.optionalVariable()
        && property.infos().size() == 1
        && property.infos().getFirst().exists()
        && property.type().id() == LogicalTypeId.STRING
        && input.schema().inScope(node.internalId())
        && !lookedUp(input, property);
  }

  /**
   * Whether a primary-key lookup in {@code plan} reads {@code property}: it is then fetched per row
   * just before the aggregate and carried through no join, so grouping by the ID saves nothing.
   */
  private static boolean lookedUp(LogicalOperator plan, PropertyExpression property) {
    if (plan instanceof QueryPrimaryKeyLookup lookup
        && containsName(List.copyOf(lookup.properties()), property)) {
      return true;
    }
    for (LogicalOperator child : plan.children()) {
      if (lookedUp(child, property)) {
        return true;
      }
    }
    return false;
  }

  /** The node bound under {@code uniqueName} by a scan or extension of {@code plan}, or null. */
  private static NodeExpression node(LogicalOperator plan, String uniqueName) {
    if (plan instanceof ScanNodeTable scan && scan.node().uniqueName().equals(uniqueName)) {
      return scan.node();
    }
    if (plan instanceof Extend extend) {
      if (extend.nbrNode().uniqueName().equals(uniqueName)) {
        return extend.nbrNode();
      }
      if (extend.boundNode().uniqueName().equals(uniqueName)) {
        return extend.boundNode();
      }
    }
    for (LogicalOperator child : plan.children()) {
      NodeExpression found = node(child, uniqueName);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  /** {@code projection} with the properties it no longer reads dropped below it. */
  private static LogicalOperator pruned(Projection projection, RuleContext context) {
    return ProjectionPushDownOptimizer.prune(projection, Set.of(), context);
  }

  private static boolean containsName(
      List<BoundExpression> expressions, BoundExpression candidate) {
    for (BoundExpression expression : expressions) {
      if (expression.uniqueName().equals(candidate.uniqueName())) {
        return true;
      }
    }
    return false;
  }
}
