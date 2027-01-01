package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.LowWordSink;

/**
 * Records value errors of a fallible definition without throwing. A definition calls {@link
 * #fail()} and returns any value; the generated code checks {@link #takeFailure()} after the call
 * and builds the native error through the definition's failure method on the failure path only.
 *
 * <p>The sink is reused across batches: {@link #takeFailure()} clears the flag. One sink belongs to
 * one worker-local evaluator or stage frame, so a steady-state batch allocates nothing.
 *
 * <p>A fallible two-word definition of the carrying form ({@code ...Wide}) computes its result
 * once, returns the high word and hands the low word to the sink ({@link #carryLow}); the caller
 * reads it with {@link #carriedLow()} right after the call.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); not thread-safe.
 */
public final class ErrorSink implements LowWordSink {

  private boolean failed;
  private long carriedLow;

  /** Records that the current value cannot be represented. */
  public void fail() {
    failed = true;
  }

  /** Whether a failure was recorded since the last call, clearing the flag. */
  public boolean takeFailure() {
    boolean recorded = failed;
    failed = false;
    return recorded;
  }

  /** Stores the low word of the two-word result being returned. */
  @Override
  public void carryLow(long word) {
    carriedLow = word;
  }

  /** The low word the last carrying definition stored. */
  public long carriedLow() {
    return carriedLow;
  }
}
