package io.github.semyonsinchenko.ladybug4j.graph;

/**
 * Borrows a neighbour batch synchronously and refines its shared selection. False skips the batch.
 * No buffers may escape.
 *
 * <p>Lifetime: immutable callback contract ({@code IMMUTABLE_PLAN}); borrowed state belongs to the
 * execution.
 */
public interface EdgeStep {
  boolean refine(io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk neighbours);
}
