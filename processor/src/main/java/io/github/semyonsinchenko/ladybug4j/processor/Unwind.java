package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import java.util.List;

/**
 * The unwind: native {@code Unwind} ({@code src/processor/operator/unwind.cpp}, change 153). For
 * each input tuple it reads the one list at {@code list}, whose chunk is flat because the planner
 * flattened every group the list depends on, and emits its elements into slot 0 of the output
 * chunk, at most the chunk's capacity per batch, the input's other groups repeating. A null or
 * empty list emits nothing; the operator pulls the next tuple instead. Every element is copied
 * once, counted as copied bytes.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the element writer is worker-local and
 * closed with the worker's state.
 */
public final class Unwind implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final DataPos list;
  private final int outputChunk;
  private final VectorLayout elementLayout;
  private final int[] outputScope;
  private final String description;
  private final int hash;

  Unwind(
      int id,
      PhysicalOperator child,
      DataPos list,
      int outputChunk,
      VectorLayout elementLayout,
      int[] outputScope,
      String description) {
    this.id = id;
    this.child = child;
    this.list = list;
    this.outputChunk = outputChunk;
    this.elementLayout = elementLayout;
    this.outputScope = outputScope.clone();
    this.description = description;
    this.hash = 31 * id + PhysicalOperatorType.UNWIND.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.UNWIND;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    DataChunk listChunk = worker.chunk(list.chunkPosition());
    DataChunk output = worker.chunk(outputChunk);
    ValueVector elements =
        VectorLayouts.install(output, List.of(elementLayout), worker.governor(), worker.scope())[0];
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    ValueWriter writer = new ValueWriter(elementLayout, output.capacity(), worker.governor());
    SelectionCursor cursor = new SelectionCursor();
    return new StreamingState(id, worker) {
      private VectorView values;
      private int start;
      private int size;
      private int done;

      @Override
      boolean next() {
        while (done == size) {
          if (!input.getNextTuple()) {
            return false;
          }
          VectorView lists = listChunk.vector(list.vectorPosition()).view();
          int row = flatRow(listChunk, cursor);
          if (row < 0 || !lists.isValid(row)) {
            size = done = 0;
            continue;
          }
          start = lists.listStart(row);
          size = lists.listEnd(row) - start;
          done = 0;
          values = lists.child(0);
        }
        int take = Math.min(size - done, output.capacity());
        output.reset(take);
        writer.bind(elements);
        for (int i = 0; i < take; i++) {
          writer.copy(values, start + done + i, i);
        }
        writer.finish();
        done += take;
        profile.add(QueryProfile.Metric.BYTES_COPIED, operatorId, writer.takeCopiedBytes());
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, take);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }

      @Override
      public void close() {
        writer.close();
      }
    };
  }

  /** The one selected row of a flat or single-state chunk, or -1 when it selects none. */
  private static int flatRow(DataChunk chunk, SelectionCursor cursor) {
    DataChunkState state = chunk.state();
    if (state.domainState() == DataChunkState.DomainState.FLAT) {
      return state.selection().lastPosition();
    }
    cursor.reset(state.selection());
    return cursor.next();
  }

  @Override
  public String describe() {
    return description;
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
