package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.graph.BidirectionalShortestSearch;
import io.github.semyonsinchenko.ladybug4j.graph.EdgeStepFactory;
import io.github.semyonsinchenko.ladybug4j.graph.FrontierRuntime;
import io.github.semyonsinchenko.ladybug4j.graph.FrontierView;
import io.github.semyonsinchenko.ladybug4j.graph.IterationControl;
import io.github.semyonsinchenko.ladybug4j.graph.LevelExecutor;
import io.github.semyonsinchenko.ladybug4j.graph.LevelSink;
import io.github.semyonsinchenko.ladybug4j.graph.PathEnumerator;
import io.github.semyonsinchenko.ladybug4j.graph.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveGraph;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveRun;
import io.github.semyonsinchenko.ladybug4j.graph.TimeRespectingSearch;
import io.github.semyonsinchenko.ladybug4j.graph.WeightedShortestSearch;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.WalkRows;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.IterativeSink;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.join.MaskBindings;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBufferSource;
import io.github.semyonsinchenko.ladybug4j.processor.scan.PredicateEdgeStep;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The variable-length extend of a recursive relationship: native {@code RecursiveExtend} ({@code
 * src/processor/operator/recursive_extend/recursive_extend.cpp}) without path tracking. It is an
 * {@link IterativeSink}: one pipeline of its own runs one GDS search per source on the coordinator,
 * and a {@link FactorizedTableScan} feeds its rows to the probe pipeline.
 *
 * <p>Two emission modes. A walk pattern without a node predicate counts walks: the run tracks
 * multiplicity, and every level entry is emitted once per walk that reached it. A TRAIL or ACYCLIC
 * pattern, or any pattern with a node predicate, records parents and drives the {@link
 * PathEnumerator}; the path-node mask, the semantics and the output mask are applied there. The
 * package-private {@code forceEnumeration} constructor flag runs a walk pattern through the
 * enumerator for differential tests; its steps must then project the relationship {@code _ID}.
 *
 * <p>Rows are written on the coordinator into one leased {@link RowBuffer} of (bound node ID,
 * neighbour node ID, INT64 length). The limit completes the pipeline early through {@link
 * WorkerContext#completeAt}. An empty recursive pattern (the binder emptied the relationship
 * entries) emits no row at all, not even a length-0 one, as the native capture requires.
 *
 * <p>Lifetime: immutable plan prototype ({@code IMMUTABLE_PLAN}); a {@link RecursiveExtendShared}
 * holds every per-execution buffer.
 */
public final class RecursiveExtend implements IterativeSink, RowBufferSource {

  /** The layout of a tracked path's element-ID columns, as the planner types them. */
  public static final VectorLayout ELEMENT_IDS =
      io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors.layoutOf(
          io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.list(
              io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.INTERNAL_ID));

  private final int id;
  private final RecursiveGraph graph;
  private final NodeTableSource[] nodeTables;
  private final long[] boundTableIds;
  private final long[] outputTableIds;
  private final int lowerBound;
  private final int upperBound;
  private final long limit;
  private final boolean recording;
  private final boolean forceEnumeration;
  // Every consumer depends on the set of rows only: emit each level entry once, not once per walk.
  private final boolean distinctWalks;
  private final boolean weightedWalks;
  private final boolean inputNodeMasked;
  private final boolean outputNodeMasked;
  private final boolean emptyPattern;
  private final boolean trackPath;
  private final boolean reversePath;
  private final PathSemantic semantic;
  private final ExpressionDescription[] stepPredicates;
  private final List<String> names;
  private final List<VectorLayout> layouts;
  private final String description;
  private final TimeRespecting timeRespecting;
  private final Shortest shortest;
  private final RecursiveGraph reversedGraph;

  /**
   * How many times fewer masked nodes the output end needs for a walk to start there; see {@code
   * startsAtOutput}.
   */
  static final int REVERSE_RATIO = 4;

  // A source-parallel walk runs only with more sources than this per slot.
  static final int PARALLEL_SOURCES_PER_SLOT = 64;

  // The source offsets one slot job claims at a time.
  static final long SOURCE_MORSEL = 256;

  private final int hash;

  /**
   * The mapper's constructor.
   *
   * @param graph the topology; one step per relationship table and direction
   * @param nodeTables the node sources in {@code graph.nodes()} order
   * @param boundTableIds the node tables of the bound node, the search sources
   * @param outputTableIds the node tables a destination may belong to
   * @param limit the pushed-down row limit, or {@link Long#MAX_VALUE}
   * @param recording whether runs record parents and enumerate paths
   * @param emptyPattern whether the binder emptied the relationship entries; no row is emitted
   * @param stepPredicates one predicate per graph step, or {@code null} when the step has none
   */
  public RecursiveExtend(
      int id,
      RecursiveGraph graph,
      NodeTableSource[] nodeTables,
      long[] boundTableIds,
      long[] outputTableIds,
      int lowerBound,
      int upperBound,
      long limit,
      boolean recording,
      boolean inputNodeMasked,
      boolean outputNodeMasked,
      boolean emptyPattern,
      PathSemantic semantic,
      ExpressionDescription[] stepPredicates,
      List<String> names,
      List<VectorLayout> layouts,
      String description) {
    this(
        id,
        graph,
        nodeTables,
        boundTableIds,
        outputTableIds,
        lowerBound,
        upperBound,
        limit,
        recording,
        false,
        inputNodeMasked,
        outputNodeMasked,
        emptyPattern,
        semantic,
        stepPredicates,
        names,
        layouts,
        description);
  }

  /** A walk-pattern operator forced through the path enumerator by a differential test. */
  public RecursiveExtend(
      int id,
      RecursiveGraph graph,
      NodeTableSource[] nodeTables,
      long[] boundTableIds,
      long[] outputTableIds,
      int lowerBound,
      int upperBound,
      long limit,
      boolean recording,
      boolean forceEnumeration,
      boolean inputNodeMasked,
      boolean outputNodeMasked,
      boolean emptyPattern,
      PathSemantic semantic,
      ExpressionDescription[] stepPredicates,
      List<String> names,
      List<VectorLayout> layouts,
      String description) {
    this(
        id,
        graph,
        nodeTables,
        boundTableIds,
        outputTableIds,
        lowerBound,
        upperBound,
        limit,
        recording,
        forceEnumeration,
        inputNodeMasked,
        outputNodeMasked,
        emptyPattern,
        false,
        false,
        semantic,
        stepPredicates,
        names,
        layouts,
        description,
        null,
        null);
  }

  /**
   * The constructor of every form. With {@code trackPath} each row also carries the path's
   * intermediate node IDs and relationship IDs as two {@code LIST(INTERNAL_ID)} columns after the
   * length, which requires recording; {@code reversePath} reports them from the destination to the
   * source, for a search that started at the pattern's right node. {@code timeRespecting}, when not
   * null, runs every source through a {@link TimeRespectingSearch} instead of the frontier runtime;
   * it requires a non-recording walk. {@code shortest}, when not null, runs native's shortest-path
   * kinds: an unweighted one records first visits and enumerates them, or, bound to a single
   * destination node, runs a {@link BidirectionalShortestSearch}; a weighted one runs a {@link
   * WeightedShortestSearch} and adds its cost column last.
   */
  public RecursiveExtend(
      int id,
      RecursiveGraph graph,
      NodeTableSource[] nodeTables,
      long[] boundTableIds,
      long[] outputTableIds,
      int lowerBound,
      int upperBound,
      long limit,
      boolean recording,
      boolean forceEnumeration,
      boolean inputNodeMasked,
      boolean outputNodeMasked,
      boolean emptyPattern,
      boolean trackPath,
      boolean reversePath,
      PathSemantic semantic,
      ExpressionDescription[] stepPredicates,
      List<String> names,
      List<VectorLayout> layouts,
      String description,
      TimeRespecting timeRespecting,
      Shortest shortest) {
    this(
        id,
        graph,
        nodeTables,
        boundTableIds,
        outputTableIds,
        lowerBound,
        upperBound,
        limit,
        recording,
        forceEnumeration,
        inputNodeMasked,
        outputNodeMasked,
        emptyPattern,
        trackPath,
        reversePath,
        semantic,
        stepPredicates,
        names,
        layouts,
        description,
        timeRespecting,
        shortest,
        WalkRows.EVERY_WALK,
        null);
  }

  /**
   * The constructor of every form, with {@code walkRows}: a plain walk (not recording, not
   * time-respecting, no shortest search, no limit) emits each level entry once when its consumers
   * depend on the set of its rows only ({@link WalkRows#DISTINCT}, run without multiplicity), or
   * once with its walk count in a last {@code INT64} column of {@code layouts} ({@link
   * WalkRows#WEIGHTED}), which the scan of its rows turns into batch multiplicity.
   */
  public RecursiveExtend(
      int id,
      RecursiveGraph graph,
      NodeTableSource[] nodeTables,
      long[] boundTableIds,
      long[] outputTableIds,
      int lowerBound,
      int upperBound,
      long limit,
      boolean recording,
      boolean forceEnumeration,
      boolean inputNodeMasked,
      boolean outputNodeMasked,
      boolean emptyPattern,
      boolean trackPath,
      boolean reversePath,
      PathSemantic semantic,
      ExpressionDescription[] stepPredicates,
      List<String> names,
      List<VectorLayout> layouts,
      String description,
      TimeRespecting timeRespecting,
      Shortest shortest,
      WalkRows walkRows,
      RecursiveGraph reversedGraph) {
    if (walkRows != WalkRows.EVERY_WALK
        && (recording || forceEnumeration || timeRespecting != null || shortest != null))
      throw new IllegalArgumentException("distinct walks require a plain, non-recording walk");
    if (walkRows == WalkRows.WEIGHTED && limit != Long.MAX_VALUE)
      throw new IllegalArgumentException("weighted walks count every walk; they take no limit");
    if (shortest != null && (timeRespecting != null || (!recording && !emptyPattern)))
      throw new IllegalArgumentException("a shortest search records paths and is not temporal");
    if (shortest != null
        && shortest.weighted()
        && !emptyPattern
        && shortest.weights().length != graph.steps().size())
      throw new IllegalArgumentException("shortest: one weight per step");
    if (timeRespecting != null && (recording || forceEnumeration || trackPath))
      throw new IllegalArgumentException("timeRespecting requires a non-recording walk");
    if (timeRespecting != null && timeRespecting.valueColumns().length != graph.steps().size())
      throw new IllegalArgumentException("timeRespecting: one value column per step");
    if (trackPath && !recording && !emptyPattern)
      throw new IllegalArgumentException("trackPath requires recording steps");
    if (layouts.size()
        != (trackPath ? 5 : 3)
            + (shortest != null && shortest.weighted() ? 1 : 0)
            + (walkRows == WalkRows.WEIGHTED ? 1 : 0))
      throw new IllegalArgumentException(
          "three output columns, five with path tracking, one more with a cost or a walk count");
    if (lowerBound < 0 || upperBound < lowerBound) throw new IllegalArgumentException("bounds");
    if (limit < 0) throw new IllegalArgumentException("limit");
    if (nodeTables.length != graph.nodes().size())
      throw new IllegalArgumentException("one node source per graph node table");
    if (forceEnumeration && !recording)
      throw new IllegalArgumentException("forceEnumeration requires recording steps");
    if (!emptyPattern && graph.steps().isEmpty())
      throw new IllegalArgumentException("graph has no relationship steps");
    if (reversedGraph != null
        && (recording
            || forceEnumeration
            || timeRespecting != null
            || shortest != null
            || limit != Long.MAX_VALUE
            || (!inputNodeMasked && !outputNodeMasked)
            || reversedGraph.nodes().size() != graph.nodes().size()
            || reversedGraph.steps().size() != graph.steps().size()))
      throw new IllegalArgumentException(
          "a reversed graph serves a plain, unlimited walk masked at an end");
    this.id = id;
    this.graph = graph;
    this.nodeTables = nodeTables.clone();
    this.boundTableIds = boundTableIds.clone();
    this.outputTableIds = outputTableIds.clone();
    this.lowerBound = lowerBound;
    this.upperBound = upperBound;
    this.limit = limit;
    this.recording = recording;
    this.forceEnumeration = forceEnumeration;
    this.distinctWalks = walkRows == WalkRows.DISTINCT;
    this.weightedWalks = walkRows == WalkRows.WEIGHTED;
    this.inputNodeMasked = inputNodeMasked;
    this.outputNodeMasked = outputNodeMasked;
    this.emptyPattern = emptyPattern;
    this.trackPath = trackPath;
    this.reversePath = reversePath;
    this.semantic = semantic;
    this.stepPredicates = stepPredicates.clone();
    this.names = List.copyOf(names);
    this.layouts = List.copyOf(layouts);
    this.description = description;
    this.reversedGraph = reversedGraph;
    this.timeRespecting = timeRespecting;
    this.shortest = shortest;
    this.hash = 31 * id + PhysicalOperatorType.RECURSIVE_EXTEND.stableCode();
  }

  /**
   * An applied time-respecting condition: the search condition, per graph step the projected column
   * holding the property value, and the result form the optimizer proved for the extend's
   * consumers, and the database's temporal adjacency store when the opt-in rule marked ordered
   * steps and the store is enabled, else {@code null}.
   */
  public record TimeRespecting(
      PlannedCondition condition,
      int[] valueColumns,
      TimeRespectingSearch.ResultForm form,
      io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore adjacency) {
    public TimeRespecting {
      java.util.Objects.requireNonNull(condition, "condition");
      java.util.Objects.requireNonNull(form, "form");
      valueColumns = valueColumns.clone();
    }

    @Override
    public int[] valueColumns() {
      return valueColumns.clone();
    }
  }

  /**
   * A time-respecting condition as planned: its gap or window bound may be a query parameter, so
   * the search condition is resolved once per execution.
   */
  public record PlannedCondition(
      TimeRespectingSearch.Values values,
      boolean reversed,
      TimeRespectingSearch.Comparison order,
      PlannedBound gap,
      PlannedBound window) {

    /**
     * The search condition of one execution, or {@code null} when a parameter bound is null: its
     * conjunct is then null for every walk, so no row passes.
     */
    TimeRespectingSearch.Condition resolve(
        io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters parameters) {
      TimeRespectingSearch.IntervalBound resolvedGap = gap == null ? null : gap.resolve(parameters);
      TimeRespectingSearch.IntervalBound resolvedWindow =
          window == null ? null : window.resolve(parameters);
      if ((gap != null && resolvedGap == null) || (window != null && resolvedWindow == null)) {
        return null;
      }
      return new TimeRespectingSearch.Condition(
          values, reversed, order, resolvedGap, resolvedWindow);
    }
  }

  /**
   * A gap or window bound: {@code literal}, or query parameter {@code parameter} compared with
   * {@code comparison}. An {@code INTERVAL} parameter's value is its two execution words, an {@code
   * INT64} day count a {@code Long}.
   */
  public record PlannedBound(
      TimeRespectingSearch.IntervalBound literal,
      TimeRespectingSearch.Comparison comparison,
      int parameter,
      io.github.semyonsinchenko.ladybug4j.expression.SourceRef source) {

    TimeRespectingSearch.IntervalBound resolve(
        io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters parameters) {
      if (literal != null) return literal;
      Object value = parameters.value(parameter, source);
      return switch (value) {
        case null -> null;
        case io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128 interval ->
            new TimeRespectingSearch.IntervalBound(comparison, interval.low(), interval.high());
        case Long days -> new TimeRespectingSearch.IntervalBound(comparison, 0, days);
        default ->
            throw new IllegalStateException(
                "time-respecting bound "
                    + source.renderedText()
                    + ": unexpected parameter value "
                    + value.getClass().getSimpleName());
      };
    }
  }

  TimeRespecting timeRespecting() {
    return timeRespecting;
  }

  /** The shortest-path search, or {@code null} for a variable-length pattern. */
  Shortest shortest() {
    return shortest;
  }

  /**
   * A shortest-path search: {@code allPaths} keeps every tied path, otherwise one per destination.
   * A weighted search has one weight per graph step and the native function name its weight errors
   * report; an unweighted one has {@code null} weights.
   */
  public record Shortest(
      boolean allPaths, WeightedShortestSearch.StepWeight[] weights, String function) {
    public Shortest {
      if ((weights == null) != (function == null))
        throw new IllegalArgumentException("a weighted search names its function");
      weights = weights == null ? null : weights.clone();
    }

    boolean weighted() {
      return weights != null;
    }
  }

  boolean enumerating() {
    return recording || forceEnumeration;
  }

  boolean emptyPattern() {
    return emptyPattern;
  }

  boolean trackPath() {
    return trackPath;
  }

  boolean reversePath() {
    return reversePath;
  }

  RecursiveGraph graph() {
    return graph;
  }

  /**
   * The graph with every step's directions reversed, or null: a walk from the output end over it
   * reaches the input end along the same walks, so a run may start at whichever masked end holds
   * fewer nodes.
   */
  RecursiveGraph reversedGraph() {
    return reversedGraph;
  }

  NodeTableSource[] nodeTables() {
    return nodeTables;
  }

  long[] boundTableIds() {
    return boundTableIds;
  }

  long[] outputTableIds() {
    return outputTableIds;
  }

  int lowerBound() {
    return lowerBound;
  }

  int upperBound() {
    return upperBound;
  }

  long limit() {
    return limit;
  }

  boolean inputNodeMasked() {
    return inputNodeMasked;
  }

  boolean outputNodeMasked() {
    return outputNodeMasked;
  }

  PathSemantic semantic() {
    return semantic;
  }

  ExpressionDescription[] stepPredicates() {
    return stepPredicates;
  }

  /** Whether at least one relationship step evaluates a predicate. */
  public boolean hasEdgePredicate() {
    for (ExpressionDescription predicate : stepPredicates) {
      if (predicate != null) return true;
    }
    return false;
  }

  /** The code generation backend that runs a relationship step predicate. */
  public String edgeStepKind() {
    return "build-time kernels";
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.RECURSIVE_EXTEND;
  }

  @Override
  public String describe() {
    return description;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new RecursiveExtendShared(this, context);
  }

  @Override
  public void iterate(LevelRunner runner) {
    RecursiveExtendShared shared = (RecursiveExtendShared) runner.execution().sharedState(id);
    shared.iterate(runner);
  }

  @Override
  public PhysicalOperator producer() {
    return this;
  }

  @Override
  public List<VectorLayout> layouts() {
    return layouts;
  }

  @Override
  public List<String> names() {
    return names;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  /** The per-execution state: the output rows, the runtime, the masks, and the profile counters. */
  static final class RecursiveExtendShared implements OperatorSharedState, RowBufferSource {

    // The rows of every frontier, path, and output chunk: the execution's vector capacity.
    private final int capacity;

    private final RecursiveExtend operator;
    private final ExecutionContext context;
    private final long[] nodeTableIds;

    /** Graph node-table index to "is one of the operator's output tables". */
    private final boolean[] outputTables;

    private final MaskBindings inputMasks;
    private final MaskBindings outputMasks;
    private final MaskBindings pathMasks;
    private final RowBuffer rows;
    private FrontierRuntime runtime;
    // Whether the walk runs from the output end over the reversed graph, emitting rows swapped.
    private boolean reversed;
    // The destinations an unweighted shortest search ends at; null when it runs every level.
    private ShortestDestinations destinations;
    private long enumerated;
    private long emitted;
    private boolean closed;

    RecursiveExtendShared(RecursiveExtend operator, ExecutionContext context) {
      this.operator = operator;
      this.context = context;
      this.capacity = context.vectorCapacity();
      this.nodeTableIds = new long[operator.graph().nodes().size()];
      this.outputTables = new boolean[nodeTableIds.length];
      for (int t = 0; t < nodeTableIds.length; t++) {
        nodeTableIds[t] = operator.graph().nodes().get(t).tableId();
        outputTables[t] = contains(operator.outputTableIds(), nodeTableIds[t]);
      }
      MaskBindings input = null;
      MaskBindings output = null;
      MaskBindings path = null;
      RowBuffer buffer = null;
      try {
        if (operator.inputNodeMasked()) {
          input = resolve(SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE);
        }
        if (operator.outputNodeMasked()) {
          output = resolve(SemiMaskTargetType.RECURSIVE_EXTEND_OUTPUT_NODE);
        }
        path = resolve(SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE);
        if (!operator.emptyPattern()) {
          buffer =
              new RowBuffer(
                  operator.layouts(),
                  context.governor(),
                  context.queryScope(),
                  context.vectorCapacity());
        }
      } catch (RuntimeException | Error failure) {
        closeMasks(path, output, input, failure);
        throw failure;
      }
      this.inputMasks = input;
      this.outputMasks = output;
      this.pathMasks = path;
      this.rows = buffer;
    }

    private static boolean contains(long[] ids, long id) {
      for (long candidate : ids) {
        if (candidate == id) return true;
      }
      return false;
    }

    private MaskBindings resolve(SemiMaskTargetType targetType) {
      List<Integer> maskerIds = new ArrayList<>();
      for (int maskerId : context.maskersOf(operator.id())) {
        SemiMasker.Masks masks = (SemiMasker.Masks) context.sharedState(maskerId);
        if (masks.targetType() == targetType) {
          maskerIds.add(maskerId);
        }
      }
      if (maskerIds.isEmpty()) return null;
      int[] ids = new int[maskerIds.size()];
      for (int i = 0; i < ids.length; i++) ids[i] = maskerIds.get(i);
      return MaskBindings.resolve(context, ids, nodeTableIds);
    }

    private static void closeMasks(
        MaskBindings path, MaskBindings output, MaskBindings input, Throwable failure) {
      for (MaskBindings masks : new MaskBindings[] {path, output, input}) {
        if (masks == null) continue;
        try {
          masks.close();
        } catch (RuntimeException closeFailure) {
          failure.addSuppressed(closeFailure);
        }
      }
    }

    void iterate(LevelRunner runner) {
      if (operator.emptyPattern()) {
        runner.recordPaths(0, 0);
        return;
      }
      WorkerContext coordinator = runner.worker(0);
      if (operator.timeRespecting() != null) {
        searchTimeRespecting(runner, coordinator);
        return;
      }
      Shortest shortest = operator.shortest();
      if (shortest != null && shortest.weighted()) {
        searchWeighted(runner, coordinator, shortest);
        return;
      }
      if (shortest != null && searchBidirectional(runner, coordinator, shortest)) {
        return;
      }
      RecursiveRun policy =
          new RecursiveRun(
              shortest != null
                  ? io.github.semyonsinchenko.ladybug4j.graph.Activation.FIRST_VISIT
                  : io.github.semyonsinchenko.ladybug4j.graph.Activation.WALK,
              !operator.enumerating() && !operator.distinctWalks,
              operator.enumerating(),
              List.of(),
              operator.upperBound());
      reversed = shortest == null && !operator.enumerating() && startsAtOutput();
      if (reversed) {
        runner.execution().profile().add(QueryProfile.Metric.REVERSED_WALKS, operator.id(), 1);
      }
      if (shortest == null && !operator.enumerating() && walksSourcesInParallel(runner)) {
        try {
          walkSourcesInParallel(runner, policy);
        } finally {
          runner.recordPaths(enumerated, emitted);
        }
        return;
      }
      try {
        runtime =
            new FrontierRuntime(
                reversed ? operator.reversedGraph() : operator.graph(),
                policy,
                coordinator.snapshot(),
                coordinator.governor(),
                runner.execution().queryScope(),
                runner.slots(),
                capacity,
                stepFactory(runner));
        destinations = null;
        if (shortest != null) {
          // A node failing the node predicate is a destination, never an intermediate node.
          runtime.expandOnly(masks(pathMasks));
          // One parent per node suffices for one shortest path per destination; every tied path
          // needs every parent edge, which only top-down levels record.
          if (!shortest.allPaths()) {
            runtime.chooseDirections(
                io.github.semyonsinchenko.ladybug4j.graph.FrontierRuntime.Direction.PER_LEVEL);
          }
          destinations = ShortestDestinations.of(outputMasks, outputTables);
        }
        if (operator.enumerating()) {
          enumerate(runner, coordinator);
        } else {
          walk(runner, coordinator);
        }
      } catch (RuntimeException | Error failure) {
        closeRuntime(failure);
        throw failure;
      } finally {
        if (runtime != null) {
          runner.record(runtime);
          // The probe pipeline needs no per-node frontier arrays or parent buffers; release them
          // now instead of holding them for the whole execution.
          runtime.close();
          runtime = null;
        }
        runner.recordPaths(enumerated, emitted);
      }
    }

    /**
     * A weighted shortest-path search on the coordinator, one source at a time in source order,
     * each source's paths emitted before the next source runs. A negative or null weight fails as
     * native's runtime error.
     */
    private void searchWeighted(LevelRunner runner, WorkerContext coordinator, Shortest shortest) {
      MemoryGovernor governor = coordinator.governor();
      MemoryScope scope = coordinator.scope();
      try (WeightedShortestSearch search =
              new WeightedShortestSearch(
                  operator.graph(),
                  shortest.weights(),
                  operator.upperBound(),
                  shortest.allPaths(),
                  shortest.function(),
                  coordinator.snapshot(),
                  governor,
                  runner.execution().queryScope(),
                  capacity,
                  stepFactory(runner));
          DataChunk paths = weightedPathChunk(governor, scope, operator.trackPath());
          Emitter emitter = new Emitter(governor, scope, runner.control(), null)) {
        search.expandOnly(masks(pathMasks));
        boolean track = operator.trackPath();
        forEachSource(
            runner,
            null,
            (table, offset) -> {
              if (emitter.stopped || emitted >= operator.limit()) return;
              try {
                search.run(table, offset, runner.control());
              } catch (WeightedShortestSearch.InvalidWeightException failure) {
                throw io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException
                    .runtime(failure.getMessage());
              }
              while (!emitter.stopped) {
                int count =
                    search.fill(
                        paths.vector(0),
                        paths.vector(1),
                        paths.vector(track ? 4 : 2),
                        track ? paths.vector(2) : null,
                        track ? paths.vector(3) : null,
                        operator.reversePath());
                if (count <= 0) break;
                emitter.begin();
                if (track) emitter.bindPaths(paths.vector(2).view(), paths.vector(3).view());
                emitter.bindCosts(paths.vector(track ? 4 : 2).view());
                ValueVector destinations = paths.vector(0);
                for (int i = 0; i < count; i++) {
                  long tableId = destinations.tableIdAt(i);
                  long dst = destinations.offsetAt(i);
                  if (!allows(tableId, dst)) continue;
                  if (!emitter.append(
                      nodeTableIds[table], offset, tableId, dst, paths.vector(1).getLong(i), i)) {
                    if (!emitter.stopped) complete(runner);
                    break;
                  }
                }
                emitter.flush();
              }
              enumerated += search.emittedPaths();
            });
        runner.recordPaths(enumerated, emitted);
      }
    }

    /**
     * An unweighted shortest search bound to one destination node, run from both ends on the
     * coordinator, one source at a time in source order. Applies when the output masks hold exactly
     * one node, no node predicate restricts the path, the lower bound is 1, and every step's
     * opposite direction is stored; returns false, having done nothing, otherwise.
     */
    private boolean searchBidirectional(
        LevelRunner runner, WorkerContext coordinator, Shortest shortest) {
      if (operator.lowerBound() != 1 || operator.distinctWalks || operator.weightedWalks) {
        return false;
      }
      if (masks(pathMasks) != null) return false;
      ShortestDestinations targets = ShortestDestinations.of(outputMasks, outputTables);
      if (targets == null || targets.size() != 1) return false;
      if (!BidirectionalShortestSearch.supports(operator.graph())) return false;
      MemoryGovernor governor = coordinator.governor();
      MemoryScope scope = coordinator.scope();
      boolean track = operator.trackPath();
      int targetTable = targets.table(0);
      long targetOffset = targets.offset(0);
      try (BidirectionalShortestSearch search =
              new BidirectionalShortestSearch(
                  operator.graph(),
                  operator.upperBound(),
                  shortest.allPaths(),
                  coordinator.snapshot(),
                  governor,
                  runner.execution().queryScope(),
                  capacity,
                  stepFactory(runner));
          DataChunk paths = pathChunk(governor, scope, track);
          Emitter emitter = new Emitter(governor, scope, runner.control(), null)) {
        try {
          forEachSource(
              runner,
              null,
              (table, offset) -> {
                if (emitter.stopped || emitted >= operator.limit()) return;
                search.run(table, offset, targetTable, targetOffset, runner.control());
                emitBidirectional(runner, search, emitter, paths, nodeTableIds[table], offset);
                enumerated += search.emittedPaths();
              });
        } finally {
          runner.record(search);
        }
      }
      runner.recordPaths(enumerated, emitted);
      return true;
    }

    private void emitBidirectional(
        LevelRunner runner,
        BidirectionalShortestSearch search,
        Emitter emitter,
        DataChunk paths,
        long sourceTableId,
        long sourceOffset) {
      boolean track = operator.trackPath();
      ValueVector destinations = paths.vector(0);
      ValueVector lengths = paths.vector(1);
      while (!emitter.stopped) {
        int count =
            search.fill(
                destinations,
                lengths,
                track ? paths.vector(2) : null,
                track ? paths.vector(3) : null,
                operator.reversePath());
        if (count <= 0) return;
        emitter.begin();
        if (track) emitter.bindPaths(paths.vector(2).view(), paths.vector(3).view());
        for (int i = 0; i < count; i++) {
          long tableId = destinations.tableIdAt(i);
          long offset = destinations.offsetAt(i);
          if (!allows(tableId, offset)) continue;
          if (!emitter.append(
              sourceTableId, sourceOffset, tableId, offset, lengths.getLong(i), i)) {
            if (!emitter.stopped) complete(runner);
            emitter.flush();
            return;
          }
        }
        emitter.flush();
      }
    }

    /** The fill chunk of a weighted search: destination, length, then elements, then cost. */
    private DataChunk weightedPathChunk(
        MemoryGovernor governor, MemoryScope scope, boolean trackPath) {
      DataChunk chunk = pathChunk(governor, scope, trackPath);
      try {
        chunk.setVector(
            trackPath ? 4 : 2,
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, false), capacity, chunk.state(), governor, scope));
        return chunk;
      } catch (RuntimeException | Error failure) {
        chunk.close();
        throw failure;
      }
    }

    /**
     * The time-respecting search on the coordinator, over batches of sources in source order. A
     * finished batch's emissions come by source, level and entry, the order of one search per
     * source; each is written once per walk, or once under a distinct result form.
     */
    private void searchTimeRespecting(LevelRunner runner, WorkerContext coordinator) {
      TimeRespecting plan = operator.timeRespecting();
      TimeRespectingSearch.Condition condition = plan.condition().resolve(context.parameters());
      if (condition == null) return;
      ExecutionOptions.TimeRespectingSettings settings = context.options().timeRespecting();
      int maxBatch = settings.sourceBatch() == 0 ? capacity : settings.sourceBatch();
      TimeRespectingSearch.ResultForm form =
          settings.resultForms() ? plan.form() : TimeRespectingSearch.ResultForm.WALKS;
      TimeRespectingSearch.Mode mode =
          new TimeRespectingSearch.Mode(
              operator.lowerBound(),
              form,
              settings.dominance() && form != TimeRespectingSearch.ResultForm.WALKS,
              maxBatch);
      try (TimeRespectingSearch search =
              new TimeRespectingSearch(
                  operator.graph(),
                  condition,
                  plan.valueColumns(),
                  operator.upperBound(),
                  mode,
                  plan.adjacency() != null
                      ? new TimeRespectingSearch.OrderedSteps(
                          plan.adjacency(), () -> coordinator.checkCancelled(operator.id()))
                      : null,
                  coordinator.snapshot(),
                  coordinator.governor(),
                  runner.execution().queryScope(),
                  capacity,
                  stepFactory(runner));
          Emitter emitter =
              new Emitter(coordinator.governor(), coordinator.scope(), runner.control(), null)) {
        SourceBatch batch =
            new SourceBatch(search, emitter, runner, maxBatch, operator.limit() != Long.MAX_VALUE);
        try {
          forEachSource(runner, null, batch::add);
          batch.run();
        } finally {
          runner.record(search);
          coordinator.profile().recordAdjacencyMode(operator.id(), search.adjacencyAccessPath());
        }
      }
      enumerated = emitted;
    }

    /**
     * The sources of the next time-respecting batch. A batch starts at {@code maxBatch} sources, or
     * at one under a pushed-down limit, and its size then follows {@link
     * TimeRespectingSearch#nextBatchSize}.
     */
    private final class SourceBatch {
      private final TimeRespectingSearch search;
      private final Emitter emitter;
      private final LevelRunner runner;
      private final int maxBatch;
      private final int[] tables;
      private final long[] offsets;
      private int size;
      private int count;
      private boolean finished;

      SourceBatch(
          TimeRespectingSearch search,
          Emitter emitter,
          LevelRunner runner,
          int maxBatch,
          boolean limited) {
        this.search = search;
        this.emitter = emitter;
        this.runner = runner;
        this.maxBatch = maxBatch;
        this.tables = new int[maxBatch];
        this.offsets = new long[maxBatch];
        this.size = limited ? 1 : maxBatch;
      }

      void add(int table, long offset) {
        if (finished) return;
        tables[count] = table;
        offsets[count] = offset;
        if (++count == size) run();
      }

      /** Searches and emits the collected sources; a no-op without any. */
      void run() {
        if (finished || count == 0) return;
        search.startBatch(tables, offsets, count);
        runner.level(0, count);
        while (search.advance(runner.control())) runner.level(search.level(), search.size());
        if (runner.control().stopRequested()) {
          finished = true;
          return;
        }
        search.finishBatch();
        finished = !emit();
        size = search.nextBatchSize(count, maxBatch);
        count = 0;
      }

      /** Writes the batch's emissions; false at the limit or after a stop. */
      private boolean emit() {
        for (int i = 0; i < search.emissionCount(); i++) {
          long tableId = nodeTableIds[search.emittedTable(i)];
          long offset = search.emittedOffset(i);
          if (!allows(tableId, offset)) continue;
          int source = search.emittedSource(i);
          long sourceTableId = nodeTableIds[tables[source]];
          long multiplicity = search.emittedMultiplicity(i);
          int length = search.emittedLevel(i);
          for (long copy = 0; copy < multiplicity; copy++) {
            if (!emitter.append(sourceTableId, offsets[source], tableId, offset, length)) {
              if (!emitter.stopped) complete(runner);
              return false;
            }
          }
        }
        emitter.flush();
        return !emitter.stopped;
      }
    }

    private void closeRuntime(Throwable failure) {
      if (runtime == null) return;
      try {
        runtime.close();
      } catch (RuntimeException | Error closeFailure) {
        failure.addSuppressed(closeFailure);
      } finally {
        runtime = null;
      }
    }

    private EdgeStepFactory stepFactory(LevelRunner runner) {
      return (slot, step, neighbours) -> {
        ExpressionDescription predicate = operator.stepPredicates()[step];
        if (predicate == null) return null;
        // The runtime's per-slot scan owns and closes the step; registering it with the runner
        // would close the same resource twice.
        return new PredicateEdgeStep(predicate, neighbours, runner.worker(slot));
      };
    }

    private void walk(LevelRunner runner, WorkerContext coordinator) {
      MemoryGovernor governor = coordinator.governor();
      MemoryScope scope = coordinator.scope();
      // Distinct walks run without multiplicities, so their sources carry no multiplicity column.
      boolean withoutMultiplicity = operator.distinctWalks;
      try (DataChunk source = sourceChunk(governor, scope, withoutMultiplicity);
          DataChunk frontier = idChunk(governor, scope);
          Emitter emitter = new Emitter(governor, scope, runner.control(), null)) {
        long[] multiplicities = new long[capacity];
        LevelSink sink =
            (level, view) -> {
              runner.level(level, view);
              if (level >= operator.lowerBound()
                  && !emitWalk(level, view, frontier, multiplicities, emitter, runner, runtime)) {
                return false;
              }
              return destinations == null || !destinations.allReached(runtime);
            };
        forEachSource(
            runner,
            source,
            (table, offset) -> {
              fillSource(source, table, offset, withoutMultiplicity);
              if (destinations != null) destinations.begin();
              runtime.run(source, runner, runner.control(), sink);
            });
        // A walk does not enumerate: each emitted row is one walk of the multiset.
        enumerated = emitted;
      }
    }

    /**
     * Whether a walk runs its sources on every worker, each worker with its own single-slot
     * runtime: a walk without a limit, over more than {@link #PARALLEL_SOURCES_PER_SLOT} sources
     * per slot.
     */
    private boolean walksSourcesInParallel(LevelRunner runner) {
      if (!context.options().parallelWalkSources()
          || runner.slots() < 2
          || operator.limit() != Long.MAX_VALUE) {
        return false;
      }
      SemiMask[] inputMask = masks(reversed ? outputMasks : inputMasks);
      long sources = 0;
      for (int table = 0; table < nodeTableIds.length; table++) {
        if (!sourceTable(table)) continue;
        SemiMask mask = inputMask == null ? null : inputMask[table];
        sources += mask == null ? sizeOf(table) : mask.getNumMaskedNodes();
      }
      return sources > (long) PARALLEL_SOURCES_PER_SLOT * runner.slots();
    }

    private boolean sourceTable(int table) {
      return reversed ? outputTables[table] : isBoundTable(nodeTableIds[table]);
    }

    private long sizeOf(int table) {
      return operator.graph().nodes().get(table).maxOffset() + 1;
    }

    /**
     * Runs the walk's sources on every slot: each slot job claims morsels of {@link #SOURCE_MORSEL}
     * source offsets in table order and runs each source on its own runtime, its levels inline,
     * appending its output batches to the shared rows under the rows' lock.
     */
    private void walkSourcesInParallel(LevelRunner runner, RecursiveRun policy) {
      SemiMask[] inputMask = masks(reversed ? outputMasks : inputMasks);
      long[] starts = new long[nodeTableIds.length + 1];
      for (int table = 0; table < nodeTableIds.length; table++) {
        starts[table + 1] = starts[table] + (sourceTable(table) ? sizeOf(table) : 0);
      }
      AtomicLong next = new AtomicLong();
      FrontierRuntime[] runtimes = new FrontierRuntime[runner.slots()];
      runner.execution().profile().add(QueryProfile.Metric.PARALLEL_SOURCE_WALKS, operator.id(), 1);
      runner.run(
          runner.slots(),
          slot -> walkSlot(runner, slot, policy, inputMask, starts, next, runtimes));
      for (FrontierRuntime slotRuntime : runtimes) {
        if (slotRuntime != null) runner.record(slotRuntime);
      }
      // A walk does not enumerate: each emitted row is one walk of the multiset.
      enumerated = emitted;
    }

    private void walkSlot(
        LevelRunner runner,
        int slot,
        RecursiveRun policy,
        SemiMask[] inputMask,
        long[] starts,
        AtomicLong next,
        FrontierRuntime[] runtimes) {
      WorkerContext worker = runner.worker(slot);
      IterationControl control = runner.control(slot);
      IterationControl slotControl =
          new IterationControl() {
            @Override
            public boolean stopRequested() {
              return control.stopRequested();
            }

            @Override
            public IterationControl forSlot(int ignored) {
              return control;
            }
          };
      LevelExecutor inline =
          new LevelExecutor() {
            @Override
            public int slots() {
              return 1;
            }

            @Override
            public void run(int jobs, io.github.semyonsinchenko.ladybug4j.graph.LevelJob job) {
              job.run(0);
            }
          };
      EdgeStepFactory steps =
          (ignored, step, neighbours) -> {
            ExpressionDescription predicate = operator.stepPredicates()[step];
            return predicate == null ? null : new PredicateEdgeStep(predicate, neighbours, worker);
          };
      MemoryGovernor governor = worker.governor();
      MemoryScope scope = worker.scope();
      boolean withoutMultiplicity = operator.distinctWalks;
      try (FrontierRuntime slotRuntime =
              new FrontierRuntime(
                  reversed ? operator.reversedGraph() : operator.graph(),
                  policy,
                  worker.snapshot(),
                  governor,
                  scope,
                  1,
                  capacity,
                  steps);
          DataChunk source = sourceChunk(governor, scope, withoutMultiplicity);
          DataChunk frontier = idChunk(governor, scope);
          Emitter emitter = new Emitter(governor, scope, slotControl, worker.profile())) {
        runtimes[slot] = slotRuntime;
        long[] multiplicities = new long[capacity];
        LevelSink sink =
            (level, view) -> {
              runner.level(level, view);
              return level < operator.lowerBound()
                  || emitWalk(level, view, frontier, multiplicities, emitter, runner, slotRuntime);
            };
        long total = starts[nodeTableIds.length];
        int table = 0;
        for (long first = next.getAndAdd(SOURCE_MORSEL);
            first < total;
            first = next.getAndAdd(SOURCE_MORSEL)) {
          while (starts[table + 1] <= first) table++;
          long end = Math.min(first + SOURCE_MORSEL, total);
          // A morsel may cross into later tables; each table's part runs in offset order.
          for (int t = table; t < nodeTableIds.length && starts[t] < end; t++) {
            if (starts[t + 1] == starts[t]) continue;
            long from = Math.max(first, starts[t]) - starts[t];
            long to = Math.min(end, starts[t + 1]) - starts[t];
            if (!walkRange(
                t,
                from,
                to,
                inputMask,
                source,
                withoutMultiplicity,
                slotRuntime,
                inline,
                slotControl,
                sink)) {
              return;
            }
          }
        }
      }
    }

    /** Runs the sources of offsets [from, to) of node table {@code table}; false after a stop. */
    private boolean walkRange(
        int table,
        long from,
        long to,
        SemiMask[] inputMask,
        DataChunk source,
        boolean withoutMultiplicity,
        FrontierRuntime slotRuntime,
        LevelExecutor inline,
        IterationControl control,
        LevelSink sink) {
      SemiMask mask = inputMask == null ? null : inputMask[table];
      NodeTableSource nodeTable = operator.nodeTables()[table];
      long offset = mask == null ? from : mask.nextMasked(from, to);
      while (offset >= 0 && offset < to) {
        if (nodeTable.isVisible(offset)) {
          if (control.stopRequested()) return false;
          fillSource(source, table, offset, withoutMultiplicity);
          slotRuntime.run(source, inline, control, sink);
        }
        offset = mask == null ? offset + 1 : mask.nextMasked(offset + 1, to);
      }
      return true;
    }

    private boolean emitWalk(
        int level,
        FrontierView view,
        DataChunk frontier,
        long[] multiplicities,
        Emitter emitter,
        LevelRunner runner,
        FrontierRuntime runtime) {
      for (long from = 0; from < view.size(); ) {
        int count = view.fill((int) from, frontier.vector(0), multiplicities);
        if (count <= 0) break;
        frontier.reset(count);
        ValueVector ids = frontier.vector(0);
        if (operator.weightedWalks) {
          if (!emitWeighted(level, count, ids, multiplicities, emitter, runtime)) {
            return emitter.stopped ? false : complete(runner);
          }
          from += count;
          continue;
        }
        for (int i = 0; i < count; i++) {
          long tableId = ids.tableIdAt(i);
          long offset = ids.offsetAt(i);
          if (!allows(tableId, offset)) continue;
          long multiplicity = operator.distinctWalks ? 1 : multiplicities[i];
          long sourceTable = runtime.sourceTableId();
          long sourceOffset = runtime.sourceOffset();
          for (long copy = 0; copy < multiplicity; copy++) {
            boolean appended =
                reversed
                    ? emitter.append(tableId, offset, sourceTable, sourceOffset, level)
                    : emitter.append(sourceTable, sourceOffset, tableId, offset, level);
            if (!appended) {
              return emitter.stopped ? false : complete(runner);
            }
          }
        }
        from += count;
      }
      emitter.flush();
      return !emitter.stopped;
    }

    /**
     * Appends each of the {@code count} fill-batch entries once with its walk count, in ascending
     * walk-count order, so the scan of the rows finds long runs of one count; false after a stop.
     */
    private boolean emitWeighted(
        int level,
        int count,
        ValueVector ids,
        long[] multiplicities,
        Emitter emitter,
        FrontierRuntime runtime) {
      long[] order = emitter.order = HeapScratch.ensure(emitter.order, count, capacity);
      int bits = 32 - Integer.numberOfLeadingZeros(capacity);
      long sortable = 1L << (63 - bits);
      boolean sorted = true;
      for (int i = 0; i < count; i++) {
        long walks = multiplicities[i];
        sorted &= walks < sortable;
        order[i] = sorted ? (walks << bits) | i : i;
      }
      // A count too large to pack keeps the fill order: the rows are the same, the runs shorter.
      if (sorted) {
        Arrays.sort(order, 0, count);
      }
      long mask = (1L << bits) - 1;
      for (int k = 0; k < count; k++) {
        int i = sorted ? (int) (order[k] & mask) : k;
        long tableId = ids.tableIdAt(i);
        long offset = ids.offsetAt(i);
        if (!allows(tableId, offset)) continue;
        long sourceTable = runtime.sourceTableId();
        long sourceOffset = runtime.sourceOffset();
        boolean appended =
            reversed
                ? emitter.appendWeighted(
                    tableId, offset, sourceTable, sourceOffset, level, multiplicities[i])
                : emitter.appendWeighted(
                    sourceTable, sourceOffset, tableId, offset, level, multiplicities[i]);
        if (!appended) {
          return false;
        }
      }
      return true;
    }

    private void enumerate(LevelRunner runner, WorkerContext coordinator) {
      MemoryGovernor governor = coordinator.governor();
      MemoryScope scope = coordinator.scope();
      PathEnumerator enumerator = runtime.pathEnumerator();
      try (DataChunk source = sourceChunk(governor, scope, true);
          DataChunk paths = pathChunk(governor, scope, operator.trackPath());
          Emitter emitter = new Emitter(governor, scope, runner.control(), null)) {
        SemiMask[] pathMask = masks(pathMasks);
        SemiMask[] outputMask = masks(outputMasks);
        forEachSource(
            runner,
            source,
            (table, offset) -> {
              fillSource(source, table, offset, true);
              if (destinations != null) destinations.begin();
              runtime.run(
                  source,
                  runner,
                  runner.control(),
                  (level, view) -> {
                    runner.level(level, view);
                    return destinations == null || !destinations.allReached(runtime);
                  });
              long remaining =
                  operator.limit() == Long.MAX_VALUE ? Long.MAX_VALUE : operator.limit() - emitted;
              if (remaining <= 0) return;
              enumerator.reset(
                  operator.lowerBound(),
                  operator.semantic(),
                  pathMask,
                  outputMask,
                  outputTables,
                  remaining,
                  operator.shortest() != null && !operator.shortest().allPaths());
              enumerateRun(runner, enumerator, emitter, paths, offset, nodeTableIds[table]);
            });
      }
    }

    private void enumerateRun(
        LevelRunner runner,
        PathEnumerator enumerator,
        Emitter emitter,
        DataChunk paths,
        long sourceOffset,
        long sourceTableId) {
      ValueVector destinations = paths.vector(0);
      ValueVector lengths = paths.vector(1);
      boolean track = operator.trackPath();
      while (true) {
        int count =
            track
                ? enumerator.fill(
                    destinations,
                    lengths,
                    paths.vector(2),
                    paths.vector(3),
                    operator.reversePath(),
                    runner.control())
                : enumerator.fill(destinations, lengths, runner.control());
        if (count <= 0) break;
        emitter.begin();
        if (track) {
          emitter.bindPaths(paths.vector(2).view(), paths.vector(3).view());
        }
        for (int i = 0; i < count; i++) {
          long tableId = destinations.tableIdAt(i);
          long offset = destinations.offsetAt(i);
          if (!allows(tableId, offset)) continue;
          if (!emitter.append(
              sourceTableId, sourceOffset, tableId, offset, lengths.getLong(i), i)) {
            if (!emitter.stopped) complete(runner);
            break;
          }
        }
        emitter.flush();
        if (emitter.stopped) break;
        if (enumerator.endedAtLimit()) {
          complete(runner);
          break;
        }
      }
      enumerated += enumerator.enumeratedPaths();
    }

    /** Whether an output table and the output mask admit a destination or level entry. */
    /**
     * Whether a walk may end at the node: one of the end's tables and masked by its mask, the
     * output end's, or the input end's for a reversed walk.
     */
    private boolean allows(long tableId, long offset) {
      boolean table = false;
      for (long id : reversed ? operator.boundTableIds() : operator.outputTableIds()) {
        if (id == tableId) {
          table = true;
          break;
        }
      }
      if (!table) return false;
      MaskBindings masks = reversed ? inputMasks : outputMasks;
      if (masks == null) return true;
      int index = graphIndex(tableId);
      SemiMask mask = index < 0 ? null : masks.mask(index);
      return mask == null || mask.isMasked(offset);
    }

    private int graphIndex(long tableId) {
      for (int t = 0; t < nodeTableIds.length; t++) {
        if (nodeTableIds[t] == tableId) return t;
      }
      return -1;
    }

    private static SemiMask[] masks(MaskBindings bindings) {
      if (bindings == null) return null;
      SemiMask[] masks = new SemiMask[bindings.maskCount()];
      boolean any = false;
      for (int t = 0; t < masks.length; t++) {
        masks[t] = bindings.mask(t);
        any |= masks[t] != null;
      }
      return any ? masks : null;
    }

    private interface SourceConsumer {
      void accept(int table, long offset);
    }

    private void forEachSource(LevelRunner runner, DataChunk source, SourceConsumer consumer) {
      if (operator.limit() == 0) {
        complete(runner);
        return;
      }
      SemiMask[] inputMask = masks(reversed ? outputMasks : inputMasks);
      for (int table = 0; table < nodeTableIds.length; table++) {
        if (reversed ? !outputTables[table] : !isBoundTable(nodeTableIds[table])) continue;
        long size = operator.graph().nodes().get(table).maxOffset() + 1;
        SemiMask mask = inputMask == null ? null : inputMask[table];
        NodeTableSource nodeTable = operator.nodeTables()[table];
        // A masked run jumps from one masked offset to the next instead of testing every offset.
        long offset = mask == null ? 0 : mask.nextMasked(0, size);
        while (offset >= 0 && offset < size) {
          if (nodeTable.isVisible(offset)) {
            if (runner.control().stopRequested()) return;
            consumer.accept(table, offset);
          }
          offset = mask == null ? offset + 1 : mask.nextMasked(offset + 1, size);
        }
      }
    }

    private boolean isBoundTable(long tableId) {
      for (long id : operator.boundTableIds()) {
        if (id == tableId) return true;
      }
      return false;
    }

    /**
     * Whether the walk starts at the output end: the operator has a reversed graph and the output
     * end's masked nodes number at most {@link #REVERSE_RATIO} times fewer than the input end's, an
     * end without a mask (none planned, or a masker that disabled it) counting every node of its
     * tables. Masks are final when the walk starts, so the counts are exact. A run pays a fixed
     * cost per source on top of the edges it reads, which the counts decide; the edges each end's
     * walks read are not known before running them.
     */
    private boolean startsAtOutput() {
      if (operator.reversedGraph() == null) return false;
      SemiMask[] input = masks(inputMasks);
      SemiMask[] output = masks(outputMasks);
      long inputNodes = 0;
      long outputNodes = 0;
      for (int table = 0; table < nodeTableIds.length; table++) {
        long size = operator.graph().nodes().get(table).maxOffset() + 1;
        if (isBoundTable(nodeTableIds[table])) {
          SemiMask mask = input == null ? null : input[table];
          inputNodes += mask == null ? size : mask.getNumMaskedNodes();
        }
        if (outputTables[table]) {
          SemiMask mask = output == null ? null : output[table];
          outputNodes += mask == null ? size : mask.getNumMaskedNodes();
        }
      }
      return outputNodes * REVERSE_RATIO <= inputNodes;
    }

    private boolean complete(LevelRunner runner) {
      if (runner.worker(0).completeAt(0)) {
        runner.execution().profile().add(QueryProfile.Metric.EARLY_COMPLETIONS, operator.id(), 1);
      }
      return false;
    }

    /** The one-row source chunk: an ID, then the multiplicity when the run tracks it. */
    private static DataChunk sourceChunk(
        MemoryGovernor governor, MemoryScope scope, boolean withoutMultiplicity) {
      DataChunk chunk = DataChunk.create(1, governor, scope);
      chunk.setVector(
          0,
          ValueVector.allocate(VectorLayout.internalId(false), 1, chunk.state(), governor, scope));
      if (!withoutMultiplicity) {
        chunk.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, false), 1, chunk.state(), governor, scope));
      }
      return chunk;
    }

    private void fillSource(DataChunk source, int table, long offset, boolean withoutMultiplicity) {
      source.reset(1);
      source.vector(0).openWriteView(0, 1).setId(0, nodeTableIds[table], offset);
      if (!withoutMultiplicity) {
        source.vector(1).openWriteView(0, 1).setLong(0, 1);
      }
    }

    private DataChunk idChunk(MemoryGovernor governor, MemoryScope scope) {
      DataChunk chunk = DataChunk.create(capacity, governor, scope);
      chunk.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(false), capacity, chunk.state(), governor, scope));
      return chunk;
    }

    private DataChunk pathChunk(MemoryGovernor governor, MemoryScope scope, boolean trackPath) {
      DataChunk chunk = DataChunk.create(capacity, governor, scope);
      chunk.setVector(
          0,
          ValueVector.allocate(
              VectorLayout.internalId(false), capacity, chunk.state(), governor, scope));
      chunk.setVector(
          1,
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), capacity, chunk.state(), governor, scope));
      if (trackPath) {
        for (int slot = 2; slot < 4; slot++) {
          chunk.setVector(
              slot, ValueVector.allocate(ELEMENT_IDS, capacity, chunk.state(), governor, scope));
        }
      }
      return chunk;
    }

    @Override
    public List<RowBuffer> finalized() {
      return rows == null ? List.of() : List.of(rows);
    }

    @Override
    public PhysicalOperator producer() {
      return operator;
    }

    @Override
    public List<VectorLayout> layouts() {
      return operator.layouts();
    }

    @Override
    public List<String> names() {
      return operator.names();
    }

    @Override
    public void close() {
      if (closed) return;
      closed = true;
      RuntimeException failure = null;
      if (runtime != null) {
        try {
          runtime.close();
        } catch (RuntimeException closeFailure) {
          failure = closeFailure;
        }
        runtime = null;
      }
      for (MaskBindings masks : new MaskBindings[] {pathMasks, outputMasks, inputMasks}) {
        failure = Cleanup.close(masks, failure);
      }
      failure = Cleanup.close(rows, failure);
      if (failure != null) throw failure;
    }

    /**
     * The coordinator-side row writer: one chunk of (bound ID, neighbour ID, length) rows. With
     * path tracking, the two element-ID list columns are appended straight from the enumerator's
     * batch, which stays valid until the next fill, so every row of a fill batch is flushed before
     * it.
     */
    private final class Emitter implements AutoCloseable {
      private final DataChunk chunk;
      private final IterationControl control;
      // A source-parallel job's worker profile; null on the coordinator, which adds to the query's.
      private final OperatorProfile slotProfile;
      // The walk-count order of a weighted fill batch, reused across batches.
      private long[] order = new long[0];
      private boolean stopped;
      private final VectorView[] views;
      private final int[] chunkOf;
      private final int[][] positions;
      private final VectorView bound;
      private final VectorView nbr;
      private final VectorView length;
      private final VectorView weight;
      private int count;

      Emitter(
          MemoryGovernor governor,
          MemoryScope scope,
          IterationControl control,
          OperatorProfile slotProfile) {
        this.control = control;
        this.slotProfile = slotProfile;
        this.chunk = DataChunk.create(capacity, governor, scope);
        chunk.setVector(
            0,
            ValueVector.allocate(
                VectorLayout.internalId(false), capacity, chunk.state(), governor, scope));
        chunk.setVector(
            1,
            ValueVector.allocate(
                VectorLayout.internalId(false), capacity, chunk.state(), governor, scope));
        chunk.setVector(
            2,
            ValueVector.allocate(
                VectorLayout.fixedWidth(8, false), capacity, chunk.state(), governor, scope));
        boolean track = operator.trackPath();
        boolean weighted = operator.shortest() != null && operator.shortest().weighted();
        int columns = 3 + (track ? 2 : 0) + (weighted ? 1 : 0) + (operator.weightedWalks ? 1 : 0);
        this.views = new VectorView[columns];
        views[0] = chunk.vector(0).view();
        views[1] = chunk.vector(1).view();
        views[2] = chunk.vector(2).view();
        // Element lists and costs are read at each row's position in the fill batch.
        this.chunkOf = new int[columns];
        for (int c = 3; c < columns; c++) chunkOf[c] = 1;
        if (operator.weightedWalks) {
          // A walk count is written beside the row, like its length.
          chunk.setVector(
              3,
              ValueVector.allocate(
                  VectorLayout.fixedWidth(8, false), capacity, chunk.state(), governor, scope));
          views[3] = chunk.vector(3).view();
          chunkOf[3] = 0;
        }
        this.positions =
            columns > 3
                ? new int[][] {new int[capacity], new int[capacity]}
                : new int[][] {new int[capacity]};
        for (int i = 0; i < capacity; i++) positions[0][i] = i;
        chunk.reset(capacity);
        this.bound = chunk.vector(0).openWriteView(0, capacity);
        this.nbr = chunk.vector(1).openWriteView(0, capacity);
        this.length = chunk.vector(2).openWriteView(0, capacity);
        this.weight = operator.weightedWalks ? chunk.vector(3).openWriteView(0, capacity) : null;
      }

      void begin() {
        count = 0;
      }

      /** The element-ID lists of the current fill batch, read at each row's path position. */
      void bindPaths(VectorView nodeIds, VectorView relIds) {
        views[3] = nodeIds;
        views[4] = relIds;
      }

      /** The costs of the current weighted fill batch, read at each row's path position. */
      void bindCosts(VectorView costs) {
        views[views.length - 1] = costs;
      }

      boolean append(
          long boundTableId, long boundOffset, long nbrTableId, long nbrOffset, long lengthValue) {
        return append(boundTableId, boundOffset, nbrTableId, nbrOffset, lengthValue, 0);
      }

      /** Appends one row of a weighted walk extend with its walk count; false after a stop. */
      boolean appendWeighted(
          long boundTableId,
          long boundOffset,
          long nbrTableId,
          long nbrOffset,
          long lengthValue,
          long walks) {
        if (count == capacity) {
          flush();
          if (stopped) return false;
        }
        weight.setLong(count, walks);
        return append(boundTableId, boundOffset, nbrTableId, nbrOffset, lengthValue, 0);
      }

      /**
       * Appends one row whose path elements, when tracked, are row {@code pathRow} of the bound
       * lists; false at the limit or after the batch that observed a stop request.
       */
      boolean append(
          long boundTableId,
          long boundOffset,
          long nbrTableId,
          long nbrOffset,
          long lengthValue,
          int pathRow) {
        if (emitted + count == operator.limit()) {
          flush();
          return false;
        }
        if (count == capacity) {
          flush();
          if (stopped) return false;
        }
        bound.setId(count, boundTableId, boundOffset);
        nbr.setId(count, nbrTableId, nbrOffset);
        length.setLong(count, lengthValue);
        if (positions.length > 1) {
          positions[1][count] = pathRow;
        }
        count++;
        return true;
      }

      void flush() {
        if (count == 0) return;
        // The coordinator emits millions of rows per level in the worst case; observing the stop
        // signal once per output batch keeps cancellation and the deadline responsive.
        if (control.stopRequested()) {
          stopped = true;
          count = 0;
          return;
        }
        chunk.reset(count);
        if (slotProfile != null) {
          flushShared();
          return;
        }
        long before = rows.copiedBytes();
        rows.append(views, chunkOf, positions, count);
        context
            .profile()
            .add(QueryProfile.Metric.BYTES_COPIED, operator.id(), rows.copiedBytes() - before);
        context.profile().add(QueryProfile.Metric.OUTPUT_ROWS, operator.id(), count);
        emitted += count;
        count = 0;
      }

      /** A source-parallel job's flush: one job appends to the shared rows at a time. */
      private void flushShared() {
        long copied;
        synchronized (rows) {
          long before = rows.copiedBytes();
          rows.append(views, chunkOf, positions, count);
          copied = rows.copiedBytes() - before;
          emitted += count;
        }
        slotProfile.add(QueryProfile.Metric.BYTES_COPIED, operator.id(), copied);
        slotProfile.add(QueryProfile.Metric.OUTPUT_ROWS, operator.id(), count);
        count = 0;
      }

      @Override
      public void close() {
        chunk.close();
      }
    }
  }
}
