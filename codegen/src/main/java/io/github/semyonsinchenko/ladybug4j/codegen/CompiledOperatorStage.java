package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame;

/**
 * The ABI generated operator stage classes implement (change 136): one call runs one phase of one
 * batch of a hash, aggregate or top-k operator over a worker's {@link OperatorFrame}.
 *
 * <p>Native counterpart: none; {@code codegen} is a deliberate JVM-specific execution backend. A
 * phase borrows the frame's segments and arrays for the call only and owns, closes, retains and
 * publishes nothing. A generated class implements the phases of its operator kind; a phase it does
 * not implement is never called. It has one constructor argument, the constants, and no other
 * state; only the class of a region that also updates the aggregate sink it feeds (fused arguments,
 * design D5), which implements {@link CompiledStage} too, reads them.
 *
 * <p>Lifetime: an instance is immutable plan state shared read-only by every worker of every
 * execution of its prepared statement ({@code IMMUTABLE_PLAN}).
 */
public interface CompiledOperatorStage {

  /**
   * Writes, for each {@code t < frame.count}, the combined hash of tuple {@code t}'s keys at row
   * {@code frame.tuples[t]} of the hash output: each key through its key hash definition, a null
   * key as the native null hash, keys combined left to right.
   */
  default void hashKeys(OperatorFrame frame) {
    throw new UnsupportedOperationException("this stage hashes no keys");
  }

  /**
   * Applies every non-{@code DISTINCT} aggregate to the frame's entries, area by area, recording
   * each aggregate's first overflow in the frame, and returns {@code true}. The caller reports the
   * lowest aggregate with a recorded overflow; the state a failed batch leaves is discarded with
   * the query.
   */
  default boolean update(OperatorFrame frame) {
    throw new UnsupportedOperationException("this stage updates no aggregate");
  }
}
