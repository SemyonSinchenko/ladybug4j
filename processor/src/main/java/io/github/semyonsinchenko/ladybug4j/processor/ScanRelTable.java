package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedSliceWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.storage.BoundCapture;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableSource;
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
 * table (design D13); the storage scan drops masked-out neighbors while decoding, so packed slices
 * and the unflat neighbor group cover surviving neighbors only, and empty batches are skipped.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); each worker opens one storage scan
 * state per (table, direction) and reuses it for every bound batch.
 */
public final class ScanRelTable implements PhysicalOperator {

  /** One scanned (relationship table, direction) and its projected column IDs. */
  record RelScan(
      RelTableSource table, RelDirection direction, long boundTableId, List<Integer> columnIds) {

    RelScan {
      columnIds = List.copyOf(columnIds);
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
   * decoding the rest (change 126) and own them (change 135.2): the mapper drops their filters.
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
   * An extend that flattens its bound group in place (change 135.1): the child delivers the bound
   * group unflat, and this operator exposes one bound node at a time as a flat single position, as
   * native {@code ScanRelTable} does with {@code setNodeIDVectorToFlat}, instead of a separate
   * {@code Flatten} below it. A single-table single-direction extend then captures the whole bound
   * batch once and serves each bound node as a range of one decoded batch. {@code flatChunks} are
   * the chunks flat in this extend's output schema, which its predicate stages see as flat.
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
        + (flattensBound ? " flatBound" : "")
        + " out=chunk "
        + chunkPosition;
  }

  /** Whether this extend flattens its bound group in place, for tests. */
  boolean flattensBound() {
    return flattensBound;
  }

  /**
   * One single-filter region per owned predicate stage, in evaluation order, over this extend's own
   * chunk (change 135.16): the code generation backend lowers and compiles them like
   * expression-stage regions and binds the results as {@link StageBindings#predicateKernelsAt} of
   * this operator. They replace no operator and are not part of the pipeline's expression stages.
   * The extend's chunk is the row domain: the scan evaluates a stage over rows {@code [0, count)}
   * of its decoded window, or, for a stage over bound-side values, over each served parent's rows
   * with that parent selected (change 145.1).
   */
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
      // Bound-side values (change 145.1) are in flat chunks, so the stage reads them as flat.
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

    LocalState(WorkerContext worker, OperatorLocalState input) {
      super(id, worker);
      this.input = input;
      this.output = worker.chunk(chunkPosition);
      this.boundChunk = worker.chunk(bound.chunkPosition());
      this.boundIds = boundChunk.vector(bound.vectorPosition());
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      this.states = new RelTableScan[scans.size()];
      this.active = new boolean[scans.size()];
      this.current = scans.size();
      this.windowed = flattensBound && scans.size() == 1;
      this.savedBound = flattensBound ? new SavedSelection(boundChunk.capacity()) : null;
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
          states[i] =
              scan.table()
                  .scan(
                      worker.snapshot(),
                      scan.direction(),
                      scan.columnIds(),
                      masks.mask(i),
                      predicateFilter,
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
      return windowed ? nextWindowed() : nextPerBoundNode();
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
      PackedSliceWriter packed = output.packedSliceWriter();
      packed.begin(1, boundChunk.state().selection().domainCount());
      packed.setParentPosition(0, position);
      packed.setPrefixOffset(0, 0);
      packed.setPrefixOffset(1, children);
      packed.publish(children);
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
        // node ID (change 116); the bound group is flat, so this is one check per input tuple.
        if (boundIds.mayHaveNulls() && boundIds.isNull(boundPosition)) {
          Arrays.fill(active, false);
          current = states.length;
          continue;
        }
        long boundTable = boundIds.tableIdAt(boundPosition);
        for (int i = 0; i < states.length; i++) {
          active[i] = scans.get(i).boundTableId() == boundTable;
          if (active[i]) {
            states[i].init(boundIds);
          }
        }
        current = 0;
      }
    }

    @Override
    public void close() {
      RuntimeException failure = null;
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
