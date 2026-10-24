package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * The deterministic denial raised by {@link MemoryGovernor#reserve(long)} when a reservation would
 * exceed the hard limit. No governor state changed. It extends {@link IllegalStateException} so
 * callers that only need "allocation failed" keep working, while callers with a disclosed fallback
 * policy (for example an index rebuild falling back to a scan) can distinguish a limit denial from
 * other state errors.
 */
public class MemoryLimitExceededException extends IllegalStateException {

  public MemoryLimitExceededException(String message) {
    super(message);
  }
}
