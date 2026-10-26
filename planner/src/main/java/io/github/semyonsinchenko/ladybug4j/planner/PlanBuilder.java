package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.IntersectCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.PackedExtendCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.PrimaryKeyLookupCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.SemiMaskCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.SubqueryGraph.QueryGraphContext;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The native {@code Planner::append*} and base-scan steps over one query graph, shared by the
 * reference planner and the join-order enumerator so both place flattens, filters, and annotations
 * by the same rules.
 */
final class PlanBuilder {

  private final QueryGraphContext context;
  private final List<BoundExpression> conjuncts;
  private final Map<String, List<PropertyExpression>> properties;

  PlanBuilder(
      QueryGraphContext context,
      List<BoundExpression> conjuncts,
      Map<String, List<PropertyExpression>> properties) {
    this.context = context;
    this.conjuncts = List.copyOf(conjuncts);
    this.properties = properties;
  }

  QueryGraphContext context() {
    return context;
  }

  /** The conjuncts assigned to this query graph, in conjunct order. */
  List<BoundExpression> conjuncts() {
    return conjuncts;
  }

  /** The trivial-node bitset: nodes without a collected non-ID property. */
  static long trivialNodes(
      List<NodeExpression> nodes, Map<String, List<PropertyExpression>> properties) {
    long result = 0;
    for (int i = 0; i < nodes.size(); i++) {
      if (scannedProperties(nodes.get(i), properties).isEmpty()) {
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
      default -> {
        for (BoundExpression child : expression.children()) {
          collectVariables(child, out);
        }
      }
    }
  }

  /** Native {@code getNewlyMatchedExprs}, in conjunct order. */
  List<BoundExpression> newlyMatched(List<SubqueryGraph> previous, SubqueryGraph next) {
    List<BoundExpression> result = new ArrayList<>();
    for (BoundExpression conjunct : conjuncts) {
      Set<String> variables = variables(conjunct);
      boolean matchedBefore = false;
      for (SubqueryGraph prev : previous) {
        if (prev.containsAllVariables(variables)) {
          matchedBefore = true;
          break;
        }
      }
      if (!matchedBefore && next.containsAllVariables(variables)) {
        result.add(conjunct);
      }
    }
    return result;
  }

  static LogicalOperator flattens(LogicalOperator plan, SortedSet<Integer> groups) {
    LogicalOperator result = plan;
    for (int pos : groups) {
      if (!result.schema().group(pos).flat()) {
        result = new Flatten(pos, result);
      }
    }
    return result;
  }

  /** Native {@code appendFilter}: FlattenAllButOne, then one filter per conjunct. */
  static LogicalOperator filters(LogicalOperator plan, List<BoundExpression> predicates) {
    LogicalOperator result = plan;
    for (BoundExpression predicate : predicates) {
      result = flattens(result, OperatorSchemas.filterFlattens(result.schema(), predicate));
      result = new Filter(predicate, result);
    }
    return result;
  }

  // Base scans.

  /** Native {@code planNodeScan}: the node with its properties and its newly matched filters. */
  LogicalOperator nodeScan(int nodePos) {
    NodeExpression node = context.graph().nodes().get(nodePos);
    LogicalOperator plan =
        new ScanNodeTable(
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
  static List<ExtendDirection> storageDirections(RelExpression rel) {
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
    LogicalOperator result = plan;
    Set<Long> boundTables = endpointTables(rel, direction, true);
    if (bound.entries().size() > boundTables.size()) {
      result = new NodeLabelFilter(bound.internalId(), List.copyOf(boundTables), result);
    }
    result = flattens(result, OperatorSchemas.extendFlattens(result.schema(), bound));
    List<PhysicalAlternative> alternatives =
        direction == ExtendDirection.BOTH ? List.of() : List.of(new PackedExtendCandidate());
    result =
        new Extend(
            bound,
            nbr,
            rel,
            direction,
            properties.getOrDefault(rel.uniqueName(), List.of()),
            result,
            alternatives);
    Set<Long> nbrTables = endpointTables(rel, direction, false);
    if (nbrTables.size() > nbr.entries().size()) {
      result = new NodeLabelFilter(nbr.internalId(), tableIds(nbr.entries()), result);
    }
    return result;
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
    LogicalOperator flatProbe =
        flattens(probe, OperatorSchemas.hashJoinProbeFlattens(probe.schema(), keys, build));
    LogicalOperator flatBuild =
        flattens(build, OperatorSchemas.hashJoinBuildFlattens(build.schema(), keys));
    List<PhysicalAlternative> all = new ArrayList<>(alternatives);
    if (keys.size() == 1 && rootScan(flatBuild) != null) {
      all.add(new SemiMaskCandidate(keys.getFirst()));
    }
    return new HashJoin(keys, flatProbe, flatBuild, all);
  }

  /** The cycle-closing join of {@code rel}, offering an intersection at {@code intersectNode}. */
  static LogicalOperator closingJoin(
      LogicalOperator probe,
      LogicalOperator build,
      List<PropertyExpression> keys,
      PropertyExpression intersectNode) {
    return hashJoin(probe, build, keys, List.of(new IntersectCandidate(intersectNode)));
  }

  /** Native {@code appendIntersect} with its probe and build key flattens. */
  static LogicalOperator intersect(
      LogicalOperator probe,
      List<LogicalOperator> builds,
      PropertyExpression intersectNodeId,
      List<PropertyExpression> keyNodeIds) {
    LogicalOperator flatProbe =
        flattens(probe, OperatorSchemas.keyGroupFlattens(probe.schema(), keyNodeIds));
    List<LogicalOperator> flatBuilds = new ArrayList<>();
    for (int i = 0; i < builds.size(); i++) {
      LogicalOperator build = builds.get(i);
      flatBuilds.add(
          flattens(
              build, OperatorSchemas.keyGroupFlattens(build.schema(), List.of(keyNodeIds.get(i)))));
    }
    return new Intersect(intersectNodeId, keyNodeIds, flatProbe, flatBuilds);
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

  /** Design D7: single-table primary-key equalities with a non-null constant. */
  private List<PhysicalAlternative> primaryKeyCandidates(NodeExpression node) {
    List<PhysicalAlternative> result = new ArrayList<>();
    if (node.entries().size() != 1) {
      return result;
    }
    for (BoundExpression conjunct : conjuncts) {
      if (conjunct.expressionType() != ExpressionType.EQUALS) {
        continue;
      }
      BoundExpression left = conjunct.children().get(0);
      BoundExpression right = conjunct.children().get(1);
      PrimaryKeyLookupCandidate candidate = candidate(node, left, right);
      if (candidate == null) {
        candidate = candidate(node, right, left);
      }
      if (candidate != null) {
        result.add(candidate);
      }
    }
    return result;
  }

  private static PrimaryKeyLookupCandidate candidate(
      NodeExpression node, BoundExpression key, BoundExpression value) {
    if (key instanceof PropertyExpression property
        && property.variableUniqueName().equals(node.uniqueName())
        && !property.infos().isEmpty()
        && property.infos().getFirst().primaryKey()
        && value instanceof LiteralExpression literal
        && !literal.isNull()) {
      return new PrimaryKeyLookupCandidate(property, literal);
    }
    return null;
  }

  static List<Long> tableIds(List<CatalogEntry> entries) {
    List<Long> result = new ArrayList<>(entries.size());
    for (CatalogEntry entry : entries) {
      result.add(entry.oid().value());
    }
    return result;
  }
}
