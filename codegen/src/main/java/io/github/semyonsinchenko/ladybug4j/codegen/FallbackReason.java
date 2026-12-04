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
  /**
   * A method of the emitted class exceeds the bytecode budget even with its rows runs' set-bit loop
   * only.
   */
  BYTECODE_BUDGET,
  /**
   * Emission failed unexpectedly, the class failed its constant-pool check, definition or audit, or
   * binding the class to the statement's constants failed.
   */
  COMPILE_FAILED,
  /**
   * The bytecode emitter cannot emit the region: a node's definition method does not resolve to
   * exactly one public static method of its owner with the node's parameter and return types.
   */
  EMIT_FAILED,
  /** Waiting for a concurrent compilation of the same stage exceeded the compile timeout. */
  COMPILE_TIMEOUT,
  /**
   * An operator's key, argument or order schema has no generated form (change 136), such as a
   * nested key; the operator runs interpreted.
   */
  UNSUPPORTED_SCHEMA
}
