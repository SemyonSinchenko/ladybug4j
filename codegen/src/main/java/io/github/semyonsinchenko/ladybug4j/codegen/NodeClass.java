package io.github.semyonsinchenko.ladybug4j.codegen;

/**
 * The execution class of one stage IR node: a value evaluated per selected row ({@link
 * #SCALAR_LANE}), a value evaluated once per batch over flat inputs ({@link #SCALAR_BATCH}), a side
 * effect that forces scalar fallback, or an operation the emitter cannot render.
 */
enum NodeClass {
  /** Evaluated once per selected row inside a run's row loop. */
  SCALAR_LANE,
  /** Evaluated once per batch over flat inputs and broadcast. */
  SCALAR_BATCH,
  /** Changes observable state; the region falls back. */
  SIDE_EFFECT,
  /**
   * No kernel definition, or the descriptor states why it cannot be fused; the region falls back.
   */
  UNSUPPORTED;

  /** Whether a region containing the class can run generated. */
  boolean supported() {
    return this == SCALAR_LANE || this == SCALAR_BATCH;
  }
}
