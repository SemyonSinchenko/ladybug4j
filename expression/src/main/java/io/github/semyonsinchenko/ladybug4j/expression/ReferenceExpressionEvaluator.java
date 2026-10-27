package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.List;

/**
 * Native {@code ReferenceExpressionEvaluator}: an input vector already computed into the caller's
 * chunks, read without re-evaluation. The vector and its flatness are bound at creation, as native
 * {@code resolveResultVector} binds them; the evaluator owns nothing.
 *
 * <p>Because flatness is fixed at creation, the caller must flatten or unflatten the input chunk
 * before creating evaluators over it, never between batches of one evaluator.
 */
final class ReferenceExpressionEvaluator implements ExpressionEvaluator {

  private final ExpressionDescription.Reference description;
  private final ValueVector vector;
  private final boolean flat;

  private ReferenceExpressionEvaluator(
      ExpressionDescription.Reference description, ValueVector vector, boolean flat) {
    this.description = description;
    this.vector = vector;
    this.flat = flat;
  }

  static ReferenceExpressionEvaluator create(
      ExpressionDescription.Reference reference, List<DataChunk> inputChunks) {
    DataPos position = reference.position();
    if (position.chunkPosition() >= inputChunks.size()) {
      throw new IllegalArgumentException(
          reference.source().renderedText()
              + " reads chunk "
              + position.chunkPosition()
              + " of "
              + inputChunks.size());
    }
    DataChunk chunk = inputChunks.get(position.chunkPosition());
    ValueVector vector =
        position.vectorPosition() < chunk.vectorSlots()
            ? chunk.vector(position.vectorPosition())
            : null;
    if (vector == null) {
      throw new IllegalArgumentException(
          reference.source().renderedText() + " reads the empty input slot " + position);
    }
    boolean flat = chunk.state().domainState() == DataChunkState.DomainState.FLAT;
    return new ReferenceExpressionEvaluator(reference, vector, flat);
  }

  @Override
  public ValueVector resultVector() {
    return vector;
  }

  @Override
  public DataChunk ownedResultChunk() {
    return null;
  }

  @Override
  public boolean isResultFlat() {
    return flat;
  }

  @Override
  public void evaluate() {}

  @Override
  public boolean select(DataChunk chunk) {
    return Selections.select(vector, flat, chunk, description.source());
  }

  @Override
  public void close() {}
}
