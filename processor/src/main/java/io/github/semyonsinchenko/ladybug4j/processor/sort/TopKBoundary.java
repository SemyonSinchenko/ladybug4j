package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;

/**
 * A top-k sink worker's current boundary on its first key, offered to a flatten below it in the
 * same pipeline and worker (opt-in rule {@code TopKBoundaryFlatten}). The sink registers it with
 * its {@link WorkerContext}; the flatten reads it once per input batch. Both run on the worker's
 * thread, so no publication is needed.
 */
public interface TopKBoundary {

  /**
   * Compacts {@code positions[0, count)} of {@code firstKey}, values of the sink's first key type,
   * to the rows whose key orders at or before the worker's boundary, keeping their order, and
   * returns how many it kept; all of them while the worker has no boundary yet. A row dropped here
   * orders strictly after rows the worker already keeps, so no output row of it can reach the top
   * k.
   */
  int keepWithinBoundary(VectorView firstKey, int[] positions, int count);
}
