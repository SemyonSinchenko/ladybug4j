package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBufferSource;
import java.util.List;

/**
 * The per-execution shared state of a count-chain operator: the one-row table holding its count,
 * which a {@link FactorizedTableScan} feeds to the plan's next pipeline.
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}); the row buffer is leased under the query
 * scope and released by {@link #close()}.
 */
final class CountRow implements OperatorSharedState, RowBufferSource {

  private final PhysicalOperator producer;
  private final List<VectorLayout> layouts;
  private final List<String> names;
  private final RowBuffer rows;
  private boolean closed;

  CountRow(
      PhysicalOperator producer,
      List<VectorLayout> layouts,
      List<String> names,
      ExecutionContext context) {
    this.producer = producer;
    this.layouts = layouts;
    this.names = names;
    this.rows =
        new RowBuffer(layouts, context.governor(), context.queryScope(), context.vectorCapacity());
  }

  /** Appends the count as the table's only row, through a one-row chunk under {@code scope}. */
  void write(long count, MemoryGovernor governor, MemoryScope scope) {
    try (DataChunk chunk = DataChunk.create(1, governor, scope)) {
      chunk.setVector(
          0, ValueVector.allocate(layouts.getFirst(), 1, chunk.state(), governor, scope));
      chunk.reset(1);
      VectorView value = chunk.vector(0).openWriteView(0, 1);
      value.setLong(0, count);
      if (layouts.getFirst().nullable()) {
        value.setValid(0);
      }
      rows.append(new VectorView[] {chunk.vector(0).view()}, new int[] {0}, new int[][] {{0}}, 1);
    }
  }

  @Override
  public List<RowBuffer> finalized() {
    return List.of(rows);
  }

  @Override
  public PhysicalOperator producer() {
    return producer;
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
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    rows.close();
  }
}
