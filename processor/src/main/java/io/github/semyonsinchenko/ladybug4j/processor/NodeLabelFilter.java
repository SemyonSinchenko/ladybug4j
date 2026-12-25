package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;

/**
 * The node-label filter: native {@code NodeLabelFiler} ({@code src/processor/operator/filter.cpp}),
 * which keeps the rows whose internal ID's table is one of the filter's tables. It refines the ID
 * chunk's selection in place (a bitmask stays a bitmask) and drops a flat row that does not
 * qualify; batches left empty are skipped. An unflat ID chunk is a group a flatten may re-emit
 * under several flat tuples, so the filter saves the input selection after each pull and restores
 * it before the next, as native {@code SelVectorOverWriter} does.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the saved selection is worker-local.
 */
public final class NodeLabelFilter implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final DataPos nodeId;
  private final long[] tableIds;
  private final int[] outputScope;
  private final int hash;

  NodeLabelFilter(
      int id, PhysicalOperator child, DataPos nodeId, long[] tableIds, int[] outputScope) {
    this.id = id;
    this.child = child;
    this.nodeId = nodeId;
    this.tableIds = tableIds.clone();
    Arrays.sort(this.tableIds);
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.FILTER.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.FILTER;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    DataChunk chunk = worker.chunk(nodeId.chunkPosition());
    ValueVector ids = chunk.vector(nodeId.vectorPosition());
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    SelectionCursor cursor = new SelectionCursor();
    SavedSelection saved = new SavedSelection(chunk.capacity());
    return new StreamingState(id, worker) {
      private boolean edited;

      @Override
      public boolean next() {
        while (true) {
          if (edited) {
            saved.restore(chunk);
            edited = false;
          }
          if (!input.getNextTuple()) {
            return false;
          }
          if (chunk.state().domainState() != DataChunkState.DomainState.FLAT) {
            saved.save(chunk);
            edited = true;
          }
          if (refine()) {
            profile.add(
                QueryProfile.Metric.SELECTED_ROWS,
                operatorId,
                chunk.state().selection().selectedCount());
            profile.add(
                QueryProfile.Metric.OUTPUT_ROWS,
                operatorId,
                SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
            return true;
          }
        }
      }

      private boolean refine() {
        VectorView view = ids.view();
        SelectionVector selection = chunk.state().selection();
        if (chunk.state().domainState() == DataChunkState.DomainState.FLAT) {
          return accepts(view.tableIdAt(selection.lastPosition()));
        }
        int domain = selection.domainCount();
        SelectionWriter writer = chunk.selectionWriter();
        cursor.reset(selection);
        if (selection.form() == SelectionForm.BITMASK) {
          MemorySegment words = writer.beginBitmask(domain);
          for (int position = cursor.next(); position >= 0; position = cursor.next()) {
            if (accepts(view.tableIdAt(position))) {
              long offset = (long) (position >>> 6) << 3;
              words.set(
                  NativeLayouts.LE_LONG,
                  offset,
                  words.get(NativeLayouts.LE_LONG, offset) | (1L << (position & 63)));
            }
          }
          writer.publishBitmask();
        } else {
          MemorySegment positions = writer.beginIndexed(domain, (int) selection.selectedCount());
          int kept = 0;
          for (int position = cursor.next(); position >= 0; position = cursor.next()) {
            if (accepts(view.tableIdAt(position))) {
              positions.set(NativeLayouts.LE_INT, (long) kept++ << 2, position);
            }
          }
          writer.publishIndexed(kept);
        }
        return chunk.state().selection().selectedCount() > 0;
      }
    };
  }

  private boolean accepts(long tableId) {
    return Arrays.binarySearch(tableIds, tableId) >= 0;
  }

  @Override
  public String describe() {
    return "nodeLabels nodeId="
        + nodeId.chunkPosition()
        + ":"
        + nodeId.vectorPosition()
        + " tables="
        + Arrays.toString(tableIds);
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
