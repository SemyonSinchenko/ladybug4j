package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.IntervalConstants;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.TimeRespectingCondition;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.graph.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveGraph;
import io.github.semyonsinchenko.ladybug4j.graph.TimeRespectingSearch;
import io.github.semyonsinchenko.ladybug4j.graph.WeightedShortestSearch;
import io.github.semyonsinchenko.ladybug4j.planner.CorrelatedScans;
import io.github.semyonsinchenko.ladybug4j.planner.GroupDependencyAnalyzer;
import io.github.semyonsinchenko.ladybug4j.planner.OperatorSchemas;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.CountChainHop;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.FactorizationGroup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.WalkRows;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedAccumulate;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTable;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTableScan;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateSpec;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.HashAggregate;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.HashAggregateScan;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.SimpleAggregate;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.SimpleAggregateScan;
import io.github.semyonsinchenko.ladybug4j.processor.join.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoin;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinBuild;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinProbe;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.join.Intersect;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.CountChainRuntime;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBufferSource;
import io.github.semyonsinchenko.ladybug4j.processor.scan.DummyScan;
import io.github.semyonsinchenko.ladybug4j.processor.scan.PrimaryKeyScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.scan.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicates;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanRelTable;
import io.github.semyonsinchenko.ladybug4j.processor.scan.SecondaryIndexScan;
import io.github.semyonsinchenko.ladybug4j.processor.scan.StorageView;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderByScan;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderBySink;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyKey;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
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
 * before anything is constructed. Every semi masker's targets are resolved from plan structure in
 * the same pass; the side of a join that receives masks is mapped first, as native does, so each
 * masker finds its targets' physical operators. Mapping holds no snapshot, allocates no native
 * memory, and schedules nothing, so a failure has no side effect.
 *
 * <p>Lifetime: one mapping call; the produced plan is immutable ({@code IMMUTABLE_PLAN}).
 */
public final class PhysicalMapper {

  private static final String PRIMARY_KEY_INDEX = "_PK";

  private final StorageView storage;
  // The optimized plan whose pass estimates order scan predicate stages; null when
  // a subtree is mapped without one, which keeps application order.
  private LogicalPlan plan;
  private PredicateOnlyProperties predicateOnlyProperties;
  private final List<PhysicalOperator> operators = new ArrayList<>();
  private final Map<PhysicalOperator, PipelineLayout> sinkLayouts = new IdentityHashMap<>();
  private final Map<LogicalOperator, List<LogicalOperator>> maskerTargets = new IdentityHashMap<>();
  private final Map<LogicalOperator, String> maskerDirections = new IdentityHashMap<>();
  private final Map<LogicalOperator, PhysicalOperator> mappedTargets = new IdentityHashMap<>();
  // The scan predicates of each sequential node scan under a filter chain.
  private final Map<LogicalOperator, List<ScanPredicates.Candidate>> scanPredicates =
      new IdentityHashMap<>();
  // The filter each scan-predicate candidate came from, and the filters an extend owns.
  private final Map<ScanPredicates.Candidate, LogicalOperator.Filter> candidateFilters =
      new IdentityHashMap<>();
  private final Set<LogicalOperator.Filter> ownedFilters =
      java.util.Collections.newSetFromMap(new IdentityHashMap<>());
  // The band pre-filter planned under each filter chain, keyed by the operator below the chain.
  private final Map<LogicalOperator, BandPlan> bandsBelow = new IdentityHashMap<>();
  private final Set<LogicalOperator> bandsChecked =
      java.util.Collections.newSetFromMap(new IdentityHashMap<>());
  // The filters whose every conjunct a band evaluates; they are not mapped.
  private final Set<LogicalOperator.Filter> bandFilters =
      java.util.Collections.newSetFromMap(new IdentityHashMap<>());

  /** Node scans whose internal IDs no consumer reads: the only consumer counts their rows. */
  private final Set<LogicalOperator> unreadIdScans =
      java.util.Collections.newSetFromMap(new IdentityHashMap<>());

  /** The accumulate each expressions scan reads, and each accumulate's collector. */
  private Map<LogicalOperator.ExpressionsScan, LogicalOperator.Accumulate> expressionsScanLinks =
      Map.of();

  private final Map<LogicalOperator.Accumulate, ResultCollector> accumulateCollectors =
      new IdentityHashMap<>();
  private final Map<PhysicalOperator, Set<Integer>> inputFlatChunks = new IdentityHashMap<>();
  private final Map<LogicalOperator, PreparedRecursive> preparedRecursive = new IdentityHashMap<>();
  private final Map<LogicalOperator, List<CountChainRuntime.Hop>> preparedHops =
      new IdentityHashMap<>();
  private final Map<PhysicalOperator, PhysicalOperator> iterativeDependencies =
      new IdentityHashMap<>();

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
    return map(plan.root(), names, outputs, storage, plan);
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
    return map(root, names, outputs, storage, null);
  }

  private static PhysicalPlan map(
      LogicalOperator root,
      List<String> names,
      List<BoundExpression> outputs,
      StorageView storage,
      LogicalPlan plan) {
    if (names.size() != outputs.size()) {
      throw new IllegalArgumentException("one name per output expression");
    }
    PhysicalMapper mapper = new PhysicalMapper(storage);
    mapper.plan = plan;
    mapper.rejectDeferred(root);
    mapper.expressionsScanLinks = CorrelatedScans.link(root);
    mapper.resolveMaskers(root);
    mapper.predicateOnlyProperties = PredicateOnlyProperties.of(root);
    for (BoundExpression output : outputs) {
      mapper.requireCollectible(output);
    }
    return mapper.mapRoot(root, names, outputs);
  }

  // ---------------------------------------------------------------------------------------------
  // Validation: everything that can fail is checked before any operator is constructed.

  private void rejectDeferred(LogicalOperator operator) {
    switch (operator) {
      case LogicalOperator.RecursiveExtend recursive -> prepareRecursive(recursive);
      case LogicalOperator.PathPropertyProbe probe -> requirePathProbe(probe);
      case LogicalOperator.HashJoin join -> rejectHashJoin(join);
      case LogicalOperator.SemiMasker masker -> rejectSemiMasker(masker);
      case LogicalOperator.Intersect intersect -> {
        for (int b = 0; b < intersect.builds().size(); b++) {
          IntersectShape.of(intersect, b);
        }
      }
      case LogicalOperator.CrossProduct cross -> {
        for (BoundExpression payload : cross.build().schema().expressionsInScope()) {
          if (!VectorLayouts.of(payload.type()).isSupported()) {
            throw Placeholder.fail(
                ProcessorContracts.CROSS_PRODUCT,
                "CROSS_PRODUCT build column " + payload.render() + " of type " + payload.type());
          }
        }
      }
      case LogicalOperator.Aggregate aggregate -> requireAggregate(aggregate);
      case LogicalOperator.Distinct distinct -> requireDistinct(distinct);
      case LogicalOperator.OrderBy orderBy -> requireOrderBy(orderBy);
      case LogicalOperator.CountRelTable count -> preparedHops.put(count, relTableHops(count));
      case LogicalOperator.CountExtendChain chain ->
          preparedHops.put(
              chain, physicalHops(chain.hops(), ProcessorContracts.COUNT_EXTEND_CHAIN));
      case LogicalOperator.CountAntiEdgeChain chain -> {
        preparedHops.put(
            chain, physicalHops(chain.suffixHops(), ProcessorContracts.COUNT_ANTI_EDGE_CHAIN));
        RelTableSource anti =
            relTable(chain.antiRelTableId(), ProcessorContracts.COUNT_ANTI_EDGE_CHAIN);
        requireDirection(anti, RelDirection.FWD, ProcessorContracts.COUNT_ANTI_EDGE_CHAIN);
        requireDirection(anti, RelDirection.BWD, ProcessorContracts.COUNT_ANTI_EDGE_CHAIN);
        nodeTable(chain.midTableId(), ProcessorContracts.COUNT_ANTI_EDGE_CHAIN);
      }
      case LogicalOperator.ScanNodeTable scan -> rejectScan(scan);
      case LogicalOperator.Extend extend -> rejectExtend(extend);
      case LogicalOperator.Accumulate accumulate -> rejectAccumulate(accumulate);
      case LogicalOperator.QueryPrimaryKeyLookup lookup -> requireLookup(lookup);
      case LogicalOperator.Union union -> {
        for (BoundExpression column : union.expressions()) {
          requireCollectible(column);
        }
      }
      case LogicalOperator.Unwind unwind -> {
        if (!VectorLayouts.of(unwind.out()).isSupported()) {
          throw Placeholder.fail(
              ProcessorContracts.UNWIND,
              "UNWIND element " + unwind.out().render() + " of type " + unwind.out().type());
        }
      }
      case LogicalOperator.NodeLabelFilter _,
          LogicalOperator.Flatten _,
          LogicalOperator.Filter _,
          LogicalOperator.Projection _,
          LogicalOperator.MultiplicityReducer _,
          LogicalOperator.Limit _,
          LogicalOperator.DummyScan _,
          LogicalOperator.TableFunctionCall _,
          LogicalOperator.ExpressionsScan _,
          LogicalOperator.EmptyResult _ -> {}
    }
    for (LogicalOperator child : operator.children()) {
      rejectDeferred(child);
    }
  }

  private static void rejectHashJoin(LogicalOperator.HashJoin join) {
    // An optional leg or a subquery correlated through a value: both sides of each condition share
    // one key type of the shared hash table; a nested key is probed one flat tuple at a time.
    for (JoinCondition condition : join.valueConditions()) {
      LogicalType probeType = condition.probeKey().type();
      LogicalType buildType = condition.buildKey().type();
      KeyShape shape = KeyShape.storedOrNull(buildType);
      if (!probeType.equals(buildType)) {
        throw HashJoin.reject(
            "HASH_JOIN key "
                + condition.probeKey().render()
                + " of type "
                + probeType
                + " cannot match "
                + condition.buildKey().render()
                + " of type "
                + buildType);
      }
      if (shape == null
          || shape.nested() && JoinShape.of(join).unflatKey()
          || buildType.id() == LogicalTypeId.NODE
          || buildType.id() == LogicalTypeId.REL
          || buildType.id() == LogicalTypeId.RECURSIVE_REL) {
        throw HashJoin.reject(
            "HASH_JOIN key " + condition.probeKey().render() + " of type " + buildType);
      }
      // A correlated key is re-read from the build side, so its match must be the same value:
      // INTERVAL keys compare normalized, and "1 month" would answer for "30 days".
      if (condition.probeKey().equals(condition.buildKey())
          && buildType.id() == LogicalTypeId.INTERVAL) {
        throw HashJoin.reject(
            "HASH_JOIN correlated INTERVAL key "
                + condition.probeKey().render()
                + " needs field-wise key equality");
      }
    }
    for (PropertyExpression key : join.joinNodeIds()) {
      if (!key.isInternalId() || key.type().id() != LogicalTypeId.INTERNAL_ID) {
        throw HashJoin.reject("HASH_JOIN key " + key.render() + " is not a node internal ID");
      }
    }
    JoinShape shape = JoinShape.of(join);
    if ((join.joinType() == JoinType.LEFT || join.joinType() == JoinType.COUNT)
        && shape.unflatKey()) {
      throw new PlannerInvariantException(
          "HASH_JOIN "
              + join.joinType()
              + " on "
              + join.printExpressions()
              + " needs flat probe keys");
    }
    // Native probes an unflat mark key only over a unique build key (requireFlatProbeKeys).
    if (join.joinType() == JoinType.MARK && shape.unflatKey() && join.requireFlatProbeKeys()) {
      throw new PlannerInvariantException(
          "HASH_JOIN MARK on " + join.printExpressions() + " needs flat probe keys");
    }
    if (shape.unflatKey() && (!shape.otherFlatPayloads().isEmpty() || !shape.lists().isEmpty())) {
      throw HashJoin.reject(
          "HASH_JOIN on "
              + join.printExpressions()
              + ": an unflat probe key with build payloads outside the key group");
    }
    List<BoundExpression> payloads = new ArrayList<>(shape.flatPayloads());
    for (List<BoundExpression> list : shape.lists()) {
      payloads.addAll(list);
    }
    for (BoundExpression payload : payloads) {
      if (!VectorLayouts.of(payload.type()).isSupported()) {
        throw HashJoin.reject(
            "HASH_JOIN payload " + payload.render() + " of type " + payload.type().id());
      }
    }
  }

  /** Whether {@code function} is a built-in {@code SUM} or {@code AVG} with a decimal result. */
  private static boolean decimalSumOrAverage(AggregateFunctionExpression function) {
    ScalarImplementation implementation = function.overload().scalarImplementation();
    return (implementation == ScalarImplementation.SUM
            || implementation == ScalarImplementation.AVG)
        && function.type().id() == LogicalTypeId.DECIMAL;
  }

  private static int decimalScale(LogicalType type) {
    return ((LogicalType.DecimalTypeInfo) type.extraTypeInfo()).scale();
  }

  /**
   * Checks what binding and planning already guarantee for an aggregate: implemented functions over
   * implemented argument types, and keys a hash table can hold.
   */
  private static void requireAggregate(LogicalOperator.Aggregate aggregate) {
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      try {
        // A decimal argument's physical type comes from its precision.
        LogicalType argument =
            function.children().isEmpty() ? null : function.children().getFirst().type();
        AggregateFunction.of(
            function.overload(), argument == null ? null : argument.physicalType(), 0);
      } catch (IllegalArgumentException unimplemented) {
        throw new PlannerInvariantException(
            "AGGREGATE " + function.render() + ": " + unimplemented.getMessage());
      }
    }
    for (BoundExpression key : aggregate.keys()) {
      requireQueryKey("AGGREGATE", key);
    }
    requirePayloads("AGGREGATE", aggregate.payloads());
  }

  /** A payload is a value stored with a layout execution can hold. */
  private static void requirePayloads(String operator, List<BoundExpression> payloads) {
    for (BoundExpression payload : payloads) {
      if (!VectorLayouts.of(payload.type()).isSupported()) {
        throw new PlannerInvariantException(
            operator + " payload " + payload.render() + " of type " + payload.type());
      }
    }
  }

  /**
   * Checks what binding and the limit pushdown already guarantee for a distinct: keys a hash table
   * can hold, and a cap that does not overflow.
   */
  private static void requireDistinct(LogicalOperator.Distinct distinct) {
    for (BoundExpression key : distinct.keys()) {
      requireQueryKey("DISTINCT", key);
    }
    requirePayloads("DISTINCT", distinct.payloads());
    distinctLimit(distinct);
  }

  /**
   * Checks what binding and planning already guarantee for an order-by: keys of the order-key
   * types, payloads with a row-buffer layout, and flat keys when the input has several groups.
   */
  private static void requireOrderBy(LogicalOperator.OrderBy orderBy) {
    Schema input = orderBy.child().schema();
    for (BoundExpression key : orderBy.keys()) {
      if (OrderKeys.formOf(key.type()) == null) {
        throw new PlannerInvariantException(
            "ORDER_BY key " + key.render() + " of type " + key.type().id());
      }
      int group = input.groupPos(key);
      if (group < 0) {
        throw new PlannerInvariantException(
            "ORDER_BY key " + key.render() + " is not in scope of its input");
      }
      if (input.groups().size() > 1 && !input.group(group).flat()) {
        throw new PlannerInvariantException(
            "ORDER_BY key " + key.render() + " is unflat over an input of several groups");
      }
    }
    for (BoundExpression payload : input.expressionsInScope()) {
      if (!VectorLayouts.of(payload.type()).isSupported()) {
        throw new PlannerInvariantException(
            "ORDER_BY payload " + payload.render() + " of type " + payload.type().id());
      }
    }
  }

  private static void requireQueryKey(String operator, BoundExpression key) {
    LogicalTypeId id = key.type().id();
    if (id.support() != TypeSupport.QUERY
        || id == LogicalTypeId.NODE
        || id == LogicalTypeId.REL
        || id == LogicalTypeId.RECURSIVE_REL) {
      throw new PlannerInvariantException(
          operator + " key " + key.render() + " of type " + key.type().id());
    }
  }

  /**
   * Native {@code mapDistinct}'s cap: {@code limit + skip} groups, and none without a limit or when
   * the sum is 0. The limit pushdown records no skip and limit whose sum overflows.
   */
  private static OptionalLong distinctLimit(LogicalOperator.Distinct distinct) {
    if (distinct.limit().isEmpty()) {
      return OptionalLong.empty();
    }
    long cap;
    try {
      cap = Math.addExact(distinct.limit().getAsLong(), distinct.skip().orElse(0));
    } catch (ArithmeticException overflow) {
      throw new PlannerInvariantException(
          "DISTINCT " + distinct.printExpressions() + ": skip + limit overflows");
    }
    return cap == 0 ? OptionalLong.empty() : OptionalLong.of(cap);
  }

  private static void rejectSemiMasker(LogicalOperator.SemiMasker masker) {
    if (masker.keyType() != SemiMaskKeyType.NODE) {
      throw SemiMasker.reject(
          "SEMI_MASKER on " + masker.key().render() + " with key type " + masker.keyType());
    }
    if (masker.targetType() == SemiMaskTargetType.GDS_GRAPH_NODE) {
      throw SemiMasker.reject(
          "SEMI_MASKER on " + masker.key().render() + " targeting " + masker.targetType());
    }
  }

  /**
   * Resolves every semi masker's targets and SIP direction from plan structure through the
   * planner's {@link SemiMaskTargets} resolution: the same kind-specific, opposite-subtree rule the
   * optimizer and the reference interpreter use, for node scans, extensions, recursive input,
   * output and path-node masks alike. A masker whose join root or targets cannot be resolved inside
   * the mapped tree fails with the semi-masker diagnostic naming it.
   */
  private void resolveMaskers(LogicalOperator root) {
    List<LogicalOperator> preorder = new ArrayList<>();
    preorder(root, preorder);
    for (int id = 0; id < preorder.size(); id++) {
      if (!(preorder.get(id) instanceof LogicalOperator.SemiMasker masker)) {
        continue;
      }
      SemiMaskTargets.Resolution resolution;
      try {
        resolution = SemiMaskTargets.resolution(root, id);
      } catch (PlannerInvariantException unresolved) {
        throw SemiMasker.reject(
            "SEMI_MASKER on " + masker.key().render() + ": " + unresolved.getMessage());
      }
      List<Integer> targets = resolution.targetIds();
      if (targets.isEmpty()) {
        throw SemiMasker.reject(
            "SEMI_MASKER on "
                + masker.key().render()
                + ": no "
                + masker.targetType()
                + " target in the opposite subtree of its join");
      }
      List<LogicalOperator> instances = new ArrayList<>();
      for (int target : targets) {
        instances.add(preorder.get(target));
      }
      maskerTargets.put(masker, instances);
      maskerDirections.put(masker, resolution.sipInfo().direction().name());
    }
  }

  private static void preorder(LogicalOperator operator, List<LogicalOperator> out) {
    out.add(operator);
    for (LogicalOperator child : operator.children()) {
      preorder(child, out);
    }
  }

  /**
   * How a hash join's build schema splits into stored columns: the keys, the flat payloads (of key
   * groups and flat groups), the subset of those outside the key groups, and one list per unflat
   * non-key group. Probe keys are excluded from the payloads as native {@code
   * excludeExpressions(expressionsToMaterialize, probeKeys)} does; so is any other build expression
   * already in scope on the probe side: it belongs to a join-key node bound on both sides, so its
   * values are equal, and native would only overwrite the probe's vector with them.
   */
  private record JoinShape(
      boolean unflatKey,
      List<BoundExpression> flatPayloads,
      List<BoundExpression> otherFlatPayloads,
      List<List<BoundExpression>> lists) {

    static JoinShape of(LogicalOperator.HashJoin join) {
      Schema probe = join.probe().schema();
      Schema build = join.build().schema();
      boolean mark = join.joinType() == JoinType.MARK;
      Set<String> keyNames = new java.util.HashSet<>();
      Set<Integer> keyGroups = new TreeSet<>();
      // Native excludes the probe keys; an unnested condition's build key (b.x of a.x = b.x) is
      // still a payload, since the join's schema carries it.
      for (JoinCondition condition : join.conditions()) {
        keyNames.add(condition.probeKey().uniqueName());
        keyGroups.add(build.groupPos(condition.buildKey()));
      }
      List<BoundExpression> flat = new ArrayList<>();
      List<BoundExpression> other = new ArrayList<>();
      Map<Integer, List<BoundExpression>> lists = new java.util.TreeMap<>();
      // Over a unique build key the join schema puts every build column into the probe key's group
      // (planner OperatorSchemas.hashJoin), as payloads of the key's entry.
      boolean uniqueKey = !mark && !join.buildKeysMayRepeat();
      // A mark join materializes no build column (native getExpressionsToMaterialize).
      for (BoundExpression payload :
          mark ? List.<BoundExpression>of() : build.expressionsInScope()) {
        if (keyNames.contains(payload.uniqueName()) || probe.inScope(payload)) {
          continue;
        }
        int group = build.groupPos(payload);
        FactorizationGroup factorization = build.group(group);
        if (keyGroups.contains(group)
            || (uniqueKey && (factorization.flat() || factorization.singleState()))) {
          flat.add(payload);
        } else if (factorization.flat() || factorization.singleState()) {
          flat.add(payload);
          other.add(payload);
        } else {
          lists.computeIfAbsent(group, ignored -> new ArrayList<>()).add(payload);
        }
      }
      boolean unflatKey = false;
      // A join keyed on values always has flat probe keys (planner buildKeysMayRepeat).
      if (join.joinNodeIds().size() == 1 && join.valueConditions().isEmpty()) {
        FactorizationGroup keyGroup = probe.group(probe.groupPos(join.joinNodeIds().getFirst()));
        unflatKey = !keyGroup.flat() && !keyGroup.singleState();
      }
      return new JoinShape(unflatKey, flat, other, List.copyOf(lists.values()));
    }
  }

  /**
   * The columns of one intersect build (native {@code mapIntersect}): its key, the flat payloads of
   * its key group and flat groups, and its one unflat group, which holds the intersect node's IDs
   * unless they are flat. Every build expression but the key reaches the intersect group.
   */
  private record IntersectShape(
      PropertyExpression key, List<BoundExpression> flat, List<BoundExpression> list) {

    static IntersectShape of(LogicalOperator.Intersect intersect, int b) {
      PropertyExpression key = intersect.keyNodeIds().get(b);
      Schema build = intersect.builds().get(b).schema();
      int keyGroup = build.groupPos(key);
      List<BoundExpression> flat = new ArrayList<>();
      List<BoundExpression> list = new ArrayList<>();
      int listGroup = -1;
      boolean hasId = false;
      for (BoundExpression expression : build.expressionsInScope()) {
        if (expression.uniqueName().equals(key.uniqueName())) {
          continue;
        }
        hasId |= expression.uniqueName().equals(intersect.intersectNodeId().uniqueName());
        int group = build.groupPos(expression);
        FactorizationGroup factorization = build.group(group);
        if (group == keyGroup || factorization.flat() || factorization.singleState()) {
          flat.add(expression);
        } else if (listGroup < 0 || listGroup == group) {
          listGroup = group;
          list.add(expression);
        } else {
          throw new PlannerInvariantException(
              "INTERSECT build of " + key.render() + " has two unflat groups");
        }
      }
      if (!hasId) {
        throw new PlannerInvariantException(
            "INTERSECT build of "
                + key.render()
                + " lacks "
                + intersect.intersectNodeId().render());
      }
      IntersectShape shape = new IntersectShape(key, flat, list);
      if (!list.isEmpty() && shape.idColumn(list, intersect.intersectNodeId()) < 0) {
        throw new PlannerInvariantException(
            "INTERSECT build of " + key.render() + " has an unflat group without the intersect ID");
      }
      return shape;
    }

    int idColumn(List<BoundExpression> columns, PropertyExpression id) {
      for (int c = 0; c < columns.size(); c++) {
        if (columns.get(c).uniqueName().equals(id.uniqueName())) {
          return c;
        }
      }
      return -1;
    }
  }

  /**
   * Native {@code mapIntersect}: the probe side first when its builds depend on it, then one
   * intersect build sink per key over its own pipeline layout, each sorting its list of intersect
   * node IDs, then the intersect, which takes the ID after the builds.
   */
  private PhysicalOperator intersect(LogicalOperator.Intersect intersect, PipelineLayout layout) {
    boolean probeFirst = intersect.sipInfo().dependency() == SipDependency.BUILD_DEPENDS_ON_PROBE;
    PhysicalOperator probeTop = probeFirst ? build(intersect.probe(), layout) : null;
    List<PipelineLayout> buildLayouts = new ArrayList<>();
    List<PhysicalOperator> buildTops = new ArrayList<>();
    for (LogicalOperator side : intersect.builds()) {
      PipelineLayout buildLayout = new PipelineLayout(side.schema());
      buildLayouts.add(buildLayout);
      buildTops.add(build(side, buildLayout));
    }
    if (!probeFirst) {
      probeTop = build(intersect.probe(), layout);
    }
    PropertyExpression id = intersect.intersectNodeId();
    int intersectId = nextId() + intersect.builds().size();
    List<Intersect.BuildSide> sides = new ArrayList<>();
    for (int b = 0; b < buildTops.size(); b++) {
      IntersectShape shape = IntersectShape.of(intersect, b);
      PipelineLayout buildLayout = buildLayouts.get(b);
      List<String> payloadNames = new ArrayList<>();
      List<DataPos> payloads = new ArrayList<>();
      List<VectorLayout> payloadLayouts = new ArrayList<>();
      List<DataPos> flatOutputs = new ArrayList<>();
      for (BoundExpression payload : shape.flat()) {
        payloadNames.add(payload.render());
        payloads.add(buildLayout.position(payload));
        payloadLayouts.add(VectorLayouts.of(payload));
        flatOutputs.add(layout.position(payload));
      }
      List<DataPos> listPositions = new ArrayList<>();
      List<VectorLayout> listLayouts = new ArrayList<>();
      List<DataPos> listOutputs = new ArrayList<>();
      for (BoundExpression payload : shape.list()) {
        listPositions.add(buildLayout.position(payload));
        listLayouts.add(VectorLayouts.of(payload));
        listOutputs.add(layout.position(payload));
      }
      int listIdColumn = shape.idColumn(shape.list(), id);
      HashJoinBuild sink =
          register(
              new HashJoinBuild(
                  nextId(),
                  intersectId,
                  buildTops.get(b),
                  List.of(shape.key().render()),
                  List.of(buildLayout.position(shape.key())),
                  payloadNames,
                  payloads,
                  payloadLayouts,
                  shape.list().isEmpty() ? List.of() : List.of(listPositions),
                  shape.list().isEmpty() ? List.of() : List.of(listLayouts),
                  buildLayout.descriptor(),
                  false,
                  HashTable.NO_ROW_LIMIT,
                  true,
                  listIdColumn,
                  false));
      sinkLayouts.put(sink, buildLayout);
      sides.add(
          new Intersect.BuildSide(
              sink,
              shape.key().render(),
              layout.position(shape.key()),
              listIdColumn,
              listIdColumn >= 0 ? -1 : shape.idColumn(shape.flat(), id),
              listOutputs,
              flatOutputs));
    }
    if (nextId() != intersectId) {
      throw new IllegalStateException("INTERSECT would not take ID " + intersectId);
    }
    return register(
        new Intersect(
            intersectId,
            probeTop,
            sides,
            id.render(),
            layout.position(id),
            intersect.sipInfo().direction().name(),
            PipelineLayout.groupsInScope(intersect.schema())));
  }

  private void rejectScan(LogicalOperator.ScanNodeTable scan) {
    switch (scan.scanType()) {
      case SECONDARY_INDEX_SCAN -> {
        requireProperties(scan);
        requirePlannedAccessMode(scan.tableIds().getFirst(), scan.primaryKeyScan().orElseThrow());
      }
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
      // A full scan reads a property a scanned table does not have as null there; a property the
      // catalog gives the table must be stored by it.
      case SCAN -> requireDeclaredProperties(scan);
    }
  }

  /**
   * A full scan reads as null only a property the catalog does not give a scanned table (native
   * {@code INVALID_COLUMN_ID}); a property the catalog declares and the table source lacks is a
   * storage the scan cannot read. The scanned tables decode a property into one vector and cast
   * none, so they must decode it to one layout: an INT32 and an INT64 {@code id} cannot share it
   * (native casts each table's column to the combined type).
   */
  private void requireDeclaredProperties(LogicalOperator.ScanNodeTable scan) {
    for (PropertyExpression property : scan.properties()) {
      VectorLayout shared = null;
      String sharedTable = null;
      for (long tableId : scan.tableIds()) {
        NodeTableSource table = storage.nodeTable(tableId);
        int column = nodeColumn(table, property);
        if (property.existsIn(tableId) && column < 0) {
          throw Placeholder.fail(
              ProcessorContracts.SCAN_NODE_TABLE,
              "property " + property.render() + " is absent from table " + table.tableName());
        }
        if (column < 0) {
          continue;
        }
        VectorLayout own = table.scanVectorLayouts(new int[] {column}).getFirst();
        if (shared == null) {
          shared = own;
          sharedTable = table.tableName();
        } else if (!shared.equals(own)) {
          throw Placeholder.fail(
              ProcessorContracts.SCAN_NODE_TABLE,
              "property "
                  + property.render()
                  + " is stored with another physical type in table "
                  + table.tableName()
                  + " than in table "
                  + sharedTable
                  + "; a scan over both would need a cast");
        }
      }
    }
  }

  /**
   * An index or primary-key scan needs every scanned property stored by its table; a full scan
   * reads a property a scanned table does not store as null (native {@code INVALID_COLUMN_ID}).
   */
  private void requireProperties(LogicalOperator.ScanNodeTable scan) {
    for (PropertyExpression property : scan.properties()) {
      for (long tableId : scan.tableIds()) {
        NodeTableSource table = storage.nodeTable(tableId);
        if (nodeColumn(table, property) < 0) {
          throw Placeholder.fail(
              ProcessorContracts.PRIMARY_KEY_SCAN_NODE_TABLE,
              "property " + property.render() + " is absent from table " + table.tableName());
        }
      }
    }
  }

  /**
   * Confirms the opened index store provides the planned primary-key access mode: the loaded mode
   * of an index already used, or else the mode its first use takes (a descriptor's effective mode
   * is {@code SCAN} until first use). A plan on an index whose rebuild was denied after planning
   * still maps: its lookups degrade to scanning the key column ({@link
   * IndexDescriptor#scanLookups()}) and the operator profile reports {@code SCAN}.
   */
  private void requirePlannedAccessMode(long tableId, PrimaryKeyScan primaryKey) {
    NodeTableSource table = storage.nodeTable(tableId);
    String indexName = primaryKey.secondary() ? primaryKey.secondaryIndex() : PRIMARY_KEY_INDEX;
    SupportEntry contract =
        primaryKey.secondary()
            ? ProcessorContracts.SECONDARY_INDEX_SCAN
            : ProcessorContracts.PRIMARY_KEY_SCAN_NODE_TABLE;
    IndexDescriptor descriptor = table.indexDescriptor(indexName);
    String planned = primaryKey.mode().name();
    String offered = "no index";
    if (descriptor != null) {
      offered =
          !descriptor.selectable() || descriptor.placeholder()
              ? "SCAN (" + descriptor.unavailableReason() + ")"
              : descriptor.effectiveMode()
                      != io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode.SCAN
                  ? descriptor.effectiveMode().name()
                  : descriptor.plannedMode().name();
    }
    boolean degraded =
        descriptor != null
            && descriptor.scanLookups()
            && descriptor.plannedMode().name().equals(planned);
    if (!degraded && !offered.equals(planned)) {
      throw Placeholder.fail(
          contract,
          "table "
              + table.tableName()
              + " index "
              + indexName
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
    }
    // As for node scans, only a property the catalog does not give a table reads as null.
    for (CatalogEntry entry : extend.rel().entries()) {
      long groupId = entry.oid().value();
      for (RelTableSource table : storage.relTables().get(groupId)) {
        for (PropertyExpression property : extend.properties()) {
          if (!property.isInternalId()
              && !property.isDirection()
              && property.existsIn(groupId)
              && relColumn(table, property) < 0) {
            throw Placeholder.fail(
                ProcessorContracts.SCAN_REL_TABLE,
                "property " + property.render() + " is absent from " + table.tableName());
          }
        }
      }
    }
  }

  /**
   * One recursive extend's storage and predicate mapping, prepared before any operator is
   * constructed. {@link #nodeTables} is in {@link #graph} node order, and {@code stepPredicates}
   * has one entry per graph step, {@code null} for a step without a predicate.
   */
  private record PreparedRecursive(
      RecursiveGraph graph,
      NodeTableSource[] nodeTables,
      long[] boundTableIds,
      long[] outputTableIds,
      int lowerBound,
      int upperBound,
      PathSemantic semantic,
      boolean recording,
      boolean emptyPattern,
      ExpressionDescription[] stepPredicates,
      List<String> names,
      List<VectorLayout> layouts,
      String description,
      RecursiveExtend.TimeRespecting timeRespecting,
      RecursiveExtend.Shortest shortest,
      RecursiveGraph reversedGraph) {}

  /** One relationship table of the recursive graph with the directions the extend scans. */
  private record StepDraft(RelTableSource table, List<RelDirection> directions) {}

  /**
   * Resolves a recursive extend's storage: the graph topology, its node extents, the relationship
   * steps with their projected columns, and one {@link ExpressionDescription} per step for the
   * relationship predicate. A property a step's table lacks becomes a typed null literal. An empty
   * recursive pattern (the binder emptied the relationship entries) maps to an empty graph and
   * emits no row.
   */
  private void prepareRecursive(LogicalOperator.RecursiveExtend recursive) {
    if (preparedRecursive.containsKey(recursive)) {
      return;
    }
    RecursiveInfo info = recursive.recursive();
    if (recursive.rel().entries().isEmpty()) {
      preparedRecursive.put(
          recursive,
          new PreparedRecursive(
              new RecursiveGraph(List.of(), List.of()),
              new NodeTableSource[0],
              new long[0],
              new long[0],
              info.lowerBound(),
              info.upperBound(),
              semanticOf(info.semantic()),
              false,
              true,
              new ExpressionDescription[0],
              List.of(),
              List.of(),
              "rel=[] dir=" + recursive.direction() + " empty",
              null,
              null,
              null));
      return;
    }
    boolean recording =
        info.semantic() != io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic.WALK
            || info.nodePredicate().isPresent()
            || recursive.trackPath()
            || info.search().shortest();
    TimeRespectingCondition timeRespecting =
        recursive.timeRespectingApplied() ? recursive.timeRespecting().get() : null;
    if (timeRespecting != null && recording) {
      throw new PlannerInvariantException(
          "RECURSIVE_EXTEND "
              + recursive.printExpressions()
              + " records paths and is time-respecting");
    }
    Set<Long> bound = tableIds(recursive.boundNode().entries());
    Set<Long> neighbor = tableIds(recursive.nbrNode().entries());
    List<StepDraft> steps = new ArrayList<>();
    // The graph holds the source tables and every relationship endpoint; a neighbor table that no
    // step reaches can hold no destination.
    Set<Long> graphTables = new TreeSet<>(bound);
    for (CatalogEntry entry : recursive.rel().entries()) {
      List<RelTableSource> group = storage.relTables().get(entry.oid().value());
      if (group == null) {
        throw Placeholder.fail(
            ProcessorContracts.RECURSIVE_EXTEND,
            "no opened relationship group " + entry.name() + " of " + recursive.rel().render());
      }
      for (RelTableSource table : group) {
        List<RelDirection> directions = new ArrayList<>(2);
        if (recursive.direction() != ExtendDirection.BWD) {
          addDirection(table, RelDirection.FWD, directions, recursive);
        }
        if (recursive.direction() != ExtendDirection.FWD) {
          addDirection(table, RelDirection.BWD, directions, recursive);
        }
        if (directions.isEmpty()) {
          continue;
        }
        steps.add(new StepDraft(table, List.copyOf(directions)));
        graphTables.add(table.srcTableId());
        graphTables.add(table.dstTableId());
      }
    }
    if (steps.isEmpty()) {
      throw Placeholder.fail(
          ProcessorContracts.RECURSIVE_EXTEND,
          "no relationship table of "
              + recursive.rel().render()
              + " connects the bound and neighbor tables in direction "
              + recursive.direction());
    }
    List<Long> ordered = new ArrayList<>(graphTables);
    java.util.Collections.sort(ordered);
    long[] tableIds = new long[ordered.size()];
    NodeTableSource[] nodeTables = new NodeTableSource[ordered.size()];
    RecursiveGraph.NodeExtent[] extents = new RecursiveGraph.NodeExtent[ordered.size()];
    for (int t = 0; t < ordered.size(); t++) {
      tableIds[t] = ordered.get(t);
      NodeTableSource table = storage.nodeTable(ordered.get(t));
      nodeTables[t] = table;
      extents[t] = new RecursiveGraph.NodeExtent(table.tableId(), table.cardinality() - 1);
    }
    Map<Long, Integer> index = new HashMap<>();
    for (int t = 0; t < tableIds.length; t++) {
      index.put(tableIds[t], t);
    }
    List<PropertyExpression> properties = new ArrayList<>();
    info.relPredicate().ifPresent(predicate -> collectProperties(predicate, properties));
    boolean needsId = recording;
    for (PropertyExpression property : properties) {
      needsId |= property.isInternalId();
    }
    ExpressionDescription[] predicates = new ExpressionDescription[steps.size()];
    int[] valueColumns = new int[steps.size()];
    WeightedShortestSearch.StepWeight[] weights =
        info.search().weighted() ? new WeightedShortestSearch.StepWeight[steps.size()] : null;
    List<RecursiveGraph.RelStep> relSteps = new ArrayList<>(steps.size());
    for (int step = 0; step < steps.size(); step++) {
      StepDraft draft = steps.get(step);
      RelTableSource table = draft.table();
      List<Integer> columns = new ArrayList<>();
      columns.add(0);
      if (needsId) {
        columns.add(1);
      }
      Map<String, Integer> slots = new HashMap<>();
      if (needsId) {
        slots.put(info.rel().internalId().uniqueName(), 1);
      }
      for (PropertyExpression property : properties) {
        int column = relColumn(table, property);
        if (column < 0) {
          continue;
        }
        int slot = columns.indexOf(column);
        if (slot < 0) {
          slot = columns.size();
          columns.add(column);
        }
        slots.put(property.uniqueName(), slot);
      }
      if (timeRespecting != null) {
        int column = relColumn(table, timeRespecting.property());
        if (column < 2) {
          throw new PlannerInvariantException(
              "time-respecting property "
                  + timeRespecting.property()
                  + " is not a column of "
                  + table.tableName());
        }
        int slot = columns.indexOf(column);
        if (slot < 0) {
          slot = columns.size();
          columns.add(column);
        }
        valueColumns[step] = slot;
      }
      if (weights != null) {
        PropertyExpression weight = info.weight().orElseThrow();
        int column = relColumn(table, weight);
        if (column < 2) {
          throw Placeholder.fail(
              ProcessorContracts.RECURSIVE_EXTEND,
              "weight property "
                  + weight.propertyName()
                  + " is not a column of "
                  + table.tableName());
        }
        int slot = columns.indexOf(column);
        if (slot < 0) {
          slot = columns.size();
          columns.add(column);
        }
        weights[step] = new WeightedShortestSearch.StepWeight(slot, weightType(weight.type().id()));
      }
      relSteps.add(
          new RecursiveGraph.RelStep(
              table,
              draft.directions(),
              index.get(table.srcTableId()),
              index.get(table.dstTableId()),
              columns));
      int stepIndex = step;
      info.relPredicate()
          .ifPresent(
              predicate ->
                  predicates[stepIndex] =
                      ExpressionMapper.mapEdgePredicate(
                          predicate,
                          name -> {
                            Integer slot = slots.get(name);
                            return slot == null
                                ? Optional.empty()
                                : Optional.of(new DataPos(0, slot));
                          }));
    }
    StringBuilder description = new StringBuilder("rel=[");
    for (int s = 0; s < steps.size(); s++) {
      description.append(s == 0 ? "" : ",").append(steps.get(s).table().tableName());
    }
    description
        .append("] dir=")
        .append(recursive.direction())
        .append(" bounds=")
        .append(info.lowerBound())
        .append("..")
        .append(info.upperBound())
        .append(" semantic=")
        .append(info.semantic());
    if (info.search().shortest()) {
      description.append(" search=").append(info.search());
      info.weight().ifPresent(w -> description.append(" weight=").append(w.propertyName()));
    }
    info.relPredicate()
        .ifPresent(predicate -> description.append(" predicate=").append(predicate.render()));
    RecursiveGraph reversedGraph =
        !recording
                && timeRespecting == null
                && info.relPredicate().isEmpty()
                && recursive.limit().isEmpty()
                && (recursive.inputNodeMasked() || recursive.outputNodeMasked())
            ? reversedGraph(extents, relSteps)
            : null;
    description
        .append(info.nodePredicate().isPresent() ? " nodePredicate" : "")
        .append(recursive.inputNodeMasked() ? " inputMask" : "")
        .append(recursive.outputNodeMasked() ? " outputMask" : "")
        .append(reversedGraph != null ? " reversible" : "");
    // An applied condition shows its state tuple and tests; a declined one says why.
    recursive
        .timeRespecting()
        .ifPresent(
            condition -> {
              description.append(" timeRespecting=[").append(condition.render()).append(']');
              if (condition.form() != TimeRespectingCondition.ResultForm.WALKS) {
                description.append(" form=").append(condition.form().label());
              }
              if (orderedSteps(condition)) {
                description.append(" orderedSteps");
              }
            });
    List<VectorLayout> layouts =
        new ArrayList<>(
            List.of(
                VectorLayout.internalId(false),
                VectorLayout.internalId(false),
                VectorLayout.fixedWidth(8, false)));
    List<String> names =
        new ArrayList<>(
            List.of(
                recursive.boundNode().internalId().uniqueName(),
                recursive.nbrNode().internalId().uniqueName(),
                info.length().uniqueName()));
    if (recursive.trackPath()) {
      layouts.add(RecursiveExtend.ELEMENT_IDS);
      layouts.add(RecursiveExtend.ELEMENT_IDS);
      names.add(recursive.pathNodeIds().uniqueName());
      names.add(recursive.pathRelIds().uniqueName());
      description.append(" trackPath");
    }
    RecursiveExtend.Shortest shortest = null;
    if (info.search().shortest()) {
      String function = null;
      if (weights != null) {
        // Native's function names: the paths variant runs when the path value is used.
        function =
            info.search().allPaths()
                ? "ALL_WEIGHTED_SP_PATHS"
                : recursive.trackPath() ? "WEIGHTED_SP_PATHS" : "WEIGHTED_SP_DESTINATIONS";
        layouts.add(VectorLayouts.of(LogicalTypeId.DOUBLE));
        names.add(info.cost().orElseThrow().uniqueName());
      }
      shortest = new RecursiveExtend.Shortest(info.search().allPaths(), weights, function);
    }
    preparedRecursive.put(
        recursive,
        new PreparedRecursive(
            new RecursiveGraph(java.util.Arrays.asList(extents), List.copyOf(relSteps)),
            nodeTables,
            bound.stream().mapToLong(Long::longValue).toArray(),
            neighbor.stream().mapToLong(Long::longValue).toArray(),
            info.lowerBound(),
            info.upperBound(),
            semanticOf(info.semantic()),
            recording,
            false,
            predicates,
            List.copyOf(names),
            List.copyOf(layouts),
            description.toString(),
            timeRespecting == null
                ? null
                : new RecursiveExtend.TimeRespecting(
                    searchCondition(
                        timeRespecting,
                        !recursive.rel().leftNodeName().equals(recursive.boundNode().uniqueName())),
                    valueColumns,
                    searchForm(timeRespecting.form()),
                    orderedSteps(timeRespecting) ? storage.temporalAdjacency() : null),
            shortest,
            reversedGraph));
  }

  /**
   * The graph of {@code steps} with every step's directions reversed, so a walk from the output end
   * follows the same walks backwards; null when a step's table does not store a reversed direction.
   */
  private static RecursiveGraph reversedGraph(
      RecursiveGraph.NodeExtent[] extents, List<RecursiveGraph.RelStep> steps) {
    List<RecursiveGraph.RelStep> reversed = new ArrayList<>(steps.size());
    for (RecursiveGraph.RelStep step : steps) {
      List<RelDirection> directions = new ArrayList<>(step.directions().size());
      for (RelDirection direction : step.directions()) {
        if (!step.table().stores(direction.opposite())) {
          return null;
        }
        directions.add(direction.opposite());
      }
      reversed.add(
          new RecursiveGraph.RelStep(
              step.table(), directions, step.sourceTable(), step.targetTable(), step.columns()));
    }
    return new RecursiveGraph(java.util.Arrays.asList(extents), reversed);
  }

  /** The search's reading of a {@code WSHORTEST} weight column of an admitted type. */
  private static final Map<LogicalTypeId, WeightedShortestSearch.WeightType> WEIGHT_TYPES =
      Map.of(
          LogicalTypeId.INT8, WeightedShortestSearch.WeightType.INT8,
          LogicalTypeId.UINT8, WeightedShortestSearch.WeightType.UINT8,
          LogicalTypeId.INT16, WeightedShortestSearch.WeightType.INT16,
          LogicalTypeId.UINT16, WeightedShortestSearch.WeightType.UINT16,
          LogicalTypeId.INT32, WeightedShortestSearch.WeightType.INT32,
          LogicalTypeId.UINT32, WeightedShortestSearch.WeightType.UINT32,
          LogicalTypeId.INT64, WeightedShortestSearch.WeightType.INT64,
          LogicalTypeId.UINT64, WeightedShortestSearch.WeightType.UINT64,
          LogicalTypeId.FLOAT, WeightedShortestSearch.WeightType.FLOAT,
          LogicalTypeId.DOUBLE, WeightedShortestSearch.WeightType.DOUBLE);

  private static WeightedShortestSearch.WeightType weightType(LogicalTypeId type) {
    WeightedShortestSearch.WeightType weight = WEIGHT_TYPES.get(type);
    if (weight == null) {
      throw new PlannerInvariantException("weight of type " + type + " passed the binder");
    }
    return weight;
  }

  /**
   * Whether an applied condition's steps may read through the temporal adjacency: the opt-in rule
   * {@code TimeRespectingOrderedSteps} marked it, an order or a gap bounds every step after the
   * first, and the store is enabled.
   */
  private boolean orderedSteps(TimeRespectingCondition condition) {
    return condition.applied()
        && condition.orderedSteps()
        && (condition.order().isPresent() || condition.gap().isPresent())
        && storage.temporalAdjacency() != null
        && storage.temporalAdjacency().enabled();
  }

  private static TimeRespectingSearch.ResultForm searchForm(
      TimeRespectingCondition.ResultForm form) {
    return switch (form) {
      case WALKS -> TimeRespectingSearch.ResultForm.WALKS;
      case DISTINCT_ENDPOINTS -> TimeRespectingSearch.ResultForm.DISTINCT_ENDPOINTS;
      case DISTINCT_SOURCES -> TimeRespectingSearch.ResultForm.DISTINCT_SOURCES;
    };
  }

  /**
   * The runtime form of an applied condition: comparisons and interval words, or a parameter slot
   * per bound. A search from the pattern's right node walks the path's relationships in reverse
   * order.
   */
  private static RecursiveExtend.PlannedCondition searchCondition(
      TimeRespectingCondition condition, boolean reversed) {
    // The rewrite admits TIMESTAMP, DATE, INT64 and INT32 values only.
    TimeRespectingSearch.Values values =
        condition.valueType() == LogicalTypeId.TIMESTAMP
            ? TimeRespectingSearch.Values.TIMESTAMP
            : condition.valueType() == LogicalTypeId.DATE
                ? TimeRespectingSearch.Values.DATE
                : TimeRespectingSearch.Values.INTEGER;
    return new RecursiveExtend.PlannedCondition(
        values,
        reversed,
        condition.order().map(PhysicalMapper::searchComparison).orElse(null),
        condition.gap().map(PhysicalMapper::searchBound).orElse(null),
        condition.window().map(PhysicalMapper::searchBound).orElse(null));
  }

  private static RecursiveExtend.PlannedBound searchBound(
      TimeRespectingCondition.IntervalBound bound) {
    TimeRespectingSearch.Comparison comparison = searchComparison(bound.comparison());
    if (bound.parameter().isPresent()) {
      BoundExpression.ParameterExpression parameter = bound.parameter().get();
      return new RecursiveExtend.PlannedBound(
          null, comparison, parameter.index(), sourceOf(parameter));
    }
    TimeRespectingSearch.IntervalBound literal =
        switch (bound.literal().get()) {
          case BoundValue.IntervalValue interval ->
              new TimeRespectingSearch.IntervalBound(
                  comparison,
                  IntervalMath.word0(interval.months(), interval.days()),
                  interval.micros());
          case BoundValue.IntegerValue days ->
              new TimeRespectingSearch.IntervalBound(comparison, 0, days.value());
          case BoundValue.NullValue _,
              BoundValue.BooleanValue _,
              BoundValue.Int128Value _,
              BoundValue.Uint128Value _,
              BoundValue.DecimalValue _,
              BoundValue.DoubleValue _,
              BoundValue.FloatValue _,
              BoundValue.DateValue _,
              BoundValue.StringValue _,
              BoundValue.TimestampValue _,
              BoundValue.BlobValue _,
              BoundValue.UuidValue _,
              BoundValue.StringListValue _,
              BoundValue.ListValue _ ->
              throw new PlannerInvariantException(
                  "time-respecting bound " + bound.render() + " is not an interval or a day count");
        };
    return new RecursiveExtend.PlannedBound(literal, comparison, -1, null);
  }

  private static TimeRespectingSearch.Comparison searchComparison(
      TimeRespectingCondition.Comparison comparison) {
    return switch (comparison) {
      case LESS -> TimeRespectingSearch.Comparison.LESS;
      case LESS_EQUALS -> TimeRespectingSearch.Comparison.LESS_EQUALS;
      case GREATER -> TimeRespectingSearch.Comparison.GREATER;
      case GREATER_EQUALS -> TimeRespectingSearch.Comparison.GREATER_EQUALS;
    };
  }

  private static void addDirection(
      RelTableSource table,
      RelDirection direction,
      List<RelDirection> out,
      LogicalOperator.RecursiveExtend recursive) {
    if (!table.stores(direction)) {
      throw Placeholder.fail(
          ProcessorContracts.RECURSIVE_EXTEND,
          table.tableName()
              + " does not store the "
              + direction.lowerName()
              + " direction "
              + recursive.rel().render()
              + " needs");
    }
    out.add(direction);
  }

  private static PathSemantic semanticOf(
      io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic semantic) {
    return switch (semantic) {
      case WALK -> PathSemantic.WALK;
      case TRAIL -> PathSemantic.TRAIL;
      case ACYCLIC -> PathSemantic.ACYCLIC;
    };
  }

  /** The properties an expression reads, in first-use order. */
  private static void collectProperties(
      BoundExpression expression, List<PropertyExpression> properties) {
    if (expression instanceof PropertyExpression property) {
      for (PropertyExpression known : properties) {
        if (known.uniqueName().equals(property.uniqueName())) {
          return;
        }
      }
      properties.add(property);
      return;
    }
    for (BoundExpression child : expression.children()) {
      collectProperties(child, properties);
    }
  }

  /**
   * Checks what planning already guarantees for a primary-key lookup join: an internal-ID key in a
   * flat group of its input, and properties stored in the node's table.
   */
  private void requireLookup(LogicalOperator.QueryPrimaryKeyLookup lookup) {
    BoundExpression key = lookup.key();
    Schema input = lookup.child().schema();
    if (lookup.bindsNode()) {
      for (BoundExpression read : GroupDependencyAnalyzer.dependentExpressions(input, key)) {
        int group = input.groupPos(read);
        if (!(input.group(group).flat() || input.group(group).singleState())) {
          throw new PlannerInvariantException(
              "QUERY_PRIMARY_KEY_LOOKUP key " + key.render() + " must be flat in its input");
        }
      }
    } else {
      if (key.type().id() != LogicalTypeId.INTERNAL_ID) {
        throw new PlannerInvariantException(
            "QUERY_PRIMARY_KEY_LOOKUP key " + key.render() + " is not a node internal ID");
      }
      int group = input.groupPos(key);
      if (group < 0 || !(input.group(group).flat() || input.group(group).singleState())) {
        throw new PlannerInvariantException(
            "QUERY_PRIMARY_KEY_LOOKUP key " + key.render() + " must be flat in its input");
      }
    }
    NodeTableSource table = storage.nodeTable(lookup.tableId());
    for (PropertyExpression property : lookup.properties()) {
      // The planner offers a lookup only over properties the catalog stores; the contract is
      // implemented, so a property storage lacks is an invariant failure, not an unsupported one.
      if (nodeColumn(table, property) < 0) {
        throw new PlannerInvariantException(
            "QUERY_PRIMARY_KEY_LOOKUP property "
                + property.render()
                + " is absent from table "
                + table.tableName());
      }
    }
  }

  private static void rejectAccumulate(LogicalOperator.Accumulate accumulate) {
    // REGULAR and unmarked OPTIONAL_ map; a logical accumulate carries no mark.
    switch (accumulate.accumulateType()) {
      case REGULAR, OPTIONAL_ -> {}
    }
    Schema input = accumulate.child().schema();
    for (BoundExpression payload : input.expressionsInScope()) {
      if (!VectorLayouts.of(payload.type()).isSupported()) {
        throw FactorizedAccumulate.reject(
            "ACCUMULATE payload " + payload.render() + " of type " + payload.type().id());
      }
    }
  }

  private void requireCollectible(BoundExpression output) {
    VectorLayout layout = VectorLayouts.of(output.type());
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
    return new PhysicalPlan(
        collector,
        new PipelineDecomposition(operators, sinkLayouts, inputFlatChunks, iterativeDependencies)
            .pipelines(collector),
        operators,
        names);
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
          scan.scanType() == ScanNodeTableType.SECONDARY_INDEX_SCAN
              ? secondaryIndexScan(scan, layout)
              : scan.scanType() == ScanNodeTableType.PRIMARY_KEY_SCAN
                  ? primaryKeyScan(scan, layout)
                  : nodeScan(scan, layout);
      case LogicalOperator.ExpressionsScan scan -> expressionsScan(scan, layout);
      case LogicalOperator.DummyScan dummy -> {
        FactorizationGroup group = dummy.schema().group(0);
        yield register(new DummyScan(nextId(), 0, group.flat() || group.singleState()));
      }
      case LogicalOperator.TableFunctionCall call -> tableFunctionCall(call, layout);
      case LogicalOperator.EmptyResult empty -> emptyResult(empty, layout);
      case LogicalOperator.Extend extend -> extend(extend, layout);
      case LogicalOperator.RecursiveExtend recursive -> recursiveExtend(recursive, layout);
      case LogicalOperator.PathPropertyProbe probe -> pathPropertyProbe(probe, layout);
      case LogicalOperator.Filter filter -> {
        collectScanPredicates(filter, layout);
        collectBand(filter, layout);
        PhysicalOperator adaptive = filter.adaptiveOrder() ? adaptiveFilter(filter, layout) : null;
        if (adaptive != null) {
          yield adaptive;
        }
        PhysicalOperator child = buildUnderBand(filter.child(), layout);
        if (ownedFilters.contains(filter) || bandFilters.contains(filter)) {
          // The extend or node scan below applies this conjunct to every batch.
          yield child;
        }
        ExpressionDescription predicate =
            ExpressionMapper.map(filter.predicate(), layout.inputs(filter.child().schema()));
        Filter mapped =
            register(
                new Filter(
                    nextId(), child, predicate, PipelineLayout.groupsInScope(filter.schema())));
        inputFlatChunks.put(mapped, layout.flatChunks(filter.child().schema()));
        yield mapped;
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
      case LogicalOperator.Unwind unwind -> unwind(unwind, layout);
      case LogicalOperator.Union union -> union(union, layout);
      case LogicalOperator.Flatten flatten -> {
        PhysicalOperator child = build(flatten.child(), layout);
        yield register(
            new Flatten(
                nextId(),
                child,
                flatten.groupPos(),
                PipelineLayout.groupsInScope(flatten.schema()),
                topKBoundarySlot(flatten, layout)));
      }
      case LogicalOperator.Limit limit -> limit(limit, layout);
      case LogicalOperator.MultiplicityReducer reducer -> {
        PhysicalOperator child = build(reducer.child(), layout);
        yield register(
            new MultiplicityReducer(
                nextId(), child, PipelineLayout.groupsInScope(reducer.schema())));
      }
      case LogicalOperator.Accumulate accumulate -> accumulate(accumulate, layout);
      case LogicalOperator.Aggregate aggregate -> aggregate(aggregate, layout);
      case LogicalOperator.Distinct distinct -> distinct(distinct, layout);
      case LogicalOperator.HashJoin join -> hashJoin(join, layout);
      case LogicalOperator.SemiMasker masker -> semiMasker(masker, layout);
      case LogicalOperator.OrderBy orderBy -> orderBy(orderBy, layout);
      case LogicalOperator.QueryPrimaryKeyLookup lookup -> queryPrimaryKeyLookup(lookup, layout);
      case LogicalOperator.CountExtendChain chain -> countExtendChain(chain, layout);
      case LogicalOperator.CountAntiEdgeChain chain -> countAntiEdgeChain(chain, layout);
      case LogicalOperator.Intersect intersect -> intersect(intersect, layout);
      case LogicalOperator.CrossProduct cross -> crossProduct(cross, layout);
      case LogicalOperator.CountRelTable count -> countRelTable(count, layout);
    };
  }

  private PhysicalOperator nodeScan(LogicalOperator.ScanNodeTable scan, PipelineLayout layout) {
    int chunk = producedChunk(layout, scan.node().internalId(), scan.properties());
    Map<Integer, List<ColumnPredicate>> bySlot = new LinkedHashMap<>();
    for (PushedPredicate pushed : scan.pushedPredicates()) {
      int slot = 1 + indexOf(scan.properties(), pushed.property());
      Optional<ColumnPredicate> predicate = ColumnPredicateConversion.columnPredicate(pushed);
      if (slot > 0 && predicate.isPresent()) {
        bySlot.computeIfAbsent(slot, ignored -> new ArrayList<>()).add(predicate.get());
      }
    }
    Map<Integer, ColumnPredicateSet> predicates = new HashMap<>();
    for (Map.Entry<Integer, List<ColumnPredicate>> entry : bySlot.entrySet()) {
      predicates.put(entry.getKey(), ColumnPredicateSet.of(entry.getValue()));
    }
    // A property no scanned table stores reads as null in all of them (native INVALID_COLUMN_ID):
    // a node value's type keeps the tables label pruning removed.
    Map<Integer, VectorLayout> absentLayouts = new HashMap<>();
    for (int i = 0; i < scan.properties().size(); i++) {
      PropertyExpression property = scan.properties().get(i);
      boolean stored = false;
      for (long tableId : scan.tableIds()) {
        stored |= nodeColumn(storage.nodeTable(tableId), property) >= 0;
      }
      if (!stored) {
        absentLayouts.put(1 + i, VectorLayouts.of(property.type()));
      }
    }
    List<ScanNodeTable.TableScan> tables = new ArrayList<>();
    for (long tableId : scan.tableIds()) {
      NodeTableSource table = storage.nodeTable(tableId);
      List<Integer> columns = new ArrayList<>();
      columns.add(
          unreadIdScans.contains(scan)
              ? NodeTableSource.UNREAD_ID_COLUMN_ID
              : NodeTableSource.INTERNAL_ID_COLUMN_ID);
      Map<Integer, ColumnPredicateSet> tablePredicates = new HashMap<>(predicates);
      for (PropertyExpression property : scan.properties()) {
        int column = nodeColumn(table, property);
        if (column < 0) {
          // A property only the other tables store reads as null here; its hints are dropped.
          tablePredicates.remove(columns.size());
          columns.add(NodeTableSource.ABSENT_COLUMN_ID);
        } else {
          columns.add(column);
        }
      }
      tables.add(new ScanNodeTable.TableScan(table, columns, tablePredicates, absentLayouts));
    }
    ScanNodeTable.KeyWindows keyWindows = keyWindows(scan);
    int id = nextId();
    List<ScanPredicates.Candidate> candidates = scanPredicates.getOrDefault(scan, List.of());
    ScanNodeTable sampled =
        new ScanNodeTable(
            id, scan.node().variableName(), tables, chunk, candidates, false, keyWindows);
    ScanNodeTable physical =
        register(
            sampled.mayOwnPredicates()
                ? new ScanNodeTable(
                    id,
                    scan.node().variableName(),
                    tables,
                    chunk,
                    candidates,
                    true,
                    keyWindows,
                    predicateOnlySlots(scan, scan.properties(), sampled.scanPredicates().ordered()))
                : sampled);
    if (physical.ownsPredicates()) {
      for (ScanPredicates.Candidate owned : physical.scanPredicates().ordered()) {
        ownedFilters.add(candidateFilters.get(owned));
      }
    }
    mappedTargets.put(scan, physical);
    return physical;
  }

  /**
   * The slots of a node scan's or extend's {@code properties} that only filters it owns read
   * ({@link PredicateOnlyProperties}): every chain filter reading the property is the filter of one
   * of the {@code owned} candidates.
   */
  private Set<Integer> predicateOnlySlots(
      LogicalOperator scan,
      List<PropertyExpression> properties,
      List<ScanPredicates.Candidate> owned) {
    Map<String, List<LogicalOperator.Filter>> predicateOnly = predicateOnlyProperties.forScan(scan);
    if (predicateOnly.isEmpty()) {
      return Set.of();
    }
    Set<LogicalOperator.Filter> ownedFilters =
        java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    for (ScanPredicates.Candidate candidate : owned) {
      ownedFilters.add(candidateFilters.get(candidate));
    }
    Set<Integer> slots = new TreeSet<>();
    for (int i = 0; i < properties.size(); i++) {
      List<LogicalOperator.Filter> readers = predicateOnly.get(properties.get(i).uniqueName());
      if (readers != null && ownedFilters.containsAll(readers)) {
        slots.add(1 + i);
      }
    }
    return slots;
  }

  /**
   * The primary-key windows the optimizer chose for a scan of several tables, with each table's
   * index confirmed to offer the planned mode; null when none were chosen.
   */
  private ScanNodeTable.KeyWindows keyWindows(LogicalOperator.ScanNodeTable scan) {
    for (PhysicalAlternative alternative : scan.alternatives()) {
      if (alternative instanceof PhysicalAlternative.PrimaryKeyWindows windows) {
        PrimaryKeyScan lookup = new PrimaryKeyScan(windows.key(), windows.value(), windows.mode());
        for (long tableId : scan.tableIds()) {
          requirePlannedAccessMode(tableId, lookup);
        }
        return new ScanNodeTable.KeyWindows(
            ExpressionMapper.map(windows.value(), name -> Optional.empty()), windows.mode().name());
      }
    }
    return null;
  }

  private PhysicalOperator primaryKeyScan(
      LogicalOperator.ScanNodeTable scan, PipelineLayout layout) {
    int chunk = producedChunk(layout, scan.node().internalId(), scan.properties());
    PrimaryKeyScan primaryKey = scan.primaryKeyScan().orElseThrow();
    ExpressionDescription key = ExpressionMapper.map(primaryKey.value(), name -> Optional.empty());
    NodeTableSource table = storage.nodeTable(scan.tableIds().getFirst());
    List<Integer> columns = new ArrayList<>();
    columns.add(NodeTableSource.INTERNAL_ID_COLUMN_ID);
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

  /** Native {@code SECONDARY_INDEX_SCAN} mapping: the key, the index, and the scanned columns. */
  private PhysicalOperator secondaryIndexScan(
      LogicalOperator.ScanNodeTable scan, PipelineLayout layout) {
    int chunk = producedChunk(layout, scan.node().internalId(), scan.properties());
    PrimaryKeyScan index = scan.primaryKeyScan().orElseThrow();
    ExpressionDescription key = ExpressionMapper.map(index.value(), name -> Optional.empty());
    NodeTableSource table = storage.nodeTable(scan.tableIds().getFirst());
    List<Integer> columns = new ArrayList<>();
    columns.add(NodeTableSource.INTERNAL_ID_COLUMN_ID);
    for (PropertyExpression property : scan.properties()) {
      columns.add(nodeColumn(table, property));
    }
    return register(
        new SecondaryIndexScan(
            nextId(),
            scan.node().variableName(),
            table,
            index.secondaryIndex(),
            columns,
            key,
            index.mode().name(),
            chunk));
  }

  /** Native {@code mapQueryPrimaryKeyLookup}: the outer side, then the lookup over it. */
  private PhysicalOperator queryPrimaryKeyLookup(
      LogicalOperator.QueryPrimaryKeyLookup lookup, PipelineLayout layout) {
    PhysicalOperator child = build(lookup.child(), layout);
    NodeTableSource table = storage.nodeTable(lookup.tableId());
    DataPos key = layout.position(lookup.bindsNode() ? lookup.node().internalId() : lookup.key());
    List<Integer> columns = new ArrayList<>();
    columns.add(NodeTableSource.INTERNAL_ID_COLUMN_ID);
    List<DataPos> outputs = new ArrayList<>();
    for (PropertyExpression property : lookup.properties()) {
      columns.add(nodeColumn(table, property));
      DataPos output = layout.position(property);
      if (output.chunkPosition() != key.chunkPosition()) {
        throw new PlannerInvariantException(
            property.render() + " is not in the group of its lookup key " + key);
      }
      outputs.add(output);
    }
    if (lookup.bindsNode()) {
      ExpressionDescription valueKey =
          ExpressionMapper.map(lookup.key(), layout.inputs(lookup.child().schema()));
      return register(
          new QueryPrimaryKeyLookup(
              nextId(),
              child,
              lookup.node().variableName(),
              table,
              key,
              valueKey,
              columns,
              outputs,
              PipelineLayout.groupsInScope(lookup.schema())));
    }
    return register(
        new QueryPrimaryKeyLookup(
            nextId(),
            child,
            lookup.node().variableName(),
            table,
            key,
            columns,
            outputs,
            PipelineLayout.groupsInScope(lookup.schema())));
  }

  private PhysicalOperator extend(LogicalOperator.Extend extend, PipelineLayout layout) {
    if (OperatorSchemas.toOne(extend.alternatives())) {
      return toOneExtend(extend, layout);
    }
    DataPos boundPos = layout.position(extend.boundNode().internalId());
    // A logical Flatten of the bound group directly below the extend is fused into
    // the extend, which flattens the group in place as native ScanRelTable does; its native
    // counterpart is that in-place flatten. The logical plan keeps the Flatten.
    boolean flattensBound =
        extend.child() instanceof LogicalOperator.Flatten flatten
            && flatten.groupPos() == boundPos.chunkPosition();
    PhysicalOperator child =
        flattensBound
            ? build(((LogicalOperator.Flatten) extend.child()).child(), layout)
            : build(extend.child(), layout);
    int chunk = producedChunk(layout, extend.nbrNode().internalId(), extend.properties());
    // An undirected relationship's direction is the last property (PlanBuilder.directionLast);
    // no table stores it, the scan writes it after the storage slots.
    List<PropertyExpression> stored = extend.properties();
    boolean writesDirection = !stored.isEmpty() && stored.getLast().isDirection();
    if (writesDirection) {
      stored = stored.subList(0, stored.size() - 1);
    }
    List<RelScanCandidate> relCandidates = relScans(extend);
    // A property no scanned table stores reads as null in all of them (native INVALID_COLUMN_ID):
    // a relationship value's type keeps the tables label pruning removed.
    Map<Integer, VectorLayout> absentLayouts = new HashMap<>();
    for (int i = 0; i < stored.size(); i++) {
      if (!storedByAny(relCandidates, stored.get(i))) {
        absentLayouts.put(1 + i, VectorLayouts.of(stored.get(i).type()));
      }
    }
    List<ScanRelTable.RelScan> scans = new ArrayList<>();
    for (RelScanCandidate candidate : relCandidates) {
      List<Integer> columns = new ArrayList<>();
      columns.add(0);
      for (PropertyExpression property : stored) {
        if (property.isDirection()) {
          throw new PlannerInvariantException(
              "the direction of " + extend.rel().render() + " is not the extend's last property");
        }
        int column = relColumn(candidate.table(), property);
        columns.add(column < 0 ? RelTableSource.ABSENT_COLUMN_ID : column);
      }
      // Native DirectionInfo::needFlip: the edge is stored against the pattern's direction.
      boolean flipped =
          extend.extendFromSource()
              ? candidate.direction() == RelDirection.BWD
              : candidate.direction() == RelDirection.FWD;
      scans.add(
          new ScanRelTable.RelScan(
              candidate.table(),
              candidate.direction(),
              candidate.boundTableId(),
              columns,
              null,
              !writesDirection
                  ? ScanRelTable.DirectionOutput.NONE
                  : flipped
                      ? ScanRelTable.DirectionOutput.FLIPPED
                      : ScanRelTable.DirectionOutput.STORED,
              absentLayouts));
    }
    List<ScanPredicates.Candidate> candidates = scanPredicates.getOrDefault(extend, List.of());
    // A degree count reads list lengths only; an owned predicate needs the decoded rows.
    boolean degreesOnly =
        candidates.isEmpty()
            && extend.alternatives().stream()
                .anyMatch(
                    alternative ->
                        alternative instanceof PhysicalAlternative.DegreeCountCandidate
                            || alternative instanceof PhysicalAlternative.DegreeColumnCandidate);
    DataPos degreeColumn = null;
    for (PhysicalAlternative alternative : extend.alternatives()) {
      if (degreesOnly
          && !flattensBound
          && alternative instanceof PhysicalAlternative.DegreeColumnCandidate column) {
        degreeColumn = layout.position(column.degree());
      }
    }
    if (degreeColumn == null
        && extend.alternatives().stream()
            .anyMatch(PhysicalAlternative.DegreeColumnCandidate.class::isInstance)) {
      throw new PlannerInvariantException(
          "extend " + extend.rel().variableName() + " cannot write its degree column");
    }
    scans =
        degreesOnly || writesDirection ? scans : withTemporalAdjacency(extend, scans, candidates);
    boolean splitsLists =
        !degreesOnly
            && plan != null
            && plan.estimatedCardinality(extend) >= LIST_SPLIT_MIN_ESTIMATE
            && scans.stream().allMatch(scan -> scan.adjacency() == null);
    ScanRelTable physical =
        register(
            new ScanRelTable(
                nextId(),
                child,
                extend.rel().variableName(),
                extend.direction().name(),
                scans,
                boundPos,
                chunk,
                PipelineLayout.groupsInScope(extend.schema()),
                candidates,
                flattensBound,
                layout.flatChunks(extend.schema()),
                storage.temporalAdjacency(),
                splitsLists,
                degreesOnly,
                degreeColumn,
                predicateOnlySlots(
                    extend, extend.properties(), ScanRelTable.ownedPredicates(scans, candidates))));
    for (ScanPredicates.Candidate owned : physical.scanPredicates().ordered()) {
      ownedFilters.add(candidateFilters.get(owned));
    }
    mappedTargets.put(extend, physical);
    return physical;
  }

  /**
   * A to-one extension ({@link PhysicalAlternative.ToOneCandidate}): the plain scans of {@link
   * #extend}, writing the neighbour's internal ID and the relationship's properties into their
   * positions in the bound group. It owns no predicate (its filters stay above it), reads no
   * temporal adjacency and splits no list.
   */
  private PhysicalOperator toOneExtend(LogicalOperator.Extend extend, PipelineLayout layout) {
    DataPos boundPos = layout.position(extend.boundNode().internalId());
    PhysicalOperator child = build(extend.child(), layout);
    List<DataPos> outputs = new ArrayList<>();
    outputs.add(layout.position(extend.nbrNode().internalId()));
    for (PropertyExpression property : extend.properties()) {
      outputs.add(layout.position(property));
    }
    List<ScanRelTable.RelScan> scans = new ArrayList<>();
    for (RelScanCandidate candidate : relScans(extend)) {
      List<Integer> columns = new ArrayList<>();
      columns.add(0);
      for (PropertyExpression property : extend.properties()) {
        int column = relColumn(candidate.table(), property);
        columns.add(column < 0 ? RelTableSource.ABSENT_COLUMN_ID : column);
      }
      Map<Integer, VectorLayout> absentLayouts = new HashMap<>();
      for (int i = 0; i < extend.properties().size(); i++) {
        absentLayouts.put(1 + i, VectorLayouts.of(extend.properties().get(i).type()));
      }
      scans.add(
          new ScanRelTable.RelScan(
              candidate.table(),
              candidate.direction(),
              candidate.boundTableId(),
              columns,
              null,
              ScanRelTable.DirectionOutput.NONE,
              absentLayouts));
    }
    ScanRelTable physical =
        register(
            new ScanRelTable(
                nextId(),
                child,
                extend.rel().variableName(),
                extend.direction().name(),
                scans,
                boundPos,
                boundPos.chunkPosition(),
                PipelineLayout.groupsInScope(extend.schema()),
                List.of(),
                false,
                layout.flatChunks(extend.schema()),
                storage.temporalAdjacency(),
                false,
                false,
                null,
                Set.of(),
                outputs));
    mappedTargets.put(extend, physical);
    return physical;
  }

  /**
   * The smallest estimated output of an extend that may expand list slices of heavy node-scan
   * ranges ({@link ScanRelTable#splitsLists}): below it the pre-pass over heavy ranges' list
   * lengths and the replicas' morsels cost more than the expansion they could spread.
   */
  static final long LIST_SPLIT_MIN_ESTIMATE = 1L << 15;

  /**
   * The largest estimated pass fraction of an owned window that plans a temporal adjacency,
   * measured by an AWS gate: windows of 0.5 % of the edges win, windows of 10 % and more lose. It
   * matches the per-node rule of {@code TemporalAdjacencyWindow}.
   */
  static final double TEMPORAL_ADJACENCY_MAX_PASS_FRACTION = 1.0 / 32;

  /**
   * One owned ordered comparison of a relationship property with a literal or a parameter, the
   * candidate it is, and its side of the window.
   */
  private record WindowSide(
      PropertyExpression property,
      ScanPredicates.Candidate candidate,
      TemporalAdjacencyBounds literal,
      ScanRelTable.ParameterBound parameter) {}

  /**
   * {@code scans} with a temporal adjacency planned: with temporal adjacency {@code AUTO} or {@code
   * EAGER}, the owned conjuncts of the extend include an error-free ordered comparison of one
   * relationship property of type {@code INT64}, {@code INT32}, {@code DATE} or a timestamp type
   * with a literal or parameter of that type, and the estimated pass fraction of that property's
   * conjuncts is at most {@link #TEMPORAL_ADJACENCY_MAX_PASS_FRACTION}, or a bound is a parameter,
   * or no estimate exists. Every such conjunct of the chosen property narrows the window, which is
   * the tightest of their bounds. Each scan of a table that stores the property with that type in
   * its direction reads through the adjacency; the others read every edge. The conjuncts stay owned
   * predicates, so no row changes. With several eligible properties, the one with the smallest
   * estimate wins.
   */
  private List<ScanRelTable.RelScan> withTemporalAdjacency(
      LogicalOperator.Extend extend,
      List<ScanRelTable.RelScan> scans,
      List<ScanPredicates.Candidate> candidates) {
    if (!storage.plansTemporalAdjacency() || candidates.isEmpty()) {
      return scans;
    }
    Map<String, List<WindowSide>> byProperty = new LinkedHashMap<>();
    for (ScanPredicates.Candidate owned : ScanRelTable.ownedPredicates(scans, candidates)) {
      WindowSide side = windowSide(candidateFilters.get(owned).predicate(), owned, extend);
      if (side != null) {
        byProperty
            .computeIfAbsent(side.property().uniqueName(), ignored -> new ArrayList<>())
            .add(side);
      }
    }
    List<WindowSide> chosen = null;
    double chosenFraction = Double.POSITIVE_INFINITY;
    for (List<WindowSide> sides : byProperty.values()) {
      double fraction = Double.NaN;
      boolean parameter = false;
      for (WindowSide side : sides) {
        parameter |= side.parameter() != null;
        double estimate = side.candidate().passFraction();
        if (!Double.isNaN(estimate)) {
          fraction = Double.isNaN(fraction) ? estimate : Math.min(fraction, estimate);
        }
      }
      if (!parameter
          && !Double.isNaN(fraction)
          && fraction > TEMPORAL_ADJACENCY_MAX_PASS_FRACTION) {
        continue;
      }
      double rank = Double.isNaN(fraction) ? Double.MAX_VALUE : fraction;
      if (chosen == null || rank < chosenFraction) {
        chosen = sides;
        chosenFraction = rank;
      }
    }
    if (chosen == null) {
      return scans;
    }
    TemporalAdjacencyBounds bounds = TemporalAdjacencyBounds.ALL;
    List<ScanRelTable.ParameterBound> parameters = new ArrayList<>();
    for (WindowSide side : chosen) {
      if (side.parameter() != null) {
        parameters.add(side.parameter());
      } else {
        bounds = bounds.intersect(side.literal());
      }
    }
    PropertyExpression property = chosen.getFirst().property();
    List<ScanRelTable.RelScan> planned = new ArrayList<>(scans.size());
    for (ScanRelTable.RelScan scan : scans) {
      RelTableSource table = scan.table();
      int column = relColumn(table, property);
      if (column < 2
          || !table.stores(scan.direction())
          || table.columnType(column).type().id() != property.type().id()) {
        planned.add(scan);
        continue;
      }
      planned.add(
          scan.withAdjacency(
              new ScanRelTable.AdjacencyPlan(
                  new TemporalAdjacencyKey(table.relTableId(), scan.direction(), column),
                  bounds,
                  parameters)));
    }
    return planned;
  }

  /**
   * {@code predicate} as one side of a temporal adjacency window over a property of {@code
   * extend}'s projection, or {@code null}: an error-free {@code <}, {@code <=}, {@code >} or {@code
   * >=} of the property (on either side; an {@code INT32} property may be widened to {@code INT64})
   * with a non-null literal or a parameter of exactly the compared type, so the window compares the
   * column's own physical values.
   */
  private static WindowSide windowSide(
      BoundExpression predicate,
      ScanPredicates.Candidate candidate,
      LogicalOperator.Extend extend) {
    PredicateForms.OrderedComparison comparison = PredicateForms.orderedComparison(predicate);
    if (comparison == null || !PredicateForms.errorFree(predicate)) {
      return null;
    }
    BoundExpression left = predicate.children().get(0);
    BoundExpression right = predicate.children().get(1);
    if (windowProperty(right) != null && windowProperty(left) == null) {
      BoundExpression swap = left;
      left = right;
      right = swap;
      comparison = comparison.mirrored();
    }
    PropertyExpression property = windowProperty(left);
    if (property == null
        || property.isInternalId()
        || indexOf(extend.properties(), property) < 0
        || TemporalAdjacencyStore.valueWidth(property.type().id()) == 0) {
      return null;
    }
    // The compared type: the property's own, or INT64 for a widened INT32 property.
    LogicalTypeId type = left.type().id();
    if (right.type().id() != type) {
      return null;
    }
    boolean lower =
        comparison == PredicateForms.OrderedComparison.GREATER_THAN
            || comparison == PredicateForms.OrderedComparison.GREATER_THAN_EQUALS;
    boolean inclusive =
        comparison == PredicateForms.OrderedComparison.GREATER_THAN_EQUALS
            || comparison == PredicateForms.OrderedComparison.LESS_THAN_EQUALS;
    if (right instanceof BoundExpression.ParameterExpression parameter) {
      return new WindowSide(
          property,
          candidate,
          null,
          new ScanRelTable.ParameterBound(
              parameter.index(), sourceOf(parameter), lower, inclusive));
    }
    if (!(right instanceof LiteralExpression literal)) {
      return null;
    }
    Long value = physicalValue(literal.value(), type);
    if (value == null) {
      return null;
    }
    TemporalAdjacencyBounds window =
        lower
            ? TemporalAdjacencyBounds.of(true, value, inclusive, false, 0, false)
            : TemporalAdjacencyBounds.of(false, 0, false, true, value, inclusive);
    return new WindowSide(property, candidate, window, null);
  }

  /**
   * The property {@code operand} compares by its stored physical value: a property, or an {@code
   * INT32} property cast to {@code INT64}, which widens exactly and keeps the order; else {@code
   * null}.
   */
  private static PropertyExpression windowProperty(BoundExpression operand) {
    if (operand instanceof PropertyExpression property) {
      return property;
    }
    if (operand instanceof ScalarFunctionExpression function
        && PredicateForms.isFunctionCall(function)
        && function.children().size() == 1
        && function.overload().name().startsWith("CAST")
        && function.type().id() == LogicalTypeId.INT64
        && function.children().getFirst() instanceof PropertyExpression property
        && property.type().id() == LogicalTypeId.INT32) {
      return property;
    }
    return null;
  }

  /**
   * The physical value of a literal of the temporal adjacency type {@code type}: the integer, the
   * date's days, or the timestamp's stored count in its own unit; {@code null} for a null literal
   * or a value of another type.
   */
  private static Long physicalValue(BoundValue value, LogicalTypeId type) {
    return switch (value) {
      case BoundValue.IntegerValue integer
          when type == LogicalTypeId.INT64 || type == LogicalTypeId.INT32 ->
          integer.value();
      case BoundValue.DateValue date when type == LogicalTypeId.DATE -> (long) date.days();
      case BoundValue.TimestampValue timestamp when timestamp.type() == type -> timestamp.value();
      case BoundValue.IntegerValue _,
          BoundValue.Int128Value _,
          BoundValue.Uint128Value _,
          BoundValue.DecimalValue _,
          BoundValue.DoubleValue _,
          BoundValue.FloatValue _,
          BoundValue.DateValue _,
          BoundValue.StringValue _,
          BoundValue.TimestampValue _,
          BoundValue.IntervalValue _,
          BoundValue.NullValue _,
          BoundValue.BooleanValue _,
          BoundValue.BlobValue _,
          BoundValue.UuidValue _,
          BoundValue.StringListValue _,
          BoundValue.ListValue _ ->
          null;
    };
  }

  private static SourceRef sourceOf(BoundExpression expression) {
    return new SourceRef(
        expression.spanStartOffset(),
        expression.spanEndOffset(),
        expression.spanLine(),
        expression.spanColumn(),
        expression.render());
  }

  /**
   * Native {@code mapRecursiveExtend}: the iterative sink alone in its pipeline, then a
   * factorized-table scan as the probe pipeline's source. The node-predicate child is a pipeline of
   * its own feeding the path-node mask; the sink's output group must be slots 0, 1, 2 of one chunk
   * (bound ID, neighbor ID, length).
   */
  private PhysicalOperator recursiveExtend(
      LogicalOperator.RecursiveExtend recursive, PipelineLayout layout) {
    PreparedRecursive prepared = preparedRecursive.get(recursive);
    if (prepared == null) {
      throw new PlannerInvariantException(
          "RECURSIVE_EXTEND " + recursive.printExpressions() + " was not prepared");
    }
    DataPos bound = layout.position(recursive.boundNode().internalId());
    DataPos neighbor = layout.position(recursive.nbrNode().internalId());
    DataPos length = layout.position(recursive.recursive().length());
    if (bound.vectorPosition() != 0
        || neighbor.vectorPosition() != 1
        || length.vectorPosition() != 2
        || bound.chunkPosition() != neighbor.chunkPosition()
        || bound.chunkPosition() != length.chunkPosition()) {
      throw new PlannerInvariantException(
          "RECURSIVE_EXTEND output is not the first three slots of one chunk");
    }
    if (recursive.trackPath()) {
      DataPos nodeIds = layout.position(recursive.pathNodeIds());
      DataPos relIds = layout.position(recursive.pathRelIds());
      if (nodeIds.vectorPosition() != 3
          || relIds.vectorPosition() != 4
          || nodeIds.chunkPosition() != bound.chunkPosition()
          || relIds.chunkPosition() != bound.chunkPosition()) {
        throw new PlannerInvariantException(
            "RECURSIVE_EXTEND path element IDs are not slots 3 and 4 of its chunk");
      }
    }
    if (recursive.recursive().cost().isPresent()) {
      DataPos cost = layout.position(recursive.recursive().cost().get());
      if (cost.vectorPosition() != (recursive.trackPath() ? 5 : 3)
          || cost.chunkPosition() != bound.chunkPosition()) {
        throw new PlannerInvariantException(
            "RECURSIVE_EXTEND cost is not the last slot of its chunk");
      }
    }
    // Elements are reported left to right in the pattern; a search from the right node reverses.
    boolean reversePath =
        recursive.trackPath()
            && !recursive.rel().leftNodeName().equals(recursive.boundNode().uniqueName());
    boolean weighted = recursive.walkRows() == WalkRows.WEIGHTED;
    List<String> names = prepared.names();
    List<VectorLayout> layouts = prepared.layouts();
    if (weighted) {
      // The walk count is a stored column the scan turns into multiplicity, never an output.
      names = new ArrayList<>(names);
      names.add("_WALKS");
      layouts = new ArrayList<>(layouts);
      layouts.add(VectorLayout.fixedWidth(8, false));
    }
    RecursiveExtend physical =
        register(
            new RecursiveExtend(
                nextId(),
                prepared.graph(),
                prepared.nodeTables(),
                prepared.boundTableIds(),
                prepared.outputTableIds(),
                prepared.lowerBound(),
                prepared.upperBound(),
                recursive.limit().isPresent() ? recursive.limit().getAsLong() : Long.MAX_VALUE,
                prepared.recording(),
                false,
                recursive.inputNodeMasked(),
                recursive.outputNodeMasked(),
                prepared.emptyPattern(),
                recursive.trackPath(),
                reversePath,
                prepared.semantic(),
                prepared.stepPredicates(),
                names,
                layouts,
                prepared.description()
                    + switch (recursive.walkRows()) {
                      case EVERY_WALK -> "";
                      case DISTINCT -> " distinct-walks";
                      case WEIGHTED -> " weighted-walks";
                    },
                prepared.timeRespecting(),
                prepared.shortest(),
                recursive.walkRows(),
                prepared.reversedGraph()));
    mappedTargets.put(recursive, physical);
    sinkLayouts.put(physical, layout);
    if (recursive.nodePredicateChild().isPresent()) {
      LogicalOperator child = recursive.nodePredicateChild().get();
      PipelineLayout childLayout = new PipelineLayout(child.schema());
      PhysicalOperator childSink = build(child, childLayout);
      iterativeDependencies.put(physical, childSink);
    }
    int[] scope = PipelineLayout.groupsInScope(recursive.schema());
    return register(
        weighted
            ? FactorizedTableScan.weighted(nextId(), physical, bound.chunkPosition(), scope)
            : new FactorizedTableScan(nextId(), physical, bound.chunkPosition(), scope));
  }

  /**
   * The storage of a count chain's hops, checked before anything is constructed: every relationship
   * table exists and stores the direction its hop reads.
   */
  private List<CountChainRuntime.Hop> physicalHops(
      List<CountChainHop> hops, SupportEntry contract) {
    List<CountChainRuntime.Hop> result = new ArrayList<>();
    for (CountChainHop hop : hops) {
      RelTableSource table = relTable(hop.relTableId(), contract);
      RelDirection direction =
          hop.direction() == ExtendDirection.FWD ? RelDirection.FWD : RelDirection.BWD;
      requireDirection(table, direction, contract);
      result.add(
          new CountChainRuntime.Hop(
              table,
              direction,
              nodeTable(hop.fromTableId(), contract),
              nodeTable(hop.toTableId(), contract)));
    }
    return List.copyOf(result);
  }

  private RelTableSource relTable(long relTableId, SupportEntry contract) {
    for (List<RelTableSource> group : storage.relTables().values()) {
      for (RelTableSource table : group) {
        if (table.relTableId() == relTableId) {
          return table;
        }
      }
    }
    throw Placeholder.fail(contract, "no opened relationship table with ID " + relTableId);
  }

  private NodeTableSource nodeTable(long tableId, SupportEntry contract) {
    NodeTableSource table = storage.nodeTables().get(tableId);
    if (table == null) {
      throw Placeholder.fail(contract, "no opened node table with ID " + tableId);
    }
    return table;
  }

  private static void requireDirection(
      RelTableSource table, RelDirection direction, SupportEntry contract) {
    if (!table.stores(direction)) {
      throw Placeholder.fail(
          contract,
          table.tableName() + " does not store the " + direction.lowerName() + " direction");
    }
  }

  /**
   * Native {@code mapCountExtendChain}: the chain operator as an iterative sink in a pipeline of
   * its own, and a factorized-table scan of its one row as the next pipeline's source.
   */
  private PhysicalOperator countExtendChain(
      LogicalOperator.CountExtendChain chain, PipelineLayout layout) {
    StringBuilder description = new StringBuilder("count extend chain Tables: ");
    for (CountChainHop hop : chain.hops()) {
      description.append(hop.relName()).append(", ");
    }
    description.append("Hops: ").append(chain.hops().size());
    int[] fromNodes = null;
    boolean[] optional = null;
    if (!chain.isChain()) {
      fromNodes = new int[chain.fromNodes().size()];
      optional = new boolean[fromNodes.length];
      for (int k = 0; k < fromNodes.length; k++) {
        fromNodes[k] = chain.fromNodes().get(k);
        optional[k] = chain.optional().get(k);
      }
      description.append(", tree from nodes ").append(chain.fromNodes());
      if (chain.optional().contains(true)) {
        description.append(", optional ").append(chain.optional());
      }
    }
    if (chain.unequalEnds()) {
      description.append(", unequal nodes 0 and ").append(chain.unequalEndsSpan());
    }
    CountExtendChain physical =
        register(
            new CountExtendChain(
                nextId(),
                preparedHops.get(chain),
                fromNodes,
                optional,
                chain.unequalEndsSpan(),
                VectorLayouts.of(chain.countExpression()),
                chain.countExpression().uniqueName(),
                description.toString()));
    return countScan(physical, chain, chain.countExpression(), layout);
  }

  /**
   * The storage of a relationship-table count, checked before anything is constructed: per
   * relationship table, a hop from its bound-side node table in the count's direction.
   */
  private List<CountChainRuntime.Hop> relTableHops(LogicalOperator.CountRelTable count) {
    SupportEntry contract = ProcessorContracts.COUNT_REL_TABLE;
    boolean forward = count.direction() == ExtendDirection.FWD;
    RelDirection direction = forward ? RelDirection.FWD : RelDirection.BWD;
    List<CountChainRuntime.Hop> result = new ArrayList<>();
    for (long relTableId : count.relTableIds()) {
      RelTableSource table = relTable(relTableId, contract);
      requireDirection(table, direction, contract);
      long from = forward ? table.srcTableId() : table.dstTableId();
      long to = forward ? table.dstTableId() : table.srcTableId();
      result.add(
          new CountChainRuntime.Hop(
              table, direction, nodeTable(from, contract), nodeTable(to, contract)));
    }
    return List.copyOf(result);
  }

  /**
   * Native {@code mapCountRelTable}: the count as an iterative sink in a pipeline of its own, and a
   * factorized-table scan of its one row as the next pipeline's source, as {@link
   * #countExtendChain} wires it.
   */
  private PhysicalOperator countRelTable(
      LogicalOperator.CountRelTable count, PipelineLayout layout) {
    CountRelTable physical =
        register(
            new CountRelTable(
                nextId(),
                preparedHops.get(count),
                VectorLayouts.of(count.countExpression()),
                count.countExpression().uniqueName(),
                "count rel table Tables: " + count.rel().render()));
    return countScan(physical, count, count.countExpression(), layout);
  }

  /** Native {@code mapCountAntiEdgeChain}, wired as {@link #countExtendChain}. */
  private PhysicalOperator countAntiEdgeChain(
      LogicalOperator.CountAntiEdgeChain chain, PipelineLayout layout) {
    CountAntiEdgeChain physical =
        register(
            new CountAntiEdgeChain(
                nextId(),
                relTable(chain.antiRelTableId(), ProcessorContracts.COUNT_ANTI_EDGE_CHAIN),
                nodeTable(chain.midTableId(), ProcessorContracts.COUNT_ANTI_EDGE_CHAIN),
                chain.n0Direction(),
                chain.n2Direction(),
                chain.antiDirection(),
                preparedHops.get(chain),
                VectorLayouts.of(chain.countExpression()),
                chain.countExpression().uniqueName(),
                "count anti-edge chain Anti-edge rel: "
                    + chain.antiRelName()
                    + ", suffix hops: "
                    + chain.suffixHops().size()));
    return countScan(physical, chain, chain.countExpression(), layout);
  }

  private PhysicalOperator countScan(
      RowBufferSource physical,
      LogicalOperator chain,
      BoundExpression count,
      PipelineLayout layout) {
    DataPos position = layout.position(count);
    if (position.vectorPosition() != 0) {
      throw new PlannerInvariantException(
          chain.type() + " count is not the first slot of its chunk");
    }
    sinkLayouts.put(physical.producer(), layout);
    int chunk = position.chunkPosition();
    return register(
        new FactorizedTableScan(
            nextId(),
            physical,
            new int[] {chunk},
            new int[] {chunk},
            PipelineLayout.groupsInScope(chain.schema()),
            new int[] {0},
            false,
            null));
  }

  /**
   * Checks what binding and planning guarantee for a path-property probe: elements whose every
   * property has an execution layout.
   */
  private static void requirePathProbe(LogicalOperator.PathPropertyProbe probe) {
    RecursiveInfo info = probe.recursive();
    if (!VectorLayouts.of(info.valueType()).isSupported()) {
      throw Placeholder.fail(
          ProcessorContracts.RECURSIVE_EXTEND,
          "path value " + probe.rel().render() + " of type " + info.valueType());
    }
  }

  /**
   * Native {@code mapPathPropertyProbe}: the tracking extend's pipeline input, each build side in
   * its own pipeline ending in an ID-keyed {@link HashJoinBuild} with the value's properties as
   * flat payloads, then the probe, which takes the ID after the build sinks.
   */
  private PhysicalOperator pathPropertyProbe(
      LogicalOperator.PathPropertyProbe probe, PipelineLayout layout) {
    LogicalOperator.RecursiveExtend extend = (LogicalOperator.RecursiveExtend) probe.child();
    RecursiveInfo info = probe.recursive();
    PhysicalOperator input = build(extend, layout);
    PipelineLayout nodeLayout =
        probe.nodeBuild().map(b -> new PipelineLayout(b.schema())).orElse(null);
    PhysicalOperator nodeTop =
        probe.nodeBuild().isPresent() ? build(probe.nodeBuild().get(), nodeLayout) : null;
    PipelineLayout relLayout =
        probe.relBuild().map(b -> new PipelineLayout(b.schema())).orElse(null);
    PhysicalOperator relTop =
        probe.relBuild().isPresent() ? build(probe.relBuild().get(), relLayout) : null;
    boolean masked = !probe.pathMaskTables().isEmpty();
    int probeId =
        nextId() + (nodeTop == null ? 0 : 1) + (relTop == null ? 0 : 1) + (masked ? 2 : 0);
    HashJoinBuild nodeSink =
        nodeTop == null
            ? null
            : pathBuildSink(
                probeId, nodeTop, nodeLayout, info.node().internalId(), info.nodeProperties());
    // An undirected pattern's relationship payloads end with each one's stored source node ID.
    List<PropertyExpression> relPayloads = new ArrayList<>(info.relProperties());
    probe.relSource().ifPresent(relPayloads::add);
    HashJoinBuild relSink =
        relTop == null
            ? null
            : pathBuildSink(probeId, relTop, relLayout, info.rel().internalId(), relPayloads);
    SemiMasker pathMask = masked ? pathMask(probe, extend, layout) : null;
    if (nextId() != probeId) {
      throw new IllegalStateException("PATH_PROPERTY_PROBE would not take ID " + probeId);
    }
    PathPropertyProbe.ElementSpec nodes =
        elementSpec(info.nodeValueType(), 0, 1, info.nodeProperties().size(), nodeLabels(info));
    PathPropertyProbe.ElementSpec rels =
        elementSpec(info.relValueType(), 3, 2, info.relProperties().size(), relLabels(info));
    return register(
        new PathPropertyProbe(
            probeId,
            input,
            nodeSink,
            relSink,
            pathMask,
            layout.position(extend.boundNode().internalId()),
            layout.position(extend.nbrNode().internalId()),
            layout.position(extend.pathNodeIds()),
            layout.position(extend.pathRelIds()),
            layout.position(probe.rel()),
            VectorLayouts.of(info.valueType()),
            probe.extendFromLeft(),
            probe.rel().srcNodeName().equals(probe.rel().leftNodeName()),
            probe.relSource().isPresent() ? info.relProperties().size() : -1,
            nodes,
            rels,
            probe.rel().render(),
            PipelineLayout.groupsInScope(probe.schema())));
  }

  /**
   * Native {@code mapPathPropertyProbe}'s mask pipeline: a second scan of the extend's result
   * feeding a node-ID-list masker, which marks each row's path node IDs and its bound and neighbour
   * IDs in the masks of the build sides' scans of the recursive node and of the relationship build
   * side's extension, whose neighbours it filters. The targets are mapped already; the masker ends
   * its pipeline.
   */
  private SemiMasker pathMask(
      LogicalOperator.PathPropertyProbe probe,
      LogicalOperator.RecursiveExtend extend,
      PipelineLayout layout) {
    if (extend.walkRows() == WalkRows.WEIGHTED) {
      throw new PlannerInvariantException(
          "PATH_PROPERTY_PROBE path mask over a weighted-walk extend " + extend.printExpressions());
    }
    List<Integer> targetIds = new ArrayList<>();
    for (LogicalOperator.ScanNodeTable target : probe.pathMaskTargets()) {
      PhysicalOperator scan = mappedTargets.get(target);
      if (scan == null) {
        throw new PlannerInvariantException(
            "PATH_PROPERTY_PROBE path mask target " + target.printExpressions() + " is not mapped");
      }
      targetIds.add(scan.id());
    }
    for (LogicalOperator.Extend relExtend : probe.pathMaskExtends()) {
      if (!(mappedTargets.get(relExtend) instanceof ScanRelTable scan)) {
        throw new PlannerInvariantException(
            "PATH_PROPERTY_PROBE path mask extension "
                + relExtend.printExpressions()
                + " is not mapped to a relationship scan");
      }
      targetIds.add(scan.id());
    }
    DataPos bound = layout.position(extend.boundNode().internalId());
    RowBufferSource extendSink = (RowBufferSource) mappedTargets.get(extend);
    FactorizedTableScan scan =
        register(
            new FactorizedTableScan(
                nextId(),
                extendSink,
                bound.chunkPosition(),
                PipelineLayout.groupsInScope(extend.schema())));
    long[] tableIds = new long[probe.pathMaskTables().size()];
    long[] cardinalities = new long[tableIds.length];
    for (int t = 0; t < tableIds.length; t++) {
      tableIds[t] = probe.pathMaskTables().get(t);
      cardinalities[t] = storage.nodeTable(tableIds[t]).cardinality();
    }
    SemiMasker masker =
        register(
            SemiMasker.nodeIdList(
                nextId(),
                scan,
                extend.pathNodeIds().render(),
                layout.position(extend.pathNodeIds()),
                bound,
                layout.position(extend.nbrNode().internalId()),
                tableIds,
                cardinalities,
                targetIds,
                SipDirection.PROBE_TO_BUILD.name(),
                PipelineLayout.groupsInScope(extend.schema())));
    sinkLayouts.put(masker, layout);
    return masker;
  }

  /** An ID-keyed build sink over {@code top} with {@code properties} as flat payloads. */
  private HashJoinBuild pathBuildSink(
      int probeId,
      PhysicalOperator top,
      PipelineLayout buildLayout,
      PropertyExpression key,
      List<PropertyExpression> properties) {
    List<String> payloadNames = new ArrayList<>();
    List<DataPos> payloads = new ArrayList<>();
    List<VectorLayout> payloadLayouts = new ArrayList<>();
    for (PropertyExpression property : properties) {
      payloadNames.add(property.render());
      payloads.add(buildLayout.position(property));
      payloadLayouts.add(VectorLayouts.of(property.type()));
    }
    HashJoinBuild sink =
        register(
            new HashJoinBuild(
                nextId(),
                probeId,
                top,
                List.of(key.render()),
                List.of(buildLayout.position(key)),
                payloadNames,
                payloads,
                payloadLayouts,
                List.of(),
                List.of(),
                buildLayout.descriptor(),
                true,
                HashTable.NO_ROW_LIMIT));
    sinkLayouts.put(sink, buildLayout);
    return sink;
  }

  /**
   * The element facts of a path value's {@code _NODES} or {@code _RELS} element: the property
   * fields after the base fields read payload columns 0, 1, … in order.
   */
  private static PathPropertyProbe.ElementSpec elementSpec(
      LogicalType element, int idField, int labelField, int properties, LabelTable labels) {
    int fields = ((LogicalType.StructTypeInfo) element.extraTypeInfo()).fields().size();
    int[] columns = new int[fields];
    java.util.Arrays.fill(columns, -1);
    for (int i = 0; i < properties; i++) {
      columns[fields - properties + i] = i;
    }
    return new PathPropertyProbe.ElementSpec(
        idField, labelField, columns, labels.tableIds(), labels.labels());
  }

  /** Labels indexed by table ID: a node table's name, or a relationship table's group name. */
  private record LabelTable(long[] tableIds, byte[][] labels) {}

  private static LabelTable nodeLabels(RecursiveInfo info) {
    List<CatalogEntry> entries = info.node().entries();
    long[] ids = new long[entries.size()];
    byte[][] labels = new byte[entries.size()][];
    for (int i = 0; i < ids.length; i++) {
      ids[i] = entries.get(i).oid().value();
      labels[i] = entries.get(i).name().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    return new LabelTable(ids, labels);
  }

  private static LabelTable relLabels(RecursiveInfo info) {
    List<Long> ids = new ArrayList<>();
    List<byte[]> labels = new ArrayList<>();
    for (CatalogEntry entry : info.rel().entries()) {
      for (CatalogEntry.RelTableInfo table :
          ((CatalogEntry.RelGroupPayload) entry.payload()).relTableInfos()) {
        ids.add(table.relTableOid());
        labels.add(entry.name().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
    }
    return new LabelTable(
        ids.stream().mapToLong(Long::longValue).toArray(), labels.toArray(new byte[0][]));
  }

  /**
   * Native {@code mapHashJoin}: the side receiving masks first, then the build sink over the build
   * side's own pipeline layout, then the probe operator in the current pipeline.
   */
  private PhysicalOperator hashJoin(LogicalOperator.HashJoin join, PipelineLayout layout) {
    Schema buildSchema = join.build().schema();
    Schema output = join.schema();
    PipelineLayout buildLayout = new PipelineLayout(buildSchema);
    PhysicalOperator probeTop;
    PhysicalOperator buildTop;
    if (join.sipInfo().dependency() == SipDependency.PROBE_DEPENDS_ON_BUILD) {
      buildTop = build(join.build(), buildLayout);
      probeTop = build(join.probe(), layout);
    } else {
      probeTop = build(join.probe(), layout);
      buildTop = build(join.build(), buildLayout);
    }
    JoinShape shape = JoinShape.of(join);
    List<String> keyNames = new ArrayList<>();
    List<DataPos> buildKeys = new ArrayList<>();
    List<DataPos> probeKeys = new ArrayList<>();
    List<LogicalType> keyTypes = new ArrayList<>();
    // Native order: value conditions, then node IDs; the first key's group holds a mark.
    for (JoinCondition condition : join.conditions()) {
      BoundExpression key = condition.probeKey();
      keyNames.add(key.render());
      buildKeys.add(buildLayout.position(condition.buildKey()));
      probeKeys.add(layout.position(key));
      keyTypes.add(key.type());
      FactorizationGroup group = output.group(output.groupPos(key));
      if (!shape.unflatKey() && !group.flat() && !group.singleState()) {
        throw new PlannerInvariantException(
            "HASH_JOIN key " + key.render() + " must be flat on the probe side");
      }
    }
    boolean valueKeys = !join.valueConditions().isEmpty();
    List<String> payloadNames = new ArrayList<>();
    List<DataPos> buildPayloads = new ArrayList<>();
    List<VectorLayout> payloadLayouts = new ArrayList<>();
    List<DataPos> payloadOutputs = new ArrayList<>();
    int flatGroupChunk = -1;
    // The join's own groups follow the probe's in the output schema.
    int probeGroups = join.probe().schema().groups().size();
    for (BoundExpression payload : shape.flatPayloads()) {
      payloadNames.add(payload.render());
      buildPayloads.add(buildLayout.position(payload));
      payloadLayouts.add(VectorLayouts.of(payload));
      DataPos target = layout.position(payload);
      payloadOutputs.add(target);
      if (shape.otherFlatPayloads().contains(payload) || output.groupPos(payload) >= probeGroups) {
        if (flatGroupChunk >= 0 && flatGroupChunk != target.chunkPosition()) {
          throw new PlannerInvariantException("HASH_JOIN flat build payloads span two groups");
        }
        flatGroupChunk = target.chunkPosition();
      }
    }
    List<List<DataPos>> buildLists = new ArrayList<>();
    List<List<VectorLayout>> listLayouts = new ArrayList<>();
    List<List<DataPos>> listOutputs = new ArrayList<>();
    for (List<BoundExpression> list : shape.lists()) {
      List<DataPos> positions = new ArrayList<>();
      List<VectorLayout> layouts = new ArrayList<>();
      List<DataPos> targets = new ArrayList<>();
      for (BoundExpression payload : list) {
        positions.add(buildLayout.position(payload));
        layouts.add(VectorLayouts.of(payload));
        DataPos target = layout.position(payload);
        if (!targets.isEmpty() && targets.getFirst().chunkPosition() != target.chunkPosition()) {
          throw new PlannerInvariantException("HASH_JOIN list payloads span two output groups");
        }
        targets.add(target);
      }
      buildLists.add(positions);
      listLayouts.add(layouts);
      listOutputs.add(targets);
    }
    // The probe is registered right after its build sink, so it takes the next ID.
    int buildId = nextId();
    HashJoinBuild buildSink =
        register(
            new HashJoinBuild(
                buildId,
                buildId + 1,
                buildTop,
                keyNames,
                buildKeys,
                payloadNames,
                buildPayloads,
                payloadLayouts,
                buildLists,
                listLayouts,
                buildLayout.descriptor(),
                shape.unflatKey(),
                HashTable.NO_ROW_LIMIT,
                false,
                -1,
                join.weightedBuild() && !shape.unflatKey() && !valueKeys,
                keyTypes));
    sinkLayouts.put(buildSink, buildLayout);
    boolean singleState = flatGroupChunk >= 0 && output.group(flatGroupChunk).singleState();
    if (nextId() != buildId + 1) {
      throw new IllegalStateException("HASH_JOIN probe would not take ID " + (buildId + 1));
    }
    return register(
        new HashJoinProbe(
            buildId + 1,
            probeTop,
            buildSink,
            keyNames,
            probeKeys,
            shape.unflatKey(),
            payloadOutputs,
            listOutputs,
            flatGroupChunk,
            singleState,
            join.batchFlatMatches(),
            join.sipInfo().direction().name(),
            PipelineLayout.groupsInScope(output),
            probeMode(join.joinType()),
            join.mark() == null ? null : layout.position(join.mark())));
  }

  private static HashJoinProbe.Mode probeMode(JoinType type) {
    return switch (type) {
      case INNER -> HashJoinProbe.Mode.INNER;
      case LEFT -> HashJoinProbe.Mode.LEFT;
      case MARK -> HashJoinProbe.Mode.MARK;
      case COUNT -> HashJoinProbe.Mode.COUNT;
    };
  }

  /** Native {@code mapSemiMasker}: the child, then the masker with its mapped targets. */
  private PhysicalOperator semiMasker(LogicalOperator.SemiMasker masker, PipelineLayout layout) {
    PhysicalOperator child = build(masker.child(), layout);
    List<Integer> targetIds = new ArrayList<>();
    for (LogicalOperator target : maskerTargets.get(masker)) {
      PhysicalOperator physical = mappedTargets.get(target);
      if (physical == null) {
        throw SemiMasker.reject(
            "SEMI_MASKER on "
                + masker.key().render()
                + ": target "
                + target.type()
                + " "
                + target.printExpressions()
                + " is not mapped before its masker");
      }
      targetIds.add(physical.id());
    }
    long[] tableIds = new long[masker.nodeTableIds().size()];
    long[] cardinalities = new long[tableIds.length];
    for (int t = 0; t < tableIds.length; t++) {
      tableIds[t] = masker.nodeTableIds().get(t);
      cardinalities[t] = storage.nodeTable(tableIds[t]).cardinality();
    }
    SemiMasker physical =
        register(
            new SemiMasker(
                nextId(),
                child,
                masker.key().render(),
                layout.position(masker.key()),
                tableIds,
                cardinalities,
                targetIds,
                maskerDirections.get(masker),
                masker.targetType(),
                PipelineLayout.groupsInScope(masker.schema())));
    // A masker ending its own subtree, as the node-predicate child's does, is a pipeline sink.
    sinkLayouts.put(physical, layout);
    return physical;
  }

  /**
   * The vector of a flatten's top-k boundary key in its flattened chunk, or -1 without one. The
   * logical flatten guarantees the key is in its group, which is the flattened chunk.
   */
  private static int topKBoundarySlot(LogicalOperator.Flatten flatten, PipelineLayout layout) {
    if (flatten.topKBoundaryKey() == null) {
      return -1;
    }
    DataPos key = layout.position(flatten.topKBoundaryKey());
    if (key.chunkPosition() != flatten.groupPos()) {
      throw new IllegalStateException(
          "top-k boundary key " + flatten.topKBoundaryKey().render() + " outside its flatten");
    }
    return key.vectorPosition();
  }

  private PhysicalOperator projection(
      LogicalOperator.Projection projection, PipelineLayout layout) {
    PhysicalOperator child = build(projection.child(), layout);
    Schema input = projection.child().schema();
    Schema output = projection.schema();
    List<String> names = new ArrayList<>();
    Set<Integer> flatChunks = layout.flatChunks(input);
    List<ExpressionStageRegion.Computed> computed = new ArrayList<>();
    // Items with one unique name (RETURN a AS x, a AS y) are one output vector: it is computed
    // once, and every item reads it.
    Set<String> computedNames = new HashSet<>();
    for (BoundExpression expression : projection.expressions()) {
      names.add(expression.render());
      if (input.groupPos(expression) >= 0
          || materializedBelow(input, expression)
          || !computedNames.add(expression.uniqueName())) {
        continue;
      }
      ExpressionDescription description = ExpressionMapper.map(expression, layout.inputs(input));
      FactorizationGroup group = output.group(output.groupPos(expression));
      boolean flat = group.flat() || group.singleState();
      DataPos target = flat ? layout.moveToOwnedChunk(expression) : layout.position(expression);
      computed.add(new ExpressionStageRegion.Computed(description, target, flat));
    }
    Set<Integer> discarded = new TreeSet<>(input.groupsInScope());
    discarded.removeAll(output.groupsInScope());
    Projection mapped =
        register(
            new Projection(
                nextId(),
                child,
                names,
                computed,
                discarded.stream().mapToInt(Integer::intValue).toArray(),
                PipelineLayout.groupsInScope(output)));
    inputFlatChunks.put(mapped, flatChunks);
    return mapped;
  }

  /**
   * Whether an operator below already wrote {@code expression} into a chunk of {@code input}, out
   * of scope since: an ORDER BY key the next projection dropped (`WITH x ORDER BY x + x RETURN x +
   * x`). Its vector holds the value for the chunk's current rows, so the projection reads it rather
   * than writing the same slot again.
   */
  private static boolean materializedBelow(Schema input, BoundExpression expression) {
    for (int group : input.groupsInScope()) {
      for (BoundExpression existing : input.group(group).expressions()) {
        if (existing.uniqueName().equals(expression.uniqueName())) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Native {@code mapUnionAll}: each arm's columns go into a collector of their own, whose rows a
   * union scan reads in arm order. The arms' columns line up by position with the union's; an
   * internal ID is nullable when it is nullable in any arm.
   */
  private PhysicalOperator union(LogicalOperator.Union union, PipelineLayout layout) {
    // The union's columns, each once; an arm supplies, for each, its own column at the first
    // result position the union column takes, so arms line up by position whatever they repeat.
    List<BoundExpression> columns = union.schema().expressionsInScope();
    int[] firstPosition = new int[columns.size()];
    for (int c = 0; c < columns.size(); c++) {
      firstPosition[c] = union.expressions().indexOf(columns.get(c));
    }
    List<List<BoundExpression>> armColumns = new ArrayList<>();
    for (LogicalOperator arm : union.children()) {
      // An arm's columns are its projection's, under its order, skip and limit operators.
      LogicalOperator top = arm;
      while (!(top instanceof LogicalOperator.Projection) && top.children().size() == 1) {
        top = top.children().getFirst();
      }
      if (!(top instanceof LogicalOperator.Projection projection)
          || projection.expressions().size() != union.expressions().size()) {
        throw new PlannerInvariantException("UNION arm has no projection of the union's width");
      }
      List<BoundExpression> projected = new ArrayList<>();
      for (int c = 0; c < columns.size(); c++) {
        projected.add(projection.expressions().get(firstPosition[c]));
      }
      armColumns.add(projected);
    }
    boolean[] nullable = new boolean[columns.size()];
    List<LogicalType> types = new ArrayList<>();
    List<String> names = new ArrayList<>();
    for (int c = 0; c < columns.size(); c++) {
      types.add(columns.get(c).type());
      names.add(columns.get(c).uniqueName());
      for (List<BoundExpression> arm : armColumns) {
        nullable[c] |= arm.get(c).nullable();
      }
    }
    List<ResultCollector> collectors = new ArrayList<>();
    for (int a = 0; a < union.children().size(); a++) {
      LogicalOperator arm = union.children().get(a);
      PipelineLayout armLayout = new PipelineLayout(arm.schema());
      PhysicalOperator top = build(arm, armLayout);
      List<DataPos> positions = new ArrayList<>();
      TreeSet<Integer> expanded = new TreeSet<>(arm.schema().groupsInScope());
      for (BoundExpression column : armColumns.get(a)) {
        DataPos position = armLayout.position(column);
        positions.add(position);
        expanded.add(position.chunkPosition());
      }
      ResultCollector collector =
          register(
              ResultCollector.unionArm(
                  nextId(),
                  top,
                  names,
                  types,
                  positions,
                  expanded.stream().mapToInt(Integer::intValue).toArray(),
                  armLayout.descriptor(),
                  nullable));
      sinkLayouts.put(collector, armLayout);
      collectors.add(collector);
    }
    DataPos first = layout.position(columns.getFirst());
    for (int c = 0; c < columns.size(); c++) {
      DataPos position = layout.position(columns.get(c));
      if (position.chunkPosition() != first.chunkPosition() || position.vectorPosition() != c) {
        throw new PlannerInvariantException(
            "UNION column " + c + " is not slot " + c + " of its group");
      }
    }
    return register(
        new FactorizedTableScan(
            nextId(),
            collectors,
            first.chunkPosition(),
            PipelineLayout.groupsInScope(union.schema())));
  }

  /**
   * Native {@code mapUnwind}: a list that is not already a column is computed first, into an
   * operator-owned flat chunk, by a projection; the unwind then reads one list per input tuple and
   * writes its elements into the alias's chunk.
   */
  private PhysicalOperator unwind(LogicalOperator.Unwind unwind, PipelineLayout layout) {
    PhysicalOperator child = build(unwind.child(), layout);
    Schema input = unwind.child().schema();
    DataPos list;
    PhysicalOperator top = child;
    if (input.groupPos(unwind.in()) >= 0) {
      list = layout.position(unwind.in());
    } else {
      ExpressionDescription description = ExpressionMapper.map(unwind.in(), layout.inputs(input));
      Set<Integer> flatChunks = layout.flatChunks(input);
      list = layout.moveToOwnedChunk(unwind.in());
      Projection computed =
          register(
              new Projection(
                  nextId(),
                  child,
                  List.of(unwind.in().render()),
                  List.of(new ExpressionStageRegion.Computed(description, list, true)),
                  new int[0],
                  PipelineLayout.groupsInScope(input)));
      inputFlatChunks.put(computed, flatChunks);
      top = computed;
    }
    DataPos out = layout.position(unwind.out());
    if (out.vectorPosition() != 0) {
      throw new PlannerInvariantException("UNWIND alias is not slot 0 of its group");
    }
    PhysicalOperator unwound =
        register(
            new Unwind(
                nextId(),
                top,
                list,
                out.chunkPosition(),
                VectorLayouts.of(unwind.out()),
                PipelineLayout.groupsInScope(unwind.schema()),
                "list="
                    + unwind.in().render()
                    + " at "
                    + list
                    + " out=chunk "
                    + out.chunkPosition()));
    if (unwind.fields().isEmpty()) {
      return unwound;
    }
    // An unwound collected node: a projection reads its internal ID and properties from each
    // element's fields into the unwound chunk.
    Schema output = unwind.schema();
    List<String> names = new ArrayList<>();
    List<ExpressionStageRegion.Computed> computed = new ArrayList<>();
    for (int f = 0; f < unwind.fields().size(); f++) {
      BoundExpression value = unwind.fieldValues().get(f);
      DataPos field = layout.position(unwind.fields().get(f));
      if (field.chunkPosition() != out.chunkPosition()) {
        throw new PlannerInvariantException("UNWIND node field outside the unwound chunk");
      }
      names.add(value.render());
      computed.add(
          new ExpressionStageRegion.Computed(
              ExpressionMapper.map(value, layout.inputs(output)), field, false));
    }
    Projection projection =
        register(
            new Projection(
                nextId(),
                unwound,
                names,
                computed,
                new int[0],
                PipelineLayout.groupsInScope(output)));
    inputFlatChunks.put(projection, layout.flatChunks(output));
    return projection;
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
    int[] columnChunks = payloadChunks(payloads, layout);
    Set<Integer> distinctChunks = new java.util.LinkedHashSet<>();
    for (int chunk : columnChunks) {
      distinctChunks.add(chunk);
    }
    Schema output = accumulate.schema();
    List<Integer> singleState = new ArrayList<>();
    for (int chunk : distinctChunks) {
      if (output.group(chunk).singleState()) {
        singleState.add(chunk);
      }
    }
    FactorizedTable.Shape shape =
        distinctChunks.size() > 1
            ? accumulateShape(payloads, columnChunks, singleState, input, childLayout)
            : FactorizedTable.Shape.flat(payloads.size());
    ResultCollector collector =
        collector(childTop, false, names, payloads, input, childLayout, shape);
    accumulateCollectors.put(accumulate, collector);
    if (accumulate.spreadRows()
        && distinctChunks.size() == 1
        && singleState.isEmpty()
        && accumulate.accumulateType() == AccumulateType.REGULAR) {
      return register(
          FactorizedTableScan.spreading(
              nextId(),
              collector,
              distinctChunks.iterator().next(),
              PipelineLayout.groupsInScope(output)));
    }
    return register(
        new FactorizedTableScan(
            nextId(),
            collector,
            columnChunks,
            singleState.stream().mapToInt(Integer::intValue).toArray(),
            PipelineLayout.groupsInScope(output),
            java.util.stream.IntStream.range(0, payloads.size()).toArray(),
            accumulate.accumulateType() == AccumulateType.OPTIONAL_,
            distinctChunks.size() > 1 ? shape : null));
  }

  /**
   * The output chunk of each payload of a materialized side: payloads from unflat groups land in
   * one output group per input group, after a single-state group of the flat payloads ({@link
   * io.github.semyonsinchenko.ladybug4j.planner.OperatorSchemas} {@code mergeSchema}); within a
   * chunk they are its leading slots in payload order.
   */
  private static int[] payloadChunks(List<BoundExpression> payloads, PipelineLayout layout) {
    int[] columnChunks = new int[payloads.size()];
    Map<Integer, Integer> slots = new HashMap<>();
    for (int i = 0; i < payloads.size(); i++) {
      DataPos position = layout.position(payloads.get(i));
      int expected = slots.getOrDefault(position.chunkPosition(), 0);
      if (position.vectorPosition() != expected) {
        throw new PlannerInvariantException(
            "materialized payload "
                + payloads.get(i).render()
                + " is not slot "
                + expected
                + " of its group");
      }
      slots.put(position.chunkPosition(), expected + 1);
      columnChunks[i] = position.chunkPosition();
    }
    return columnChunks;
  }

  /**
   * Native {@code mapCrossProduct}: the build side is mapped first into an accumulate collector
   * over every expression in its scope, stored as factorized tuples when they lie in several
   * groups; the probe side streams, and the cross product reads the build tuples back for every
   * probe batch. An optional cross product yields a row of nulls over an empty build.
   */
  private PhysicalOperator crossProduct(LogicalOperator.CrossProduct cross, PipelineLayout layout) {
    Schema buildSchema = cross.build().schema();
    PipelineLayout buildLayout = new PipelineLayout(buildSchema);
    PhysicalOperator buildTop = build(cross.build(), buildLayout);
    List<BoundExpression> payloads = buildSchema.expressionsInScope();
    List<String> names = new ArrayList<>();
    for (BoundExpression payload : payloads) {
      names.add(payload.uniqueName());
    }
    int[] columnChunks = payloadChunks(payloads, layout);
    Set<Integer> chunks = new java.util.LinkedHashSet<>();
    for (int chunk : columnChunks) {
      chunks.add(chunk);
    }
    List<Integer> singleState = new ArrayList<>();
    for (int chunk : chunks) {
      if (cross.schema().group(chunk).singleState()) {
        singleState.add(chunk);
      }
    }
    FactorizedTable.Shape shape =
        chunks.size() > 1
            ? accumulateShape(payloads, columnChunks, singleState, buildSchema, buildLayout)
            : FactorizedTable.Shape.flat(payloads.size());
    ResultCollector collector =
        collector(buildTop, false, names, payloads, buildSchema, buildLayout, shape);
    PhysicalOperator probeTop = build(cross.probe(), layout);
    boolean optional = cross.accumulateType() == AccumulateType.OPTIONAL_;
    int id = nextId();
    FactorizedTableScan reader =
        new FactorizedTableScan(
            id,
            collector,
            columnChunks,
            singleState.stream().mapToInt(Integer::intValue).toArray(),
            PipelineLayout.groupsInScope(cross.schema()),
            java.util.stream.IntStream.range(0, payloads.size()).toArray(),
            optional,
            chunks.size() > 1 ? shape : null);
    return register(new CrossProduct(id, probeTop, collector, reader, optional));
  }

  /**
   * The stored-tuple shape of an accumulate whose payloads go to several output chunks (change
   * 142): the payloads of the one single-state chunk are the tuple's flat columns and must come
   * from flat or single-state input groups; every other chunk is a list group fed by exactly one
   * unflat input group, which feeds no other chunk.
   */
  private static FactorizedTable.Shape accumulateShape(
      List<BoundExpression> payloads,
      int[] columnChunks,
      List<Integer> singleState,
      Schema input,
      PipelineLayout childLayout) {
    if (singleState.size() > 1) {
      throw new PlannerInvariantException(
          "accumulate output has several single-state groups " + singleState);
    }
    List<Integer> flat = new ArrayList<>();
    Map<Integer, List<Integer>> lists = new LinkedHashMap<>();
    Map<Integer, Integer> listInputs = new HashMap<>();
    for (int i = 0; i < payloads.size(); i++) {
      BoundExpression payload = payloads.get(i);
      FactorizationGroup group = input.group(input.groupPos(payload));
      boolean flatInput = group.flat() || group.singleState();
      int inputChunk = childLayout.position(payload).chunkPosition();
      if (singleState.contains(columnChunks[i])) {
        if (!flatInput) {
          throw new PlannerInvariantException(
              "accumulated payload " + payload.render() + " is flat but its input group is not");
        }
        flat.add(i);
        continue;
      }
      Integer previous = listInputs.putIfAbsent(columnChunks[i], inputChunk);
      if (flatInput || (previous != null && previous != inputChunk)) {
        throw new PlannerInvariantException(
            "accumulated group " + columnChunks[i] + " is not one unflat input group");
      }
      lists.computeIfAbsent(columnChunks[i], chunk -> new ArrayList<>()).add(i);
    }
    if (new HashSet<>(listInputs.values()).size() != listInputs.size()) {
      throw new PlannerInvariantException("one input group feeds several accumulated groups");
    }
    int[][] listPayloads = new int[lists.size()][];
    int g = 0;
    for (List<Integer> members : lists.values()) {
      listPayloads[g++] = members.stream().mapToInt(Integer::intValue).toArray();
    }
    return new FactorizedTable.Shape(
        flat.stream().mapToInt(Integer::intValue).toArray(), listPayloads);
  }

  /**
   * Native {@code mapExpressionsScan}: a scan of the expressions' columns of the table the linked
   * accumulate collected, mapped before this scan because a correlated leg's probe side maps first
   * ({@code BUILD_DEPENDS_ON_PROBE}). The scan's pipeline therefore depends on the collector's.
   */
  /** The source of an in-query {@code CALL}: output column {@code i} at slot i. */
  /** An empty source with a vector for every expression in scope of the plan it replaced. */
  private PhysicalOperator emptyResult(LogicalOperator.EmptyResult empty, PipelineLayout layout) {
    int[] groups = PipelineLayout.groupsInScope(empty.schema());
    int[] chunkPositions = new int[groups.length];
    int[][] slots = new int[groups.length][];
    List<List<VectorLayout>> layouts = new ArrayList<>();
    for (int g = 0; g < groups.length; g++) {
      List<BoundExpression> expressions = empty.schema().expressionsInScope(groups[g]);
      slots[g] = new int[expressions.size()];
      List<VectorLayout> group = new ArrayList<>();
      for (int e = 0; e < expressions.size(); e++) {
        DataPos position = layout.position(expressions.get(e));
        chunkPositions[g] = position.chunkPosition();
        slots[g][e] = position.vectorPosition();
        group.add(VectorLayouts.of(expressions.get(e)));
      }
      layouts.add(group);
    }
    return register(new EmptyResult(nextId(), chunkPositions, slots, layouts));
  }

  private PhysicalOperator tableFunctionCall(
      LogicalOperator.TableFunctionCall call, PipelineLayout layout) {
    DataPos first = layout.position(call.columns().getFirst());
    List<VectorLayout> layouts = new ArrayList<>();
    for (int c = 0; c < call.columns().size(); c++) {
      DataPos position = layout.position(call.columns().get(c));
      if (position.chunkPosition() != first.chunkPosition() || position.vectorPosition() != c) {
        throw new PlannerInvariantException(
            "TABLE_FUNCTION_CALL column " + c + " is not slot " + c + " of its group");
      }
      layouts.add(VectorLayouts.of(call.columns().get(c)));
    }
    return register(
        new TableFunctionCall(
            nextId(), call.functionName(), first.chunkPosition(), layouts, call.rows()));
  }

  private PhysicalOperator expressionsScan(
      LogicalOperator.ExpressionsScan scan, PipelineLayout layout) {
    LogicalOperator.Accumulate accumulate = expressionsScanLinks.get(scan);
    ResultCollector collector = accumulate == null ? null : accumulateCollectors.get(accumulate);
    if (collector == null) {
      throw new PlannerInvariantException(
          "EXPRESSIONS_SCAN of " + scan.printExpressions() + " has no mapped outer accumulate");
    }
    int[] columns = new int[scan.expressions().size()];
    int[] chunks = new int[columns.length];
    for (int i = 0; i < columns.length; i++) {
      BoundExpression expression = scan.expressions().get(i);
      int payload = collector.names().indexOf(expression.uniqueName());
      if (payload < 0) {
        throw new PlannerInvariantException(
            "EXPRESSIONS_SCAN reads " + expression.render() + ", which its accumulate lacks");
      }
      // A factorized accumulate stores its unflat payloads as lists; the planner flattens the
      // correlated expressions before the accumulate, so a scan never reads one.
      columns[i] = collector.shape().tupleColumn(payload);
      if (columns[i] < 0) {
        throw new PlannerInvariantException(
            "EXPRESSIONS_SCAN reads "
                + expression.render()
                + ", an unflat accumulated payload of "
                + collector.describe());
      }
      DataPos position = layout.position(expression);
      if (position.vectorPosition() != i) {
        throw new PlannerInvariantException(
            "EXPRESSIONS_SCAN output " + expression.render() + " is not slot " + i);
      }
      chunks[i] = position.chunkPosition();
    }
    return register(
        new FactorizedTableScan(
            nextId(),
            collector,
            chunks,
            new int[0],
            PipelineLayout.groupsInScope(scan.schema()),
            columns,
            false,
            null));
  }

  /**
   * Native {@code mapAggregate}: a hash-aggregate sink with keys, a simple-aggregate sink without,
   * each followed by its result scan (see {@link #aggregateSink}). Each aggregate's multiplicity
   * chunks are the input's unflat groups in scope that are neither a key group nor the argument's
   * group, as native {@code getAggregateInputInfos} computes them; its state columns follow the
   * previous aggregate's.
   */
  /** Whether an aggregate has no keys and only non-distinct {@code count(*)} functions. */
  private static boolean countsRowsOnly(LogicalOperator.Aggregate aggregate) {
    if (!aggregate.keys().isEmpty()) {
      return false;
    }
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      if (function.distinct()
          || AggregateKind.of(function.overload()) != AggregateKind.COUNT_STAR) {
        return false;
      }
    }
    return true;
  }

  /**
   * The {@code _ID} field of a node or relationship struct a {@code COLLECT(DISTINCT)} dedups by.
   */
  private static int collectIdField(LogicalType element) {
    if ((element.id() == LogicalTypeId.NODE || element.id() == LogicalTypeId.REL)
        && element.extraTypeInfo() instanceof LogicalType.StructTypeInfo struct) {
      for (int f = 0; f < struct.fields().size(); f++) {
        if (struct.fields().get(f).name().equals("_ID")) {
          return f;
        }
      }
    }
    throw new PlannerInvariantException(
        "COLLECT(DISTINCT) over " + element + " is not implemented");
  }

  private PhysicalOperator aggregate(LogicalOperator.Aggregate aggregate, PipelineLayout layout) {
    Schema input = aggregate.child().schema();
    PipelineLayout childLayout = new PipelineLayout(input);
    if (aggregate.child() instanceof LogicalOperator.ScanNodeTable scan
        && countsRowsOnly(aggregate)) {
      // count(*) over a scan reads its row multiplicity only, never the node IDs.
      unreadIdScans.add(scan);
    }
    PhysicalOperator childTop = build(aggregate.child(), childLayout);
    Set<Integer> keyGroups = new TreeSet<>();
    for (BoundExpression key : aggregate.keys()) {
      keyGroups.add(input.groupPos(key));
    }
    List<Integer> unflatGroups = new ArrayList<>();
    for (int group : input.groupsInScope()) {
      if (!input.group(group).flat() && !keyGroups.contains(group)) {
        unflatGroups.add(group);
      }
    }
    List<AggregateSpec> specs = new ArrayList<>();
    int offset = 0;
    int elementGroup = 0;
    for (AggregateFunctionExpression function : aggregate.aggregates()) {
      BoundExpression argument =
          function.children().isEmpty() ? null : function.children().getFirst();
      DataPos argumentPosition = argument == null ? null : childLayout.position(argument);
      LogicalType argumentType = argument == null ? null : argument.type();
      AggregateFunction state =
          AggregateFunction.of(
              function.overload(),
              argumentType == null ? null : argumentType.physicalType(),
              offset);
      if (decimalSumOrAverage(function)) {
        state = state.decimalResult(decimalScale(argumentType), decimalScale(function.type()));
      }
      boolean distinct = function.distinct();
      if (state.collectsNested()) {
        // A nested COLLECT keeps its elements in its own store; DISTINCT over a node or a
        // relationship dedups by the element's _ID field when the list is written.
        int idField = distinct ? collectIdField(argumentType) : -1;
        state = state.collectingInto(elementGroup++, idField);
        distinct = false;
      }
      offset += state.stateBytes();
      List<Integer> multiplicity = new ArrayList<>();
      for (int group : unflatGroups) {
        if (argumentPosition == null || group != argumentPosition.chunkPosition()) {
          multiplicity.add(group);
        }
      }
      specs.add(
          new AggregateSpec(
              function.render(),
              state,
              distinct,
              argumentType,
              argumentPosition,
              multiplicity.stream().mapToInt(Integer::intValue).toArray(),
              function.type().id()));
    }
    return aggregateSink(
        aggregate.keys(),
        aggregate.payloads(),
        aggregate.aggregates(),
        specs,
        OptionalLong.empty(),
        childTop,
        input,
        childLayout,
        layout);
  }

  /**
   * Native {@code mapDistinct} through {@code createDistinctHashAggregate}: a hash-aggregate sink
   * over the distinct keys without aggregates, capped by the pushed-down limit, and its result
   * scan.
   */
  private PhysicalOperator distinct(LogicalOperator.Distinct distinct, PipelineLayout layout) {
    Schema input = distinct.child().schema();
    PipelineLayout childLayout = new PipelineLayout(input);
    PhysicalOperator childTop = build(distinct.child(), childLayout);
    return aggregateSink(
        distinct.keys(),
        distinct.payloads(),
        List.of(),
        List.of(),
        distinctLimit(distinct),
        childTop,
        input,
        childLayout,
        layout);
  }

  /**
   * The aggregate sink ending a pipeline over the child's own layout, a hash aggregate with keys
   * and a simple aggregate without, then the matching result scan, which takes the next ID and
   * starts the current pipeline. The scan writes the keys, then the payloads, then the results,
   * into the first slots of one output chunk.
   */
  private PhysicalOperator aggregateSink(
      List<BoundExpression> keys,
      List<BoundExpression> payloads,
      List<AggregateFunctionExpression> results,
      List<AggregateSpec> specs,
      OptionalLong distinctLimit,
      PhysicalOperator childTop,
      Schema input,
      PipelineLayout childLayout,
      PipelineLayout layout) {
    List<String> keyNames = new ArrayList<>();
    List<DataPos> keyPositions = new ArrayList<>();
    List<LogicalType> keyTypes = new ArrayList<>();
    for (BoundExpression key : keys) {
      keyNames.add(key.render());
      keyPositions.add(childLayout.position(key));
      keyTypes.add(key.type());
    }
    List<DataPos> payloadPositions = new ArrayList<>();
    List<VectorLayout> payloadLayouts = new ArrayList<>();
    for (BoundExpression payload : payloads) {
      payloadPositions.add(childLayout.position(payload));
      payloadLayouts.add(VectorLayouts.of(payload));
    }
    int[] inputScope = PipelineLayout.groupsInScope(input);
    List<BoundExpression> outputs = new ArrayList<>(keys);
    outputs.addAll(payloads);
    outputs.addAll(results);
    int chunk = layout.position(outputs.getFirst()).chunkPosition();
    VectorLayout[] bySlot = new VectorLayout[outputs.size()];
    int[] slots = new int[outputs.size()];
    for (int i = 0; i < outputs.size(); i++) {
      DataPos position = layout.position(outputs.get(i));
      if (position.chunkPosition() != chunk || position.vectorPosition() >= bySlot.length) {
        throw new PlannerInvariantException(
            "aggregate output "
                + outputs.get(i).render()
                + " is not in the first "
                + bySlot.length
                + " slots of chunk "
                + chunk);
      }
      slots[i] = position.vectorPosition();
      bySlot[slots[i]] = VectorLayouts.of(outputs.get(i));
    }
    // A key repeated in the group shares one slot; the slots in use must still be 0..n-1.
    int used = 0;
    while (used < bySlot.length && bySlot[used] != null) {
      used++;
    }
    for (int slot = used; slot < bySlot.length; slot++) {
      if (bySlot[slot] != null) {
        throw new PlannerInvariantException("aggregate outputs leave slot " + used + " empty");
      }
    }
    List<VectorLayout> layouts = List.of(Arrays.copyOf(bySlot, used));
    int keyCount = keys.size();
    int payloadEnd = keyCount + payloads.size();
    int[] keySlots = Arrays.copyOfRange(slots, 0, keyCount);
    int[] payloadSlots = Arrays.copyOfRange(slots, keyCount, payloadEnd);
    int[] aggregateSlots = Arrays.copyOfRange(slots, payloadEnd, slots.length);
    int[] outputScope = {chunk};
    int sinkId = nextId();
    if (keys.isEmpty()) {
      SimpleAggregate sink =
          register(
              new SimpleAggregate(sinkId, childTop, specs, childLayout.descriptor(), inputScope));
      sinkLayouts.put(sink, childLayout);
      return register(
          new SimpleAggregateScan(sinkId + 1, sink, chunk, aggregateSlots, layouts, outputScope));
    }
    HashAggregate sink =
        register(
            new HashAggregate(
                sinkId,
                childTop,
                keyNames,
                keyPositions,
                keyTypes,
                payloadPositions,
                payloadLayouts,
                specs,
                childLayout.descriptor(),
                inputScope,
                distinctLimit));
    sinkLayouts.put(sink, childLayout);
    return register(
        new HashAggregateScan(
            sinkId + 1, sink, chunk, keySlots, payloadSlots, aggregateSlots, layouts, outputScope));
  }

  /**
   * Native {@code mapOrderBy}: an order-by sink ending a pipeline over the child's own layout, a
   * top-k when a limit is present and {@code skip + limit} does not overflow, else a full sort,
   * then its result scan, which takes the next ID and starts the current pipeline. The payloads are
   * every expression in the child's scope. Without unflat payload groups they are one stored row
   * per selected tuple; otherwise the flat-part payloads are one row per batch and each unflat
   * group a factorized range. Each output group's payloads must fill its first slots in the parent
   * layout; their stored columns follow those slots.
   */
  private PhysicalOperator orderBy(LogicalOperator.OrderBy orderBy, PipelineLayout layout) {
    Schema input = orderBy.child().schema();
    PipelineLayout childLayout = new PipelineLayout(input);
    PhysicalOperator childTop = build(orderBy.child(), childLayout);
    List<BoundExpression> payloads = input.expressionsInScope();
    List<BoundExpression> flatPart = new ArrayList<>();
    Map<Integer, List<BoundExpression>> unflat = new java.util.TreeMap<>();
    for (BoundExpression payload : payloads) {
      int group = input.groupPos(payload);
      if (input.group(group).flat()) {
        flatPart.add(payload);
      } else {
        unflat.computeIfAbsent(group, ignored -> new ArrayList<>()).add(payload);
      }
    }
    boolean factorized = !unflat.isEmpty() && (!flatPart.isEmpty() || unflat.size() > 1);
    int rowChunk = -1;
    List<List<BoundExpression>> lists = new ArrayList<>();
    if (factorized) {
      lists.addAll(unflat.values());
    } else {
      flatPart = payloads;
      if (!unflat.isEmpty()) {
        rowChunk = childLayout.position(payloads.getFirst()).chunkPosition();
      }
    }
    flatPart = bySlot("ORDER_BY", flatPart, layout);
    int flatChunk = layout.position(flatPart.getFirst()).chunkPosition();
    if (orderBy.schema().group(orderBy.schema().groupPos(flatPart.getFirst())).singleState()
        != factorized) {
      throw new PlannerInvariantException(
          "ORDER_BY output group of " + flatPart.getFirst().render() + " has the wrong state");
    }
    List<DataPos> payloadPositions = new ArrayList<>();
    List<VectorLayout> payloadLayouts = new ArrayList<>();
    for (BoundExpression payload : flatPart) {
      payloadPositions.add(childLayout.position(payload));
      payloadLayouts.add(VectorLayouts.of(payload));
    }
    List<List<DataPos>> listPositions = new ArrayList<>();
    List<List<VectorLayout>> listLayouts = new ArrayList<>();
    int[] listChunks = new int[lists.size()];
    for (int g = 0; g < lists.size(); g++) {
      List<BoundExpression> group = bySlot("ORDER_BY", lists.get(g), layout);
      listChunks[g] = layout.position(group.getFirst()).chunkPosition();
      List<DataPos> positions = new ArrayList<>();
      List<VectorLayout> layouts = new ArrayList<>();
      for (BoundExpression payload : group) {
        positions.add(childLayout.position(payload));
        layouts.add(VectorLayouts.of(payload));
      }
      listPositions.add(positions);
      listLayouts.add(layouts);
    }
    List<ValueForm> kinds = new ArrayList<>();
    List<Boolean> descending = new ArrayList<>();
    List<Boolean> unsigned = new ArrayList<>();
    List<Boolean> floating = new ArrayList<>();
    List<Boolean> interval = new ArrayList<>();
    List<DataPos> keyPositions = new ArrayList<>();
    int[] keyColumns = new int[orderBy.keys().size()];
    for (int k = 0; k < keyColumns.length; k++) {
      BoundExpression key = orderBy.keys().get(k);
      kinds.add(OrderKeys.formOf(key.type()));
      unsigned.add(OrderKeys.unsignedKey(key.type().id()));
      floating.add(OrderKeys.floatingKey(key.type().id()));
      interval.add(OrderKeys.intervalKey(key.type().id()));
      descending.add(!orderBy.ascending().get(k));
      keyPositions.add(childLayout.position(key));
      keyColumns[k] = -1;
      for (int c = 0; c < flatPart.size(); c++) {
        if (flatPart.get(c).uniqueName().equals(key.uniqueName())) {
          keyColumns[k] = c;
        }
      }
      if (keyColumns[k] < 0) {
        throw new PlannerInvariantException(
            "ORDER_BY key " + key.render() + " is not a payload of the flat part");
      }
    }
    OrderKeys keys = new OrderKeys(kinds, descending, unsigned, floating, interval, keyColumns);
    long skip = orderBy.skip().orElse(0);
    long limit = -1;
    boolean topK = false;
    if (orderBy.limit().isPresent()) {
      limit = orderBy.limit().getAsLong();
      try {
        Math.addExact(skip, limit);
        topK = true;
      } catch (ArithmeticException overflow) {
        topK = false;
      }
    }
    TreeSet<Integer> outputScope = new TreeSet<>();
    outputScope.add(flatChunk);
    for (int chunk : listChunks) {
      outputScope.add(chunk);
    }
    List<String> keyNames = new ArrayList<>();
    for (BoundExpression key : orderBy.keys()) {
      keyNames.add(key.render());
    }
    List<String> payloadNames = new ArrayList<>();
    for (BoundExpression payload : payloads) {
      payloadNames.add(payload.render());
    }
    int sinkId = nextId();
    OrderBySink sink =
        register(
            new OrderBySink(
                sinkId,
                topK ? PhysicalOperatorType.TOP_K : PhysicalOperatorType.ORDER_BY,
                childTop,
                String.join(",", keyNames),
                String.join(",", payloadNames),
                keys,
                keyPositions,
                new OrderBySink.Columns(
                    payloadPositions, payloadLayouts, listPositions, listLayouts, rowChunk),
                PipelineLayout.groupsInScope(input),
                topK ? skip : 0,
                topK ? limit : -1,
                topK && orderBy.generatedStage()));
    sinkLayouts.put(sink, childLayout);
    return register(
        new OrderByScan(
            sinkId + 1,
            topK ? PhysicalOperatorType.TOP_K_SCAN : PhysicalOperatorType.ORDER_BY_SCAN,
            sink,
            flatChunk,
            listChunks,
            skip,
            limit < 0 ? Long.MAX_VALUE : limit,
            outputScope.stream().mapToInt(Integer::intValue).toArray()));
  }

  /**
   * {@code expressions} ordered by their slot in {@code layout}, after checking that they share one
   * chunk and fill its slots {@code [0, n)}.
   */
  private static List<BoundExpression> bySlot(
      String operator, List<BoundExpression> expressions, PipelineLayout layout) {
    BoundExpression[] bySlot = new BoundExpression[expressions.size()];
    int chunk = layout.position(expressions.getFirst()).chunkPosition();
    for (BoundExpression expression : expressions) {
      DataPos position = layout.position(expression);
      if (position.chunkPosition() != chunk
          || position.vectorPosition() >= bySlot.length
          || bySlot[position.vectorPosition()] != null) {
        throw new PlannerInvariantException(
            operator
                + " output "
                + expression.render()
                + " is not in the first "
                + bySlot.length
                + " slots of chunk "
                + chunk);
      }
      bySlot[position.vectorPosition()] = expression;
    }
    return List.of(bySlot);
  }

  private ResultCollector collector(
      PhysicalOperator child,
      boolean root,
      List<String> names,
      List<BoundExpression> payloads,
      Schema input,
      PipelineLayout layout) {
    return collector(
        child, root, names, payloads, input, layout, FactorizedTable.Shape.flat(payloads.size()));
  }

  private ResultCollector collector(
      PhysicalOperator child,
      boolean root,
      List<String> names,
      List<BoundExpression> payloads,
      Schema input,
      PipelineLayout layout,
      FactorizedTable.Shape shape) {
    List<LogicalType> types = new ArrayList<>();
    List<DataPos> positions = new ArrayList<>();
    boolean[] nullableIds = new boolean[payloads.size()];
    TreeSet<Integer> expanded = new TreeSet<>(input.groupsInScope());
    for (BoundExpression payload : payloads) {
      nullableIds[types.size()] = payload.nullable();
      types.add(payload.type());
      DataPos position = layout.position(payload);
      positions.add(position);
      expanded.add(position.chunkPosition());
    }
    int[] expandedChunks = expanded.stream().mapToInt(Integer::intValue).toArray();
    ResultCollector collector =
        register(
            root
                ? ResultCollector.withTypes(
                    nextId(),
                    child,
                    true,
                    names,
                    types,
                    positions,
                    expandedChunks,
                    layout.descriptor(),
                    nullableIds)
                : ResultCollector.accumulate(
                    nextId(),
                    child,
                    names,
                    types,
                    positions,
                    expandedChunks,
                    layout.descriptor(),
                    nullableIds,
                    shape));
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
  // Storage resolution.

  /** One applicable (relationship table, direction) of an extend. */
  private record RelScanCandidate(
      RelTableSource table, RelDirection direction, long boundTableId) {}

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
      List<RelTableSource> group = storage.relTables().get(entry.oid().value());
      if (group == null) {
        throw new IllegalArgumentException("no opened relationship group " + entry.name());
      }
      for (RelTableSource table : group) {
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

  private static int nodeColumn(NodeTableSource table, PropertyExpression property) {
    for (int column = 0; column < table.columnCount(); column++) {
      if (table.columnName(column).equalsIgnoreCase(property.propertyName())) {
        return column;
      }
    }
    return -1;
  }

  private static boolean storedByAny(
      List<RelScanCandidate> candidates, PropertyExpression property) {
    for (RelScanCandidate candidate : candidates) {
      if (relColumn(candidate.table(), property) >= 0) {
        return true;
      }
    }
    return false;
  }

  private static int relColumn(RelTableSource table, PropertyExpression property) {
    if (property.isInternalId()) {
      return 1;
    }
    return relColumn(table, property.propertyName());
  }

  private static int relColumn(RelTableSource table, String name) {
    for (int column = 2; column < table.columnCount(); column++) {
      if (table.columnName(column).equalsIgnoreCase(name)) {
        return column;
      }
    }
    return -1;
  }

  /** A band pre-filter: the unflat value it narrows and its terms, both sides present. */
  private record BandPlan(DataPos value, boolean intValue, List<BandFilter.Term> terms) {}

  /** One band term before placement: the unflat property it bounds, the term and its filter. */
  private record BandTerm(
      PropertyExpression value, BandFilter.Term term, LogicalOperator.Filter filter) {}

  /** {@code child} mapped, under the band pre-filter planned below its filter chain, if any. */
  private PhysicalOperator buildUnderBand(LogicalOperator child, PipelineLayout layout) {
    PhysicalOperator built = build(child, layout);
    BandPlan band = bandsBelow.get(child);
    if (band == null) {
      return built;
    }
    return register(
        new BandFilter(
            nextId(),
            built,
            band.value(),
            band.intValue(),
            band.terms(),
            PipelineLayout.groupsInScope(child.schema())));
  }

  /**
   * Beyond native: plans a {@link BandFilter} under the chain of filters headed by {@code top} when
   * every conjunct of the chain is error-free (constant intervals count when they evaluate), and
   * the conjuncts that no scan or extend below may take bound one value of an unflat group from
   * both sides by flat values of other groups: {@code u > f} or {@code u >= f} and their mirrors,
   * over values of one integer, date or timestamp type, and {@code u - f} or {@code f - u} against
   * a constant, for {@code DATE} differences in days and {@code TIMESTAMP} differences against an
   * interval in its normalized microseconds. The value with the most terms wins. Each term is exact
   * for its conjunct (integer values, the normalized interval order, a bound past the {@code long}
   * range opening or emptying its side, a null failing), so the band owns the filters of its terms,
   * which are not mapped; the chain's other filters stay above it.
   */
  private void collectBand(LogicalOperator.Filter top, PipelineLayout layout) {
    List<LogicalOperator.Filter> chain = new ArrayList<>();
    LogicalOperator current = top;
    while (current instanceof LogicalOperator.Filter filter) {
      chain.add(filter);
      current = filter.child();
    }
    if (!bandsChecked.add(current)) {
      return;
    }
    for (LogicalOperator.Filter filter : chain) {
      if (!bandSafe(filter.predicate())) {
        return;
      }
    }
    Schema schema = current.schema();
    Map<String, List<BandTerm>> byValue = new LinkedHashMap<>();
    for (int i = chain.size() - 1; i >= 0; i--) {
      LogicalOperator.Filter filter = chain.get(i);
      if (candidateFilters.containsValue(filter)) {
        continue;
      }
      List<BoundExpression> conjuncts = PredicateForms.conjuncts(filter.predicate());
      if (conjuncts.size() != 1) {
        continue;
      }
      BandTerm term = bandTerm(conjuncts.getFirst(), schema, layout);
      if (term != null) {
        byValue
            .computeIfAbsent(term.value().uniqueName(), ignored -> new ArrayList<>())
            .add(new BandTerm(term.value(), term.term(), filter));
      }
    }
    List<BandTerm> chosen = null;
    for (List<BandTerm> terms : byValue.values()) {
      boolean lower = false;
      boolean upper = false;
      for (BandTerm term : terms) {
        lower |= term.term().lower();
        upper |= !term.term().lower();
      }
      if (lower && upper && (chosen == null || terms.size() > chosen.size())) {
        chosen = terms;
      }
    }
    if (chosen == null) {
      return;
    }
    PropertyExpression value = chosen.getFirst().value();
    List<BandFilter.Term> terms = new ArrayList<>();
    for (BandTerm term : chosen) {
      terms.add(term.term());
      bandFilters.add(term.filter());
    }
    bandsBelow.put(
        current,
        new BandPlan(
            layout.inputs(schema).apply(value.uniqueName()).orElseThrow(),
            intBand(value.type().id()),
            terms));
  }

  /** Whether {@code expression} cannot raise, counting constant intervals that evaluate. */
  private static boolean bandSafe(BoundExpression expression) {
    if (PredicateForms.errorFree(expression)) {
      return true;
    }
    if (expression instanceof ScalarFunctionExpression function) {
      if (IntervalConstants.valueOf(function) != null) {
        return true;
      }
      if (function.overload().errorBehavior() != ErrorBehavior.NEVER) {
        return false;
      }
      for (BoundExpression child : function.children()) {
        if (!bandSafe(child)) {
          return false;
        }
      }
      return true;
    }
    return false;
  }

  /** {@code conjunct} as a band term over {@code schema}, or {@code null}. */
  private static BandTerm bandTerm(BoundExpression conjunct, Schema schema, PipelineLayout layout) {
    PredicateForms.OrderedComparison comparison = PredicateForms.orderedComparison(conjunct);
    if (comparison == null) {
      return null;
    }
    BoundExpression left = conjunct.children().get(0);
    BoundExpression right = conjunct.children().get(1);
    if (left instanceof PropertyExpression a && right instanceof PropertyExpression b) {
      if (!a.type().equals(b.type()) || !bandType(a.type().id())) {
        return null;
      }
      BandTerm term = bandTerm(a, comparison, b, 0, conjunct, schema, layout);
      return term != null
          ? term
          : bandTerm(b, comparison.mirrored(), a, 0, conjunct, schema, layout);
    }
    if (right instanceof ScalarFunctionExpression) {
      BoundExpression swap = left;
      left = right;
      right = swap;
      comparison = comparison.mirrored();
    }
    if (!(left instanceof ScalarFunctionExpression difference)
        || difference.children().size() != 2
        || !(difference.children().get(0) instanceof PropertyExpression a)
        || !(difference.children().get(1) instanceof PropertyExpression b)
        || !a.type().equals(b.type())) {
      return null;
    }
    Long width = differenceWidth(difference, a.type().id(), right);
    if (width == null) {
      return null;
    }
    // a - b OP w is a OP b + w; with b the bounded value, b OP' a - w with OP' mirrored.
    BandTerm term = bandTerm(a, comparison, b, width, conjunct, schema, layout);
    if (term != null || width == Long.MIN_VALUE) {
      return term;
    }
    return bandTerm(b, comparison.mirrored(), a, -width, conjunct, schema, layout);
  }

  /**
   * The constant {@code w} of {@code difference OP w} in the difference's unit, or {@code null}: a
   * {@code DATE} difference counts days against an integer literal, a {@code TIMESTAMP} difference
   * is exact against a constant interval's normalized microseconds.
   */
  private static Long differenceWidth(
      ScalarFunctionExpression difference, LogicalTypeId operands, BoundExpression constant) {
    ScalarImplementation implementation = difference.overload().scalarImplementation();
    if (implementation == ScalarImplementation.DATE_DIFF && operands == LogicalTypeId.DATE) {
      return constant instanceof LiteralExpression literal
              && literal.value() instanceof BoundValue.IntegerValue integer
          ? integer.value()
          : null;
    }
    if (implementation != ScalarImplementation.TIMESTAMP_DIFF
        || operands != LogicalTypeId.TIMESTAMP) {
      return null;
    }
    BoundValue.IntervalValue interval = IntervalConstants.valueOf(constant);
    if (interval == null) {
      return null;
    }
    try {
      long days =
          Math.addExact(
              Math.multiplyExact((long) interval.months(), IntervalMath.DAYS_PER_MONTH),
              interval.days());
      return Math.addExact(
          Math.multiplyExact(days, IntervalMath.MICROS_PER_DAY), interval.micros());
    } catch (ArithmeticException overflow) {
      return null;
    }
  }

  /**
   * The term {@code value OP bound + offset} when {@code value} lies in an unflat group and {@code
   * bound} in another group that is flat or single-state, both in scope, else {@code null}.
   */
  private static BandTerm bandTerm(
      PropertyExpression value,
      PredicateForms.OrderedComparison comparison,
      PropertyExpression bound,
      long offset,
      BoundExpression conjunct,
      Schema schema,
      PipelineLayout layout) {
    int valueGroup = schema.groupPos(value);
    int boundGroup = schema.groupPos(bound);
    if (valueGroup < 0 || boundGroup < 0 || valueGroup == boundGroup) {
      return null;
    }
    FactorizationGroup unflat = schema.group(valueGroup);
    FactorizationGroup flat = schema.group(boundGroup);
    if (unflat.flat() || unflat.singleState() || !(flat.flat() || flat.singleState())) {
      return null;
    }
    DataPos boundPosition = layout.inputs(schema).apply(bound.uniqueName()).orElse(null);
    if (boundPosition == null || layout.inputs(schema).apply(value.uniqueName()).isEmpty()) {
      return null;
    }
    if ((comparison == PredicateForms.OrderedComparison.GREATER_THAN && offset == Long.MAX_VALUE)
        || (comparison == PredicateForms.OrderedComparison.LESS_THAN && offset == Long.MIN_VALUE)) {
      return null;
    }
    boolean lower =
        switch (comparison) {
          case GREATER_THAN, GREATER_THAN_EQUALS -> true;
          case LESS_THAN, LESS_THAN_EQUALS -> false;
        };
    long inclusive =
        switch (comparison) {
          case GREATER_THAN -> offset + 1;
          case GREATER_THAN_EQUALS, LESS_THAN_EQUALS -> offset;
          case LESS_THAN -> offset - 1;
        };
    return new BandTerm(
        value,
        new BandFilter.Term(
            boundPosition,
            intBand(bound.type().id()),
            lower,
            inclusive,
            ExpressionMapper.map(conjunct, layout.inputs(schema)).source().renderedText()),
        null);
  }

  /** Whether values of {@code type} compare as their stored integers in a band. */
  private static boolean bandType(LogicalTypeId type) {
    return intBand(type)
        || type == LogicalTypeId.INT64
        || type == LogicalTypeId.TIMESTAMP
        || type == LogicalTypeId.TIMESTAMP_TZ
        || type == LogicalTypeId.TIMESTAMP_MS
        || type == LogicalTypeId.TIMESTAMP_NS
        || type == LogicalTypeId.TIMESTAMP_SEC;
  }

  /** Whether a band reads values of {@code type} as 32-bit integers. */
  private static boolean intBand(LogicalTypeId type) {
    return type == LogicalTypeId.INT32 || type == LogicalTypeId.DATE;
  }

  /**
   * The adaptive filter of the run of marked filters starting at {@code top}, or null when the run
   * has fewer than two. The run stops at the first filter that is not marked or that a scan or
   * extend below may take as its own predicate (a candidate of {@link #collectScanPredicates}), so
   * owned and hinted conjuncts keep their operators; conjuncts are listed in application order.
   */
  private PhysicalOperator adaptiveFilter(LogicalOperator.Filter top, PipelineLayout layout) {
    List<LogicalOperator.Filter> run = new ArrayList<>();
    LogicalOperator current = top;
    while (current instanceof LogicalOperator.Filter filter
        && filter.adaptiveOrder()
        && !candidateFilters.containsValue(filter)) {
      run.add(filter);
      current = filter.child();
    }
    int kept = 0;
    for (LogicalOperator.Filter filter : run) {
      kept += bandFilters.contains(filter) ? 0 : 1;
    }
    if (kept < 2) {
      return null;
    }
    PhysicalOperator child = buildUnderBand(current, layout);
    List<ExpressionDescription> predicates = new ArrayList<>(run.size());
    for (int i = run.size() - 1; i >= 0; i--) {
      LogicalOperator.Filter filter = run.get(i);
      if (bandFilters.contains(filter)) {
        continue;
      }
      predicates.add(
          ExpressionMapper.map(filter.predicate(), layout.inputs(filter.child().schema())));
    }
    return register(
        new AdaptiveFilter(
            nextId(), child, predicates, PipelineLayout.groupsInScope(top.schema())));
  }

  /**
   * Native has no counterpart: when {@code top} heads a chain of filters over a sequential node
   * scan or an extend, conjuncts that read only the scan's projection become the scan's predicates,
   * in application order (nearest the scan first). Every error-free such conjunct is taken, and a
   * conjunct that may raise only when every conjunct applied before it in the chain is taken too,
   * so it stays behind its guards. Conjuncts applied below the scan's operator hold for every row
   * it sees and guard nothing here. An extend also takes {@code CASE} conjuncts over its
   * relationship properties and, with them, bound-side values: properties of groups flat at the
   * extend other than its own. An extend owns the conjuncts its scan takes, and their filters are
   * not mapped. A node scan owns them only when its sources apply row filters and they read every
   * property it decodes or the statistics estimate them selective ({@link
   * ScanNodeTable#mayOwnPredicates}); otherwise it samples them and their filters stay.
   */
  private void collectScanPredicates(LogicalOperator.Filter top, PipelineLayout layout) {
    List<LogicalOperator.Filter> chain = new ArrayList<>();
    LogicalOperator current = top;
    while (current instanceof LogicalOperator.Filter filter) {
      chain.add(filter);
      current = filter.child();
    }
    List<PropertyExpression> projected;
    Schema scanSchema;
    if (current instanceof LogicalOperator.ScanNodeTable scan
        && scan.scanType() != ScanNodeTableType.PRIMARY_KEY_SCAN) {
      projected = scan.properties();
      scanSchema = scan.schema();
    } else if (current instanceof LogicalOperator.Extend extend
        && !OperatorSchemas.toOne(extend.alternatives())) {
      projected = extend.properties();
      scanSchema = extend.schema();
    } else {
      return;
    }
    if (scanPredicates.containsKey(current)) {
      return;
    }
    boolean extend = current instanceof LogicalOperator.Extend;
    BoundSide boundSide =
        extend && !projected.isEmpty()
            ? new BoundSide(scanSchema, scanSchema.groupPos(projected.getFirst()), layout)
            : null;
    List<ScanPredicates.Candidate> found = new ArrayList<>();
    boolean guardsTaken = true;
    for (int i = chain.size() - 1; i >= 0; i--) {
      BoundExpression predicate = chain.get(i).predicate();
      boolean errorFree = PredicateForms.errorFree(predicate);
      java.util.TreeSet<Integer> slots = new java.util.TreeSet<>();
      java.util.LinkedHashSet<DataPos> boundInputs = new java.util.LinkedHashSet<>();
      boolean readable =
          readsOnly(predicate, projected, extend, boundSide, slots, boundInputs)
              && !slots.isEmpty();
      if (!readable || (!errorFree && !guardsTaken)) {
        guardsTaken = false;
        continue;
      }
      LogicalPlan.PassEstimate estimate =
          plan == null ? null : plan.passEstimate(chain.get(i)).orElse(null);
      ScanPredicates.Candidate candidate =
          new ScanPredicates.Candidate(
              ExpressionMapper.map(predicate, layout.inputs(scanSchema)),
              new ArrayList<>(slots),
              estimate == null ? Double.NaN : estimate.passFraction(),
              estimate == null ? -1 : estimate.rangeGroup(),
              new ArrayList<>(boundInputs),
              estimate != null && estimate.fromStatistics());
      found.add(candidate);
      candidateFilters.put(candidate, chain.get(i));
    }
    scanPredicates.put(current, found);
  }

  /**
   * The bound side of an extend: the groups of its schema other than its own that are flat or
   * single-state there, whose values are one per served parent, and where they live.
   */
  private record BoundSide(Schema schema, int ownGroup, PipelineLayout layout) {

    /** The position of {@code property} when it is a scalar bound-side value, else null. */
    DataPos position(PropertyExpression property) {
      int group = schema.groupPos(property);
      if (group < 0 || group == ownGroup) {
        return null;
      }
      FactorizationGroup factorization = schema.group(group);
      if (!factorization.flat() && !factorization.singleState()) {
        return null;
      }
      if (!ScanPredicates.scalar(VectorLayouts.of(property.type()))) {
        return null;
      }
      return layout.inputs(schema).apply(property.uniqueName()).orElse(null);
    }
  }

  /**
   * Whether {@code expression} reads nothing but {@code properties} (a scan's projection),
   * literals, parameters and, with a {@code boundSide}, scalar bound-side values of an extend,
   * through functions and, with {@code cases}, {@code CASE} expressions; adds the output slot of
   * every property it reads to {@code slots} and the position of every bound-side value to {@code
   * boundInputs}.
   */
  private static boolean readsOnly(
      BoundExpression expression,
      List<PropertyExpression> properties,
      boolean cases,
      BoundSide boundSide,
      java.util.Set<Integer> slots,
      java.util.Set<DataPos> boundInputs) {
    return switch (expression) {
      case PropertyExpression property -> {
        int index = indexOf(properties, property);
        if (index >= 0) {
          slots.add(1 + index);
          yield true;
        }
        DataPos bound = boundSide == null ? null : boundSide.position(property);
        if (bound != null) {
          boundInputs.add(bound);
        }
        yield bound != null;
      }
      case LiteralExpression _, BoundExpression.ParameterExpression _ -> true;
      case ScalarFunctionExpression function ->
          allReadOnly(function.children(), properties, cases, boundSide, slots, boundInputs);
      case BoundExpression.CaseExpression caseExpression ->
          cases
              && allReadOnly(
                  caseExpression.children(), properties, true, boundSide, slots, boundInputs);
      case BoundExpression.NodeExpression _,
          BoundExpression.RelExpression _,
          BoundExpression.PathExpression _,
          AggregateFunctionExpression _,
          BoundExpression.VariableExpression _,
          BoundExpression.LambdaExpression _,
          BoundExpression.SubqueryExpression _ ->
          false;
    };
  }

  private static boolean allReadOnly(
      List<BoundExpression> expressions,
      List<PropertyExpression> properties,
      boolean cases,
      BoundSide boundSide,
      java.util.Set<Integer> slots,
      java.util.Set<DataPos> boundInputs) {
    for (BoundExpression child : expressions) {
      if (!readsOnly(child, properties, cases, boundSide, slots, boundInputs)) {
        return false;
      }
    }
    return true;
  }

  private static int indexOf(List<PropertyExpression> properties, PropertyExpression property) {
    for (int i = 0; i < properties.size(); i++) {
      if (properties.get(i).uniqueName().equals(property.uniqueName())) {
        return i;
      }
    }
    return -1;
  }
}
