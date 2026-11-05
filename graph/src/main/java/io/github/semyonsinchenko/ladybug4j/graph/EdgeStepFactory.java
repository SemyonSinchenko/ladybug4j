package io.github.semyonsinchenko.ladybug4j.graph;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;

/**
 * Creates one edge step per worker slot and relationship step. {@code step} is the index of the
 * step in {@link RecursiveGraph#steps()}; a slot may own more than one step when a runtime expands
 * several relationship tables. The factory runs for every worker slot and directional scan while
 * the runtime is constructed and owns every step it returns; a step that is {@link AutoCloseable}
 * is closed with its scan. The neighbour chunk is borrowed for the runtime's lifetime and must not
 * escape the step.
 *
 * <p>Lifetime: immutable callback contract ({@code IMMUTABLE_PLAN}); returned steps belong to the
 * runtime.
 */
@FunctionalInterface
public interface EdgeStepFactory {
  EdgeStep create(int slot, int step, DataChunk neighbours);
}
