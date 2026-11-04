package io.github.semyonsinchenko.ladybug4j.function.kernel;

/**
 * Records value errors of a fallible definition without throwing. A definition calls {@link
 * #fail()} and returns any value; the generated code checks {@link #takeFailure()} after the call
 * and builds the native error through the definition's failure method on the failure path only.
 *
 * <p>The sink is reused across batches: {@link #takeFailure()} clears the flag. One sink belongs to
 * one worker-local evaluator or stage frame, so a steady-state batch allocates nothing.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); not thread-safe.
 */
public final class ErrorSink {

  private boolean failed;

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
}
