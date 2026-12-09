package io.github.semyonsinchenko.ladybug4j.common.spill;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * One sealed, immutable piece of a consumer's state that any thread may write to a spill file and
 * release (change 137 design D3). The owning worker never touches a sealed run's bytes again except
 * through {@link #pin()}, so the owner and a thread spilling on its behalf never race.
 *
 * <p>State, changed only by compare-and-set: in memory with a pin count of zero or more, spilling
 * (claimed by exactly one thread), spilled, or dropped. A pinned run cannot be claimed; a claimed
 * run cannot be pinned until its spill completes, and is then read back by its reader. Dropping a
 * run waits for a spill in progress, so a run's bytes and file are released exactly once.
 *
 * <p>Subclasses implement {@link #bytes()}, {@link #writeAndRelease()} and {@link #release()} over
 * their own buffers; {@code writeAndRelease} must not reserve memory, because it runs inside a
 * denied reservation.
 */
public abstract class SpillableRun {

  private static final int SPILLING = -1;
  private static final int SPILLED = -2;
  private static final int DROPPED = -3;

  /** How long {@link #pin()} and {@link #drop()} wait at most for another thread's spill. */
  private static final long SPILL_WAIT_NANOS = TimeUnit.MINUTES.toNanos(5);

  private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

  /** A pin count of zero or more while in memory, else one of the negative states. */
  private final AtomicInteger state = new AtomicInteger();

  private volatile SpillFile file;

  /** What {@link #pin()} found. */
  public enum Pin {
    /** The run is in memory and pinned; the caller unpins it when done. */
    IN_MEMORY,
    /** The run was spilled; the caller reads {@link #file()} back instead. */
    SPILLED
  }

  /** The memory bytes the run holds while in memory; measured, constant once sealed. */
  public abstract long bytes();

  /**
   * Writes the run to a spill file, releases its memory, and returns the file. Runs on the claiming
   * thread, which may be any thread; must not reserve memory.
   *
   * @throws SpillException if the file cannot be written; the run's memory is then untouched
   */
  protected abstract SpillFile writeAndRelease();

  /** Releases the run's memory without spilling it; called once, by {@link #drop()}. */
  protected abstract void release();

  /**
   * Deletes the run's spill files other than {@link #file()}, such as a second stream it wrote;
   * called once, by {@link #drop()} of a spilled run, after {@link #file()} was deleted. Does
   * nothing by default.
   */
  protected void deleteOtherFiles() {}

  /**
   * Makes this new run one that was written straight to {@code written} and never held in memory,
   * such as the output of a merge pass (change 139); called once, before the run is shared.
   *
   * @throws IllegalStateException if the run was pinned, spilled or dropped before
   */
  protected final void adoptSpilled(SpillFile written) {
    file = written;
    if (!state.compareAndSet(0, SPILLED)) {
      file = null;
      throw new IllegalStateException("only a new run adopts a spill file");
    }
  }

  /** Whether the run is in memory and unpinned, so a claim could succeed now; racy, a hint. */
  public final boolean claimable() {
    return state.get() == 0;
  }

  /** Whether the run was spilled. */
  public final boolean isSpilled() {
    return state.get() == SPILLED;
  }

  /** The run's spill file once spilled; {@code null} before. */
  public final SpillFile file() {
    return file;
  }

  /**
   * Claims and spills the run on the calling thread when it is in memory and unpinned.
   *
   * @return the memory bytes released; 0 when the run was pinned, already claimed, or dropped
   * @throws SpillException if writing failed; the run is then in memory again and unpinned
   */
  public final long trySpill() {
    if (!state.compareAndSet(0, SPILLING)) {
      return 0;
    }
    long bytes = bytes();
    SpillFile written;
    try {
      written = writeAndRelease();
    } catch (RuntimeException | Error failure) {
      state.set(0);
      throw failure;
    }
    file = written;
    state.set(SPILLED);
    return bytes;
  }

  /**
   * Pins the run for reading. A run being spilled is waited for and reported as spilled.
   *
   * @throws IllegalStateException if the run was dropped, or another thread's spill did not end
   *     within the bound
   */
  public final Pin pin() {
    long deadline = System.nanoTime() + SPILL_WAIT_NANOS;
    while (true) {
      int current = state.get();
      if (current >= 0) {
        if (state.compareAndSet(current, current + 1)) {
          return Pin.IN_MEMORY;
        }
      } else if (current == SPILLED) {
        return Pin.SPILLED;
      } else if (current == DROPPED) {
        throw new IllegalStateException("spillable run was dropped");
      } else {
        waitForSpill(deadline);
      }
    }
  }

  /** Releases one pin taken by {@link #pin()} that returned {@link Pin#IN_MEMORY}. */
  public final void unpin() {
    int current = state.getAndDecrement();
    if (current <= 0) {
      state.incrementAndGet();
      throw new IllegalStateException("spillable run unpinned more often than pinned");
    }
  }

  /**
   * Releases the run: its memory when in memory and unpinned, its file when spilled; waits for a
   * spill in progress first. Idempotent.
   *
   * @throws IllegalStateException if the run is still pinned
   */
  public final void drop() {
    long deadline = System.nanoTime() + SPILL_WAIT_NANOS;
    while (true) {
      int current = state.get();
      if (current == DROPPED) {
        return;
      }
      if (current > 0) {
        throw new IllegalStateException("spillable run dropped while pinned " + current + " times");
      }
      if (current == SPILLING) {
        waitForSpill(deadline);
        continue;
      }
      if (state.compareAndSet(current, DROPPED)) {
        if (current == 0) {
          release();
        } else {
          try {
            file.delete();
          } finally {
            deleteOtherFiles();
          }
        }
        return;
      }
    }
  }

  private static void waitForSpill(long deadline) {
    if (System.nanoTime() - deadline > 0) {
      throw new IllegalStateException("a spill of this run did not end within its bound");
    }
    LockSupport.parkNanos(POLL_NANOS);
  }
}
