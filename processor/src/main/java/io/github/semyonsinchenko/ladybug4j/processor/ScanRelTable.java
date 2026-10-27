package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.RelTable;
import io.github.semyonsinchenko.ladybug4j.storage.RelTableScanState;
import java.util.ArrayList;
import java.util.List;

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
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); each worker opens one storage scan
 * state per (table, direction) and reuses it for every bound batch.
 */
public final class ScanRelTable implements PhysicalOperator {

  /** One scanned (relationship table, direction) and its projected column IDs. */
  record RelScan(
      RelTable table, RelDirection direction, long boundTableId, List<Integer> columnIds) {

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
    this.id = id;
    this.child = child;
    this.relName = relName;
    this.direction = direction;
    this.scans = List.copyOf(scans);
    this.bound = bound;
    this.chunkPosition = chunkPosition;
    this.outputScope = outputScope.clone();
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
        + " out=chunk "
        + chunkPosition;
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
    private final RelTableScanState[] states;
    private final boolean[] active;
    private int current;

    LocalState(WorkerContext worker, OperatorLocalState input) {
      super(id, worker);
      this.input = input;
      this.output = worker.chunk(chunkPosition);
      this.boundChunk = worker.chunk(bound.chunkPosition());
      this.boundIds = boundChunk.vector(bound.vectorPosition());
      this.chunks = worker.chunks().toArray(DataChunk[]::new);
      this.states = new RelTableScanState[scans.size()];
      this.active = new boolean[scans.size()];
      this.current = scans.size();
      try {
        for (int i = 0; i < states.length; i++) {
          RelScan scan = scans.get(i);
          states[i] =
              scan.table()
                  .scan(
                      worker.snapshot(),
                      scan.direction(),
                      scan.columnIds(),
                      null,
                      worker.governor(),
                      worker.scope());
          if (i > 0 && !states[i].vectorLayouts().equals(states[0].vectorLayouts())) {
            throw new IllegalStateException(
                "extend "
                    + relName
                    + ": "
                    + scan.table().tableName()
                    + " decodes to different vector layouts than "
                    + scans.getFirst().table().tableName());
          }
        }
        List<VectorLayout> layouts = states[0].vectorLayouts();
        for (int slot = 0; slot < layouts.size(); slot++) {
          output.setVector(
              slot,
              ValueVector.allocate(
                  layouts.get(slot),
                  output.capacity(),
                  output.state(),
                  worker.governor(),
                  worker.scope()));
        }
      } catch (RuntimeException | Error failure) {
        close();
        throw failure;
      }
    }

    @Override
    boolean next() {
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
        if (!input.getNextTuple()) {
          return false;
        }
        long boundTable = boundIds.tableIdAt(firstSelected(boundChunk.state().selection()));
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
        RelTableScanState state = states[i];
        if (state == null) {
          continue;
        }
        states[i] = null;
        ScanNodeTable.recordStorage(profile, operatorId, state.metrics());
        failure = Cleanup.close(state, failure);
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
