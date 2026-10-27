package io.github.semyonsinchenko.ladybug4j.codegen;

/**
 * The execution class of one stage IR node. {@link #VECTOR_GATHER} and {@link #BARRIER} complete
 * the vocabulary but are never produced: the Vector API cannot gather from a memory segment, and
 * barriers are already region boundaries.
 */
enum NodeClass {
  /** 64-row word operations on validity and value bits. */
  VECTOR_DENSE,
  /** Vector API lanes under explicit full-vector bounds and in-range tail masks. */
  VECTOR_MASKED,
  VECTOR_GATHER,
  /** Evaluated per selected row inside a scalar island. */
  SCALAR_LANE,
  /** Evaluated once per batch over flat inputs and broadcast. */
  SCALAR_BATCH,
  BARRIER,
  /** Changes observable state; the region falls back. */
  SIDE_EFFECT,
  /** No template; the region falls back. */
  UNSUPPORTED;

  /** Whether a region containing the class can run generated. */
  boolean supported() {
    return this == VECTOR_DENSE
        || this == VECTOR_MASKED
        || this == SCALAR_LANE
        || this == SCALAR_BATCH;
  }
}
