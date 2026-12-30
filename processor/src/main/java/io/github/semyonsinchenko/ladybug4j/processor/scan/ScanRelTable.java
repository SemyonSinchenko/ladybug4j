package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.MorselTracker;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.SavedSelection;
import io.github.semyonsinchenko.ladybug4j.processor.SelectionEdits;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.VectorLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.join.MaskBindings;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyKey;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyWindow;
import io.github.semyonsinchenko.ladybug4j.storage.model.BoundCapture;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
  public record AdjacencyPlan(
      TemporalAdjacencyKey key,
      TemporalAdjacencyBounds bounds,
      List<ParameterBound> parameterBounds) {

    public AdjacencyPlan {
      if (key == null || bounds == null || parameterBounds == null) {
        throw new IllegalArgumentException("temporal adjacency key and bounds");
      }
      parameterBounds = List.copyOf(parameterBounds);
    }

    /** A plan with literal bounds only. */
    public AdjacencyPlan(TemporalAdjacencyKey key, TemporalAdjacencyBounds bounds) {
      this(key, bounds, List.of());
    }

    /**
     * The window of one execution: {@link #bounds()} intersected with every parameter bound whose
     * value {@code parameters} hold as a {@code Long} or {@code Integer} (the constant forms of the
     * planned property types). A null value or any other form leaves its side open; the owned
     * conjunct still decides every edge read, so an open side changes no row.
     */
    public TemporalAdjacencyBounds resolve(ExecutionParameters parameters) {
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
  public record ParameterBound(int index, SourceRef source, boolean lower, boolean inclusive) {

    public ParameterBound {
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
   * Whether an extend writes an undirected relationship's direction (native {@code
   * DirectionInfo::needFlip}) into the slot after its storage slots, and its value for one scan:
   * {@code FLIPPED} where the scan reads edges stored from the pattern's destination to its source.
   */
  public enum DirectionOutput {
    NONE,
    STORED,
    FLIPPED
  }

  /**
   * One scanned (relationship table, direction), its projected column IDs, the temporal adjacency
   * it reads through, or {@code null} to read every edge, the direction value it writes, and the
   * layout of each slot no scanned table stores (read as null, native {@code INVALID_COLUMN_ID}): a
   * property of a relationship value whose type keeps tables label pruning removed.
   */
  public record RelScan(
      RelTableSource table,
      RelDirection direction,
      long boundTableId,
      List<Integer> columnIds,
      AdjacencyPlan adjacency,
      DirectionOutput directionOutput,
      Map<Integer, VectorLayout> absentLayouts) {

    public RelScan {
      columnIds = List.copyOf(columnIds);
      Objects.requireNonNull(directionOutput, "directionOutput");
      absentLayouts = Map.copyOf(absentLayouts);
      if (adjacency != null
          && (adjacency.key().relTableId() != table.relTableId()
              || adjacency.key().direction() != direction)) {
        throw new IllegalArgumentException(
            "temporal adjacency " + adjacency.key() + " is not of scan " + table.tableName());
      }
    }

    /** A scan that reads every edge and writes no direction. */
    public RelScan(
        RelTableSource table, RelDirection direction, long boundTableId, List<Integer> columnIds) {
      this(table, direction, boundTableId, columnIds, null, DirectionOutput.NONE, Map.of());
    }

    /** A scan that writes no direction. */
    public RelScan(
        RelTableSource table,
        RelDirection direction,
        long boundTableId,
        List<Integer> columnIds,
        AdjacencyPlan adjacency) {
      this(table, direction, boundTableId, columnIds, adjacency, DirectionOutput.NONE, Map.of());
    }

    /** This scan reading through {@code adjacency}. */
    public RelScan withAdjacency(AdjacencyPlan adjacency) {
      return new RelScan(
          table, direction, boundTableId, columnIds, adjacency, directionOutput, absentLayouts);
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
  // Slots only the owned predicates read: not written at the relationships that pass.
  private final Set<Integer> predicateOnlySlots;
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

  /**
   * Where a to-one extension writes each decoded slot (the neighbour's internal ID, then the
   * relationship's properties), all in the bound group, or {@code null} for every other form; see
   * the constructor.
   */
  private final List<DataPos> toOneOutputs;

  /**
   * The output slot of an undirected relationship's direction, after the storage slots, or {@code
   * -1}; per scan, whether it writes true ({@link DirectionOutput#FLIPPED}).
   */
  private final int directionSlot;

  private final boolean[] flips;

  /** The layout of a direction slot: non-null bit-packed {@code BOOL}. */
  private static final VectorLayout DIRECTION_LAYOUT = VectorLayout.booleanLayout(false);

  private final int hash;

  public ScanRelTable(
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
  public ScanRelTable(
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
  public ScanRelTable(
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
  public ScanRelTable(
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
  public ScanRelTable(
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
  public ScanRelTable(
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
        degreeColumn,
        Set.of());
  }

  /**
   * As above; the extend does not write {@code predicateOnlySlots} at the relationships that pass,
   * because only its predicates read them ({@code ScanRowFilter.emits}).
   */
  public ScanRelTable(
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
      DataPos degreeColumn,
      Set<Integer> predicateOnlySlots) {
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
        degreeColumn,
        predicateOnlySlots,
        null);
  }

  /**
   * As above; with {@code toOneOutputs} (which requires the plain form: no flatten, degrees,
   * predicates, list splits, temporal adjacency or direction slot) the extension reaches at most
   * one neighbour per bound node and reads each input batch of bound nodes whole: it decodes into a
   * worker-local chunk, writes decoded slot {@code i} of every bound node with a neighbour at that
   * node's position of {@code toOneOutputs[i]}, a vector of the bound group, narrows the bound
   * group's selection to those nodes, and emits the batch once with the input's multiplicity. A
   * bound node with a second neighbour fails the batch with a {@link FormatException} before it is
   * emitted. {@code chunkPosition} is then the bound group.
   */
  public ScanRelTable(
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
      DataPos degreeColumn,
      Set<Integer> predicateOnlySlots,
      List<DataPos> toOneOutputs) {
    if (toOneOutputs != null) {
      requireToOneForm(
          relName,
          scans,
          bound,
          toOneOutputs,
          scanPredicates,
          flattensBound,
          splitsLists,
          degreesOnly || degreeColumn != null);
    }
    this.toOneOutputs = toOneOutputs == null ? null : List.copyOf(toOneOutputs);
    this.predicateOnlySlots = Set.copyOf(predicateOnlySlots);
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
    int slot = -1;
    this.flips = new boolean[scans.size()];
    for (int i = 0; i < scans.size(); i++) {
      RelScan scan = scans.get(i);
      int own = scan.directionOutput() == DirectionOutput.NONE ? -1 : scan.columnIds().size();
      if (i > 0 && own != slot) {
        throw new IllegalArgumentException(
            "extend " + relName + ": every scan or none writes the direction, in one slot");
      }
      slot = own;
      flips[i] = scan.directionOutput() == DirectionOutput.FLIPPED;
    }
    if (slot >= 0 && degreesOnly) {
      throw new IllegalArgumentException(
          "extend " + relName + " reads degrees only and writes a direction");
    }
    this.directionSlot = slot;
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

  private static void requireToOneForm(
      String relName,
      List<RelScan> scans,
      DataPos bound,
      List<DataPos> outputs,
      List<ScanPredicates.Candidate> scanPredicates,
      boolean flattensBound,
      boolean splitsLists,
      boolean degrees) {
    if (flattensBound || splitsLists || degrees || !scanPredicates.isEmpty()) {
      throw new IllegalArgumentException(
          "extend "
              + relName
              + " to one neighbour flattens nothing, owns no predicate, splits no list and reads"
              + " no degrees");
    }
    for (RelScan scan : scans) {
      if (scan.adjacency() != null
          || scan.directionOutput() != DirectionOutput.NONE
          || scan.columnIds().size() != outputs.size()) {
        throw new IllegalArgumentException(
            "extend "
                + relName
                + " to one neighbour writes one bound-group slot per decoded column and no"
                + " direction, without a temporal adjacency");
      }
    }
    for (DataPos output : outputs) {
      if (output.chunkPosition() != bound.chunkPosition()) {
        throw new IllegalArgumentException(
            "extend " + relName + " to one neighbour writes its columns into the bound group");
      }
    }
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
        + (predicateOnlySlots.isEmpty()
            ? ""
            : " predicateOnly=" + new java.util.TreeSet<>(predicateOnlySlots))
        + adjacencyDescription()
        + (flattensBound ? " flatBound" : "")
        + (toOneOutputs == null ? "" : " toOne")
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
  public static List<ScanPredicates.Candidate> ownedPredicates(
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
  public boolean splitsLists() {
    return splitsLists;
  }

  /** The scanned (relationship table, direction) pairs. */
  List<RelScan> relScans() {
    return scans;
  }

  /** Whether this extend writes its neighbour into the bound group, for tests. */
  public boolean toOne() {
    return toOneOutputs != null;
  }

  /** Whether this extend flattens its bound group in place, for tests. */
  public boolean flattensBound() {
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
  public ScanPredicates scanPredicates() {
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
    for (int slot = 0; slot < shared.size(); slot++) {
      if (shared.get(slot) == null) {
        shared.set(slot, scans.getFirst().absentLayouts().get(slot));
      }
    }
    return shared;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  /** Whether this extend's scans evaluate owned predicates over relationship properties. */
  public boolean ownsPredicates() {
    return !scanPredicates.isEmpty();
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }

  // Outcomes of a bound-run lookup besides an index in the current batch.
  private static final int RUN_NO_CHILDREN = -1;
  private static final int RUN_FALL_BACK = -2;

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

    // The direction slot's vector, or null; its rows [0, directionRows) hold directionValue.
    private ValueVector directionVector;
    private int directionRows;
    private boolean directionValue;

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
    // To-one protocol (toOneOutputs): the worker-local decode chunk (also `output`), the columns
    // written into the bound group, and per bound position the batch that wrote it; the decoded
    // rows and bound positions of one decoded batch.
    private final DataChunk decodeChunk;
    private final ToOneColumns toOneColumns;
    private int[] toOneStamps;
    private int toOneBatch;
    private int[] toOneRows;
    private int[] toOnePositions;
    private int listSlice;
    private int listSlices = 1;
    private long listSliceRows = Long.MAX_VALUE;

    // Bound runs (servesRuns): a flat-bound single-scan extend whose nearest upstream extend of the
    // same bound vector (runSource) serves several parents per decoded batch captures the rest of
    // that batch's parents at once and serves each parent it is asked for as a range of its own
    // decoded batches, instead of one capture, header window and decoder setup per input tuple.
    // Requests arrive in the source's served order (ascending offsets); a request out of that
    // order,
    // or a repeated parent whose list spanned two batches, falls back to the per-bound-node
    // capture of that tuple (draining). servedBatches counts this extend's decoded batches, so a
    // downstream extend sees when the parents it captured from are no longer the current ones.
    private final LocalState runSource;
    private final boolean servesRuns;
    private long servedBatches;
    private long runSourceBatch = -1;
    private int[] runPositions;
    private int[] runRank;
    private int[] runStamp;
    private int runCapture;
    private boolean runOpen;
    private boolean runExhausted;
    private int runParents;
    private int runIndex;
    private int lastRank = -1;
    private int lastIndex = -1;
    private boolean lastSpans;
    private boolean continuing;
    private int continuingPosition;
    private boolean draining;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      super(id, worker);
      this.input = input;
      this.boundChunk = worker.chunk(bound.chunkPosition());
      this.decodeChunk =
          toOneOutputs == null
              ? null
              : DataChunk.create(boundChunk.capacity(), worker.governor(), worker.scope());
      this.output = decodeChunk != null ? decodeChunk : worker.chunk(chunkPosition);
      this.boundIds = boundChunk.vector(bound.vectorPosition());
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      this.states = new RelTableScan[scans.size()];
      this.windows = new TemporalAdjacencyWindow[scans.size()];
      this.windowMorsels = new long[scans.size()];
      this.cancellation = () -> worker.checkCancelled(operatorId);
      this.active = new boolean[scans.size()];
      this.current = scans.size();
      this.windowed = flattensBound && scans.size() == 1 && directionSlot < 0;
      this.slicesLists = splitsLists && worker.pipeline().slicesListsOf(ScanRelTable.this);
      this.savedBound =
          flattensBound || degreeColumn != null || toOneOutputs != null
              ? new SavedSelection(boundChunk.capacity())
              : null;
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
          scanPredicates.newFilter(
              true, flattensBound ? bound.chunkPosition() : -1, predicateOnlySlots);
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
                      new GovernedMemory(worker.governor(), worker.scope()));
        }
        List<VectorLayout> layouts = sharedLayouts();
        if (directionSlot >= 0) {
          layouts.add(DIRECTION_LAYOUT);
        }
        if (decodeChunk != null) {
          ValueVector[] decoded =
              VectorLayouts.install(output, layouts, worker.governor(), worker.scope());
          this.toOneColumns = new ToOneColumns(List.of(decoded), toOneTargets(layouts));
          this.toOneStamps = new int[boundChunk.capacity()];
          this.toOneRows = new int[output.capacity()];
          this.toOnePositions = new int[output.capacity()];
        } else {
          VectorLayouts.install(output, layouts, worker);
          this.toOneColumns = null;
        }
        if (directionSlot >= 0) {
          directionVector = output.vector(directionSlot);
        }
        if (predicateFilter != null) {
          predicateFilter.open(
              worker, id, worker.execution().stageBindings().predicateKernelsAt(id));
        }
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
      this.runSource = runSourceOf(input);
      this.servesRuns = runSource != null;
      if (servesRuns) {
        int capacity = boundChunk.capacity();
        this.runPositions = new int[capacity];
        this.runRank = new int[capacity];
        this.runStamp = new int[capacity];
      }
    }

    private ScanRelTable operator() {
      return ScanRelTable.this;
    }

    /**
     * The to-one extension's vectors of the bound group, one per decoded slot in {@code layouts},
     * installed at {@code toOneOutputs}; the bound chunk owns them.
     */
    private List<ValueVector> toOneTargets(List<VectorLayout> layouts) {
      List<ValueVector> targets = new ArrayList<>(layouts.size());
      for (int slot = 0; slot < layouts.size(); slot++) {
        ValueVector target =
            ValueVector.allocate(
                layouts.get(slot),
                boundChunk.capacity(),
                boundChunk.state(),
                worker.governor(),
                worker.scope());
        boundChunk.setVector(toOneOutputs.get(slot).vectorPosition(), target);
        targets.add(target);
      }
      return targets;
    }

    /**
     * The nearest upstream extend of this extend's bound vector, reached through extends only, when
     * this extend may serve runs of its parents: a flat-bound single-table scan without a temporal
     * window, list slices, scan predicates or a degree protocol, over a storage that captures
     * position runs, below a source that is not a degree protocol either; null otherwise.
     */
    private LocalState runSourceOf(OperatorLocalState child) {
      if (flattensBound
          || degreesOnly
          || degreeColumn != null
          || toOneOutputs != null
          || directionSlot >= 0
          || states.length != 1
          || windows[0] != null
          || slicesLists
          || predicateFilter != null
          || !states[0].capturesPositionRuns()) {
        return null;
      }
      OperatorLocalState state = child;
      while (state instanceof LocalState upstream) {
        ScanRelTable operator = upstream.operator();
        if (operator.degreesOnly
            || operator.degreeColumn != null
            || operator.toOneOutputs != null
            || operator.directionSlot >= 0) {
          return null;
        }
        if (operator.bound.equals(bound)) {
          return upstream.states.length == 1 ? upstream : null;
        }
        state = upstream.input;
      }
      return null;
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
          shared.set(slot, scans.getFirst().absentLayouts().get(slot));
        }
        if (shared.get(slot) == null) {
          throw new IllegalStateException(
              "extend " + relName + ": no scanned table stores the column of slot " + slot);
        }
      }
      return shared;
    }

    @Override
    public boolean next() {
      if (toOneColumns != null) {
        return nextToOne();
      }
      if (degreeColumn != null) {
        return nextDegreeColumn();
      }
      if (degreesOnly) {
        return nextDegree();
      }
      if (windowed) {
        return nextWindowed();
      }
      return servesRuns ? nextServingRuns() : nextPerBoundNode();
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
     * The to-one protocol ({@code toOneOutputs}): the next input batch with a bound node that has a
     * neighbour, its neighbour's slots written into the bound group at the bound positions and the
     * bound group's selection narrowed to those nodes. The input's selection is restored before
     * every pull.
     */
    private boolean nextToOne() {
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
        if (boundSize == 0) {
          continue;
        }
        int kept = expandToOne();
        if (kept == 0) {
          continue;
        }
        if (kept < boundSize) {
          narrowToStamped(kept);
        }
        profile.add(QueryProfile.Metric.EXPANSIONS, operatorId, kept);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }
    }

    /**
     * Decodes the saved bound batch through every scan and writes each served parent's neighbour
     * into the bound group; returns the bound nodes with a neighbour, stamped with this batch.
     *
     * @throws FormatException when a bound node has more than one neighbour
     */
    private int expandToOne() {
      if (++toOneBatch == Integer.MAX_VALUE) {
        Arrays.fill(toOneStamps, 0);
        toOneBatch = 1;
      }
      toOneColumns.open(boundChunk.capacity());
      int kept = 0;
      try {
        for (RelTableScan scan : states) {
          scan.init(boundIds, BoundCapture.MATCHING_NON_NULL);
          int children;
          while ((children = scan.next(output)) >= 0) {
            if (children > 0) {
              kept += collectToOne(scan);
            }
          }
        }
      } finally {
        toOneColumns.close();
      }
      return kept;
    }

    /** Collects and scatters the served parents of the scan's last decoded batch. */
    private int collectToOne(RelTableScan scan) {
      int parents = scan.servedParentCount();
      int count = 0;
      for (int parent = 0; parent < parents; parent++) {
        long start = scan.prefixOffsetAt(parent);
        long children = scan.prefixOffsetAt(parent + 1) - start;
        int position = scan.servedParentAt(parent);
        if (children > 1 || toOneStamps[position] == toOneBatch) {
          throw secondNeighbour(position);
        }
        if (children == 1) {
          toOneStamps[position] = toOneBatch;
          toOneRows[count] = (int) start;
          toOnePositions[count] = position;
          count++;
        }
      }
      toOneColumns.scatter(toOneRows, toOnePositions, count);
      return count;
    }

    private FormatException secondNeighbour(int position) {
      return new FormatException(
          "extend "
              + relName
              + ": bound node "
              + boundIds.tableIdAt(position)
              + ":"
              + boundIds.offsetAt(position)
              + " has more than one neighbour, which the relationship's to-one plan excludes");
    }

    /** Narrows the bound group's selection to the stamped positions, in the saved order. */
    private void narrowToStamped(int kept) {
      int domain = boundChunk.state().selection().domainCount();
      SelectionWriter writer = boundChunk.selectionWriter();
      java.lang.foreign.MemorySegment positions = writer.beginIndexed(domain, kept);
      int written = 0;
      for (int i = 0; i < boundSize; i++) {
        int position = savedBound.position(i);
        if (toOneStamps[position] == toOneBatch) {
          positions.setAtIndex(NativeLayouts.LE_INT, written++, position);
        }
      }
      writer.publishTrusted(kept);
      narrowed = true;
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
          if (children >= 0) {
            servedBatches++;
          }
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
          if (children >= 0) {
            servedBatches++;
          }
          if (children > 0 && directionVector != null) {
            writeDirection(flips[current], children);
          }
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

    /**
     * Rows {@code [0, rows)} of the direction slot hold {@code value}: only the rows not already
     * holding it are written, so a scan's batches after the first cost nothing unless they grow.
     */
    private void writeDirection(boolean value, int rows) {
      int from = value == directionValue ? directionRows : 0;
      if (from < rows) {
        VectorView view = directionVector.openWriteView(0, rows);
        for (int row = from; row < rows; row++) {
          view.setBoolean(row, value);
        }
        directionRows = rows;
        directionValue = value;
      }
      directionVector.setBaseAndCount(0, rows);
    }

    /**
     * The bound-run protocol ({@code servesRuns}): each flat bound tuple is served from the run
     * captured from the source's current batch when it is there in order, else captured alone as by
     * {@link #nextPerBoundNode()}. A served parent last in a decoded batch may continue in the next
     * one, which is decoded on the following call before the child is pulled again.
     */
    private boolean nextServingRuns() {
      RelTableScan scan = states[0];
      while (true) {
        if (draining) {
          int children = scan.next(output);
          if (children >= 0) {
            servedBatches++;
          }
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
            draining = false;
          }
          continue;
        }
        if (continuing) {
          continuing = false;
          if (nextRunBatch(scan) && scan.servedParentAt(0) == continuingPosition) {
            serveRun(scan, 0);
            return true;
          }
        }
        if (!input.getNextTuple()) {
          return false;
        }
        int position = firstSelected(boundChunk.state().selection());
        // As in the per-bound-node protocol: a null bound node, or one of another table, has no
        // neighbours here.
        if (boundIds.mayHaveNulls() && boundIds.isNull(position)) {
          continue;
        }
        if (boundIds.tableIdAt(position) != scans.get(0).boundTableId()) {
          continue;
        }
        int index = locateInRun(scan, position);
        if (index >= 0) {
          serveRun(scan, index);
          return true;
        }
        if (index == RUN_FALL_BACK) {
          runOpen = false;
          scan.init(boundIds);
          draining = true;
        }
      }
    }

    /**
     * The index of bound {@code position} in the current decoded batch of the run, capturing a new
     * run from the source first when needed; {@link #RUN_NO_CHILDREN} when the run proves it has no
     * neighbours, {@link #RUN_FALL_BACK} when it must be captured alone.
     */
    private int locateInRun(RelTableScan scan, int position) {
      if (position >= runRank.length) {
        return RUN_FALL_BACK;
      }
      if (!runOpen
          || runSource.servedBatches != runSourceBatch
          || runStamp[position] != runCapture) {
        if (!captureRun(scan, position)) {
          return RUN_FALL_BACK;
        }
      }
      int rank = runRank[position];
      if (rank < lastRank) {
        return RUN_FALL_BACK;
      }
      if (rank == lastRank) {
        // The same parent again: its range is still in the current batch unless it spanned two.
        return lastIndex >= 0 && lastSpans ? RUN_FALL_BACK : lastIndex;
      }
      lastRank = rank;
      lastIndex = RUN_NO_CHILDREN;
      while (true) {
        while (runIndex < runParents && runRank[scan.servedParentAt(runIndex)] < rank) {
          runIndex++;
        }
        if (runIndex < runParents) {
          break;
        }
        if (runExhausted || !nextRunBatch(scan)) {
          return RUN_NO_CHILDREN;
        }
      }
      lastSpans = false;
      if (scan.servedParentAt(runIndex) == position) {
        lastIndex = runIndex;
      }
      return lastIndex;
    }

    /**
     * Captures the source's current served parents from {@code position} on as one run; false when
     * {@code position} is not among them or their offsets do not ascend.
     */
    private boolean captureRun(RelTableScan scan, int position) {
      runOpen = false;
      RelTableScan source = runSource.states[0];
      int parents = source.servedParentCount();
      int from = 0;
      while (from < parents && source.servedParentAt(from) != position) {
        from++;
      }
      if (from == parents) {
        return false;
      }
      int count = parents - from;
      runCapture++;
      long previous = Long.MIN_VALUE;
      for (int i = 0; i < count; i++) {
        int parent = source.servedParentAt(from + i);
        if (parent >= runRank.length) {
          return false;
        }
        if (!(boundIds.mayHaveNulls() && boundIds.isNull(parent))) {
          long offset = boundIds.offsetAt(parent);
          if (offset < previous) {
            return false;
          }
          previous = offset;
        }
        runPositions[i] = parent;
        runRank[parent] = i;
        runStamp[parent] = runCapture;
      }
      scan.init(boundIds, runPositions, count);
      runSourceBatch = runSource.servedBatches;
      runOpen = true;
      runExhausted = false;
      runParents = 0;
      runIndex = 0;
      lastRank = -1;
      lastIndex = RUN_NO_CHILDREN;
      lastSpans = false;
      continuing = false;
      profile.add(QueryProfile.Metric.BOUND_RUNS, operatorId, 1);
      return true;
    }

    /** Decodes the run's next batch; false when the run is exhausted. */
    private boolean nextRunBatch(RelTableScan scan) {
      lastSpans = true;
      runIndex = 0;
      int children = scan.next(output);
      if (children < 0) {
        runExhausted = true;
        runParents = 0;
        return false;
      }
      servedBatches++;
      runParents = scan.servedParentCount();
      return true;
    }

    /** Exposes parent {@code index} of the current batch as the range of its children. */
    private void serveRun(RelTableScan scan, int index) {
      int position = scan.servedParentAt(index);
      int start = (int) scan.prefixOffsetAt(index);
      int children = (int) scan.prefixOffsetAt(index + 1) - start;
      output.selectRange(start, children);
      output
          .packedSliceWriter()
          .publishSingle(position, boundChunk.state().selection().domainCount(), children);
      profile.add(QueryProfile.Metric.EXPANSIONS, operatorId, children);
      profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, children);
      profile.add(
          QueryProfile.Metric.OUTPUT_ROWS,
          operatorId,
          SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
      if (index == runParents - 1) {
        continuing = true;
        continuingPosition = position;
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
      if (decodeChunk != null) {
        failure = Cleanup.close(decodeChunk, failure);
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
