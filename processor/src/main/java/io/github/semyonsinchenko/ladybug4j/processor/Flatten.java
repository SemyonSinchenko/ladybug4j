package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import java.util.List;

/**
 * The flatten: native {@code Flatten} ({@code src/processor/operator/flatten.cpp}). It saves the
 * child's selection of one chunk, then exposes one selected position per output as a flat
 * single-position selection on the same row domain, and restores the child's selection before
 * pulling the child again. No vector data is copied. Sources and extends never emit empty batches,
 * so an empty input is an invariant violation, not a loop.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the saved positions are a worker-local
 * buffer sized once for the chunk capacity.
 */
public final class Flatten implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final int chunkPosition;
  private final int[] outputScope;
  private final int hash;

  Flatten(int id, PhysicalOperator child, int chunkPosition, int[] outputScope) {
    this.id = id;
    this.child = child;
    this.chunkPosition = chunkPosition;
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.FLATTEN.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.FLATTEN;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    DataChunk chunk = worker.chunk(chunkPosition);
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    SavedSelection saved = new SavedSelection(chunk.capacity());
    worker.registerFlattenRun(chunkPosition, saved);
    // Operators above are created after this point and bind their references as flat.
    chunk.setFlatSingleValue(0);
    chunk.setCount(1);
    return new StreamingState(id, worker) {
      private int size;
      private int index;
      private boolean holding;

      @Override
      boolean next() {
        if (index == size) {
          if (holding) {
            chunk.setUnflat();
            saved.restore(chunk);
            holding = false;
          }
          if (!input.getNextTuple()) {
            return false;
          }
          saved.save(chunk);
          size = saved.selected();
          index = 0;
          holding = true;
          if (size == 0) {
            throw new IllegalStateException(
                "flatten of chunk " + chunkPosition + " received an empty batch");
          }
        }
        chunk.setFlatSingleValue(saved.position(index++));
        chunk.setCount(1);
        profile.add(QueryProfile.Metric.FLATTENED_ROWS, operatorId, 1);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }
    };
  }

  @Override
  public String describe() {
    return "chunk " + chunkPosition;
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
