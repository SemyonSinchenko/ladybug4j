package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.processor.sort.TopKBoundary;
import java.util.List;

/**
 * The flatten: native {@code Flatten} ({@code src/processor/operator/flatten.cpp}). It saves the
 * child's selection of one chunk, then exposes one selected position per output as a flat
 * single-position selection on the same row domain, and restores the child's selection before
 * pulling the child again. No vector data is copied. Sources and extends never emit empty batches,
 * so an empty input is an invariant violation, not a loop.
 *
 * <p>A flatten with a top-k boundary key ({@code boundaryKeySlot >= 0}, opt-in rule {@code
 * TopKBoundaryFlatten}) first keeps only the saved rows whose key, a vector of the flattened chunk,
 * orders at or before the boundary of the top-k sink of its pipeline worker ({@link TopKBoundary}),
 * and skips a batch that keeps none. The child's selection is restored unchanged.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the saved and kept positions are
 * worker-local buffers sized once for the chunk capacity.
 */
public final class Flatten implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator child;
  private final int chunkPosition;
  private final int[] outputScope;
  // The top-k boundary key's vector in the flattened chunk, or -1 without a boundary check.
  private final int boundaryKeySlot;
  private final int hash;

  Flatten(int id, PhysicalOperator child, int chunkPosition, int[] outputScope) {
    this(id, child, chunkPosition, outputScope, -1);
  }

  Flatten(
      int id, PhysicalOperator child, int chunkPosition, int[] outputScope, int boundaryKeySlot) {
    this.id = id;
    this.child = child;
    this.chunkPosition = chunkPosition;
    this.outputScope = outputScope.clone();
    this.boundaryKeySlot = boundaryKeySlot;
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
    int[] kept = boundaryKeySlot >= 0 ? new int[chunk.capacity()] : null;
    return new StreamingState(id, worker) {
      private int size;
      private int index;
      private boolean holding;
      // The rows kept by the boundary check, when it ran for the held batch.
      private boolean filtered;

      @Override
      public boolean next() {
        while (index == size) {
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
          filtered = kept != null && keepWithinBoundary();
        }
        chunk.setFlatSingleValue(filtered ? kept[index++] : saved.position(index++));
        chunk.setCount(1);
        profile.add(QueryProfile.Metric.FLATTENED_ROWS, operatorId, 1);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, 1);
        profile.add(
            QueryProfile.Metric.OUTPUT_ROWS,
            operatorId,
            SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
        return true;
      }

      /**
       * Keeps the held batch's rows within the worker's top-k boundary in {@code kept} and sets
       * {@code size} to their count; false, leaving the batch whole, while no boundary is offered.
       */
      private boolean keepWithinBoundary() {
        TopKBoundary boundary = worker.topKBoundary();
        if (boundary == null) {
          return false;
        }
        for (int i = 0; i < size; i++) {
          kept[i] = saved.position(i);
        }
        int count = boundary.keepWithinBoundary(chunk.vector(boundaryKeySlot).view(), kept, size);
        profile.add(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, operatorId, size - count);
        size = count;
        return true;
      }
    };
  }

  @Override
  public String describe() {
    return boundaryKeySlot < 0
        ? "chunk " + chunkPosition
        : "chunk " + chunkPosition + " topKBoundary=" + chunkPosition + ":" + boundaryKeySlot;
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
