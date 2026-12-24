package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.storage.BoundCapture;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyKey;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyWindow;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * The CSR extend: native {@code ScanRelTable} in its non-source mode ({@code
 * src/processor/operator/scan/scan_rel_table.cpp}). For each bound-node batch pulled from its
 * child, it drains every applicable (relationship table, direction) scan state into the neighbor
 * chunk, resuming inside adjacency lists longer than one output batch, and pulls the next bound
 * batch only when every direction is exhausted. Bound batches without neighbors are skipped without
 * emitting an empty batch. {@code BOTH} scans forward then backward per bound batch.
 *
 * <p>The neighbor group stays unflat, with packed slices mapping children to their bound parents.
 * Native fuses an extend over a property-less scan into a non-parallel source-mode scan; Ladybug4j
 * keeps the node scan and this operator, parallel by node morsel, with identical results. Extend
 * always ends a generated-block region and stays a visible physical operator.
 *
 * <p>An extension targeted by semi maskers hands each scan state the merged mask of its neighbor
 * table; the storage scan drops masked-out neighbors while decoding, so packed slices and the
 * unflat neighbor group cover surviving neighbors only, and empty batches are skipped.
 *
 * <p>A scan planned with a temporal adjacency reads each bound node's edges inside its owned window
 * only. Once per morsel, before capturing a bound batch, the worker asks the database's {@link
 * TemporalAdjacencyStore} for the pinned structure; when the answer is no (off, memory denied,
 * evicted, being built, failed) the scan reads every edge for that morsel. The rows never change:
 * the window's conjunct stays one of the owned predicates. The profile records the access path per
 * operator, {@code REBUILT} or {@code SCAN(<reason>)}.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); each worker opens one storage scan
 * state per (table, direction) and reuses it for every bound batch, and holds at most one
 * temporal-adjacency pin per scan, released at the next morsel and at close.
 */
public final class ScanRelTable implements PredicateScan {

  /**
   * The temporal adjacency one scan reads through: the structure's slot key and the owned window in
   * the property's physical unit, as planned: {@code bounds} from the literal bounds and {@code
   * parameterBounds}, resolved per execution. The window's conjuncts must be among the extend's
   * owned predicates, so the window only narrows what they keep.
   */
  record AdjacencyPlan(
      TemporalAdjacencyKey key,
      TemporalAdjacencyBounds bounds,
      List<ParameterBound> parameterBounds) {

    AdjacencyPlan {
      if (key == null || bounds == null || parameterBounds == null) {
        throw new IllegalArgumentException("temporal adjacency key and bounds");
      }
      parameterBounds = List.copyOf(parameterBounds);
    }

    /** A plan with literal bounds only. */
    AdjacencyPlan(TemporalAdjacencyKey key, TemporalAdjacencyBounds bounds) {
      this(key, bounds, List.of());
    }

    /**
     * The window of one execution: {@link #bounds()} intersected with every parameter bound whose
     * value {@code parameters} hold as a {@code Long} or {@code Integer} (the constant forms of the
     * planned property types). A null value or any other form leaves its side open; the owned
     * conjunct still decides every edge read, so an open side changes no row.
     */
    TemporalAdjacencyBounds resolve(ExecutionParameters parameters) {
      TemporalAdjacencyBounds window = bounds;
      for (ParameterBound bound : parameterBounds) {
        Object value = parameters.value(bound.index(), bound.source());
        long physical;
        if (value instanceof Long longValue) {
          physical = longValue;
        } else if (value instanceof Integer intValue) {
          physical = intValue;
        } else {
          continue;
        }
        window = window.intersect(bound.window(physical));
      }
      return window;
    }
  }

  /**
   * One side of a temporal adjacency window whose value is query parameter {@code index}: a lower
   * bound ({@code property > $p} or {@code >=}) or an upper one, inclusive or not.
   */
  record ParameterBound(int index, SourceRef source, boolean lower, boolean inclusive) {

    ParameterBound {
      if (index < 0 || source == null) {
        throw new IllegalArgumentException("parameter index and source");
      }
    }

    /** The window this side admits for the parameter value {@code value}. */
    TemporalAdjacencyBounds window(long value) {
      return lower
          ? TemporalAdjacencyBounds.of(true, value, inclusive, false, 0, false)
          : TemporalAdjacencyBounds.of(false, 0, false, true, value, inclusive);
    }
  }

  /**
   * One scanned (relationship table, direction), its projected column IDs, and the temporal
   * adjacency it reads through, or {@code null} to read every edge.
   */
  record RelScan(
      RelTableSource table,
      RelDirection direction,
      long boundTableId,
      List<Integer> columnIds,
      AdjacencyPlan adjacency) {

    RelScan {
      columnIds = List.copyOf(columnIds);
      if (adjacency != null
          && (adjacency.key().relTableId() != table.relTableId()
              || adjacency.key().direction() != direction)) {
        throw new IllegalArgumentException(
            "temporal adjacency " + adjacency.key() + " is not of scan " + table.tableName());
      }
    }

    /** A scan that reads every edge. */
    RelScan(
        RelTableSource table, RelDirection direction, long boundTableId, List<Integer> columnIds) {
      this(table, direction, boundTableId, columnIds, null);
    }
  }

  private final int id;
  private final PhysicalOperator child;
  private final String relName;
  private final String direction;
  private final List<RelScan> scans;
  private final DataPos bound;
  private final int chunkPosition;
  private final int[] outputScope;
  private final ScanPredicates scanPredicates;
  private final boolean flattensBound;
  private final Set<Integer> flatChunks;
  private final TemporalAdjacencyStore adjacencyStore;
  private final boolean splitsLists;

  /** The layout of a degree column: non-null {@code INT64}. */
  private static final VectorLayout DEGREE_LAYOUT = VectorLayout.fixedWidth(8, false);

  /** Whether the extend carries each bound node's degree as multiplicity; see the constructor. */
  private final boolean degreesOnly;

  /**
   * Where the extend writes each bound node's degree, in the bound group, or {@code null}; see the
   * constructor.
   */
  private final DataPos degreeColumn;

  private final int hash;

  ScanRelTable(
      int id,
      PhysicalOperator child,
      String relName,
      String direction,
      List<RelScan> scans,
      DataPos bound,
      int chunkPosition,
      int[] outputScope) {
    this(id, child, relName, direction, scans, bound, chunkPosition, outputScope, List.of());
  }

  /**
   * An extend whose scans evaluate {@code scanPredicates} over relationship properties before
   * decoding the rest and own them: the mapper drops their filters.
   */
  ScanRelTable(
      int id,
      PhysicalOperator child,
      String relName,
      String direction,
      List<RelScan> scans,
      DataPos bound,
      int chunkPosition,
      int[] outputScope,
      List<ScanPredicates.Candidate> scanPredicates) {
    this(
        id,
        child,
        relName,
        direction,
        scans,
        bound,
        chunkPosition,
        outputScope,
        scanPredicates,
        false,
        Set.of());
  }

  /**
   * An extend that flattens its bound group in place: the child delivers the bound group unflat,
   * and this operator exposes one bound node at a time as a flat single position, as native {@code
   * ScanRelTable} does with {@code setNodeIDVectorToFlat}, instead of a separate {@code Flatten}
   * below it. A single-table single-direction extend then captures the whole bound batch once and
   * serves each bound node as a range of one decoded batch. {@code flatChunks} are the chunks flat
   * in this extend's output schema, which its predicate stages see as flat.
   */
  ScanRelTable(
      int id,
      PhysicalOperator child,
      String relName,
      String direction,
      List<RelScan> scans,
      DataPos bound,
      int chunkPosition,
      int[] outputScope,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean flattensBound,
      Set<Integer> flatChunks) {
    this(
        id,
        child,
        relName,
        direction,
        scans,
        bound,
        chunkPosition,
        outputScope,
        scanPredicates,
        flattensBound,
        flatChunks,
        null);
  }

  /**
   * An extend whose scans with an {@link AdjacencyPlan} read through {@code adjacencyStore}; it
   * expands whole lists.
   */
  ScanRelTable(
      int id,
      PhysicalOperator child,
      String relName,
      String direction,
      List<RelScan> scans,
      DataPos bound,
      int chunkPosition,
      int[] outputScope,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean flattensBound,
      Set<Integer> flatChunks,
      TemporalAdjacencyStore adjacencyStore) {
    this(
        id,
        child,
        relName,
        direction,
        scans,
        bound,
        chunkPosition,
        outputScope,
        scanPredicates,
        flattensBound,
        flatChunks,
        adjacencyStore,
        false,
        false);
  }

  /**
   * An extend whose scans with an {@link AdjacencyPlan} read through {@code adjacencyStore}, the
   * database's temporal adjacencies; the store may be {@code null} only when no scan plans one.
   * With {@code splitsLists}, as the first expanding operator of its pipeline after a node scan, it
   * expands the list slice of each morsel the scan hands out (see {@link #splitsLists}); no scan of
   * it may plan a temporal adjacency then. With {@code degreesOnly}, nothing above reads the
   * neighbour group: each bound node with neighbours is one batch whose neighbour group holds one
   * undecoded row and whose multiplicity is multiplied by the node's visible degree, the sum over
   * its scans read from list lengths (see {@link RelTableScan#degrees}); such an extend owns no
   * predicate, splits no list and reads no temporal adjacency.
   */
  ScanRelTable(
      int id,
      PhysicalOperator child,
      String relName,
      String direction,
      List<RelScan> scans,
      DataPos bound,
      int chunkPosition,
      int[] outputScope,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean flattensBound,
      Set<Integer> flatChunks,
      TemporalAdjacencyStore adjacencyStore,
      boolean splitsLists,
      boolean degreesOnly) {
    this(
        id,
        child,
        relName,
        direction,
        scans,
        bound,
        chunkPosition,
        outputScope,
        scanPredicates,
        flattensBound,
        flatChunks,
        adjacencyStore,
        splitsLists,
        degreesOnly,
        null);
  }

  /**
   * As above; with a {@code degreeColumn} (which requires {@code degreesOnly} and no {@code
   * flattensBound}) the extend reads each input batch of bound nodes whole: it writes every
   * selected bound node's degree into that {@code INT64} slot of the bound group, narrows the bound
   * group's selection to the nodes with neighbours, and emits the batch once with its neighbour
   * group one undecoded row and the input's multiplicity.
   */
  ScanRelTable(
      int id,
      PhysicalOperator child,
      String relName,
      String direction,
      List<RelScan> scans,
      DataPos bound,
      int chunkPosition,
      int[] outputScope,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean flattensBound,
      Set<Integer> flatChunks,
      TemporalAdjacencyStore adjacencyStore,
      boolean splitsLists,
      boolean degreesOnly,
      DataPos degreeColumn) {
    if (degreeColumn != null
        && (!degreesOnly
            || flattensBound
            || degreeColumn.chunkPosition() != bound.chunkPosition())) {
      throw new IllegalArgumentException(
          "extend "
              + relName
              + " writes a degree column only reading degrees over its unflat bound group");
    }
    if (degreesOnly && (splitsLists || !scanPredicates.isEmpty())) {
      throw new IllegalArgumentException(
          "extend " + relName + " reads degrees only; it owns no predicate and splits no list");
    }
    for (RelScan scan : scans) {
      if (scan.adjacency() != null && degreesOnly) {
        throw new IllegalArgumentException(
            "extend " + relName + " reads degrees only and plans a temporal adjacency");
      }
      if (scan.adjacency() != null && adjacencyStore == null) {
        throw new IllegalArgumentException(
            "extend " + relName + " plans a temporal adjacency without a store");
      }
      if (scan.adjacency() != null && splitsLists) {
        throw new IllegalArgumentException(
            "extend " + relName + " splits lists and plans a temporal adjacency");
      }
    }
    this.splitsLists = splitsLists;
    this.degreesOnly = degreesOnly;
    this.degreeColumn = degreeColumn;
    this.adjacencyStore = adjacencyStore;
    this.id = id;
    this.flatChunks = Set.copyOf(flatChunks);
    this.child = child;
    this.relName = relName;
    this.direction = direction;
    this.scans = List.copyOf(scans);
    this.bound = bound;
    this.chunkPosition = chunkPosition;
    this.outputScope = outputScope.clone();
    this.scanPredicates =
        scanPredicates.isEmpty()
            ? ScanPredicates.NONE
            : ScanPredicates.of(scanPredicates, planLayouts(this.scans));
    this.flattensBound = flattensBound;
    this.hash = 31 * id + PhysicalOperatorType.SCAN_REL_TABLE.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.SCAN_REL_TABLE;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    long[] neighborTables = new long[scans.size()];
    for (int i = 0; i < neighborTables.length; i++) {
      RelScan scan = scans.get(i);
      neighborTables[i] =
          scan.direction().neighborTableId(scan.table().srcTableId(), scan.table().dstTableId());
    }
    return MaskBindings.resolve(context, context.maskersOf(id), neighborTables);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
    return new LocalState(worker, child);
  }

  @Override
  public String describe() {
    List<String> tables = new ArrayList<>();
    for (RelScan scan : scans) {
      tables.add(scan.table().tableName() + ":" + scan.direction().lowerName() + scan.columnIds());
    }
    return "rel="
        + relName
        + " direction="
        + direction
        + " scans="
        + tables
        + " bound="
        + bound.chunkPosition()
        + ":"
        + bound.vectorPosition()
        + scanPredicates.describe("predicates")
        + adjacencyDescription()
        + (flattensBound ? " flatBound" : "")
        + (degreesOnly ? " degrees" : "")
        + (degreeColumn == null
            ? ""
            : "=" + degreeColumn.chunkPosition() + ":" + degreeColumn.vectorPosition())
        + " out=chunk "
        + chunkPosition;
  }

  /**
   * The planned access path of the explain line: {@code adjacency=REBUILT(<property>)} when a scan
   * reads through a temporal adjacency, else empty. Every planned scan orders by the same property,
   * named by the first one.
   */
  private String adjacencyDescription() {
    for (RelScan scan : scans) {
      if (scan.adjacency() != null) {
        return " adjacency=REBUILT("
            + scan.table().columnName(scan.adjacency().key().propertyColumnId())
            + ")";
      }
    }
    return "";
  }

  /**
   * The owned predicates an extend over {@code scans} takes from {@code candidates}, in evaluation
   * order: the conjuncts the physical mapper may narrow with a temporal adjacency.
   */
  static List<ScanPredicates.Candidate> ownedPredicates(
      List<RelScan> scans, List<ScanPredicates.Candidate> candidates) {
    return candidates.isEmpty()
        ? List.of()
        : ScanPredicates.of(candidates, planLayouts(scans)).ordered();
  }

  /**
   * Whether this extend may expand list slices: as the first operator after a node scan that
   * expands, separated from it only by operators that keep or drop rows, it lets the scan replicate
   * heavy ranges for their long lists (see {@link NodeScanMorsels#sliceLists}), and expands list
   * slice {@code j} of every bound node's list in replica {@code j}, slice 0 in the range's own
   * morsel. Decided at mapping from the extend's estimated output.
   */
  boolean splitsLists() {
    return splitsLists;
  }

  /** The scanned (relationship table, direction) pairs. */
  List<RelScan> relScans() {
    return scans;
  }

  /** Whether this extend flattens its bound group in place, for tests. */
  boolean flattensBound() {
    return flattensBound;
  }

  /**
   * One single-filter region per owned predicate stage, in evaluation order, over this extend's own
   * chunk: the code generation backend lowers and compiles them like expression-stage regions and
   * binds the results as {@link StageBindings#predicateKernelsAt} of this operator. They replace no
   * operator and are not part of the pipeline's expression stages. The extend's chunk is the row
   * domain: the scan evaluates a stage over rows {@code [0, count)} of its decoded window, or, for
   * a stage over bound-side values, over each served parent's rows with that parent selected.
   */
  @Override
  public List<ExpressionStageRegion> predicateStages() {
    List<ExpressionStageRegion> regions = new ArrayList<>();
    List<Integer> scope = new ArrayList<>(outputScope.length);
    for (int group : outputScope) {
      scope.add(group);
    }
    for (ScanPredicates.Candidate candidate : scanPredicates.ordered()) {
      List<DataPos> inputs = new ArrayList<>(candidate.slots().size());
      for (int slot : candidate.slots()) {
        inputs.add(new DataPos(chunkPosition, slot));
      }
      // Bound-side values are in flat chunks, so the stage reads them as flat.
      inputs.addAll(candidate.boundInputs());
      regions.add(
          new ExpressionStageRegion(
              List.of(id),
              inputs,
              List.of(),
              List.of(
                  new ExpressionStageRegion.FilterStep(
                      id, candidate.expression(), chunkPosition, scope)),
              flatChunks));
    }
    return regions;
  }

  /** The owned predicates in evaluation order; the mapper drops the filters they came from. */
  ScanPredicates scanPredicates() {
    return scanPredicates;
  }

  /** The output layout per slot from the first table storing it; worker scans recheck sharing. */
  private static List<VectorLayout> planLayouts(List<RelScan> scans) {
    List<VectorLayout> shared = null;
    for (RelScan scan : scans) {
      int[] columns = scan.columnIds().stream().mapToInt(Integer::intValue).toArray();
      List<VectorLayout> own = scan.table().scanVectorLayouts(columns);
      if (shared == null) {
        shared = new ArrayList<>(own);
      }
      for (int slot = 0; slot < shared.size(); slot++) {
        if (shared.get(slot) == null) {
          shared.set(slot, own.get(slot));
        }
      }
    }
    return shared;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  /** Whether this extend's scans evaluate owned predicates over relationship properties. */
  boolean ownsPredicates() {
    return !scanPredicates.isEmpty();
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  private final class LocalState extends StreamingState {

    private final OperatorLocalState input;
    private final DataChunk output;
    private final DataChunk boundChunk;
    private final ValueVector boundIds;
    private final DataChunk[] chunks;
    private final RelTableScan[] states;
    private final boolean[] active;
    private final ScanPredicateFilter predicateFilter;
    private int current;

    // Per scan, the temporal adjacency window (null without a plan) and the morsel it was last
    // attached in; the building query's cancellation check for a build on this worker.
    private final TemporalAdjacencyWindow[] windows;
    private final long[] windowMorsels;
    private final Runnable cancellation;

    // In-place flatten of the bound group (flattensBound): the bound batch's saved selection and
    // the next position to expose.
    private final SavedSelection savedBound;
    private int boundSize;
    private int boundIndex;
    private boolean holdingBound;

    // Window serving (flattensBound with one scan): the parents of the last decoded batch and the
    // next one to serve; batchOpen while the captured bound batch has batches left.
    private final boolean windowed;
    private int windowParents;
    private int windowIndex;
    private boolean batchOpen;

    // The list slice the scans expand, that of the current morsel, when this is the pipeline's
    // list-splitting extend (slicesLists); whole lists otherwise.
    private final boolean slicesLists;

    // Degree protocol (degreesOnly): the input batch's multiplicity, the degrees of the saved
    // bound batch's positions, and the list-length scratch of one vector of offsets.
    private long inputMultiplicity = 1;
    private long[] boundDegrees = new long[0];
    private final java.lang.foreign.MemorySegment degreeScratch;
    private final ScratchBuffers.Allocation degreeScratchAllocation;
    // Degree column (degreeColumn): the vector the degrees are written to, and whether the bound
    // group's selection was narrowed and must be restored before the next pull.
    private final ValueVector degrees;
    private boolean narrowed;
    private int listSlice;
    private int listSlices = 1;
    private long listSliceRows = Long.MAX_VALUE;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      super(id, worker);
      this.input = input;
      this.output = worker.chunk(chunkPosition);
      this.boundChunk = worker.chunk(bound.chunkPosition());
      this.boundIds = boundChunk.vector(bound.vectorPosition());
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      this.states = new RelTableScan[scans.size()];
      this.windows = new TemporalAdjacencyWindow[scans.size()];
      this.windowMorsels = new long[scans.size()];
      this.cancellation = () -> worker.checkCancelled(operatorId);
      this.active = new boolean[scans.size()];
      this.current = scans.size();
      this.windowed = flattensBound && scans.size() == 1;
      this.slicesLists = splitsLists && worker.pipeline().slicesListsOf(ScanRelTable.this);
      this.savedBound =
          flattensBound || degreeColumn != null ? new SavedSelection(boundChunk.capacity()) : null;
      this.degreeScratchAllocation =
          degreesOnly
              ? ScratchBuffers.allocate(
                  (long) boundChunk.capacity() * Long.BYTES, worker.governor(), worker.scope())
              : null;
      this.degreeScratch =
          degreesOnly ? degreeScratchAllocation.segment() : java.lang.foreign.MemorySegment.NULL;
      if (degreeColumn != null) {
        this.degrees =
            ValueVector.allocate(
                DEGREE_LAYOUT,
                boundChunk.capacity(),
                boundChunk.state(),
                worker.governor(),
                worker.scope());
        boundChunk.setVector(degreeColumn.vectorPosition(), degrees);
      } else {
        this.degrees = null;
      }
      if (flattensBound) {
        // Operators above are created after this point and bind the bound group as flat.
        boundChunk.setFlatSingleValue(0);
        boundChunk.setCount(1);
      }
      MaskBindings masks = (MaskBindings) worker.execution().sharedState(id);
      this.predicateFilter =
          scanPredicates.newFilter(true, flattensBound ? bound.chunkPosition() : -1);
      try {
        for (int i = 0; i < states.length; i++) {
          RelScan scan = scans.get(i);
          windowMorsels[i] = -1;
          if (scan.adjacency() != null) {
            windows[i] = new TemporalAdjacencyWindow(scan.adjacency().resolve(worker.parameters()));
          }
          states[i] =
              scan.table()
                  .scan(
                      worker.snapshot(),
                      scan.direction(),
                      scan.columnIds(),
                      masks.mask(i),
                      predicateFilter,
                      windows[i],
                      worker.governor(),
                      worker.scope());
        }
        VectorLayouts.install(output, sharedLayouts(), worker);
        if (predicateFilter != null) {
          predicateFilter.open(
              worker, id, worker.execution().stageBindings().predicateKernelsAt(id));
        }
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
    }

    /**
     * The output layout per slot shared by every scanned table: the layout of the tables that store
     * the slot's column; a table without it ({@link RelTableSource#ABSENT_COLUMN_ID}) writes nulls.
     */
    private List<VectorLayout> sharedLayouts() {
      List<VectorLayout> shared = new ArrayList<>(states[0].vectorLayouts());
      for (RelTableScan state : states) {
        List<VectorLayout> own = state.vectorLayouts();
        for (int slot = 0; slot < shared.size(); slot++) {
          if (shared.get(slot) == null) {
            shared.set(slot, own.get(slot));
          } else if (own.get(slot) != null && !own.get(slot).equals(shared.get(slot))) {
            throw new IllegalStateException(
                "extend "
                    + relName
                    + ": the scanned tables decode slot "
                    + slot
                    + " to different vector layouts");
          }
        }
      }
      for (int slot = 0; slot < shared.size(); slot++) {
        if (shared.get(slot) == null) {
          throw new IllegalStateException(
              "extend " + relName + ": no scanned table stores the column of slot " + slot);
        }
      }
      return shared;
    }

    @Override
    boolean next() {
      if (degreeColumn != null) {
        return nextDegreeColumn();
      }
      if (degreesOnly) {
        return nextDegree();
      }
      return windowed ? nextWindowed() : nextPerBoundNode();
    }

    /**
     * The degree protocol ({@code degreesOnly}): the next bound node with neighbours, its neighbour
     * group one undecoded row and the batch multiplicity the input's times its degree. The input's
     * multiplicity is restored before every pull, so the child never sees a multiplied one.
     */
    private boolean nextDegree() {
      while (true) {
        int position;
        long degree;
        if (flattensBound) {
          if (boundIndex == boundSize) {
            worker.resultSet().setMultiplicity(inputMultiplicity);
            if (!pullBoundBatch()) {
              return false;
            }
            inputMultiplicity = worker.resultSet().multiplicity();
            readBoundDegrees();
          }
          degree = boundDegrees[boundIndex];
          position = savedBound.position(boundIndex++);
          if (degree == 0) {
            continue;
          }
          boundChunk.setFlatSingleValue(position);
          boundChunk.setCount(1);
          profile.add(QueryProfile.Metric.FLATTENED_ROWS, operatorId, 1);
        } else {
          worker.resultSet().setMultiplicity(inputMultiplicity);
          if (!input.getNextTuple()) {
            return false;
          }
          inputMultiplicity = worker.resultSet().multiplicity();
          position = firstSelected(boundChunk.state().selection());
          degree = degreeAt(position);
          if (degree == 0) {
            continue;
          }
        }
        output.reset(1);
        worker.resultSet().setMultiplicity(Math.multiplyExact(inputMultiplicity, degree));
        profile.add(QueryProfile.Metric.EXPANSIONS, operatorId, degree);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }
    }

    /**
     * The degree-column protocol ({@code degreeColumn}): the next input batch with a bound node
     * that has neighbours, its degrees written into {@link #degrees} at the bound positions, the
     * bound group's selection narrowed to those nodes, and the neighbour group one undecoded row.
     * The input's selection is restored before every pull.
     */
    private boolean nextDegreeColumn() {
      while (true) {
        if (narrowed) {
          savedBound.restore(boundChunk);
          narrowed = false;
        }
        if (!input.getNextTuple()) {
          return false;
        }
        savedBound.save(boundChunk);
        boundSize = savedBound.selected();
        readBoundDegrees();
        int domain = boundChunk.state().selection().domainCount();
        degrees.setBaseAndCount(0, boundChunk.capacity());
        long expansions = 0;
        int kept = 0;
        for (int i = 0; i < boundSize; i++) {
          long degree = boundDegrees[i];
          if (degree != 0) {
            degrees.setLong(savedBound.position(i), degree);
            expansions += degree;
            kept++;
          }
        }
        if (kept == 0) {
          continue;
        }
        if (kept < boundSize) {
          // A flat bound group holds one position, so only an unflat one is narrowed.
          SelectionWriter writer = boundChunk.selectionWriter();
          java.lang.foreign.MemorySegment positions = writer.beginIndexed(domain, kept);
          int written = 0;
          for (int i = 0; i < boundSize; i++) {
            if (boundDegrees[i] != 0) {
              positions.setAtIndex(NativeLayouts.LE_INT, written++, savedBound.position(i));
            }
          }
          writer.publishTrusted(kept);
          narrowed = true;
        }
        output.reset(1);
        profile.add(QueryProfile.Metric.EXPANSIONS, operatorId, expansions);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }
    }

    /**
     * The degrees of the saved bound batch's positions into {@link #boundDegrees}: one list-length
     * read over the batch's offset span when it fits a vector and every node is of one table, else
     * one read per node.
     */
    private void readBoundDegrees() {
      boundDegrees = HeapScratch.ensure(boundDegrees, boundSize, boundChunk.capacity());
      long first = Long.MAX_VALUE;
      long last = -1;
      long table = -1;
      boolean oneTable = true;
      for (int i = 0; i < boundSize; i++) {
        int position = savedBound.position(i);
        if (boundIds.mayHaveNulls() && boundIds.isNull(position)) {
          oneTable = false;
          continue;
        }
        long offset = boundIds.offsetAt(position);
        long nodeTable = boundIds.tableIdAt(position);
        oneTable &= table < 0 || nodeTable == table;
        table = nodeTable;
        first = Math.min(first, offset);
        last = Math.max(last, offset);
      }
      if (!oneTable || last < 0 || last - first >= degreeScratch.byteSize() / Long.BYTES) {
        for (int i = 0; i < boundSize; i++) {
          boundDegrees[i] = degreeAt(savedBound.position(i));
        }
        return;
      }
      int span = (int) (last - first + 1);
      Arrays.fill(boundDegrees, 0, boundSize, 0L);
      for (int s = 0; s < states.length; s++) {
        if (scans.get(s).boundTableId() != table) {
          continue;
        }
        states[s].degrees(first, span, degreeScratch);
        for (int i = 0; i < boundSize; i++) {
          long offset = boundIds.offsetAt(savedBound.position(i));
          boundDegrees[i] =
              Math.addExact(
                  boundDegrees[i], degreeScratch.getAtIndex(NativeLayouts.LE_LONG, offset - first));
        }
      }
    }

    /** The visible degree of the bound node at {@code position} over every applicable scan. */
    private long degreeAt(int position) {
      if (boundIds.mayHaveNulls() && boundIds.isNull(position)) {
        return 0;
      }
      long table = boundIds.tableIdAt(position);
      long offset = boundIds.offsetAt(position);
      long degree = 0;
      for (int s = 0; s < states.length; s++) {
        if (scans.get(s).boundTableId() == table) {
          states[s].degrees(offset, 1, degreeScratch);
          degree = Math.addExact(degree, degreeScratch.getAtIndex(NativeLayouts.LE_LONG, 0));
        }
      }
      return degree;
    }

    /**
     * Single-scan in-place flatten: one storage capture per bound batch, one storage batch per
     * window of up to {@code BATCH_CAPACITY} children, and each served parent exposed as the flat
     * bound position plus the range {@code ALL(start, count)} of its children in that batch: no
     * per-node capture, reset, decode or copy.
     */
    private boolean nextWindowed() {
      RelTableScan scan = states[0];
      while (true) {
        if (windowIndex < windowParents) {
          serveParent(scan, windowIndex++);
          return true;
        }
        if (batchOpen) {
          int children = scan.next(output);
          if (children > 0) {
            profile.add(QueryProfile.Metric.EXPANSIONS, operatorId, children);
            windowParents = scan.servedParentCount();
            windowIndex = 0;
          } else if (children < 0) {
            batchOpen = false;
          }
          continue;
        }
        if (!pullBoundBatch()) {
          return false;
        }
        profile.add(QueryProfile.Metric.FLATTENED_ROWS, operatorId, boundSize);
        refreshWindow(0);
        applyListSlice();
        scan.init(boundIds, BoundCapture.MATCHING_NON_NULL);
        batchOpen = true;
        windowParents = 0;
        windowIndex = 0;
      }
    }

    private void serveParent(RelTableScan scan, int parent) {
      int position = scan.servedParentAt(parent);
      int start = (int) scan.prefixOffsetAt(parent);
      int children = (int) scan.prefixOffsetAt(parent + 1) - start;
      boundChunk.setFlatSingleValue(position);
      boundChunk.setCount(1);
      output.selectRange(start, children);
      output
          .packedSliceWriter()
          .publishSingle(position, boundChunk.state().selection().domainCount(), children);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, children);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
    }

    /**
     * Restores the bound group's selection if it is held flat, pulls the next bound batch and saves
     * its selection; false when the child is exhausted. The bound group stays unflat until the
     * first position is exposed.
     */
    private boolean pullBoundBatch() {
      while (true) {
        if (holdingBound) {
          boundChunk.setUnflat();
          savedBound.restore(boundChunk);
          holdingBound = false;
        }
        if (!input.getNextTuple()) {
          return false;
        }
        savedBound.save(boundChunk);
        boundSize = savedBound.selected();
        boundIndex = 0;
        holdingBound = true;
        if (boundSize > 0) {
          return true;
        }
      }
    }

    /**
     * The per-bound-node protocol: each bound tuple (from a flat child, or exposed in place from an
     * unflat bound batch) captures every applicable scan and drains it.
     */
    private boolean nextPerBoundNode() {
      while (true) {
        while (current < states.length) {
          if (!active[current]) {
            current++;
            continue;
          }
          int children = states[current].next(output);
          if (children > 0) {
            profile.add(QueryProfile.Metric.EXPANSIONS, operatorId, children);
            profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, children);
            profile.add(
                QueryProfile.Metric.OUTPUT_ROWS,
                operatorId,
                SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
            return true;
          }
          if (children < 0) {
            current++;
          }
        }
        if (flattensBound) {
          if (boundIndex == boundSize && !pullBoundBatch()) {
            return false;
          }
          boundChunk.setFlatSingleValue(savedBound.position(boundIndex++));
          boundChunk.setCount(1);
          profile.add(QueryProfile.Metric.FLATTENED_ROWS, operatorId, 1);
        } else if (!input.getNextTuple()) {
          return false;
        }
        int boundPosition = firstSelected(boundChunk.state().selection());
        // A node an optional match null-extended has no neighbours, as native skips a null bound
        // node ID; the bound group is flat, so this is one check per input tuple.
        if (boundIds.mayHaveNulls() && boundIds.isNull(boundPosition)) {
          Arrays.fill(active, false);
          current = states.length;
          continue;
        }
        long boundTable = boundIds.tableIdAt(boundPosition);
        applyListSlice();
        for (int i = 0; i < states.length; i++) {
          active[i] = scans.get(i).boundTableId() == boundTable;
          if (active[i]) {
            refreshWindow(i);
            states[i].init(boundIds);
          }
        }
        current = 0;
      }
    }

    /** Before a bound capture: narrows every scan to the current morsel's list slice. */
    private void applyListSlice() {
      if (!slicesLists) {
        return;
      }
      MorselTracker morsels = worker.morsels();
      int slice = morsels.listSlice();
      int slices = morsels.listSlices();
      long sliceRows = morsels.listSliceRows();
      if (slice != listSlice || slices != listSlices || sliceRows != listSliceRows) {
        for (RelTableScan state : states) {
          state.sliceLists(slice, slices, sliceRows);
        }
        listSlice = slice;
        listSlices = slices;
        listSliceRows = sliceRows;
      }
    }

    /**
     * Once per morsel, before scan {@code i} captures a bound batch: releases the window's pin and
     * asks the store for the structure again, which may build it on this worker, and records the
     * access path and any build time. A scan without a window does nothing.
     */
    private void refreshWindow(int i) {
      TemporalAdjacencyWindow window = windows[i];
      if (window == null) {
        return;
      }
      long morsel = worker.morselCount();
      if (morsel == windowMorsels[i]) {
        return;
      }
      windowMorsels[i] = morsel;
      RelScan scan = scans.get(i);
      adjacencyStore.attach(
          scan.adjacency().key(), scan.table(), worker.snapshot(), cancellation, window);
      profile.recordAdjacencyMode(operatorId, window.accessPath());
      profile.add(QueryProfile.Metric.ADJACENCY_BUILD_NANOS, operatorId, window.buildNanos());
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      for (TemporalAdjacencyWindow window : windows) {
        if (window != null) {
          failure = Cleanup.close(window, failure);
        }
      }
      for (int i = 0; i < states.length; i++) {
        RelTableScan state = states[i];
        if (state == null) {
          continue;
        }
        states[i] = null;
        ScanNodeTable.recordStorage(profile, operatorId, state.metrics());
        failure = Cleanup.close(state, failure);
      }
      if (predicateFilter != null) {
        failure = Cleanup.close(predicateFilter, failure);
      }
      if (degreeScratchAllocation != null) {
        failure = Cleanup.close(degreeScratchAllocation.lease(), failure);
        failure = Cleanup.close(degreeScratchAllocation.owner(), failure);
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  /** The first selected position of a non-empty selection, in any form. */
  static int firstSelected(SelectionVector selection) {
    return switch (selection.form()) {
      case ALL, INDEXED -> selection.positionAt(0);
      case BITMASK -> selection.nextPosition(0);
    };
  }
}
