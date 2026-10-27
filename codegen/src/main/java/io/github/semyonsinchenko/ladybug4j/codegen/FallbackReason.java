package io.github.semyonsinchenko.ladybug4j.codegen;

/** Why a region runs on its scalar evaluators instead of a generated stage. */
enum FallbackReason {
  /** A node is classified {@code UNSUPPORTED}. */
  UNSUPPORTED_NODE,
  /** A node has a side effect. */
  SIDE_EFFECT,
  /** The region's shape has no generated form, such as a projection of a constant. */
  INELIGIBLE,
  /**
   * The region evaluates no expression: its projections only pass references through, so its
   * operators run unchanged and nothing is compiled.
   */
  EMPTY,
  /** The rendered source exceeds the budget after method splitting. */
  SOURCE_BUDGET,
  /**
   * Rendering failed, Janino rejected the source, the class failed its load-time audit, or binding
   * the class to the statement's constants failed.
   */
  COMPILE_FAILED,
  /** Waiting for a concurrent compilation of the same stage exceeded the compile timeout. */
  COMPILE_TIMEOUT
}
