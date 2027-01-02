package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.planner.OperatorSchemas;
import io.github.semyonsinchenko.ladybug4j.planner.PathTracking;
import io.github.semyonsinchenko.ladybug4j.planner.PlanBuilder;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;

/**
 * One node of a logical plan, mirroring the native {@code planner::LogicalOperator} subclasses of
 * Ladybug {@code v0.22.1} that the read-only planner emits.
 *
 * <p>Every record derives its output {@link Schema} from its children with the native factorization
 * rule: the convenience constructors compute it, and the canonical constructor rejects a supplied
 * schema that differs. Construction fails with {@link PlannerInvariantException} only for a
 * structurally malformed operator. Scope and required flatness are not enforced here: a
 * flatten-free intermediate plan must be constructible, as in native {@code Optimizer::optimize}.
 * {@link PlanValidator} enforces both at named checkpoints.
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

  /**
   * This operator over {@code children} (same count and order as {@link #children()}), with its
   * schema re-derived. Returns {@code this} when every child is the identical object.
   */
  LogicalOperator withChildren(List<LogicalOperator> children);

  private static Schema checked(Schema supplied, Schema derived, LogicalOperatorType type) {
    if (supplied != null && !supplied.equals(derived)) {
      throw new PlannerInvariantException(type + " schema differs from its native rule");
    }
    return derived;
  }

  /**
   * Appends {@code , Payload [p1, p2, ]} for the payloads of an aggregate or distinct, each
   * followed by a separator as in native's aggregate sections; nothing when there are none, so
   * plans without payloads print as native.
   */
  private static void appendPayloads(StringBuilder out, List<BoundExpression> payloads) {
    if (payloads.isEmpty()) {
      return;
    }
    out.append(", Payload [");
    for (BoundExpression payload : payloads) {
      out.append(payload.render()).append(", ");
    }
    out.append(']');
  }

  /** Whether {@code next} holds exactly the objects of {@code current}. */
  private static boolean sameChildren(List<LogicalOperator> current, List<LogicalOperator> next) {
    if (current.size() != next.size()) {
      throw new PlannerInvariantException(
          "expected " + current.size() + " children, got " + next.size());
    }
    for (int i = 0; i < current.size(); i++) {
      if (current.get(i) != next.get(i)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Native {@code LogicalScanNodeTable}: a node's internal ID plus the scanned properties. A chosen
   * primary-key scan ({@code scanType == PRIMARY_KEY_SCAN} exactly when {@code primaryKeyScan} is
   * present) and pushed predicates are optimizer rewrites; the planner emits a plain {@code SCAN}.
   */
  record ScanNodeTable(
      NodeExpression node,
      List<Long> tableIds,
      List<PropertyExpression> properties,
      ScanNodeTableType scanType,
      Optional<PrimaryKeyScan> primaryKeyScan,
      List<PushedPredicate> pushedPredicates,
      List<PhysicalAlternative> alternatives,
      Schema schema)
      implements LogicalOperator {

    public ScanNodeTable {
      Objects.requireNonNull(node, "node");
      tableIds = List.copyOf(tableIds);
      properties = List.copyOf(properties);
      Objects.requireNonNull(scanType, "scanType");
      Objects.requireNonNull(primaryKeyScan, "primaryKeyScan");
      pushedPredicates = List.copyOf(pushedPredicates);
      alternatives = List.copyOf(alternatives);
      OperatorSchemas.requireOwnProperties(node.uniqueName(), properties, "SCAN_NODE_TABLE");
      OperatorSchemas.requireNotInternalId(properties, "SCAN_NODE_TABLE");
      if (scanType != primaryKeyScan.map(PrimaryKeyScan::scanType).orElse(ScanNodeTableType.SCAN)) {
        throw new PlannerInvariantException(
            "SCAN_NODE_TABLE has a primary-key scan exactly when its type is PRIMARY_KEY_SCAN, and"
                + " a secondary index scan exactly when it is SECONDARY_INDEX_SCAN");
      }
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
      this(
          node,
          tableIds,
          properties,
          ScanNodeTableType.SCAN,
          Optional.empty(),
          List.of(),
          alternatives,
          null);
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      sameChildren(List.of(), children);
      return this;
    }

    @Override
    public String printExpressions() {
      return node.internalId().render()
          + " "
          + BoundExpression.renderAll(List.<BoundExpression>copyOf(properties));
    }
  }

  /**
   * Native {@code LogicalExtend}: one non-recursive relationship hop from a bound node, with the
   * pushed property predicates of an optimizer rewrite.
   */
  record Extend(
      NodeExpression boundNode,
      NodeExpression nbrNode,
      RelExpression rel,
      ExtendDirection direction,
      boolean extendFromSource,
      List<PropertyExpression> properties,
      List<PushedPredicate> pushedPredicates,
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
      pushedPredicates = List.copyOf(pushedPredicates);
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
              OperatorSchemas.extend(child.schema(), boundNode, nbrNode, properties, alternatives),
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
          List.of(),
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

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Extend(
          boundNode,
          nbrNode,
          rel,
          direction,
          extendFromSource,
          properties,
          pushedPredicates,
          children.getFirst(),
          alternatives,
          null);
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
   * Native {@code LogicalRecursiveExtend}: the GDS variable-length search from {@code boundNode} to
   * {@code nbrNode}. Its only child is the optional node-predicate semi-mask plan, which builds the
   * path-node mask. Path tracking is off in this change, so the output group is the bound node's
   * internal ID, the neighbour's internal ID and the relationship's INT64 length, as native's
   * {@code getResultColumns} lists them.
   */
  record RecursiveExtend(
      NodeExpression boundNode,
      NodeExpression nbrNode,
      RelExpression rel,
      ExtendDirection direction,
      Optional<LogicalOperator> nodePredicateChild,
      OptionalLong limit,
      boolean inputNodeMasked,
      boolean outputNodeMasked,
      boolean trackPath,
      Optional<io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition>
          timeRespecting,
      WalkRows walkRows,
      Schema schema)
      implements LogicalOperator {

    /**
     * {@code walkRows}: the rows emitted for the walk multiset ({@link WalkRows}). Only a plain
     * walk, without a node predicate, path tracking, shortest search, time-respecting condition or
     * limit, can emit anything but {@link WalkRows#EVERY_WALK}.
     */
    public RecursiveExtend {
      Objects.requireNonNull(timeRespecting, "timeRespecting");
      Objects.requireNonNull(boundNode, "boundNode");
      Objects.requireNonNull(nbrNode, "nbrNode");
      Objects.requireNonNull(rel, "rel");
      Objects.requireNonNull(direction, "direction");
      Objects.requireNonNull(nodePredicateChild, "nodePredicateChild");
      Objects.requireNonNull(limit, "limit");
      if (!rel.isRecursive()) {
        throw new PlannerInvariantException(
            "RECURSIVE_EXTEND over non-recursive " + rel.uniqueName());
      }
      boolean endpoints =
          (rel.srcNodeName().equals(boundNode.uniqueName())
                  && rel.dstNodeName().equals(nbrNode.uniqueName()))
              || (rel.dstNodeName().equals(boundNode.uniqueName())
                  && rel.srcNodeName().equals(nbrNode.uniqueName()));
      if (!endpoints) {
        throw new PlannerInvariantException(
            "RECURSIVE_EXTEND endpoints do not match " + rel.uniqueName());
      }
      if (limit.isPresent() && limit.getAsLong() < 0) {
        throw new PlannerInvariantException("RECURSIVE_EXTEND limit is negative");
      }
      Objects.requireNonNull(walkRows, "walkRows");
      if (walkRows != WalkRows.EVERY_WALK
          && !plainWalk(rel, nodePredicateChild, trackPath, timeRespecting)) {
        throw new PlannerInvariantException(
            "RECURSIVE_EXTEND "
                + rel.uniqueName()
                + " is not a plain walk; it cannot emit "
                + walkRows);
      }
      if (walkRows == WalkRows.WEIGHTED && limit.isPresent()) {
        throw new PlannerInvariantException(
            "RECURSIVE_EXTEND " + rel.uniqueName() + " has a limit; it cannot emit weighted walks");
      }
      schema =
          checked(
              schema,
              OperatorSchemas.recursiveExtend(boundNode, nbrNode, rel, trackPath),
              LogicalOperatorType.RECURSIVE_EXTEND);
    }

    /** The canonical form: one row per walk. */
    public RecursiveExtend(
        NodeExpression boundNode,
        NodeExpression nbrNode,
        RelExpression rel,
        ExtendDirection direction,
        Optional<LogicalOperator> nodePredicateChild,
        OptionalLong limit,
        boolean inputNodeMasked,
        boolean outputNodeMasked,
        boolean trackPath,
        Optional<io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition>
            timeRespecting,
        Schema schema) {
      this(
          boundNode,
          nbrNode,
          rel,
          direction,
          nodePredicateChild,
          limit,
          inputNodeMasked,
          outputNodeMasked,
          trackPath,
          timeRespecting,
          WalkRows.EVERY_WALK,
          schema);
    }

    private static boolean plainWalk(
        RelExpression rel,
        Optional<LogicalOperator> nodePredicateChild,
        boolean trackPath,
        Optional<io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition>
            timeRespecting) {
      var info = rel.recursive().orElseThrow();
      return info.semantic() == io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic.WALK
          && info.nodePredicate().isEmpty()
          && nodePredicateChild.isEmpty()
          && !info.search().shortest()
          && !trackPath
          && timeRespecting.isEmpty();
    }

    /** Whether this extend is a plain walk, the only kind that can emit distinct walks. */
    public boolean plainWalk() {
      return plainWalk(rel, nodePredicateChild, trackPath, timeRespecting);
    }

    /** Whether this extend emits each (source, destination, length) once, without its count. */
    public boolean distinctWalks() {
      return walkRows == WalkRows.DISTINCT;
    }

    /** This extend emitting {@code rows} for its walk multiset. */
    public RecursiveExtend withWalkRows(WalkRows rows) {
      return new RecursiveExtend(
          boundNode,
          nbrNode,
          rel,
          direction,
          nodePredicateChild,
          limit,
          inputNodeMasked,
          outputNodeMasked,
          trackPath,
          timeRespecting,
          rows,
          null);
    }

    public RecursiveExtend(
        NodeExpression boundNode,
        NodeExpression nbrNode,
        RelExpression rel,
        ExtendDirection direction) {
      this(
          boundNode,
          nbrNode,
          rel,
          direction,
          Optional.empty(),
          OptionalLong.empty(),
          false,
          false,
          false,
          Optional.empty(),
          null);
    }

    public RecursiveExtend(
        NodeExpression boundNode,
        NodeExpression nbrNode,
        RelExpression rel,
        ExtendDirection direction,
        Optional<LogicalOperator> nodePredicateChild,
        OptionalLong limit,
        boolean inputNodeMasked,
        boolean outputNodeMasked) {
      this(
          boundNode,
          nbrNode,
          rel,
          direction,
          nodePredicateChild,
          limit,
          inputNodeMasked,
          outputNodeMasked,
          false,
          Optional.empty(),
          null);
    }

    /**
     * This extend with path tracking: it also outputs each path's intermediate node IDs and
     * relationship IDs ({@link PathTracking}), which a path-property probe above turns into the
     * relationship's value.
     */
    public RecursiveExtend tracking() {
      return new RecursiveExtend(
          boundNode,
          nbrNode,
          rel,
          direction,
          nodePredicateChild,
          limit,
          inputNodeMasked,
          outputNodeMasked,
          true,
          timeRespecting,
          null);
    }

    /**
     * This extend with the time-respecting condition of its path, when present. An applied
     * condition replaces the conjuncts it stands for: the extend follows only the edges that keep
     * its walks passing, and emits only the walks that pass.
     */
    public RecursiveExtend withTimeRespecting(
        Optional<io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition>
            condition) {
      return new RecursiveExtend(
          boundNode,
          nbrNode,
          rel,
          direction,
          nodePredicateChild,
          limit,
          inputNodeMasked,
          outputNodeMasked,
          trackPath,
          condition,
          condition.isEmpty() ? walkRows : WalkRows.EVERY_WALK,
          null);
    }

    /** Whether an applied time-respecting condition replaces conjuncts over this path. */
    public boolean timeRespectingApplied() {
      return timeRespecting.isPresent() && timeRespecting.get().applied();
    }

    /** The intermediate node IDs column of a tracking extend. */
    public PropertyExpression pathNodeIds() {
      return PathTracking.nodeIds(rel);
    }

    /** The relationship IDs column of a tracking extend. */
    public PropertyExpression pathRelIds() {
      return PathTracking.relIds(rel);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.RECURSIVE_EXTEND;
    }

    @Override
    public List<LogicalOperator> children() {
      return nodePredicateChild.map(List::of).orElse(List.of());
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      if (children.size() > 1) {
        throw new PlannerInvariantException("RECURSIVE_EXTEND has at most one child");
      }
      return new RecursiveExtend(
          boundNode,
          nbrNode,
          rel,
          direction,
          children.isEmpty() ? Optional.empty() : Optional.of(children.getFirst()),
          limit,
          inputNodeMasked,
          outputNodeMasked,
          trackPath,
          timeRespecting,
          children.isEmpty() ? walkRows : WalkRows.EVERY_WALK,
          null);
    }

    /** The recursive details, always present on this operator's relationship. */
    public io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo recursive() {
      return rel.recursive().orElseThrow();
    }

    /** The pattern text native's {@code getExpressionsForPrinting} stands for. */
    @Override
    public String printExpressions() {
      StringBuilder out = new StringBuilder();
      out.append(boundNode.render());
      switch (direction) {
        case FWD -> out.append("-[:");
        case BWD, BOTH -> out.append("<-[:");
      }
      for (int i = 0; i < rel.entries().size(); i++) {
        out.append(i == 0 ? "" : "|").append(rel.entries().get(i).name());
      }
      var info = recursive();
      out.append('*').append(info.lowerBound()).append("..").append(info.upperBound());
      if (info.search().shortest()) {
        out.append(' ').append(info.search().name());
        info.weight().ifPresent(w -> out.append('(').append(w.propertyName()).append(')'));
      } else if (info.semantic()
          != io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic.WALK) {
        out.append(' ').append(info.semantic().name());
      }
      out.append("]-");
      if (direction != ExtendDirection.BWD) {
        out.append('>');
      }
      out.append(nbrNode.render());
      if (info.relPredicate().isPresent()) {
        out.append(" WHERE ").append(info.relPredicate().get().render());
      }
      if (info.nodePredicate().isPresent()) {
        out.append(" PATH_NODE ").append(info.nodePredicate().get().render());
      }
      if (limit.isPresent()) {
        out.append(" LIMIT ").append(limit.getAsLong());
      }
      if (inputNodeMasked) {
        out.append(" INPUT_MASKED");
      }
      if (outputNodeMasked) {
        out.append(" OUTPUT_MASKED");
      }
      if (trackPath) {
        out.append(" TRACK_PATH");
      }
      switch (walkRows) {
        case EVERY_WALK -> {}
        case DISTINCT -> out.append(" DISTINCT_WALKS");
        case WEIGHTED -> out.append(" WEIGHTED_WALKS");
      }
      timeRespecting.ifPresent(
          condition -> out.append(" TIME_RESPECTING(").append(condition.render()).append(')'));
      return out.toString();
    }
  }

  /**
   * Native {@code LogicalPathPropertyProbe} with {@code TRACK_PATH}: above a tracking recursive
   * extend, it turns each row's intermediate node IDs and relationship IDs into the recursive
   * relationship's {@code RECURSIVE_REL} value, with element properties read from its build sides
   * keyed by {@code _ID}: {@code nodeBuild}, a scan of the intermediate node tables with the node
   * value's properties, present exactly when the node value has a property field, and {@code
   * relBuild}, a scan and extension with the relationship value's properties, present exactly when
   * the relationship value has a field beyond its base fields. {@code extendFromLeft} is whether
   * the extend's bound node is the pattern's left node; elements are reported left to right, so a
   * right-bound extend's elements are reversed.
   */
  record PathPropertyProbe(
      RelExpression rel,
      ExtendDirection direction,
      boolean extendFromLeft,
      LogicalOperator child,
      Optional<LogicalOperator> nodeBuild,
      Optional<LogicalOperator> relBuild,
      List<Long> pathMaskTables,
      Schema schema)
      implements LogicalOperator {

    public PathPropertyProbe {
      Objects.requireNonNull(rel, "rel");
      Objects.requireNonNull(direction, "direction");
      Objects.requireNonNull(child, "child");
      Objects.requireNonNull(nodeBuild, "nodeBuild");
      Objects.requireNonNull(relBuild, "relBuild");
      pathMaskTables = List.copyOf(pathMaskTables);
      if (!rel.isRecursive()) {
        throw new PlannerInvariantException(
            "PATH_PROPERTY_PROBE over non-recursive " + rel.uniqueName());
      }
      schema =
          checked(
              schema,
              OperatorSchemas.pathPropertyProbe(child.schema(), rel),
              LogicalOperatorType.PATH_PROPERTY_PROBE);
    }

    public PathPropertyProbe(
        RelExpression rel,
        ExtendDirection direction,
        boolean extendFromLeft,
        LogicalOperator child,
        Optional<LogicalOperator> nodeBuild,
        Optional<LogicalOperator> relBuild) {
      this(rel, direction, extendFromLeft, child, nodeBuild, relBuild, List.of(), null);
    }

    /**
     * This probe with a path mask over {@code tables}: native {@code visitPathPropertyProbe}'s
     * {@code NODE_ID_LIST} semi masker, which marks every emitted path's node IDs and its bound and
     * neighbour IDs, and whose targets are {@link #pathMaskTargets()} and {@link
     * #pathMaskExtends()}. Empty removes the mask.
     */
    public PathPropertyProbe withPathMaskTables(List<Long> tables) {
      return new PathPropertyProbe(
          rel, direction, extendFromLeft, child, nodeBuild, relBuild, tables, schema);
    }

    /**
     * The scans a path mask filters: the plain scans of the recursive node in the build sides, in
     * node-build then relationship-build order.
     */
    public List<ScanNodeTable> pathMaskTargets() {
      PropertyExpression node = recursive().node().internalId();
      List<ScanNodeTable> targets = new ArrayList<>();
      for (LogicalOperator build : children().subList(1, children().size())) {
        collectPlainScans(build, node, targets);
      }
      return List.copyOf(targets);
    }

    /**
     * The extensions a path mask filters by neighbour: those of the relationship build side from
     * the recursive node to its copy. A relationship on an emitted path has both endpoints on that
     * path, so the mask keeps every relationship the probe can look up.
     */
    public List<Extend> pathMaskExtends() {
      PropertyExpression node = recursive().node().internalId();
      List<Extend> extensions = new ArrayList<>();
      relBuild.ifPresent(build -> collectExtends(build, node, extensions));
      return List.copyOf(extensions);
    }

    private static void collectExtends(
        LogicalOperator operator, PropertyExpression node, List<Extend> out) {
      if (operator instanceof Extend extend && extend.boundNode().internalId().equals(node)) {
        out.add(extend);
      }
      for (LogicalOperator child : operator.children()) {
        collectExtends(child, node, out);
      }
    }

    private static void collectPlainScans(
        LogicalOperator operator, PropertyExpression node, List<ScanNodeTable> out) {
      if (operator instanceof ScanNodeTable scan
          && scan.scanType() == ScanNodeTableType.SCAN
          && scan.node().internalId().equals(node)) {
        out.add(scan);
      }
      for (LogicalOperator child : operator.children()) {
        collectPlainScans(child, node, out);
      }
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.PATH_PROPERTY_PROBE;
    }

    /** The tracking extend, then the node build side, then the relationship build side. */
    @Override
    public List<LogicalOperator> children() {
      List<LogicalOperator> children = new ArrayList<>(3);
      children.add(child);
      nodeBuild.ifPresent(children::add);
      relBuild.ifPresent(children::add);
      return List.copyOf(children);
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      int next = 1;
      Optional<LogicalOperator> nodes =
          nodeBuild.isPresent() ? Optional.of(children.get(next++)) : Optional.empty();
      Optional<LogicalOperator> rels =
          relBuild.isPresent() ? Optional.of(children.get(next)) : Optional.empty();
      return new PathPropertyProbe(
          rel, direction, extendFromLeft, children.getFirst(), nodes, rels, pathMaskTables, null);
    }

    /**
     * Of an undirected pattern, the stored source node ID of each relationship in the relationship
     * build side: the last expression its projection lists ({@code PlanBuilder}'s path relationship
     * scan), from which the probe orients each hop. Empty for a directed pattern.
     */
    public Optional<PropertyExpression> relSource() {
      if (!rel.undirected()) {
        return Optional.empty();
      }
      if (relBuild.orElse(null) instanceof Projection projection
          && projection.expressions().getLast() instanceof PropertyExpression source
          && source.isInternalId()) {
        return Optional.of(source);
      }
      throw new PlannerInvariantException(
          "PATH_PROPERTY_PROBE over undirected " + rel.uniqueName() + " has no source column");
    }

    /** The intermediate node IDs column the probe reads. */
    public PropertyExpression pathNodeIds() {
      return PathTracking.nodeIds(rel);
    }

    /** The relationship IDs column the probe reads. */
    public PropertyExpression pathRelIds() {
      return PathTracking.relIds(rel);
    }

    /** The recursive details of the probed relationship. */
    public io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo recursive() {
      return rel.recursive().orElseThrow();
    }

    @Override
    public String printExpressions() {
      return rel.render()
          + (nodeBuild.isPresent() ? " NODE_PROPERTIES" : "")
          + (relBuild.isPresent() ? " REL_PROPERTIES" : "")
          + (pathMaskTables.isEmpty() ? "" : " PATH_MASK" + pathMaskTables);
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new NodeLabelFilter(nodeId, tableIds, children.getFirst());
    }

    @Override
    public String printExpressions() {
      return nodeId.render();
    }
  }

  /**
   * Native {@code LogicalFlatten}: factorization group {@code groupPos} becomes flat. A non-null
   * {@code topKBoundaryKey} (set by the opt-in rule {@code TopKBoundaryFlatten}) is the first key
   * of a top-k in the same pipeline above, a property in the flattened group: before flattening a
   * batch, the flatten drops the rows whose key orders strictly after the top-k worker's current
   * boundary.
   */
  record Flatten(
      int groupPos, LogicalOperator child, Schema schema, BoundExpression topKBoundaryKey)
      implements LogicalOperator {

    public Flatten {
      Objects.requireNonNull(child, "child");
      schema =
          checked(
              schema,
              OperatorSchemas.flatten(child.schema(), groupPos),
              LogicalOperatorType.FLATTEN);
      if (topKBoundaryKey != null && child.schema().groupPos(topKBoundaryKey) != groupPos) {
        throw new PlannerInvariantException(
            "a flatten's top-k boundary key must be in its group: " + topKBoundaryKey.render());
      }
    }

    public Flatten(int groupPos, LogicalOperator child, Schema schema) {
      this(groupPos, child, schema, null);
    }

    public Flatten(int groupPos, LogicalOperator child) {
      this(groupPos, child, null, null);
    }

    /** This flatten checking the top-k boundary on {@code key} before it flattens a batch. */
    public Flatten withTopKBoundaryKey(BoundExpression key) {
      return new Flatten(groupPos, child, schema, Objects.requireNonNull(key, "key"));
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      LogicalOperator newChild = children.getFirst();
      // The mark survives a rewrite below only while its key stays in the flattened group.
      BoundExpression key =
          topKBoundaryKey != null
                  && newChild.schema().inScope(topKBoundaryKey)
                  && newChild.schema().groupPos(topKBoundaryKey) == groupPos
              ? topKBoundaryKey
              : null;
      return new Flatten(groupPos, newChild, null, key);
    }

    @Override
    public String printExpressions() {
      return topKBoundaryKey == null ? "" : "topKBoundary(" + topKBoundaryKey.render() + ")";
    }
  }

  /**
   * Native {@code LogicalUnwind}: every element of the list {@code in}, read from a flat input,
   * bound to {@code out} in a new unflat group; a null or empty list yields no row. An unwound
   * collected node list also binds that node: {@code fields} are its internal ID, first, and the
   * properties the query reads, each computed as {@code fieldValues}' element field into the same
   * group.
   */
  record Unwind(
      BoundExpression in,
      BoundExpression.VariableExpression out,
      List<BoundExpression.PropertyExpression> fields,
      List<BoundExpression> fieldValues,
      LogicalOperator child,
      Schema schema)
      implements LogicalOperator {

    public Unwind {
      Objects.requireNonNull(in, "in");
      Objects.requireNonNull(out, "out");
      fields = List.copyOf(fields);
      fieldValues = List.copyOf(fieldValues);
      if (fields.size() != fieldValues.size()
          || !fields.isEmpty() && !fields.getFirst().isInternalId()) {
        throw new IllegalArgumentException("unwind node fields start with the internal ID");
      }
      Objects.requireNonNull(child, "child");
      schema =
          checked(
              schema,
              OperatorSchemas.unwind(child.schema(), out, fields),
              LogicalOperatorType.UNWIND);
    }

    public Unwind(
        BoundExpression in,
        BoundExpression.VariableExpression out,
        List<BoundExpression.PropertyExpression> fields,
        List<BoundExpression> fieldValues,
        LogicalOperator child) {
      this(in, out, fields, fieldValues, child, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.UNWIND;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Unwind(in, out, fields, fieldValues, children.getFirst());
    }

    /** Native {@code LogicalUnwind::getExpressionsForPrinting}: the list expression. */
    @Override
    public String printExpressions() {
      return in.render();
    }
  }

  /**
   * Native {@code LogicalUnion} ({@code UNION_ALL}): every row of each child, the single queries of
   * a {@code UNION}, under the first child's columns {@code expressions}. Each child is
   * materialized whole, so the output is one unflat group of the expressions; the arms' own groups
   * need no flattening.
   */
  record Union(List<BoundExpression> expressions, List<LogicalOperator> children, Schema schema)
      implements LogicalOperator {

    public Union {
      expressions = List.copyOf(expressions);
      children = List.copyOf(children);
      if (children.size() < 2) {
        throw new PlannerInvariantException("UNION_ALL needs two children");
      }
      schema = checked(schema, OperatorSchemas.union(expressions), LogicalOperatorType.UNION_ALL);
    }

    public Union(List<BoundExpression> expressions, List<LogicalOperator> children) {
      this(expressions, children, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.UNION_ALL;
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Union(expressions, children);
    }

    @Override
    public String printExpressions() {
      StringBuilder out = new StringBuilder();
      for (BoundExpression expression : expressions) {
        out.append(out.isEmpty() ? "" : ",").append(expression.render());
      }
      return out.toString();
    }
  }

  /** Native {@code LogicalFilter}: one {@code BOOL} conjunct. */
  /**
   * {@code adaptiveOrder}: the opt-in rule {@code AdaptiveConjunctOrder} marked this error-free
   * filter, so the physical mapper may evaluate it together with the marked filters next to it in
   * an order observed at run time; it chooses the order, never the rows.
   */
  record Filter(
      BoundExpression predicate, LogicalOperator child, Schema schema, boolean adaptiveOrder)
      implements LogicalOperator {

    public Filter {
      Objects.requireNonNull(predicate, "predicate");
      Objects.requireNonNull(child, "child");
      schema = checked(schema, OperatorSchemas.filter(child.schema()), LogicalOperatorType.FILTER);
    }

    public Filter(BoundExpression predicate, LogicalOperator child, Schema schema) {
      this(predicate, child, schema, false);
    }

    public Filter(BoundExpression predicate, LogicalOperator child) {
      this(predicate, child, null, false);
    }

    /** This filter marked for an adaptive conjunct order. */
    public Filter withAdaptiveOrder() {
      return new Filter(predicate, child, schema, true);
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Filter(predicate, children.getFirst(), null, adaptiveOrder);
    }

    @Override
    public String printExpressions() {
      return adaptiveOrder ? predicate.render() + " adaptiveOrder" : predicate.render();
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Projection(expressions, children.getFirst());
    }

    @Override
    public String printExpressions() {
      return BoundExpression.renderAll(expressions);
    }
  }

  /**
   * Native {@code LogicalAggregate}: grouping keys, payloads and aggregates in one output group. A
   * payload is native's dependent key: a node or relationship value carried with its internal-ID
   * key, stored once per group and never hashed or compared.
   */
  record Aggregate(
      List<BoundExpression> keys,
      List<BoundExpression> payloads,
      List<AggregateFunctionExpression> aggregates,
      LogicalOperator child,
      List<PhysicalAlternative> alternatives,
      Schema schema)
      implements LogicalOperator {

    public Aggregate {
      keys = List.copyOf(keys);
      payloads = List.copyOf(payloads);
      aggregates = List.copyOf(aggregates);
      Objects.requireNonNull(child, "child");
      alternatives = List.copyOf(alternatives);
      if (aggregates.isEmpty()) {
        throw new PlannerInvariantException("AGGREGATE without aggregates");
      }
      if (keys.isEmpty() && !payloads.isEmpty()) {
        throw new PlannerInvariantException("AGGREGATE payloads without keys");
      }
      schema =
          checked(
              schema,
              OperatorSchemas.aggregate(keys, payloads, aggregates),
              LogicalOperatorType.AGGREGATE);
    }

    public Aggregate(
        List<BoundExpression> keys,
        List<AggregateFunctionExpression> aggregates,
        LogicalOperator child,
        List<PhysicalAlternative> alternatives) {
      this(keys, List.of(), aggregates, child, alternatives, null);
    }

    public Aggregate(
        List<BoundExpression> keys,
        List<BoundExpression> payloads,
        List<AggregateFunctionExpression> aggregates,
        LogicalOperator child,
        List<PhysicalAlternative> alternatives) {
      this(keys, payloads, aggregates, child, alternatives, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.AGGREGATE;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Aggregate(keys, payloads, aggregates, children.getFirst(), alternatives);
    }

    /**
     * Native {@code LogicalAggregate::getExpressionsForPrinting}, trailing separators included; the
     * payloads print only when present.
     */
    @Override
    public String printExpressions() {
      StringBuilder out = new StringBuilder("Group By [");
      for (BoundExpression key : keys) {
        out.append(key.render()).append(", ");
      }
      out.append(']');
      appendPayloads(out, payloads);
      out.append(", Aggregate [");
      for (AggregateFunctionExpression aggregate : aggregates) {
        out.append(aggregate.render()).append(", ");
      }
      return out.append("]").toString();
    }
  }

  /**
   * Native {@code LogicalDistinct} over keys, with the payloads native's dependent keys carry: a
   * node or relationship value stored with its internal-ID key. A skip and limit (native {@code
   * skipNum}/{@code limitNum}) are a limit-pushdown rewrite that caps the distinct at {@code skip +
   * limit} groups; the planner emits neither, and the limit operator above still applies them.
   */
  record Distinct(
      List<BoundExpression> keys,
      List<BoundExpression> payloads,
      OptionalLong skip,
      OptionalLong limit,
      LogicalOperator child,
      Schema schema)
      implements LogicalOperator {

    public Distinct {
      keys = List.copyOf(keys);
      payloads = List.copyOf(payloads);
      Objects.requireNonNull(skip, "skip");
      Objects.requireNonNull(limit, "limit");
      Objects.requireNonNull(child, "child");
      if (keys.isEmpty()) {
        throw new PlannerInvariantException("DISTINCT without keys");
      }
      if ((skip.isPresent() && skip.getAsLong() < 0)
          || (limit.isPresent() && limit.getAsLong() < 0)) {
        throw new PlannerInvariantException("DISTINCT with a negative skip or limit");
      }
      schema =
          checked(schema, OperatorSchemas.distinct(keys, payloads), LogicalOperatorType.DISTINCT);
    }

    public Distinct(
        List<BoundExpression> keys,
        List<BoundExpression> payloads,
        OptionalLong skip,
        OptionalLong limit,
        LogicalOperator child) {
      this(keys, payloads, skip, limit, child, null);
    }

    public Distinct(
        List<BoundExpression> keys, OptionalLong skip, OptionalLong limit, LogicalOperator child) {
      this(keys, List.of(), skip, limit, child, null);
    }

    public Distinct(List<BoundExpression> keys, LogicalOperator child) {
      this(keys, List.of(), OptionalLong.empty(), OptionalLong.empty(), child, null);
    }

    public Distinct(
        List<BoundExpression> keys, List<BoundExpression> payloads, LogicalOperator child) {
      this(keys, payloads, OptionalLong.empty(), OptionalLong.empty(), child, null);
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Distinct(keys, payloads, skip, limit, children.getFirst());
    }

    /**
     * Native prints the keys only; the cap shows on its own explain line, and the payloads follow
     * the keys only when present, in the aggregate's payload form.
     */
    @Override
    public String printExpressions() {
      StringBuilder out = new StringBuilder(BoundExpression.renderAll(keys));
      appendPayloads(out, payloads);
      return out.toString();
    }
  }

  /**
   * Native {@code LogicalOrderBy}. A fused skip/limit (native top-k, {@code isTopK()} when a limit
   * is present) is an optimizer rewrite; the planner emits neither.
   */
  /**
   * {@code generatedStage}: the opt-in rule {@code GeneratedTopK} marked this top-k for the
   * generated top-k stage; it chooses the backend, never the rows.
   */
  record OrderBy(
      List<BoundExpression> keys,
      List<Boolean> ascending,
      OptionalLong skip,
      OptionalLong limit,
      LogicalOperator child,
      Schema schema,
      boolean generatedStage)
      implements LogicalOperator {

    public OrderBy {
      keys = List.copyOf(keys);
      ascending = List.copyOf(ascending);
      Objects.requireNonNull(skip, "skip");
      Objects.requireNonNull(limit, "limit");
      Objects.requireNonNull(child, "child");
      if (keys.isEmpty() || keys.size() != ascending.size()) {
        throw new PlannerInvariantException("ORDER_BY needs one direction per key");
      }
      schema =
          checked(schema, OperatorSchemas.orderBy(child.schema()), LogicalOperatorType.ORDER_BY);
    }

    public OrderBy(
        List<BoundExpression> keys,
        List<Boolean> ascending,
        OptionalLong skip,
        OptionalLong limit,
        LogicalOperator child) {
      this(keys, ascending, skip, limit, child, null, false);
    }

    public OrderBy(List<BoundExpression> keys, List<Boolean> ascending, LogicalOperator child) {
      this(keys, ascending, OptionalLong.empty(), OptionalLong.empty(), child, null, false);
    }

    /** This top-k marked for the generated top-k stage. */
    public OrderBy withGeneratedStage() {
      return new OrderBy(keys, ascending, skip, limit, child, schema, true);
    }

    /** Native {@code isTopK}: a fused limit is present. */
    public boolean topK() {
      return limit.isPresent();
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.ORDER_BY;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new OrderBy(keys, ascending, skip, limit, children.getFirst(), null, generatedStage);
    }

    /** Native: the keys and a space, then {@code SKIP n} and {@code LIMIT m} with no separator. */
    @Override
    public String printExpressions() {
      StringBuilder out = new StringBuilder(BoundExpression.renderAll(keys)).append(' ');
      if (skip.isPresent()) {
        out.append("SKIP ").append(skip.getAsLong());
      }
      if (limit.isPresent()) {
        out.append("LIMIT ").append(limit.getAsLong());
      }
      return out.toString();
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new MultiplicityReducer(children.getFirst());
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
      schema = checked(schema, child.schema(), LogicalOperatorType.LIMIT);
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Limit(skip, limit, children.getFirst());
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
   * Native {@code LogicalHashJoin}; probe is the first child. Its join conditions are {@link
   * #valueConditions} followed by one {@code (id, id)} condition per {@link #joinNodeIds} entry, in
   * native order. Several keys close a cycle. Value conditions come only from an optional leg
   * correlated through a non-ID expression; no such join is mapped. Every native join type is
   * supported. A {@code MARK} join carries its {@link #mark}, the {@code EXISTS} subquery whose
   * {@code BOOL} column it produces; every other join carries none. With {@link #batchFlatMatches}
   * an inner join whose build keys may repeat puts its new build expressions into one new unflat
   * group when its probe keys are flat (beyond native, set only after join ordering); see {@link
   * OperatorSchemas#hashJoin}. With {@link #uniqueByMultiplicity} a build key reached over a
   * relationship whose declared multiplicity is {@code ONE} on the bound side also counts as unique
   * (beyond native, set only after join ordering); see {@link OperatorSchemas#buildKeysMayRepeat}.
   * With {@link #weightedBuild} the build stores each tuple once with its batch multiplicity as a
   * weight and the probe emits it as the multiplicity of each match's batch (beyond native, set by
   * the rule that weights walks, only where every ancestor honours multiplicity).
   */
  record HashJoin(
      List<PropertyExpression> joinNodeIds,
      List<JoinCondition> valueConditions,
      JoinType joinType,
      SubqueryExpression mark,
      SipInfo sipInfo,
      LogicalOperator probe,
      LogicalOperator build,
      List<PhysicalAlternative> alternatives,
      boolean batchFlatMatches,
      boolean uniqueByMultiplicity,
      boolean weightedBuild,
      Schema schema)
      implements LogicalOperator {

    public HashJoin {
      joinNodeIds = List.copyOf(joinNodeIds);
      valueConditions = List.copyOf(valueConditions);
      Objects.requireNonNull(joinType, "joinType");
      Objects.requireNonNull(sipInfo, "sipInfo");
      Objects.requireNonNull(probe, "probe");
      Objects.requireNonNull(build, "build");
      alternatives = List.copyOf(alternatives);
      for (PropertyExpression key : joinNodeIds) {
        if (!key.isInternalId()) {
          throw new PlannerInvariantException("HASH_JOIN keys are internal IDs");
        }
      }
      if ((joinType == JoinType.MARK) != (mark != null)) {
        throw new PlannerInvariantException(
            "a MARK hash join carries its mark expression and no other join carries one, got "
                + joinType
                + (mark == null ? " without a mark" : " with mark " + mark.render()));
      }
      schema =
          checked(
              schema,
              OperatorSchemas.hashJoin(
                  probe.schema(),
                  build.schema(),
                  conditions(joinNodeIds, valueConditions),
                  joinType,
                  mark,
                  batchFlatMatches
                      && OperatorSchemas.buildKeysMayRepeat(
                          conditions(joinNodeIds, valueConditions),
                          build,
                          joinNodeIds,
                          uniqueByMultiplicity),
                  joinType != JoinType.MARK
                      && !OperatorSchemas.buildKeysMayRepeat(
                          conditions(joinNodeIds, valueConditions),
                          build,
                          joinNodeIds,
                          uniqueByMultiplicity)),
              LogicalOperatorType.HASH_JOIN);
    }

    /** A join with native factorization. */
    public HashJoin(
        List<PropertyExpression> joinNodeIds,
        List<JoinCondition> valueConditions,
        JoinType joinType,
        SubqueryExpression mark,
        SipInfo sipInfo,
        LogicalOperator probe,
        LogicalOperator build,
        List<PhysicalAlternative> alternatives,
        Schema schema) {
      this(
          joinNodeIds,
          valueConditions,
          joinType,
          mark,
          sipInfo,
          probe,
          build,
          alternatives,
          false,
          false,
          false,
          schema);
    }

    /** A join without a mark. */
    public HashJoin(
        List<PropertyExpression> joinNodeIds,
        List<JoinCondition> valueConditions,
        JoinType joinType,
        SipInfo sipInfo,
        LogicalOperator probe,
        LogicalOperator build,
        List<PhysicalAlternative> alternatives,
        Schema schema) {
      this(
          joinNodeIds,
          valueConditions,
          joinType,
          null,
          sipInfo,
          probe,
          build,
          alternatives,
          schema);
    }

    /** A join on node internal IDs only. */
    public HashJoin(
        List<PropertyExpression> joinNodeIds,
        JoinType joinType,
        SipInfo sipInfo,
        LogicalOperator probe,
        LogicalOperator build,
        List<PhysicalAlternative> alternatives,
        Schema schema) {
      this(joinNodeIds, List.of(), joinType, sipInfo, probe, build, alternatives, schema);
    }

    public HashJoin(
        List<PropertyExpression> joinNodeIds,
        LogicalOperator probe,
        LogicalOperator build,
        List<PhysicalAlternative> alternatives) {
      this(joinNodeIds, List.of(), JoinType.INNER, SipInfo.NONE, probe, build, alternatives, null);
    }

    /** Every join condition in native order: value conditions, then node-ID conditions. */
    public List<JoinCondition> conditions() {
      return conditions(joinNodeIds, valueConditions);
    }

    /**
     * Native {@code LogicalHashJoin::requireFlatProbeKeys}: whether the probe keys must be flat, so
     * only a single-key inner or mark join over a unique build key probes an unflat key.
     */
    public boolean requireFlatProbeKeys() {
      return OperatorSchemas.requireFlatProbeKeys(this);
    }

    /**
     * Whether a probe key may match several build tuples: several keys, a value key, or a node-ID
     * key not provably unique on the build side.
     */
    public boolean buildKeysMayRepeat() {
      return OperatorSchemas.buildKeysMayRepeat(
          conditions(), build, joinNodeIds, uniqueByMultiplicity);
    }

    /**
     * Whether a probe key may match several build tuples under the native analysis alone, ignoring
     * {@link #uniqueByMultiplicity}.
     */
    public boolean buildKeysMayRepeatNatively() {
      return OperatorSchemas.buildKeysMayRepeat(conditions(), build, joinNodeIds, false);
    }

    private static List<JoinCondition> conditions(
        List<PropertyExpression> joinNodeIds, List<JoinCondition> valueConditions) {
      List<JoinCondition> result = new ArrayList<>(valueConditions);
      for (PropertyExpression id : joinNodeIds) {
        result.add(new JoinCondition(id, id));
      }
      return result;
    }

    /** This join with another SIP decision, keeping everything else. */
    public HashJoin withSipInfo(SipInfo newSipInfo) {
      return new HashJoin(
          joinNodeIds,
          valueConditions,
          joinType,
          mark,
          newSipInfo,
          probe,
          build,
          alternatives,
          batchFlatMatches,
          uniqueByMultiplicity,
          weightedBuild,
          null);
    }

    /** This join with its flat probe tuples' matches batched, when the schema rule admits it. */
    public HashJoin withBatchedFlatMatches() {
      return batchFlatMatches
          ? this
          : new HashJoin(
              joinNodeIds,
              valueConditions,
              joinType,
              mark,
              sipInfo,
              probe,
              build,
              alternatives,
              true,
              uniqueByMultiplicity,
              weightedBuild,
              null);
    }

    /**
     * This join with its build keys also judged unique through declared relationship multiplicity.
     */
    public HashJoin withUniqueByMultiplicity() {
      return uniqueByMultiplicity
          ? this
          : new HashJoin(
              joinNodeIds,
              valueConditions,
              joinType,
              mark,
              sipInfo,
              probe,
              build,
              alternatives,
              batchFlatMatches,
              true,
              weightedBuild,
              null);
    }

    /**
     * This join with a weighted build: its build stores each tuple once with its batch multiplicity
     * as a weight, and its probe emits a match's weight as the multiplicity of the match's batch.
     * Set only on a join whose every ancestor honours batch multiplicity.
     */
    public HashJoin withWeightedBuild() {
      return weightedBuild
          ? this
          : new HashJoin(
              joinNodeIds,
              valueConditions,
              joinType,
              mark,
              sipInfo,
              probe,
              build,
              alternatives,
              batchFlatMatches,
              uniqueByMultiplicity,
              true,
              null);
    }

    /** This join with new SIP and sides, keeping its keys, type, mark and alternatives. */
    public HashJoin withSides(
        SipInfo newSipInfo, LogicalOperator newProbe, LogicalOperator newBuild) {
      return new HashJoin(
          joinNodeIds,
          valueConditions,
          joinType,
          mark,
          newSipInfo,
          newProbe,
          newBuild,
          alternatives,
          batchFlatMatches,
          uniqueByMultiplicity,
          weightedBuild,
          null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.HASH_JOIN;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(probe, build);
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return withSides(sipInfo, children.get(0), children.get(1));
    }

    /**
     * Native node-ID-only joins print their ID renderings sorted ({@code toStringOrdered}); other
     * joins print every condition in order ({@code ExpressionUtil::toString} of the pairs).
     */
    @Override
    public String printExpressions() {
      if (!valueConditions.isEmpty()) {
        List<String> pairs = new ArrayList<>();
        for (JoinCondition condition : conditions()) {
          pairs.add(condition.render());
        }
        return String.join(",", pairs);
      }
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
      SipInfo sipInfo,
      LogicalOperator probe,
      List<LogicalOperator> builds,
      Schema schema)
      implements LogicalOperator {

    public Intersect {
      Objects.requireNonNull(intersectNodeId, "intersectNodeId");
      keyNodeIds = List.copyOf(keyNodeIds);
      Objects.requireNonNull(sipInfo, "sipInfo");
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
      this(intersectNodeId, keyNodeIds, SipInfo.NONE, probe, builds, null);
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Intersect(
          intersectNodeId,
          keyNodeIds,
          sipInfo,
          children.getFirst(),
          children.subList(1, children.size()),
          null);
    }

    @Override
    public String printExpressions() {
      return intersectNodeId.render();
    }
  }

  /**
   * Native {@code LogicalCrossProduct} of two disconnected subplans. An {@code OPTIONAL_} cross
   * product joins an uncorrelated optional leg: its build side null-extends when empty.
   */
  record CrossProduct(
      AccumulateType accumulateType, LogicalOperator probe, LogicalOperator build, Schema schema)
      implements LogicalOperator {

    public CrossProduct {
      Objects.requireNonNull(accumulateType, "accumulateType");
      Objects.requireNonNull(probe, "probe");
      Objects.requireNonNull(build, "build");
      schema =
          checked(
              schema,
              OperatorSchemas.crossProduct(probe.schema(), build.schema()),
              LogicalOperatorType.CROSS_PRODUCT);
    }

    public CrossProduct(LogicalOperator probe, LogicalOperator build) {
      this(AccumulateType.REGULAR, probe, build, null);
    }

    public CrossProduct(
        AccumulateType accumulateType, LogicalOperator probe, LogicalOperator build) {
      this(accumulateType, probe, build, null);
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new CrossProduct(accumulateType, children.get(0), children.get(1));
    }

    @Override
    public String printExpressions() {
      return "";
    }
  }

  /**
   * Native {@code LogicalSemiMasker}: passes its child through and collects the offsets of {@code
   * key} into the masks of its targets. Native holds raw target pointers; Ladybug4j derives the
   * targets from plan structure ({@link SemiMaskTargets}), so rewrites cannot leave them stale.
   *
   * <p>An {@code EXTEND_NBR_NODE} masker names its target extensions by their relationship's unique
   * name in {@code targetRelNames}, because native probe-to-build SIP drops extensions below a
   * cardinality threshold from the targets. Every other target type has no names.
   */
  record SemiMasker(
      SemiMaskKeyType keyType,
      SemiMaskTargetType targetType,
      PropertyExpression key,
      List<Long> nodeTableIds,
      List<String> targetRelNames,
      LogicalOperator child,
      Schema schema)
      implements LogicalOperator {

    public SemiMasker {
      Objects.requireNonNull(keyType, "keyType");
      Objects.requireNonNull(targetType, "targetType");
      Objects.requireNonNull(key, "key");
      nodeTableIds = List.copyOf(nodeTableIds);
      targetRelNames = List.copyOf(targetRelNames);
      if ((targetType == SemiMaskTargetType.EXTEND_NBR_NODE) == targetRelNames.isEmpty()) {
        throw new PlannerInvariantException(
            "SEMI_MASKER names target relationships exactly for EXTEND_NBR_NODE targets");
      }
      Objects.requireNonNull(child, "child");
      schema = checked(schema, child.schema(), LogicalOperatorType.SEMI_MASKER);
    }

    /** A masker of a target type other than {@code EXTEND_NBR_NODE}. */
    public SemiMasker(
        SemiMaskKeyType keyType,
        SemiMaskTargetType targetType,
        PropertyExpression key,
        List<Long> nodeTableIds,
        LogicalOperator child) {
      this(keyType, targetType, key, nodeTableIds, List.of(), child, null);
    }

    /** An {@code EXTEND_NBR_NODE} masker of the extensions of {@code targetRelNames}. */
    public SemiMasker(
        SemiMaskKeyType keyType,
        PropertyExpression key,
        List<Long> nodeTableIds,
        List<String> targetRelNames,
        LogicalOperator child) {
      this(
          keyType,
          SemiMaskTargetType.EXTEND_NBR_NODE,
          key,
          nodeTableIds,
          targetRelNames,
          child,
          null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.SEMI_MASKER;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new SemiMasker(
          keyType, targetType, key, nodeTableIds, targetRelNames, children.getFirst(), null);
    }

    @Override
    public String printExpressions() {
      return key.render();
    }
  }

  /**
   * Native {@code LogicalAccumulate} without a mark: materializes its child, the probe side of a
   * probe-to-build SIP join, and keeps every in-scope expression. With {@code spreadRows} (beyond
   * native, opt-in rule {@code SpreadFanOut}) the child is a fan-out from a one-row seed whose rows
   * are all flat, and the scan above hands its rows out in slices of single rows across every
   * worker instead of by the expanding-work rule.
   */
  record Accumulate(
      AccumulateType accumulateType,
      List<BoundExpression> flatExpressions,
      LogicalOperator child,
      boolean spreadRows,
      Schema schema)
      implements LogicalOperator {

    public Accumulate {
      Objects.requireNonNull(accumulateType, "accumulateType");
      flatExpressions = List.copyOf(flatExpressions);
      Objects.requireNonNull(child, "child");
      schema =
          checked(
              schema, OperatorSchemas.accumulate(child.schema()), LogicalOperatorType.ACCUMULATE);
    }

    public Accumulate(AccumulateType accumulateType, LogicalOperator child) {
      this(accumulateType, List.of(), child, false, null);
    }

    /**
     * Native {@code LogicalAccumulate} with {@code flatExprs}: the expressions whose groups the
     * factorization rule flattens below it ({@link FlattenRules}), as native {@code
     * appendAccumulate(flatExprs)} and {@code FactorizationRewriter::visitAccumulate} do (change
     * 142).
     */
    public Accumulate(
        AccumulateType accumulateType,
        List<BoundExpression> flatExpressions,
        LogicalOperator child) {
      this(accumulateType, flatExpressions, child, false, null);
    }

    /** A regular accumulate of {@code child} whose rows spread across workers. */
    public static Accumulate spreading(
        List<BoundExpression> flatExpressions, LogicalOperator child) {
      return new Accumulate(AccumulateType.REGULAR, flatExpressions, child, true, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.ACCUMULATE;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new Accumulate(accumulateType, flatExpressions, children.getFirst(), spreadRows, null);
    }

    @Override
    public String printExpressions() {
      return spreadRows ? "spread rows" : "";
    }
  }

  /**
   * Native {@code LogicalCountRelTable}: the direct relationship count that replaces a keyless
   * {@code COUNT(*)} or {@code COUNT(rel._ID)} aggregate over one unfiltered extension from a
   * property-free node scan. It reads the CSR of {@code relTableIds} (the inner tables whose bound
   * and neighbour tables the pattern binds) and emits one row holding {@code countExpression} in a
   * single-state group. Ladybug4j keeps the replaced relationship and its neighbour so validation
   * still sees the pattern covered; both are absent natively.
   */
  record CountRelTable(
      List<Long> relTableIds,
      List<Long> boundNodeTableIds,
      RelExpression rel,
      NodeExpression boundNode,
      NodeExpression nbrNode,
      ExtendDirection direction,
      AggregateFunctionExpression countExpression,
      Schema schema)
      implements LogicalOperator {

    public CountRelTable {
      relTableIds = List.copyOf(relTableIds);
      boundNodeTableIds = List.copyOf(new TreeSet<>(boundNodeTableIds));
      Objects.requireNonNull(rel, "rel");
      Objects.requireNonNull(boundNode, "boundNode");
      Objects.requireNonNull(nbrNode, "nbrNode");
      Objects.requireNonNull(direction, "direction");
      Objects.requireNonNull(countExpression, "countExpression");
      if (direction == ExtendDirection.BOTH) {
        throw new PlannerInvariantException("COUNT_REL_TABLE cannot count BOTH directions");
      }
      if (relTableIds.isEmpty()) {
        throw new PlannerInvariantException("COUNT_REL_TABLE without relationship tables");
      }
      schema =
          checked(
              schema,
              OperatorSchemas.countRelTable(countExpression),
              LogicalOperatorType.COUNT_REL_TABLE);
    }

    public CountRelTable(
        List<Long> relTableIds,
        List<Long> boundNodeTableIds,
        RelExpression rel,
        NodeExpression boundNode,
        NodeExpression nbrNode,
        ExtendDirection direction,
        AggregateFunctionExpression countExpression) {
      this(
          relTableIds,
          boundNodeTableIds,
          rel,
          boundNode,
          nbrNode,
          direction,
          countExpression,
          null);
    }

    /**
     * The count of {@code extend}'s relationship as native {@code CountRelTableOptimizer} builds
     * it: the inner tables whose bound and neighbour tables both belong to the pattern's nodes, in
     * catalog order. Empty when no inner table matches.
     */
    public static Optional<CountRelTable> of(
        Extend extend, AggregateFunctionExpression countExpression) {
      Set<Long> bound = new TreeSet<>(PlanBuilder.tableIds(extend.boundNode().entries()));
      Set<Long> nbr = new TreeSet<>(PlanBuilder.tableIds(extend.nbrNode().entries()));
      List<Long> relTableIds = new ArrayList<>();
      for (CatalogEntry entry : extend.rel().entries()) {
        CatalogEntry.RelGroupPayload group = (CatalogEntry.RelGroupPayload) entry.payload();
        for (CatalogEntry.RelTableInfo info : group.relTableInfos()) {
          boolean matches =
              extend.extendFromSource()
                  ? bound.contains(info.srcTableId()) && nbr.contains(info.dstTableId())
                  : bound.contains(info.dstTableId()) && nbr.contains(info.srcTableId());
          if (matches) {
            relTableIds.add(info.relTableOid());
          }
        }
      }
      if (relTableIds.isEmpty() || extend.direction() == ExtendDirection.BOTH) {
        return Optional.empty();
      }
      return Optional.of(
          new CountRelTable(
              relTableIds,
              List.copyOf(bound),
              extend.rel(),
              extend.boundNode(),
              extend.nbrNode(),
              extend.direction(),
              countExpression));
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.COUNT_REL_TABLE;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of();
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      sameChildren(List.of(), children);
      return this;
    }

    /** Native {@code countExpr->toString()}. */
    @Override
    public String printExpressions() {
      return countExpression.render();
    }
  }

  /**
   * Native {@code LogicalCountExtendChain}: the keyless {@code COUNT(*)} over a linear chain of
   * single-label extensions, counted per node offset instead of enumerated. {@code hops} are in
   * chain order, each hop's to-table being the next hop's from-table. Ladybug4j keeps the replaced
   * relationships and the chain's nodes in chain order so validation still sees the pattern
   * covered; both are absent natively. The schema is one single-state group holding {@code
   * countExpression}.
   *
   * <p>Ladybug4j also counts a tree of extensions (the opt-in rule {@code CountExtendTrees}):
   * {@code fromNodes.get(k)} is the index in {@code nodes} of hop {@code k}'s from-node, and {@code
   * nodes.get(k + 1)} is its to-node, so every hop starts at the root {@code nodes.get(0)} or at a
   * node an earlier hop reached. A chain has {@code fromNodes} {@code 0, 1, ..., n - 1}. An {@code
   * optional} hop (an {@code OPTIONAL MATCH} of one relationship) ends at a leaf and counts at
   * least one row per from-node; a chain has none.
   *
   * <p>A linear chain may absorb one conjunct {@code NOT_EQUALS(a._ID, b._ID)} (Ladybug4j only)
   * where {@code a} is {@code nodes.get(0)} and {@code b} is {@code nodes.get(span)} for a {@link
   * #unequalEndsSpan} of two or three, both of one table: {@code absorbedPredicates} then holds it,
   * and the count is the chain count minus the paths in which the two are the same row. Otherwise
   * {@code absorbedPredicates} is empty.
   */
  record CountExtendChain(
      List<CountChainHop> hops,
      List<RelExpression> rels,
      List<NodeExpression> nodes,
      List<Integer> fromNodes,
      List<Boolean> optional,
      List<BoundExpression> absorbedPredicates,
      AggregateFunctionExpression countExpression,
      Schema schema)
      implements LogicalOperator {

    public CountExtendChain {
      hops = List.copyOf(hops);
      rels = List.copyOf(rels);
      nodes = List.copyOf(nodes);
      fromNodes = List.copyOf(fromNodes);
      optional = List.copyOf(optional);
      absorbedPredicates = List.copyOf(absorbedPredicates);
      Objects.requireNonNull(countExpression, "countExpression");
      if (hops.size() < 2
          || rels.size() != hops.size()
          || nodes.size() != hops.size() + 1
          || fromNodes.size() != hops.size()
          || optional.size() != hops.size()) {
        throw new PlannerInvariantException(
            "COUNT_EXTEND_CHAIN needs two or more hops, one relationship and one from-node per"
                + " hop, and one more node than hops");
      }
      requireTree(hops, fromNodes, "COUNT_EXTEND_CHAIN");
      if (!absorbedPredicates.isEmpty()) {
        for (int k = 0; k < hops.size(); k++) {
          if (fromNodes.get(k) != k || optional.get(k)) {
            throw new PlannerInvariantException(
                "COUNT_EXTEND_CHAIN absorbs an end-node inequality only for a linear chain");
          }
        }
        int span = unequalEndsSpan(absorbedPredicates, nodes);
        if (absorbedPredicates.size() != 1
            || (span != 2 && span != 3)
            || hops.getFirst().fromTableId() != hops.get(span - 1).toTableId()) {
          throw new PlannerInvariantException(
              "COUNT_EXTEND_CHAIN absorbs one internal-ID inequality of its first node and the"
                  + " node two or three hops on, of the same table");
        }
      }
      for (int k = 0; k < hops.size(); k++) {
        if (optional.get(k) && fromNodes.contains(k + 1)) {
          throw new PlannerInvariantException(
              "COUNT_EXTEND_CHAIN optional hop " + k + " does not end at a leaf");
        }
      }
      schema =
          checked(
              schema,
              OperatorSchemas.countRelTable(countExpression),
              LogicalOperatorType.COUNT_EXTEND_CHAIN);
    }

    /** A linear chain: hop {@code k} starts at node {@code k}. */
    public CountExtendChain(
        List<CountChainHop> hops,
        List<RelExpression> rels,
        List<NodeExpression> nodes,
        AggregateFunctionExpression countExpression) {
      this(hops, rels, nodes, List.of(), countExpression);
    }

    /**
     * A linear chain that absorbs {@code absorbedPredicates}: empty, or the one end-node
     * inequality.
     */
    public CountExtendChain(
        List<CountChainHop> hops,
        List<RelExpression> rels,
        List<NodeExpression> nodes,
        List<BoundExpression> absorbedPredicates,
        AggregateFunctionExpression countExpression) {
      this(
          hops,
          rels,
          nodes,
          chainFromNodes(hops.size()),
          java.util.Collections.nCopies(hops.size(), false),
          absorbedPredicates,
          countExpression,
          null);
    }

    /** Whether the count subtracts the paths whose end nodes are the same row. */
    public boolean unequalEnds() {
      return !absorbedPredicates.isEmpty();
    }

    /**
     * The index in {@code nodes} of the node the absorbed inequality compares with the first node,
     * 0 without one.
     */
    public int unequalEndsSpan() {
      return unequalEndsSpan(absorbedPredicates, nodes);
    }

    private static int unequalEndsSpan(
        List<BoundExpression> absorbedPredicates, List<NodeExpression> nodes) {
      if (absorbedPredicates.isEmpty()) {
        return 0;
      }
      BoundExpression inequality = absorbedPredicates.getFirst();
      if (inequality.children().size() != 2
          || !(inequality.children().get(0) instanceof PropertyExpression a)
          || !(inequality.children().get(1) instanceof PropertyExpression b)) {
        return -1;
      }
      String first = nodes.getFirst().uniqueName();
      if (!first.equals(a.variableUniqueName()) && !first.equals(b.variableUniqueName())) {
        return -1;
      }
      String other =
          first.equals(a.variableUniqueName()) ? b.variableUniqueName() : a.variableUniqueName();
      for (int k = 1; k < nodes.size(); k++) {
        if (nodes.get(k).uniqueName().equals(other)) {
          return k;
        }
      }
      return -1;
    }

    /**
     * A tree of hops; see the record's documentation for {@code fromNodes} and {@code optional}.
     */
    public CountExtendChain(
        List<CountChainHop> hops,
        List<RelExpression> rels,
        List<NodeExpression> nodes,
        List<Integer> fromNodes,
        List<Boolean> optional,
        AggregateFunctionExpression countExpression) {
      this(hops, rels, nodes, fromNodes, optional, List.of(), countExpression, null);
    }

    /** Whether hop {@code k} starts at node {@code k} for every hop and no hop is optional. */
    public boolean isChain() {
      for (int k = 0; k < fromNodes.size(); k++) {
        if (fromNodes.get(k) != k || optional.get(k)) {
          return false;
        }
      }
      return true;
    }

    private static List<Integer> chainFromNodes(int hops) {
      List<Integer> from = new java.util.ArrayList<>(hops);
      for (int k = 0; k < hops; k++) {
        from.add(k);
      }
      return from;
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.COUNT_EXTEND_CHAIN;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of();
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      sameChildren(List.of(), children);
      return this;
    }

    /** Native {@code countExpr->toString()}. */
    @Override
    public String printExpressions() {
      return countExpression.render();
    }
  }

  /**
   * Native {@code LogicalCountAntiEdgeChain}: the LSQB q9 shape counted by arithmetic. The pattern
   * is {@code n0 - n1 - n2 - suffix} over one relationship table {@code antiRelTableId} for the two
   * prefix hops, minus the tuples where the same relationship joins {@code n0} and {@code n2}, and
   * minus the tuples with {@code n0 = n2}. {@code n0}, {@code n1} and {@code n2} belong to {@code
   * midTableId}.
   *
   * <p>Directions are relative to a named node: {@code n0Direction} and {@code n2Direction} read
   * the prefix hops from {@code n1} ({@code FWD}: {@code n1} is the source), and {@code
   * antiDirection} reads the negated edge from {@code n0}. {@code suffixHops} start at {@code n2}'s
   * table. Ladybug4j keeps the replaced relationships, the nodes, and the absorbed conjuncts (the
   * negated mark and the internal-ID inequalities) so validation sees the pattern covered and the
   * conjuncts applied; all are absent natively.
   */
  record CountAntiEdgeChain(
      long antiRelTableId,
      String antiRelName,
      long midTableId,
      ExtendDirection n0Direction,
      ExtendDirection n2Direction,
      ExtendDirection antiDirection,
      List<CountChainHop> suffixHops,
      List<RelExpression> rels,
      List<NodeExpression> nodes,
      List<BoundExpression> absorbedPredicates,
      AggregateFunctionExpression countExpression,
      Schema schema)
      implements LogicalOperator {

    public CountAntiEdgeChain {
      Objects.requireNonNull(antiRelName, "antiRelName");
      Objects.requireNonNull(n0Direction, "n0Direction");
      Objects.requireNonNull(n2Direction, "n2Direction");
      Objects.requireNonNull(antiDirection, "antiDirection");
      suffixHops = List.copyOf(suffixHops);
      rels = List.copyOf(rels);
      nodes = List.copyOf(nodes);
      absorbedPredicates = List.copyOf(absorbedPredicates);
      Objects.requireNonNull(countExpression, "countExpression");
      if (suffixHops.isEmpty() || suffixHops.getFirst().fromTableId() != midTableId) {
        throw new PlannerInvariantException(
            "COUNT_ANTI_EDGE_CHAIN needs a suffix starting at the middle node's table");
      }
      requireLinked(suffixHops, "COUNT_ANTI_EDGE_CHAIN");
      if (absorbedPredicates.size() < 2) {
        throw new PlannerInvariantException(
            "COUNT_ANTI_EDGE_CHAIN absorbs the negated mark and an internal-ID inequality");
      }
      schema =
          checked(
              schema,
              OperatorSchemas.countRelTable(countExpression),
              LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN);
    }

    public CountAntiEdgeChain(
        long antiRelTableId,
        String antiRelName,
        long midTableId,
        ExtendDirection n0Direction,
        ExtendDirection n2Direction,
        ExtendDirection antiDirection,
        List<CountChainHop> suffixHops,
        List<RelExpression> rels,
        List<NodeExpression> nodes,
        List<BoundExpression> absorbedPredicates,
        AggregateFunctionExpression countExpression) {
      this(
          antiRelTableId,
          antiRelName,
          midTableId,
          n0Direction,
          n2Direction,
          antiDirection,
          suffixHops,
          rels,
          nodes,
          absorbedPredicates,
          countExpression,
          null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of();
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      sameChildren(List.of(), children);
      return this;
    }

    /** Native {@code countExpr->toString()}. */
    @Override
    public String printExpressions() {
      return countExpression.render();
    }
  }

  /**
   * Every hop starts at the root (node 0) or at a node an earlier hop reached ({@code fromNodes[k]
   * <= k}), and its from-table is that node's table: the root's is the first hop's from-table, and
   * node {@code j + 1}'s is hop {@code j}'s to-table.
   */
  private static void requireTree(
      List<CountChainHop> hops, List<Integer> fromNodes, String operator) {
    for (int k = 0; k < hops.size(); k++) {
      int from = Objects.requireNonNull(fromNodes.get(k), "fromNodes");
      if (from < 0 || from > k) {
        throw new PlannerInvariantException(
            operator + " hop " + k + " starts at node " + from + ", not at a reached node");
      }
      long table = from == 0 ? hops.getFirst().fromTableId() : hops.get(from - 1).toTableId();
      if (hops.get(k).fromTableId() != table) {
        throw new PlannerInvariantException(operator + " hops are not linked by node tables");
      }
    }
  }

  private static void requireLinked(List<CountChainHop> hops, String operator) {
    for (int i = 1; i < hops.size(); i++) {
      if (hops.get(i - 1).toTableId() != hops.get(i).fromTableId()) {
        throw new PlannerInvariantException(operator + " hops are not linked by node tables");
      }
    }
  }

  /**
   * Native {@code LogicalQueryPrimaryKeyLookup}: per flat row of the child, the single-table {@code
   * node} whose key equals {@code key}, with the node's {@code properties}. Two forms:
   *
   * <ul>
   *   <li>the lookup join the {@code v0.22.1} join-order planner emits: the key is the node's
   *       internal ID, already bound by the child, resolved directly to its offset to fetch the
   *       properties the outer side lacks; the lookup binds no new node;
   *   <li>a value lookup: the key is a value of the node table's primary-key type evaluated over
   *       the child, resolved through the primary-key index; the lookup binds the node, writing its
   *       internal ID with the properties. A row whose key is null or names no visible node is
   *       dropped, as the equality the lookup replaces would drop it.
   * </ul>
   *
   * <p>The outputs live in the key's group of the child: the internal ID's group, or for a value
   * key the group of the first expression of the child the key reads. The groups the key reads are
   * flat below the lookup. The planner flattens every group of the outer side below a lookup join
   * (one probe per flat row), while factorization reconstruction flattens only the key's groups, as
   * native {@code FactorizationRewriter::visitQueryPrimaryKeyLookup} does; {@code
   * reconstruct(strip(p))} therefore differs from a planner-produced lookup-join plan exactly as
   * the native plans differ.
   */
  record QueryPrimaryKeyLookup(
      NodeExpression node,
      long tableId,
      List<PropertyExpression> properties,
      BoundExpression key,
      LogicalOperator child,
      Schema schema)
      implements LogicalOperator {

    public QueryPrimaryKeyLookup {
      Objects.requireNonNull(node, "node");
      properties = List.copyOf(properties);
      Objects.requireNonNull(key, "key");
      Objects.requireNonNull(child, "child");
      if (node.entries().size() != 1 || node.entries().getFirst().oid().value() != tableId) {
        throw new PlannerInvariantException(
            "QUERY_PRIMARY_KEY_LOOKUP of " + node.uniqueName() + " needs its single table");
      }
      OperatorSchemas.requireOwnProperties(
          node.uniqueName(), properties, "QUERY_PRIMARY_KEY_LOOKUP");
      OperatorSchemas.requireNotInternalId(properties, "QUERY_PRIMARY_KEY_LOOKUP");
      boolean bindsNode = !key.uniqueName().equals(node.internalId().uniqueName());
      if (!bindsNode && properties.isEmpty()) {
        throw new PlannerInvariantException("QUERY_PRIMARY_KEY_LOOKUP fetches no property");
      }
      schema =
          checked(
              schema,
              bindsNode
                  ? OperatorSchemas.queryPrimaryKeyValueLookup(
                      child.schema(), key, node.internalId(), properties)
                  : OperatorSchemas.queryPrimaryKeyLookup(
                      child.schema(), node.internalId(), properties),
              LogicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP);
    }

    /** The lookup join: the key is the node's internal ID, which {@code child} binds. */
    public QueryPrimaryKeyLookup(
        NodeExpression node,
        long tableId,
        List<PropertyExpression> properties,
        LogicalOperator child) {
      this(node, tableId, properties, node.internalId(), child, null);
    }

    /** The value lookup of {@code node} by its primary key's value {@code key}. */
    public QueryPrimaryKeyLookup(
        NodeExpression node,
        long tableId,
        List<PropertyExpression> properties,
        BoundExpression key,
        LogicalOperator child) {
      this(node, tableId, properties, key, child, null);
    }

    /**
     * Whether the lookup binds its node from a key value rather than joining on its internal ID.
     */
    public boolean bindsNode() {
      return !key.uniqueName().equals(node.internalId().uniqueName());
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of(child);
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      if (sameChildren(children(), children)) {
        return this;
      }
      return new QueryPrimaryKeyLookup(node, tableId, properties, key, children.getFirst());
    }

    /** Native {@code key->toString()}. */
    @Override
    public String printExpressions() {
      return key().render();
    }
  }

  /**
   * Native {@code LogicalTableFunctionCall} of an in-query {@code CALL}: a leaf whose rows the
   * binder computed, one unflat group of the output variables in column order.
   */
  record TableFunctionCall(
      String functionName,
      List<BoundExpression.VariableExpression> columns,
      List<List<BoundValue>> rows,
      Schema schema)
      implements LogicalOperator {

    public TableFunctionCall {
      Objects.requireNonNull(functionName, "functionName");
      columns = List.copyOf(columns);
      rows = List.copyOf(rows);
      schema =
          checked(
              schema,
              OperatorSchemas.expressionsScan(List.copyOf(columns)),
              LogicalOperatorType.TABLE_FUNCTION_CALL);
    }

    public TableFunctionCall(
        String functionName,
        List<BoundExpression.VariableExpression> columns,
        List<List<BoundValue>> rows) {
      this(functionName, columns, rows, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of();
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      sameChildren(List.of(), children);
      return this;
    }

    /** Native {@code LogicalTableFunctionCall::getExpressionsForPrinting}: the function name. */
    @Override
    public String printExpressions() {
      return functionName;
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      sameChildren(List.of(), children);
      return this;
    }

    @Override
    public String printExpressions() {
      return "";
    }
  }

  /**
   * Native {@code LogicalExpressionsScan}: the leaf of a correlated optional leg's build side that
   * reads {@code expressions} back from the outer accumulate, one unflat group. The accumulate it
   * reads is the one the {@code CorrelatedSubqueryUnnestSolver} links it to, found by {@link
   * CorrelatedScans}; the operator itself holds no reference to it, so the plan stays a tree.
   */
  record ExpressionsScan(List<BoundExpression> expressions, Schema schema)
      implements LogicalOperator {

    public ExpressionsScan {
      expressions = List.copyOf(expressions);
      if (expressions.isEmpty()) {
        throw new PlannerInvariantException("EXPRESSIONS_SCAN without expressions");
      }
      schema =
          checked(
              schema,
              OperatorSchemas.expressionsScan(expressions),
              LogicalOperatorType.EXPRESSIONS_SCAN);
    }

    public ExpressionsScan(List<BoundExpression> expressions) {
      this(expressions, null);
    }

    @Override
    public LogicalOperatorType type() {
      return LogicalOperatorType.EXPRESSIONS_SCAN;
    }

    @Override
    public List<LogicalOperator> children() {
      return List.of();
    }

    @Override
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      sameChildren(List.of(), children);
      return this;
    }

    /** Native {@code ExpressionUtil::toString}. */
    @Override
    public String printExpressions() {
      List<String> rendered = new ArrayList<>();
      for (BoundExpression expression : expressions) {
        rendered.add(expression.render());
      }
      return String.join(",", rendered);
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
    public LogicalOperator withChildren(List<LogicalOperator> children) {
      sameChildren(List.of(), children);
      return this;
    }

    @Override
    public String printExpressions() {
      return "";
    }
  }
}
