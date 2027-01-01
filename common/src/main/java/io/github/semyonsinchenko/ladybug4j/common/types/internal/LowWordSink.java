package io.github.semyonsinchenko.ladybug4j.common.types.internal;

/**
 * Receives the low word of a two-word result that a method computes together with the high word it
 * returns, so a costly computation runs once per value instead of once per word. The receiver is a
 * reused, worker-local object; a method hands it the low word before returning, and the caller
 * reads it back before the next call.
 */
public interface LowWordSink {

  /** Stores the low word of the result being returned. */
  void carryLow(long word);
}
