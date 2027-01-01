package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.SubqueryGraph.QueryGraphContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.IntersectCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PackedExtendCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyLookupCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.SemiMaskCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;

/**
 * The native {@code Planner::append*} and base-scan steps over one query graph, shared by the
 * reference planner and the join-order enumerator so both place flattens, filters, and annotations
 * by the same rules.
 */
public final class PlanBuilder {

  private final QueryGraphContext context;
  private final List<BoundExpression> conjuncts;

  /** Per conjunct, the positions of the query graph's nodes and relationships it reads. */
  private final long[] conjunctNodeMasks;

  private final long[] conjunctRelMasks;
  private final Map<String, List<PropertyExpression>> properties;

  /** Unique names of the read node values and tracked recursive relationships. */
  private final Set<String> valueVariables;

  /**
   * Unique names of the nodes correlated with the plan before this graph and scanned by internal ID
   * only (native {@code planNodeIDScan}); their properties come from that plan.
   */
  private final Set<String> idOnlyNodes;

  /**
   * The correlated expressions of a correlated optional leg (native {@code CORRELATED} planning),
   * empty otherwise. The leg's correlated nodes are not scanned: an expressions scan of these
   * expressions binds them.
   */
  private final List<BoundExpression> correlatedExpressions;

  /** Unique names of the nodes the expressions scan binds. */
  private final Set<String> expressionsScanNodes;

  /** The match clause's time-respecting conditions by recursive relationship. */
  private final Map<String, TimeRespectingCondition> timeRespecting;

  PlanBuilder(
      QueryGraphContext context,
      List<BoundExpression> conjuncts,
      Map<String, List<PropertyExpression>> properties,
      Set<String> valueVariables,
      Set<String> idOnlyNodes) {
    this(
        context, conjuncts, properties, valueVariables, idOnlyNodes, List.of(), Set.of(), Map.of());
  }

  PlanBuilder(
      QueryGraphContext context,
      List<BoundExpression> conjuncts,
      Map<String, List<PropertyExpression>> properties,
      Set<String> valueVariables,
      Set<String> idOnlyNodes,
      List<BoundExpression> correlatedExpressions,
      Set<String> expressionsScanNodes,
      Map<String, TimeRespectingCondition> timeRespecting) {
    this.context = context;
    this.timeRespecting = Map.copyOf(timeRespecting);
    this.conjuncts = List.copyOf(conjuncts);
    this.conjunctNodeMasks = new long[this.conjuncts.size()];
    this.conjunctRelMasks = new long[this.conjuncts.size()];
    for (int i = 0; i < this.conjuncts.size(); i++) {
      for (String variable : variables(this.conjuncts.get(i))) {
        int nodePos = context.nodePos(variable);
        if (nodePos >= 0) {
          conjunctNodeMasks[i] |= 1L << nodePos;
        }
        int relPos = context.relPos(variable);
        if (relPos >= 0) {
          conjunctRelMasks[i] |= 1L << relPos;
        }
      }
      // A correlated value, such as an UNWIND alias, is in scope only once the expressions scan
      // is: the conjunct also needs the nodes that scan binds.
      if (readsAny(this.conjuncts.get(i), correlatedExpressions)) {
        for (String node : expressionsScanNodes) {
          conjunctNodeMasks[i] |= 1L << context.nodePos(node);
        }
      }
    }
    this.properties = properties;
    this.valueVariables = Set.copyOf(valueVariables);
    this.idOnlyNodes = Set.copyOf(idOnlyNodes);
    this.correlatedExpressions = List.copyOf(correlatedExpressions);
    this.expressionsScanNodes = Set.copyOf(expressionsScanNodes);
  }

  /** Whether an expressions scan binds this graph's correlated nodes. */
  boolean hasCorrelatedBase() {
    return !expressionsScanNodes.isEmpty();
  }

  /** Whether {@code node} is bound by the correlated expressions scan rather than scanned. */
  boolean boundByExpressionsScan(NodeExpression node) {
    return expressionsScanNodes.contains(node.uniqueName());
  }

  /**
   * The storage directions a relationship scan of {@code rel} is planned in. In a correlated leg, a
   * relationship with exactly one endpoint bound by the expressions scan is anchored on that
   * endpoint, as native {@code planRelScan} does for correlated planning.
   */
  List<ExtendDirection> relScanDirections(RelExpression rel) {
    List<ExtendDirection> storage = storageDirections(rel);
    if (!hasCorrelatedBase() || rel.isRecursive()) {
      return storage;
    }
    boolean srcCorrelated = boundByExpressionsScan(node(rel.srcNodeName()));
    boolean dstCorrelated = boundByExpressionsScan(node(rel.dstNodeName()));
    if (srcCorrelated == dstCorrelated) {
      return storage;
    }
    ExtendDirection anchored = srcCorrelated ? ExtendDirection.FWD : ExtendDirection.BWD;
    return storage.contains(anchored) ? List.of(anchored) : storage;
  }

  /** The subgraph of the nodes the expressions scan binds. */
  SubqueryGraph correlatedSubgraph() {
    SubqueryGraph result = SubqueryGraph.empty(context);
    for (int pos = 0; pos < context.graph().nodes().size(); pos++) {
      if (boundByExpressionsScan(context.graph().nodes().get(pos))) {
        result = result.withNode(pos);
      }
    }
    return result;
  }

  /**
   * Native {@code planCorrelatedExpressionsScan}: the expressions scan of the correlated
   * expressions, the conjuncts it newly matches, and a distinct on the correlated expressions.
   */
  LogicalOperator correlatedBase() {
    LogicalOperator plan = new LogicalOperator.ExpressionsScan(correlatedExpressions);
    SubqueryGraph empty = SubqueryGraph.empty(context);
    plan = filters(plan, newlyMatched(List.of(empty), correlatedSubgraph()));
    return FlattenRules.flattenChildren(
        new LogicalOperator.Distinct(correlatedExpressions, List.of(), plan));
  }

  /** Whether {@code node} is a correlated node scanned by internal ID only. */
  boolean idOnly(NodeExpression node) {
    return idOnlyNodes.contains(node.uniqueName());
  }

  QueryGraphContext context() {
    return context;
  }

  /** The conjuncts assigned to this query graph, in conjunct order. */
  List<BoundExpression> conjuncts() {
    return conjuncts;
  }

  /**
   * The trivial-node bitset: nodes without a collected non-ID property whose whole value is not
   * read, and the ID-only correlated nodes, whose properties and value the plan before provides.
   */
  static long trivialNodes(
      List<NodeExpression> nodes,
      Map<String, List<PropertyExpression>> properties,
      Set<String> valueNodes,
      Set<String> idOnlyNodes) {
    long result = 0;
    for (int i = 0; i < nodes.size(); i++) {
      if (idOnlyNodes.contains(nodes.get(i).uniqueName())
          || scannedProperties(nodes.get(i), properties).isEmpty()
              && !valueNodes.contains(nodes.get(i).uniqueName())) {
        result |= 1L << i;
      }
    }
    return result;
  }

  /** Native {@code removeInternalIDProperty} over the collected properties of a node. */
  static List<PropertyExpression> scannedProperties(
      NodeExpression node, Map<String, List<PropertyExpression>> properties) {
    List<PropertyExpression> result = new ArrayList<>();
    for (PropertyExpression property : properties.getOrDefault(node.uniqueName(), List.of())) {
      if (!property.isInternalId()) {
        result.add(property);
      }
    }
    return result;
  }

  // Predicates.

  /** Native {@code DependentVarNameCollector}: node and relationship unique names read. */
  static Set<String> variables(BoundExpression expression) {
    Set<String> result = new LinkedHashSet<>();
    collectVariables(expression, result);
    return result;
  }

  private static void collectVariables(BoundExpression expression, Set<String> out) {
    switch (expression) {
      case PropertyExpression property -> out.add(property.variableUniqueName());
      case NodeExpression node -> out.add(node.uniqueName());
      case RelExpression rel -> out.add(rel.uniqueName());
      case BoundExpression.PathExpression path -> out.add(path.uniqueName());
      case LiteralExpression _,
          BoundExpression.ParameterExpression _,
          ScalarFunctionExpression _,
          AggregateFunctionExpression _,
          BoundExpression.LambdaExpression _,
          BoundExpression.SubqueryExpression _,
          BoundExpression.VariableExpression _,
          BoundExpression.CaseExpression _ -> {
        for (BoundExpression child : expression.children()) {
          collectVariables(child, out);
        }
      }
    }
  }

  /** Whether {@code expression} contains one of {@code expressions}, by unique name. */
  static boolean readsAny(BoundExpression expression, List<BoundExpression> expressions) {
    for (BoundExpression candidate : expressions) {
      if (candidate.uniqueName().equals(expression.uniqueName())) {
        return true;
      }
    }
    for (BoundExpression child : expression.children()) {
      if (readsAny(child, expressions)) {
        return true;
      }
    }
    return false;
  }

  /** Native {@code getNewlyMatchedExprs}, in conjunct order. */
  List<BoundExpression> newlyMatched(List<SubqueryGraph> previous, SubqueryGraph next) {
    List<BoundExpression> result = new ArrayList<>();
    for (int i = 0; i < conjuncts.size(); i++) {
      long nodeMask = conjunctNodeMasks[i];
      long relMask = conjunctRelMasks[i];
      boolean matchedBefore = false;
      for (SubqueryGraph prev : previous) {
        if (prev.containsAll(nodeMask, relMask)) {
          matchedBefore = true;
          break;
        }
      }
      if (!matchedBefore && next.containsAll(nodeMask, relMask)) {
        result.add(conjuncts.get(i));
      }
    }
    return result;
  }

  /**
   * Native {@code appendFilter} per conjunct: the subqueries it contains, then FlattenAllButOne,
   * then the filter.
   */
  static LogicalOperator filters(LogicalOperator plan, List<BoundExpression> predicates) {
    LogicalOperator result = plan;
    for (BoundExpression predicate : predicates) {
      result = Subqueries.planIfNecessary(result, predicate);
      result = FlattenRules.flattenChildren(new Filter(predicate, result));
    }
    return result;
  }

  // Base scans.

  /**
   * Native {@code planNodeScan}: the node with its properties and its newly matched filters. A
   * correlated node is native {@code planNodeIDScan}: its internal ID alone, with no primary-key
   * candidate.
   */
  LogicalOperator nodeScan(int nodePos) {
    NodeExpression node = context.graph().nodes().get(nodePos);
    LogicalOperator plan =
        idOnly(node)
            ? new ScanNodeTable(node, tableIds(node.entries()), List.of(), List.of())
            : new ScanNodeTable(
                node,
                tableIds(node.entries()),
                scannedProperties(node, properties),
                primaryKeyCandidates(node));
    SubqueryGraph empty = SubqueryGraph.empty(context);
    return filters(plan, newlyMatched(List.of(empty), empty.withNode(nodePos)));
  }

  /**
   * Native {@code planRelScan} for one storage direction: an ID-only scan of the bound endpoint,
   * the extension, and the relationship's newly matched filters.
   */
  LogicalOperator relScan(int relPos, ExtendDirection storageDirection) {
    RelExpression rel = context.graph().rels().get(relPos);
    NodeExpression bound =
        node(storageDirection == ExtendDirection.FWD ? rel.srcNodeName() : rel.dstNodeName());
    NodeExpression nbr =
        node(storageDirection == ExtendDirection.FWD ? rel.dstNodeName() : rel.srcNodeName());
    LogicalOperator plan =
        new ScanNodeTable(bound, tableIds(bound.entries()), List.of(), List.of());
    plan = extend(plan, rel, bound, nbr);
    SubqueryGraph empty = SubqueryGraph.empty(context);
    return filters(plan, newlyMatched(List.of(empty), empty.withRel(relPos)));
  }

  NodeExpression node(String uniqueName) {
    return context.graph().nodes().get(context.nodePos(uniqueName));
  }

  // Extensions and joins.

  /**
   * Native {@code getExtendDirection}: {@code BOTH} for undirected rels, else by bound endpoint.
   */
  static ExtendDirection extendDirection(RelExpression rel, NodeExpression bound) {
    if (rel.undirected()) {
      return ExtendDirection.BOTH;
    }
    return rel.srcNodeName().equals(bound.uniqueName()) ? ExtendDirection.FWD : ExtendDirection.BWD;
  }

  /**
   * Native {@code RelExpression::getExtendDirections}: the storage directions every bound rel group
   * stores ({@code storageDirectionCode} 0 = FWD, 1 = BWD, 2 = BOTH).
   */
  public static List<ExtendDirection> storageDirections(RelExpression rel) {
    boolean forward = true;
    boolean backward = true;
    for (CatalogEntry entry : rel.entries()) {
      if (!(entry.payload() instanceof CatalogEntry.RelGroupPayload group)) {
        throw new PlannerInvariantException(
            "relationship " + rel.uniqueName() + " binds a non-rel table");
      }
      int code = group.storageDirectionCode();
      forward &= code == 0 || code == 2;
      backward &= code == 1 || code == 2;
    }
    List<ExtendDirection> result = new ArrayList<>();
    if (forward) {
      result.add(ExtendDirection.FWD);
    }
    if (backward) {
      result.add(ExtendDirection.BWD);
    }
    if (result.isEmpty()) {
      throw new PlannerException(
          "Binder exception: There are no common storage directions among the rel tables matched"
              + " by pattern '"
              + rel.render()
              + "' (some tables have storage direction 'fwd' while others have storage direction"
              + " 'bwd'). Scanning different tables matching the same pattern in different"
              + " directions is currently unsupported.");
    }
    return result;
  }

  /** Whether the relationship may be extended from {@code bound}. */
  static boolean canExtendFrom(RelExpression rel, NodeExpression bound) {
    ExtendDirection direction = extendDirection(rel, bound);
    return direction == ExtendDirection.BOTH || storageDirections(rel).contains(direction);
  }

  /**
   * Native {@code appendNonRecursiveExtend}: optional label filters around the explicit flatten of
   * the bound group and the extension carrying the relationship's collected properties.
   */
  LogicalOperator extend(
      LogicalOperator plan, RelExpression rel, NodeExpression bound, NodeExpression nbr) {
    ExtendDirection direction = extendDirection(rel, bound);
    if (rel.isRecursive()) {
      return recursiveExtend(plan, rel, bound, nbr, direction);
    }
    LogicalOperator result = plan;
    Set<Long> boundTables = endpointTables(rel, direction, true);
    if (bound.entries().size() > boundTables.size()) {
      result = new NodeLabelFilter(bound.internalId(), List.copyOf(boundTables), result);
    }
    List<PhysicalAlternative> alternatives =
        direction == ExtendDirection.BOTH ? List.of() : List.of(new PackedExtendCandidate());
    result =
        FlattenRules.flattenChildren(
            new Extend(
                bound,
                nbr,
                rel,
                direction,
                directionLast(properties.getOrDefault(rel.uniqueName(), List.of())),
                result,
                alternatives));
    Set<Long> nbrTables = endpointTables(rel, direction, false);
    if (nbrTables.size() > nbr.entries().size()) {
      result = new NodeLabelFilter(nbr.internalId(), tableIds(nbr.entries()), result);
    }
    return result;
  }

  /**
   * The extend's properties with an undirected relationship's direction, which no table stores and
   * the scan writes itself, last: the scan's storage slots are then the leading ones.
   */
  private static List<PropertyExpression> directionLast(List<PropertyExpression> properties) {
    List<PropertyExpression> ordered = new ArrayList<>(properties.size());
    PropertyExpression direction = null;
    for (PropertyExpression property : properties) {
      if (property.isDirection()) {
        direction = property;
      } else {
        ordered.add(property);
      }
    }
    if (direction != null) {
      ordered.add(direction);
    }
    return ordered;
  }

  /**
   * Native {@code appendRecursiveExtend} without a path-property probe: the recursive extend is the
   * probe side of an inner hash join keyed on the bound node's internal ID, and the plan built so
   * far is the build side. A node predicate becomes the extend's only child.
   */
  private LogicalOperator recursiveExtend(
      LogicalOperator plan,
      RelExpression rel,
      NodeExpression bound,
      NodeExpression nbr,
      ExtendDirection direction) {
    RecursiveInfo info = rel.recursive().orElseThrow();
    Optional<LogicalOperator> nodePredicateChild = Optional.empty();
    if (info.nodePredicate().isPresent()) {
      NodeExpression node = info.node();
      List<PropertyExpression> properties = new ArrayList<>();
      collectProperties(info.nodePredicate().get(), properties);
      LogicalOperator child =
          new ScanNodeTable(node, tableIds(node.entries()), properties, List.of());
      child = new Filter(info.nodePredicate().get(), child);
      child =
          new SemiMasker(
              SemiMaskKeyType.NODE,
              SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE,
              node.internalId(),
              tableIds(node.entries()),
              child);
      nodePredicateChild = Optional.of(child);
    }
    TimeRespectingCondition condition = timeRespecting.get(rel.uniqueName());
    RelExpression extendRel =
        condition != null && condition.applied() ? TimeRespectingRewrite.asWalk(rel) : rel;
    RecursiveExtend extend =
        new RecursiveExtend(
                bound,
                nbr,
                extendRel,
                direction,
                nodePredicateChild,
                OptionalLong.empty(),
                false,
                false)
            .withTimeRespecting(Optional.ofNullable(condition));
    LogicalOperator probe =
        valueVariables.contains(rel.uniqueName())
            ? pathPropertyProbe(extend.tracking(), rel, bound, direction)
            : extend;
    return hashJoin(probe, plan, List.of(bound.internalId()), List.of());
  }

  /**
   * Native {@code appendRecursiveExtend} with {@code TRACK_PATH}: the path-property probe over the
   * tracking extend, with a node build side scanning the intermediate node tables with the node
   * value's properties, and a relationship build side extending from them with the relationship
   * value's properties and {@code _ID}; each side only when its value has properties.
   */
  private static LogicalOperator pathPropertyProbe(
      RecursiveExtend extend, RelExpression rel, NodeExpression bound, ExtendDirection direction) {
    RecursiveInfo info = rel.recursive().orElseThrow();
    NodeExpression node = info.node();
    Optional<LogicalOperator> nodeBuild = Optional.empty();
    if (!info.nodeProperties().isEmpty()) {
      nodeBuild =
          Optional.of(
              new ScanNodeTable(node, tableIds(node.entries()), info.nodeProperties(), List.of()));
    }
    Optional<LogicalOperator> relBuild = Optional.empty();
    if (rel.undirected()) {
      // Each relationship once, in a direction its tables store, with its stored source node.
      ExtendDirection stored = storageDirections(info.rel()).getFirst();
      relBuild = Optional.of(pathRelPropertyScan(info, stored, true));
    } else if (!info.relProperties().isEmpty()) {
      relBuild = Optional.of(pathRelPropertyScan(info, direction, false));
    }
    boolean fromLeft = rel.leftNodeName().equals(bound.uniqueName());
    return new PathPropertyProbe(rel, direction, fromLeft, extend, nodeBuild, relBuild);
  }

  /**
   * Native {@code createPathRelPropertyScanPlan}: a scan of the intermediate node, an extension in
   * the recursive extend's direction to a copy of it over the relationship tables with the
   * relationship value's properties and {@code _ID}, and their projection. The comprehension's
   * relationship has no endpoints, so its endpoints become the node and the copy here. With {@code
   * source} (an undirected pattern, {@code direction} then a stored one), the projection ends with
   * the stored source node's internal ID ({@link LogicalOperator.PathPropertyProbe#relSource}).
   */
  private static LogicalOperator pathRelPropertyScan(
      RecursiveInfo info, ExtendDirection direction, boolean source) {
    NodeExpression node = info.node();
    NodeExpression copy = PathTracking.nodeCopy(node);
    RelExpression rel = PathTracking.endpointRel(info.rel(), node, copy, direction);
    List<PropertyExpression> properties = new ArrayList<>(info.relProperties());
    if (!properties.contains(rel.internalId())) {
      properties.add(rel.internalId());
    }
    List<BoundExpression> projected = new ArrayList<>(properties);
    Optional<BoundExpression> filter =
        info.relPredicate().filter(predicate -> isSafeRelFilter(predicate, rel.uniqueName()));
    if (filter.isPresent()) {
      collectProperties(filter.get(), properties);
    }
    LogicalOperator scan = new ScanNodeTable(node, tableIds(node.entries()), List.of(), List.of());
    LogicalOperator plan =
        FlattenRules.flattenChildren(
            new Extend(node, copy, rel, direction, properties, scan, List.of()));
    if (filter.isPresent()) {
      plan = FlattenRules.flattenChildren(new Filter(filter.get(), plan));
    }
    if (source) {
      projected.add(direction == ExtendDirection.BWD ? copy.internalId() : node.internalId());
    }
    return FlattenRules.flattenChildren(new LogicalOperator.Projection(projected, plan));
  }

  /**
   * Whether the recursive pattern's relationship predicate may filter the path-property build side:
   * a relationship that fails it is on no path, so its properties are never probed. Only a
   * predicate that cannot fail or vary qualifies, because the build evaluates it on relationships
   * the extend never visits: {@code AND}, {@code OR}, {@code NOT}, comparisons and null tests over
   * the relationship's own properties, literals and parameters.
   */
  private static boolean isSafeRelFilter(BoundExpression predicate, String relUniqueName) {
    if (predicate instanceof PropertyExpression property) {
      return property.variableUniqueName().equals(relUniqueName);
    }
    if (predicate instanceof BoundExpression.LiteralExpression
        || predicate instanceof BoundExpression.ParameterExpression) {
      return true;
    }
    if (!(predicate instanceof BoundExpression.ScalarFunctionExpression function)
        || !SAFE_FILTER_TYPES.contains(function.expressionType())) {
      return false;
    }
    for (BoundExpression child : function.children()) {
      if (!isSafeRelFilter(child, relUniqueName)) {
        return false;
      }
    }
    return true;
  }

  private static final Set<ExpressionType> SAFE_FILTER_TYPES =
      EnumSet.of(
          ExpressionType.AND,
          ExpressionType.OR,
          ExpressionType.XOR,
          ExpressionType.NOT,
          ExpressionType.EQUALS,
          ExpressionType.NOT_EQUALS,
          ExpressionType.GREATER_THAN,
          ExpressionType.GREATER_THAN_EQUALS,
          ExpressionType.LESS_THAN,
          ExpressionType.LESS_THAN_EQUALS,
          ExpressionType.IS_NULL,
          ExpressionType.IS_NOT_NULL);

  /** The properties a predicate reads, in first-use order. */
  /** The properties {@code expression} reads; the internal ID, which every scan binds, excepted. */
  private static void collectProperties(BoundExpression expression, List<PropertyExpression> out) {
    if (expression instanceof PropertyExpression property) {
      if (!property.isInternalId() && !out.contains(property)) out.add(property);
      return;
    }
    for (BoundExpression child : expression.children()) collectProperties(child, out);
  }

  /** Native {@code getBoundNodeTableIDSet} / {@code getNbrNodeTableIDSet}, sorted. */
  private static Set<Long> endpointTables(
      RelExpression rel, ExtendDirection direction, boolean boundSide) {
    Set<Long> result = new TreeSet<>();
    for (CatalogEntry entry : rel.entries()) {
      CatalogEntry.RelGroupPayload group = (CatalogEntry.RelGroupPayload) entry.payload();
      for (CatalogEntry.RelTableInfo info : group.relTableInfos()) {
        boolean forwardBound = direction != ExtendDirection.BWD;
        boolean backwardBound = direction != ExtendDirection.FWD;
        if (forwardBound) {
          result.add(boundSide ? info.srcTableId() : info.dstTableId());
        }
        if (backwardBound) {
          result.add(boundSide ? info.dstTableId() : info.srcTableId());
        }
      }
    }
    return result;
  }

  /** Native {@code appendHashJoin} on node IDs with its probe and build flattens. */
  static LogicalOperator hashJoin(
      LogicalOperator probe,
      LogicalOperator build,
      List<PropertyExpression> keys,
      List<PhysicalAlternative> alternatives) {
    List<PhysicalAlternative> all = new ArrayList<>(alternatives);
    if (keys.size() == 1 && rootScan(build) != null) {
      all.add(new SemiMaskCandidate(keys.getFirst()));
    }
    return FlattenRules.flattenChildren(new HashJoin(keys, probe, build, all));
  }

  /**
   * Native {@code appendHashJoin(..., JoinType::LEFT, ...)} of an optional leg: {@code previous} is
   * the probe side and the leg the build side, joined on its node-ID conditions and value
   * conditions; flattens follow the left-join rules.
   */
  static LogicalOperator leftJoin(
      LogicalOperator previous,
      LogicalOperator leg,
      List<PropertyExpression> keys,
      List<JoinCondition> valueConditions) {
    List<PhysicalAlternative> alternatives = new ArrayList<>();
    if (valueConditions.isEmpty() && keys.size() == 1 && rootScan(leg) != null) {
      alternatives.add(new SemiMaskCandidate(keys.getFirst()));
    }
    return FlattenRules.flattenChildren(
        new HashJoin(
            keys, valueConditions, JoinType.LEFT, SipInfo.NONE, previous, leg, alternatives, null));
  }

  /** The cycle-closing join of {@code rel}, offering an intersection at {@code intersectNode}. */
  static LogicalOperator closingJoin(
      LogicalOperator probe,
      LogicalOperator build,
      List<PropertyExpression> keys,
      PropertyExpression intersectNode) {
    return hashJoin(probe, build, keys, List.of(new IntersectCandidate(intersectNode)));
  }

  /**
   * Native {@code appendIntersect} with its probe and build key flattens. The builds, with their
   * keys, are ordered by the key's variable name and then the build's join encoding, not by the
   * order the query writes its patterns in; the order does not change the result.
   */
  static LogicalOperator intersect(
      LogicalOperator probe,
      List<LogicalOperator> builds,
      PropertyExpression intersectNodeId,
      List<PropertyExpression> keyNodeIds) {
    Integer[] order = new Integer[builds.size()];
    for (int i = 0; i < order.length; i++) {
      order[i] = i;
    }
    java.util.Arrays.sort(
        order,
        java.util.Comparator.<Integer, String>comparing(i -> keyNodeIds.get(i).render())
            .thenComparing(i -> LogicalPlan.encodeJoin(builds.get(i))));
    List<LogicalOperator> sortedBuilds = new ArrayList<>(builds.size());
    List<PropertyExpression> sortedKeys = new ArrayList<>(builds.size());
    for (int i : order) {
      sortedBuilds.add(builds.get(i));
      sortedKeys.add(keyNodeIds.get(i));
    }
    return FlattenRules.flattenChildren(
        new Intersect(intersectNodeId, sortedKeys, probe, sortedBuilds));
  }

  /** The scan at the bottom of a single-child chain, or {@code null}. */
  static ScanNodeTable rootScan(LogicalOperator plan) {
    LogicalOperator current = plan;
    while (current.children().size() == 1) {
      current = current.children().getFirst();
    }
    return current instanceof ScanNodeTable scan ? scan : null;
  }

  // Annotations.

  /**
   * Design D7: primary-key equalities with a non-null literal or a query parameter; over several
   * tables the property must be the primary key of each.
   */
  private List<PhysicalAlternative> primaryKeyCandidates(NodeExpression node) {
    List<PhysicalAlternative> result = new ArrayList<>();
    if (node.entries().isEmpty()) {
      return result;
    }
    for (BoundExpression conjunct : conjuncts) {
      if (!PredicateForms.isKeyEquality(conjunct)) {
        continue;
      }
      BoundExpression left = conjunct.children().get(0);
      BoundExpression right = conjunct.children().get(1);
      PrimaryKeyLookupCandidate candidate = candidate(node, left, right);
      if (candidate == null) {
        candidate = candidate(node, right, left);
      }
      // A node rebound by a later MATCH of the same part repeats its inline-map equality (native
      // rewriteMatchPattern), so one lookup is listed once.
      if (candidate != null && !result.contains(candidate)) {
        result.add(candidate);
      }
    }
    return result;
  }

  private static PrimaryKeyLookupCandidate candidate(
      NodeExpression node, BoundExpression key, BoundExpression value) {
    if (key instanceof PropertyExpression property
        && property.variableUniqueName().equals(node.uniqueName())
        && primaryKeyOfEveryTable(property, node)
        && PhysicalAlternative.isLookupKey(value)) {
      return new PrimaryKeyLookupCandidate(property, value);
    }
    return null;
  }

  private static boolean primaryKeyOfEveryTable(PropertyExpression property, NodeExpression node) {
    if (property.infos().size() != node.entries().size()) {
      return false;
    }
    for (var info : property.infos()) {
      if (!info.exists() || !info.primaryKey()) {
        return false;
      }
    }
    return true;
  }

  public static List<Long> tableIds(List<CatalogEntry> entries) {
    List<Long> result = new ArrayList<>(entries.size());
    for (CatalogEntry entry : entries) {
      result.add(entry.oid().value());
    }
    return result;
  }
}
