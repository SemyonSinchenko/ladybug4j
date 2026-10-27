package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.planner.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.FactorizationGroup;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.Schema;
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.RelTable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Maps an optimized logical plan to a physical plan: native {@code PlanMapper} ({@code
 * src/processor/map/plan_mapper.cpp}). The tree is mapped root first through one {@code switch};
 * children are mapped before their parent takes the next operator ID, as native {@code
 * getOperatorID()} after {@code mapOperator(child)} assigns them, so IDs are deterministic. A
 * non-sink root is wrapped in a root result collector over the plan's output expressions. Data
 * positions come from each pipeline sink's input schema.
 *
 * <p>Mapping first visits the whole tree: the first deferred operator in pre-order, or a planned
 * primary-key access mode the opened index store cannot provide, fails with its stable diagnostic
 * before anything is constructed. Mapping holds no snapshot, allocates no native memory, and
 * schedules nothing, so a failure has no side effect.
 *
 * <p>Lifetime: one mapping call; the produced plan is immutable ({@code IMMUTABLE_PLAN}).
 */
public final class PhysicalMapper {

  private static final String PRIMARY_KEY_INDEX = "_PK";

  private final StorageView storage;
  private final List<PhysicalOperator> operators = new ArrayList<>();
  private final Map<PhysicalOperator, PipelineLayout> sinkLayouts = new IdentityHashMap<>();

  private PhysicalMapper(StorageView storage) {
    this.storage = storage;
  }

  /**
   * Maps an optimized plan, rooting it at a result collector over the plan's result columns.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException with the
   *     stable diagnostic of the first deferred operator, or of an unavailable planned index access
   *     mode
   * @throws PlannerInvariantException for a plan that violates a mapping invariant
   */
  public static PhysicalPlan map(LogicalPlan plan, StorageView storage) {
    List<String> names = new ArrayList<>();
    List<BoundExpression> outputs = new ArrayList<>();
    for (BoundStatementResult.Column column : plan.result().columns()) {
      names.add(column.name());
      outputs.add(column.expression());
    }
    return map(plan.root(), names, outputs, storage);
  }

  /**
   * Maps the logical subtree rooted at {@code root}, rooted at a result collector over {@code
   * outputs} (named {@code names}), which must be in scope of the root's schema.
   */
  public static PhysicalPlan map(
      LogicalOperator root,
      List<String> names,
      List<BoundExpression> outputs,
      StorageView storage) {
    if (names.size() != outputs.size()) {
      throw new IllegalArgumentException("one name per output expression");
    }
    PhysicalMapper mapper = new PhysicalMapper(storage);
    mapper.rejectDeferred(root);
    for (BoundExpression output : outputs) {
      mapper.requireCollectible(output);
    }
    return mapper.mapRoot(root, names, outputs);
  }

  // ---------------------------------------------------------------------------------------------
  // Validation: everything that can fail is checked before any operator is constructed.

  private void rejectDeferred(LogicalOperator operator) {
    switch (operator) {
      case LogicalOperator.HashJoin join ->
          throw HashJoin.reject("HASH_JOIN on " + join.printExpressions());
      case LogicalOperator.SemiMasker masker ->
          throw SemiMasker.reject("SEMI_MASKER on " + masker.key().render());
      case LogicalOperator.Intersect intersect ->
          throw Intersect.reject("INTERSECT on " + intersect.intersectNodeId().render());
      case LogicalOperator.CrossProduct ignored -> throw CrossProduct.reject("CROSS_PRODUCT");
      case LogicalOperator.Aggregate aggregate ->
          throw Aggregate.reject("AGGREGATE " + aggregate.printExpressions());
      case LogicalOperator.Distinct distinct ->
          throw Distinct.reject("DISTINCT " + distinct.printExpressions());
      case LogicalOperator.OrderBy orderBy ->
          throw OrderBy.reject(
              (orderBy.topK() ? "TOP_K " : "ORDER_BY ") + orderBy.printExpressions());
      case LogicalOperator.CountRelTable count ->
          throw CountRelTable.reject("COUNT_REL_TABLE " + count.rel().render());
      case LogicalOperator.ScanNodeTable scan -> rejectScan(scan);
      case LogicalOperator.Extend extend -> rejectExtend(extend);
      case LogicalOperator.Accumulate accumulate -> rejectAccumulate(accumulate);
      default -> {}
    }
    for (LogicalOperator child : operator.children()) {
      rejectDeferred(child);
    }
  }

  private void rejectScan(LogicalOperator.ScanNodeTable scan) {
    switch (scan.scanType()) {
      case SECONDARY_INDEX_SCAN ->
          throw SecondaryIndexScan.reject("SECONDARY_INDEX_SCAN of " + scan.node().render());
      case PRIMARY_KEY_SCAN -> {
        requireProperties(scan);
        if (scan.tableIds().size() != 1) {
          throw Placeholder.fail(
              ProcessorContracts.PRIMARY_KEY_SCAN_NODE_TABLE,
              "primary-key scan of "
                  + scan.node().render()
                  + " over "
                  + scan.tableIds().size()
                  + " tables; only a single-table lookup is mapped");
        }
        requirePlannedAccessMode(scan.tableIds().getFirst(), scan.primaryKeyScan().orElseThrow());
      }
      case SCAN -> requireProperties(scan);
    }
  }

  private void requireProperties(LogicalOperator.ScanNodeTable scan) {
    for (long tableId : scan.tableIds()) {
      NodeTable table = storage.nodeTable(tableId);
      for (PropertyExpression property : scan.properties()) {
        if (nodeColumn(table, property) < 0) {
          throw Placeholder.fail(
              scan.scanType() == ScanNodeTableType.SCAN
                  ? ProcessorContracts.SCAN_NODE_TABLE
                  : ProcessorContracts.PRIMARY_KEY_SCAN_NODE_TABLE,
              "property " + property.render() + " is absent from table " + table.tableName());
        }
      }
    }
  }

  /**
   * Confirms the opened index store provides the planned primary-key access mode: the loaded mode
   * of an index already used, or else the mode its first use takes (a descriptor's effective mode
   * is {@code SCAN} until first use).
   */
  private void requirePlannedAccessMode(long tableId, PrimaryKeyScan primaryKey) {
    NodeTable table = storage.nodeTable(tableId);
    IndexDescriptor descriptor = storage.indexes().descriptor(tableId, PRIMARY_KEY_INDEX);
    String planned = primaryKey.mode().name();
    String offered = "no index";
    if (descriptor != null) {
      offered =
          !descriptor.selectable() || descriptor.placeholder()
              ? "SCAN (" + descriptor.unavailableReason() + ")"
              : descriptor.effectiveMode()
                      != io.github.semyonsinchenko.ladybug4j.storage.IndexAccessMode.SCAN
                  ? descriptor.effectiveMode().name()
                  : descriptor.plannedMode().name();
    }
    if (!offered.equals(planned)) {
      throw Placeholder.fail(
          ProcessorContracts.PRIMARY_KEY_SCAN_NODE_TABLE,
          "table "
              + table.tableName()
              + " index "
              + PRIMARY_KEY_INDEX
              + ": the planned access mode "
              + planned
              + " is unavailable; the opened index store offers "
              + offered);
    }
  }

  private void rejectExtend(LogicalOperator.Extend extend) {
    List<RelScanCandidate> candidates = relScans(extend);
    if (candidates.isEmpty()) {
      throw Placeholder.fail(
          ProcessorContracts.SCAN_REL_TABLE,
          "no relationship table of "
              + extend.rel().render()
              + " connects the bound and neighbor tables");
    }
    for (RelScanCandidate candidate : candidates) {
      if (!candidate.table().stores(candidate.direction())) {
        throw Placeholder.fail(
            ProcessorContracts.SCAN_REL_TABLE,
            candidate.table().tableName()
                + " does not store the "
                + candidate.direction().lowerName()
                + " direction "
                + extend.rel().render()
                + " needs");
      }
      for (PropertyExpression property : extend.properties()) {
        if (relColumn(candidate.table(), property) < 0) {
          throw Placeholder.fail(
              ProcessorContracts.SCAN_REL_TABLE,
              "property " + property.render() + " is absent from " + candidate.table().tableName());
        }
      }
    }
  }

  private static void rejectAccumulate(LogicalOperator.Accumulate accumulate) {
    if (accumulate.accumulateType() != AccumulateType.REGULAR) {
      throw FactorizedAccumulate.reject("ACCUMULATE " + accumulate.accumulateType());
    }
    Schema input = accumulate.child().schema();
    for (BoundExpression payload : input.expressionsInScope()) {
      FactorizationGroup group = input.group(input.groupPos(payload));
      if (!group.flat() && !group.singleState()) {
        throw FactorizedAccumulate.reject(
            "ACCUMULATE payload " + payload.render() + " is in an unflat group");
      }
      if (!VectorLayouts.of(payload.type().id()).isSupported()) {
        throw FactorizedAccumulate.reject(
            "ACCUMULATE payload " + payload.render() + " of type " + payload.type().id());
      }
    }
  }

  private void requireCollectible(BoundExpression output) {
    VectorLayout layout = VectorLayouts.of(output.type().id());
    if (!layout.isSupported()) {
      throw Placeholder.fail(
          ProcessorContracts.RESULT_COLLECTOR,
          "result column " + output.render() + " of type " + output.type().id());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Construction.

  private PhysicalPlan mapRoot(
      LogicalOperator root, List<String> names, List<BoundExpression> outputs) {
    PipelineLayout layout = new PipelineLayout(root.schema());
    PhysicalOperator top = build(root, layout);
    for (BoundExpression output : outputs) {
      if (root.schema().groupPos(output) < 0) {
        throw new PlannerInvariantException(
            "result column " + output.render() + " is not in scope of the plan root");
      }
    }
    ResultCollector collector = collector(top, true, names, outputs, root.schema(), layout);
    List<Pipeline> pipelines = new ArrayList<>();
    decompose(collector, pipelines);
    return new PhysicalPlan(collector, pipelines, operators, names);
  }

  private int nextId() {
    return operators.size();
  }

  private <T extends PhysicalOperator> T register(T operator) {
    if (operator.id() != operators.size()) {
      throw new IllegalStateException("operator IDs must be assigned in construction order");
    }
    operators.add(operator);
    return operator;
  }

  private PhysicalOperator build(LogicalOperator logical, PipelineLayout layout) {
    return switch (logical) {
      case LogicalOperator.ScanNodeTable scan ->
          scan.scanType() == ScanNodeTableType.PRIMARY_KEY_SCAN
              ? primaryKeyScan(scan, layout)
              : nodeScan(scan, layout);
      case LogicalOperator.DummyScan dummy -> {
        FactorizationGroup group = dummy.schema().group(0);
        yield register(new DummyScan(nextId(), 0, group.flat() || group.singleState()));
      }
      case LogicalOperator.EmptyResult ignored -> register(new EmptyResult(nextId()));
      case LogicalOperator.Extend extend -> extend(extend, layout);
      case LogicalOperator.Filter filter -> {
        PhysicalOperator child = build(filter.child(), layout);
        ExpressionDescription predicate =
            ExpressionMapper.map(filter.predicate(), layout.inputs(filter.child().schema()));
        yield register(
            new Filter(nextId(), child, predicate, PipelineLayout.groupsInScope(filter.schema())));
      }
      case LogicalOperator.NodeLabelFilter labels -> {
        PhysicalOperator child = build(labels.child(), layout);
        long[] tables = labels.tableIds().stream().mapToLong(Long::longValue).toArray();
        yield register(
            new NodeLabelFilter(
                nextId(),
                child,
                layout.position(labels.nodeId()),
                tables,
                PipelineLayout.groupsInScope(labels.schema())));
      }
      case LogicalOperator.Projection projection -> projection(projection, layout);
      case LogicalOperator.Flatten flatten -> {
        PhysicalOperator child = build(flatten.child(), layout);
        yield register(
            new Flatten(
                nextId(),
                child,
                flatten.groupPos(),
                PipelineLayout.groupsInScope(flatten.schema())));
      }
      case LogicalOperator.Limit limit -> limit(limit, layout);
      case LogicalOperator.MultiplicityReducer reducer -> {
        PhysicalOperator child = build(reducer.child(), layout);
        yield register(
            new MultiplicityReducer(
                nextId(), child, PipelineLayout.groupsInScope(reducer.schema())));
      }
      case LogicalOperator.Accumulate accumulate -> accumulate(accumulate, layout);
      default ->
          throw new PlannerInvariantException(
              logical.type() + " reached physical construction after validation");
    };
  }

  private PhysicalOperator nodeScan(LogicalOperator.ScanNodeTable scan, PipelineLayout layout) {
    int chunk = producedChunk(layout, scan.node().internalId(), scan.properties());
    Map<Integer, List<ColumnPredicate>> bySlot = new LinkedHashMap<>();
    for (PushedPredicate pushed : scan.pushedPredicates()) {
      int slot = 1 + indexOf(scan.properties(), pushed.property());
      Optional<ColumnPredicate> predicate = columnPredicate(pushed);
      if (slot > 0 && predicate.isPresent()) {
        bySlot.computeIfAbsent(slot, ignored -> new ArrayList<>()).add(predicate.get());
      }
    }
    Map<Integer, ColumnPredicateSet> predicates = new HashMap<>();
    for (Map.Entry<Integer, List<ColumnPredicate>> entry : bySlot.entrySet()) {
      predicates.put(entry.getKey(), ColumnPredicateSet.of(entry.getValue()));
    }
    List<ScanNodeTable.TableScan> tables = new ArrayList<>();
    for (long tableId : scan.tableIds()) {
      NodeTable table = storage.nodeTable(tableId);
      List<Integer> columns = new ArrayList<>();
      columns.add(NodeTable.INTERNAL_ID_COLUMN_ID);
      for (PropertyExpression property : scan.properties()) {
        columns.add(nodeColumn(table, property));
      }
      tables.add(new ScanNodeTable.TableScan(table, columns, predicates));
    }
    return register(new ScanNodeTable(nextId(), scan.node().variableName(), tables, chunk));
  }

  private PhysicalOperator primaryKeyScan(
      LogicalOperator.ScanNodeTable scan, PipelineLayout layout) {
    int chunk = producedChunk(layout, scan.node().internalId(), scan.properties());
    PrimaryKeyScan primaryKey = scan.primaryKeyScan().orElseThrow();
    ExpressionDescription key = ExpressionMapper.map(primaryKey.value(), name -> Optional.empty());
    NodeTable table = storage.nodeTable(scan.tableIds().getFirst());
    List<Integer> columns = new ArrayList<>();
    columns.add(NodeTable.INTERNAL_ID_COLUMN_ID);
    for (PropertyExpression property : scan.properties()) {
      columns.add(nodeColumn(table, property));
    }
    return register(
        new PrimaryKeyScanNodeTable(
            nextId(),
            scan.node().variableName(),
            table,
            columns,
            key,
            primaryKey.mode().name(),
            chunk));
  }

  private PhysicalOperator extend(LogicalOperator.Extend extend, PipelineLayout layout) {
    PhysicalOperator child = build(extend.child(), layout);
    int chunk = producedChunk(layout, extend.nbrNode().internalId(), extend.properties());
    List<ScanRelTable.RelScan> scans = new ArrayList<>();
    for (RelScanCandidate candidate : relScans(extend)) {
      List<Integer> columns = new ArrayList<>();
      columns.add(0);
      for (PropertyExpression property : extend.properties()) {
        columns.add(relColumn(candidate.table(), property));
      }
      scans.add(
          new ScanRelTable.RelScan(
              candidate.table(), candidate.direction(), candidate.boundTableId(), columns));
    }
    return register(
        new ScanRelTable(
            nextId(),
            child,
            extend.rel().variableName(),
            extend.direction().name(),
            scans,
            layout.position(extend.boundNode().internalId()),
            chunk,
            PipelineLayout.groupsInScope(extend.schema())));
  }

  private PhysicalOperator projection(
      LogicalOperator.Projection projection, PipelineLayout layout) {
    PhysicalOperator child = build(projection.child(), layout);
    Schema input = projection.child().schema();
    Schema output = projection.schema();
    List<String> names = new ArrayList<>();
    List<Projection.Computed> computed = new ArrayList<>();
    for (BoundExpression expression : projection.expressions()) {
      names.add(expression.render());
      if (input.groupPos(expression) >= 0) {
        continue;
      }
      ExpressionDescription description = ExpressionMapper.map(expression, layout.inputs(input));
      FactorizationGroup group = output.group(output.groupPos(expression));
      boolean flat = group.flat() || group.singleState();
      DataPos target = flat ? layout.moveToOwnedChunk(expression) : layout.position(expression);
      computed.add(new Projection.Computed(description, target, flat));
    }
    Set<Integer> discarded = new TreeSet<>(input.groupsInScope());
    discarded.removeAll(output.groupsInScope());
    return register(
        new Projection(
            nextId(),
            child,
            names,
            computed,
            discarded.stream().mapToInt(Integer::intValue).toArray(),
            PipelineLayout.groupsInScope(output)));
  }

  private PhysicalOperator limit(LogicalOperator.Limit limit, PipelineLayout layout) {
    PhysicalOperator child = build(limit.child(), layout);
    Schema input = limit.child().schema();
    int[] scope = PipelineLayout.groupsInScope(input);
    int selectChunk = -1;
    for (int group : scope) {
      FactorizationGroup factorization = input.group(group);
      if (!factorization.flat() && !factorization.singleState()) {
        if (selectChunk >= 0) {
          throw new PlannerInvariantException(
              "LIMIT over more than one unflat group: " + selectChunk + " and " + group);
        }
        selectChunk = group;
      }
    }
    PhysicalOperator top = child;
    if (limit.skip().isPresent() && limit.skip().getAsLong() > 0) {
      top = register(new Skip(nextId(), top, limit.skip().getAsLong(), scope, selectChunk));
    }
    if (limit.limit().isPresent()) {
      top = register(new Limit(nextId(), top, limit.limit().getAsLong(), scope, selectChunk));
    }
    return top;
  }

  private PhysicalOperator accumulate(
      LogicalOperator.Accumulate accumulate, PipelineLayout layout) {
    Schema input = accumulate.child().schema();
    PipelineLayout childLayout = new PipelineLayout(input);
    PhysicalOperator childTop = build(accumulate.child(), childLayout);
    List<BoundExpression> payloads = input.expressionsInScope();
    List<String> names = new ArrayList<>();
    for (BoundExpression payload : payloads) {
      names.add(payload.uniqueName());
    }
    ResultCollector collector = collector(childTop, false, names, payloads, input, childLayout);
    DataPos first = layout.position(payloads.getFirst());
    for (int i = 0; i < payloads.size(); i++) {
      DataPos position = layout.position(payloads.get(i));
      if (position.chunkPosition() != first.chunkPosition() || position.vectorPosition() != i) {
        throw new PlannerInvariantException(
            "accumulated payload "
                + payloads.get(i).render()
                + " is not slot "
                + i
                + " of one group");
      }
    }
    return register(
        new FactorizedTableScan(
            nextId(),
            collector,
            first.chunkPosition(),
            PipelineLayout.groupsInScope(accumulate.schema())));
  }

  private ResultCollector collector(
      PhysicalOperator child,
      boolean root,
      List<String> names,
      List<BoundExpression> payloads,
      Schema input,
      PipelineLayout layout) {
    List<LogicalTypeId> types = new ArrayList<>();
    List<DataPos> positions = new ArrayList<>();
    TreeSet<Integer> expanded = new TreeSet<>(input.groupsInScope());
    for (BoundExpression payload : payloads) {
      types.add(payload.type().id());
      DataPos position = layout.position(payload);
      positions.add(position);
      expanded.add(position.chunkPosition());
    }
    ResultCollector collector =
        register(
            new ResultCollector(
                nextId(),
                child,
                root,
                names,
                types,
                positions,
                expanded.stream().mapToInt(Integer::intValue).toArray(),
                layout.descriptor()));
    sinkLayouts.put(collector, layout);
    return collector;
  }

  /**
   * The chunk a source or extend writes, after checking that its internal ID and properties are
   * vector slots {@code [0, k)} of that chunk, the slots the storage scan state fills.
   */
  private static int producedChunk(
      PipelineLayout layout, PropertyExpression internalId, List<PropertyExpression> properties) {
    DataPos id = layout.position(internalId);
    if (id.vectorPosition() != 0) {
      throw new PlannerInvariantException(internalId.render() + " is not slot 0 of its group");
    }
    for (int i = 0; i < properties.size(); i++) {
      DataPos position = layout.position(properties.get(i));
      if (position.chunkPosition() != id.chunkPosition() || position.vectorPosition() != i + 1) {
        throw new PlannerInvariantException(
            properties.get(i).render() + " is not slot " + (i + 1) + " of its scan group");
      }
    }
    return id.chunkPosition();
  }

  // ---------------------------------------------------------------------------------------------
  // Pipelines: cut exactly at sinks, dependencies before dependents, native decomposePlanIntoTask.

  private Pipeline decompose(PhysicalOperator sink, List<Pipeline> pipelines) {
    List<PhysicalOperator> chain = new ArrayList<>();
    chain.add(sink);
    PhysicalOperator operator = sink.children().getFirst();
    while (true) {
      chain.add(operator);
      if (operator.isSource()) {
        break;
      }
      operator = operator.children().getFirst();
    }
    List<Pipeline> dependencies = new ArrayList<>();
    List<PhysicalOperator> sourceChildren = operator.children();
    for (int i = sourceChildren.size() - 1; i >= 0; i--) {
      dependencies.add(decompose(sourceChildren.get(i), pipelines));
    }
    java.util.Collections.reverse(chain);
    Pipeline pipeline =
        new Pipeline(
            pipelines.size(),
            chain,
            dependencies,
            sinkLayouts.get(sink).descriptor(),
            expressionStages(chain));
    pipelines.add(pipeline);
    return pipeline;
  }

  /**
   * Maximal runs of adjacent filters and projections, from the source towards the sink. A node
   * label filter has native type {@code FILTER} but tests table IDs, not an expression, so it ends
   * a region; explain marks it {@code nodeLabels}.
   */
  private static List<ExpressionStageRegion> expressionStages(List<PhysicalOperator> chain) {
    List<ExpressionStageRegion> regions = new ArrayList<>();
    List<Integer> ids = new ArrayList<>();
    List<DataPos> inputs = new ArrayList<>();
    List<DataPos> outputs = new ArrayList<>();
    for (PhysicalOperator operator : chain) {
      boolean expression = operator instanceof Filter || operator instanceof Projection;
      if (!expression) {
        if (!ids.isEmpty()) {
          regions.add(new ExpressionStageRegion(ids, inputs, outputs));
          ids = new ArrayList<>();
          inputs = new ArrayList<>();
          outputs = new ArrayList<>();
        }
        continue;
      }
      ids.add(operator.id());
      List<ExpressionDescription> descriptions = new ArrayList<>();
      if (operator instanceof Filter filter) {
        descriptions.add(filter.predicate());
      } else {
        for (Projection.Computed computed : ((Projection) operator).computed()) {
          descriptions.add(computed.description());
        }
      }
      for (ExpressionDescription description : descriptions) {
        collectReferences(description, inputs, outputs);
      }
      if (operator instanceof Projection projection) {
        for (Projection.Computed computed : projection.computed()) {
          if (!outputs.contains(computed.target())) {
            outputs.add(computed.target());
          }
        }
      }
    }
    return regions;
  }

  private static void collectReferences(
      ExpressionDescription description, List<DataPos> inputs, List<DataPos> outputs) {
    switch (description) {
      case ExpressionDescription.Reference reference -> {
        if (!outputs.contains(reference.position()) && !inputs.contains(reference.position())) {
          inputs.add(reference.position());
        }
      }
      case ExpressionDescription.Function function -> {
        for (ExpressionDescription child : function.children()) {
          collectReferences(child, inputs, outputs);
        }
      }
      default -> {}
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Storage resolution.

  /** One applicable (relationship table, direction) of an extend. */
  private record RelScanCandidate(RelTable table, RelDirection direction, long boundTableId) {}

  /**
   * The (table, direction) pairs native {@code getRelTableScanInfos} selects: forward, backward, or
   * both (forward first), restricted to tables connecting a bound table to a neighbor table.
   */
  private List<RelScanCandidate> relScans(LogicalOperator.Extend extend) {
    Set<Long> bound = tableIds(extend.boundNode().entries());
    Set<Long> neighbor = tableIds(extend.nbrNode().entries());
    List<RelDirection> directions =
        extend.direction() == ExtendDirection.BOTH
            ? List.of(RelDirection.FWD, RelDirection.BWD)
            : List.of(
                extend.direction() == ExtendDirection.FWD ? RelDirection.FWD : RelDirection.BWD);
    List<RelScanCandidate> candidates = new ArrayList<>();
    for (CatalogEntry entry : extend.rel().entries()) {
      RelGroup group = storage.relGroups().get(entry.oid().value());
      if (group == null) {
        throw new IllegalArgumentException("no opened relationship group " + entry.name());
      }
      for (RelTable table : group.tables()) {
        for (RelDirection direction : directions) {
          long boundTable = direction.boundTableId(table.srcTableId(), table.dstTableId());
          long neighborTable = direction.neighborTableId(table.srcTableId(), table.dstTableId());
          if (bound.contains(boundTable) && neighbor.contains(neighborTable)) {
            candidates.add(new RelScanCandidate(table, direction, boundTable));
          }
        }
      }
    }
    return candidates;
  }

  private static Set<Long> tableIds(List<CatalogEntry> entries) {
    Set<Long> ids = new TreeSet<>();
    for (CatalogEntry entry : entries) {
      ids.add(entry.oid().value());
    }
    return ids;
  }

  private static int nodeColumn(NodeTable table, PropertyExpression property) {
    for (int column = 0; column < table.columnCount(); column++) {
      if (table.columnName(column).equalsIgnoreCase(property.propertyName())) {
        return column;
      }
    }
    return -1;
  }

  private static int relColumn(RelTable table, PropertyExpression property) {
    if (property.isInternalId()) {
      return 1;
    }
    for (int column = 2; column < table.columnCount(); column++) {
      if (table.columnName(column).equalsIgnoreCase(property.propertyName())) {
        return column;
      }
    }
    return -1;
  }

  private static int indexOf(List<PropertyExpression> properties, PropertyExpression property) {
    for (int i = 0; i < properties.size(); i++) {
      if (properties.get(i).uniqueName().equals(property.uniqueName())) {
        return i;
      }
    }
    return -1;
  }

  /**
   * The storage column predicate of a pushed conjunct whose semantics storage reproduces exactly:
   * an {@code INT64} or {@code DATE} property compared with a literal of its type, or a {@code
   * STRING} property equal to a string literal. Any other shape is not pushed; the retained filter
   * applies it.
   */
  static Optional<ColumnPredicate> columnPredicate(PushedPredicate pushed) {
    if (!(pushed.conjunct() instanceof ScalarFunctionExpression function)
        || function.children().size() != 2) {
      return Optional.empty();
    }
    BoundExpression left = function.children().get(0);
    BoundExpression right = function.children().get(1);
    String operator = function.overload().name().toUpperCase(java.util.Locale.ROOT);
    boolean flipped = false;
    if (left instanceof LiteralExpression && right instanceof PropertyExpression) {
      BoundExpression swap = left;
      left = right;
      right = swap;
      flipped = true;
    }
    if (!(left instanceof PropertyExpression property)
        || !property.uniqueName().equals(pushed.property().uniqueName())
        || !(right instanceof LiteralExpression literal)) {
      return Optional.empty();
    }
    int code =
        switch (operator) {
          case "EQUALS" -> ColumnPredicate.EQUALS;
          case "NOT_EQUALS" -> ColumnPredicate.NOT_EQUALS;
          case "GREATER_THAN" -> flipped ? ColumnPredicate.LESS_THAN : ColumnPredicate.GREATER_THAN;
          case "GREATER_THAN_EQUALS" ->
              flipped ? ColumnPredicate.LESS_THAN_EQUALS : ColumnPredicate.GREATER_THAN_EQUALS;
          case "LESS_THAN" -> flipped ? ColumnPredicate.GREATER_THAN : ColumnPredicate.LESS_THAN;
          case "LESS_THAN_EQUALS" ->
              flipped ? ColumnPredicate.GREATER_THAN_EQUALS : ColumnPredicate.LESS_THAN_EQUALS;
          default -> -1;
        };
    if (code < 0) {
      return Optional.empty();
    }
    LogicalTypeId type = property.type().id();
    return switch (literal.value()) {
      case BoundValue.Int64Value value when type == LogicalTypeId.INT64 ->
          Optional.of(ColumnPredicate.compare(code, value.value()));
      case BoundValue.DateValue value when type == LogicalTypeId.DATE ->
          Optional.of(ColumnPredicate.compare(code, value.days()));
      case BoundValue.StringValue value
          when type == LogicalTypeId.STRING && code == ColumnPredicate.EQUALS ->
          Optional.of(ColumnPredicate.stringEquals(value.value().copyBytes()));
      default -> Optional.empty();
    };
  }
}
