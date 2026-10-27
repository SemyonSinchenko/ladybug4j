package io.github.semyonsinchenko.ladybug4j.codegen;

/** Why a region runs on its scalar evaluators instead of a generated stage. */
enum FallbackReason {
  /** A node is classified {@code UNSUPPORTED}. */
  UNSUPPORTED_NODE,
  /** A node has a side effect. */
  SIDE_EFFECT,
  /** The region's shape has no generated form, such as a projection of a constant. */
  INELIGIBLE,
  /** The rendered source exceeds the budget after method splitting. */
  SOURCE_BUDGET,
  /** Janino rejected the source or the class failed its load-time audit. */
  COMPILE_FAILED,
  /** Waiting for a concurrent compilation of the same stage exceeded the compile timeout. */
  COMPILE_TIMEOUT
}
