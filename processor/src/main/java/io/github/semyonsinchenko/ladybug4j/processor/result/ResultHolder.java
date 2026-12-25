package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The memory of one result: the governor that reserves its result batches and any buffers its
 * consumers allocate, the {@code RESULT} scope their owners register in, and a count of live
 * tokens. Production holds one token while it runs, every result batch one until it closes, and
 * each consumer, such as a Java result or an Arrow export, one until it lets go. The thread that
 * releases the last token closes the scope and then the governor, so the holder disappears only
 * after every byte it reserved was released. A production holder's governor is in the result-stream
 * region mode: closing it closes the stream region's remaining epoch arenas, the one shared-arena
 * close of the result.
 *
 * <p>Threading: tokens are taken and released from any thread without a lock; release may run on an
 * Arrow release callback thread, so it never waits.
 *
 * <p>Lifetime: from {@link #create} until the last token is released ({@code EXECUTION_GLOBAL}); it
 * may outlive its query, its session, and its database.
 */
public final class ResultHolder {

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final AtomicLong tokens = new AtomicLong(1);

  private ResultHolder(MemoryGovernor governor, MemoryScope scope) {
    this.governor = governor;
    this.scope = scope;
  }

  /**
   * A holder over {@code governor}, which it owns from now on, with a new {@code RESULT} scope
   * named {@code name}. The caller holds the first token.
   */
  public static ResultHolder create(MemoryGovernor governor, String name) {
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    return new ResultHolder(governor, MemoryScope.create(name, ScopeRole.RESULT));
  }

  /** The governor that reserves the result's bytes. */
  public MemoryGovernor governor() {
    return governor;
  }

  /** The {@code RESULT} scope of the result's owners. */
  public MemoryScope scope() {
    return scope;
  }

  /**
   * Takes one more token for a holder of an existing token.
   *
   * @throws IllegalStateException if every token was already released
   */
  public void acquire() {
    while (true) {
      long current = tokens.get();
      if (current <= 0) {
        throw new IllegalStateException("result holder is closed");
      }
      if (tokens.compareAndSet(current, current + 1)) {
        return;
      }
    }
  }

  /**
   * Releases one token; the last one closes the scope and then the governor.
   *
   * @throws IllegalStateException if more tokens were released than taken
   * @throws RuntimeException the first failure of closing the scope or the governor; both are
   *     attempted
   */
  public void release() {
    long left = tokens.decrementAndGet();
    if (left > 0) {
      return;
    }
    if (left < 0) {
      throw new IllegalStateException("result holder token released more often than taken");
    }
    RuntimeException failure = Cleanup.close(scope, null);
    try {
      governor.close();
    } catch (RuntimeException | Error closeFailure) {
      failure = Cleanup.attach(failure, closeFailure);
    }
    if (failure != null) {
      throw failure;
    }
  }

  /** Whether the last token was released; for tests and diagnostics. */
  public boolean isClosed() {
    return tokens.get() <= 0;
  }
}
