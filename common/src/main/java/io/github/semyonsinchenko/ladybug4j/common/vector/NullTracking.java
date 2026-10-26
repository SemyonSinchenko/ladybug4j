package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * The conservative may-have-nulls flag of one allocating {@link ValueVector}, shared by its slices
 * and pool borrow shells because they share its validity buffer. Set by every path that can write a
 * null bit; cleared only when the whole validity buffer is reset to all-valid. Batch access is
 * single-threaded by contract, and cross-thread publication supplies the happens-before edge, so a
 * plain field suffices.
 */
final class NullTracking {

  boolean mayHaveNulls;

  NullTracking(boolean mayHaveNulls) {
    this.mayHaveNulls = mayHaveNulls;
  }
}
