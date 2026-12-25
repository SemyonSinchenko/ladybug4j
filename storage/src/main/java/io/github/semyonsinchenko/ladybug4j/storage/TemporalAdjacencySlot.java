package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One lazy temporal adjacency of a {@link TemporalAdjacencyStore}: unbuilt, building, resident or
 * failed with its reason. The first request that finds the slot unbuilt claims the build by one
 * compare-and-set and builds on its own thread; every other request during the build reads every
 * edge instead of waiting (wait limit zero). A published structure is pinned by readers through its
 * residency word; eviction releases only an unpinned one and returns the slot to unbuilt, so the
 * next request rebuilds it ("rebuilt after eviction").
 *
 * <p>Failures: a cancelled or transient build releases every byte and returns the slot to unbuilt
 * for a later request; a memory denial (after one retry that evicts the store's idle structures)
 * and a native-format failure leave the slot failed with its reason until the store closes, and the
 * format failure propagates to the building query.
 *
 * <p>Concurrency: every transition is a compare-and-set on the state word or happens on the one
 * thread that owns the build; nothing blocks, so nothing waits.
 */
final class TemporalAdjacencySlot {

  enum State {
    UNBUILT,
    BUILDING,
    RESIDENT,
    FAILED,
    CLOSED
  }

  /** The access path of a request that found another request building. */
  static final String SCAN_BUILDING = "SCAN(being built)";

  /** The access path of a request that found another request rebuilding after an eviction. */
  static final String SCAN_REBUILDING = "SCAN(evicted, being rebuilt by another query)";

  /** The access path of a request that lost its pin to a concurrent eviction. */
  static final String SCAN_EVICTED = "SCAN(evicted)";

  static final String BUILT_REASON = "built on first use";
  static final String REBUILT_REASON = "rebuilt after eviction";

  private final TemporalAdjacencyStore store;
  private final TemporalAdjacencyKey key;
  private final AtomicReference<State> state = new AtomicReference<>(State.UNBUILT);
  private volatile TemporalAdjacency adjacency;
  private volatile String failure;
  private volatile boolean evicted;
  private volatile String residentReason = "";
  private volatile long builds;
  private volatile long evictions;
  private volatile long lastBuildNanos;

  TemporalAdjacencySlot(TemporalAdjacencyStore store, TemporalAdjacencyKey key) {
    this.store = store;
    this.key = key;
  }

  /**
   * Attaches the resident structure to {@code window}, pinned, or builds it when the slot is
   * unbuilt, or records the reason the window reads every edge.
   */
  void attach(
      RelTableSource source,
      ReadSnapshot snapshot,
      Runnable cancellation,
      TemporalAdjacencyWindow window) {
    while (true) {
      switch (state.get()) {
        case RESIDENT -> {
          TemporalAdjacency resident = adjacency;
          if (resident != null && resident.residency().tryPin()) {
            resident.residency().touch(System.nanoTime());
            window.attach(resident, 0);
          } else {
            window.fallBack(SCAN_EVICTED, 0);
          }
          return;
        }
        case BUILDING -> {
          window.fallBack(evicted ? SCAN_REBUILDING : SCAN_BUILDING, 0);
          return;
        }
        case FAILED -> {
          window.fallBack(failure, 0);
          return;
        }
        case CLOSED -> {
          window.fallBack(TemporalAdjacencyStore.SCAN_CLOSED, 0);
          return;
        }
        case UNBUILT -> {
          if (state.compareAndSet(State.UNBUILT, State.BUILDING)) {
            build(source, snapshot, cancellation, window);
            return;
          }
        }
      }
    }
  }

  /** The build this thread claimed; publishes and attaches, or falls back, or rethrows. */
  private void build(
      RelTableSource source,
      ReadSnapshot snapshot,
      Runnable cancellation,
      TemporalAdjacencyWindow window) {
    long start = System.nanoTime();
    TemporalAdjacency built;
    try {
      built = buildOnce(source, snapshot, cancellation);
    } catch (IndexRebuildDeniedException | MemoryLimitExceededException denied) {
      // The store's governor denied the structure or its build scratch.
      fail("SCAN(memory denied: " + denied.getMessage() + ")");
      window.fallBack(failure, System.nanoTime() - start);
      return;
    } catch (FormatException corruption) {
      fail("SCAN(failed: " + corruption.getMessage() + ")");
      throw corruption;
    } catch (RuntimeException | Error transientFailure) {
      // Cancellation, a closed store scope, a changed file: nothing was published.
      state.compareAndSet(State.BUILDING, State.UNBUILT);
      throw transientFailure;
    }
    try {
      snapshot.requireUnchanged();
    } catch (RuntimeException | Error changed) {
      built.residency().tryRelease();
      state.compareAndSet(State.BUILDING, State.UNBUILT);
      throw changed;
    }
    long nanos = System.nanoTime() - start;
    // The builder's own pin first, so no eviction can release the structure before it attaches.
    built.residency().tryPin();
    built.residency().touch(System.nanoTime());
    residentReason = evicted ? REBUILT_REASON : BUILT_REASON;
    evicted = false;
    lastBuildNanos = nanos;
    builds = builds + 1;
    adjacency = built;
    if (!state.compareAndSet(State.BUILDING, State.RESIDENT)) {
      // The store closed during the build and saw no resident structure: this pin is the last.
      built.residency().releaseWhenUnpinned();
    }
    window.attach(built, nanos);
  }

  /**
   * One build; a budget denial first evicts the store's other idle structures without waiting and
   * retries once if that released anything.
   */
  private TemporalAdjacency buildOnce(
      RelTableSource source, ReadSnapshot snapshot, Runnable cancellation) {
    try {
      return TemporalAdjacencyBuilder.build(
          key, source, snapshot, store.governor(), store.scope(), cancellation);
    } catch (IndexRebuildDeniedException | MemoryLimitExceededException denied) {
      boolean entryLimit =
          denied instanceof IndexRebuildDeniedException rebuild && !rebuild.budgetDenial();
      if (entryLimit || store.evictIdle(this, Long.MAX_VALUE) == 0) {
        throw denied;
      }
      return TemporalAdjacencyBuilder.build(
          key, source, snapshot, store.governor(), store.scope(), cancellation);
    }
  }

  private void fail(String reason) {
    failure = reason;
    if (!state.compareAndSet(State.BUILDING, State.FAILED)) {
      failure = TemporalAdjacencyStore.SCAN_CLOSED;
    }
  }

  /**
   * When the resident structure was last pinned, for the store's least-recently-pinned order;
   * {@code -1} when the slot holds no evictable structure.
   */
  long evictionStamp() {
    TemporalAdjacency resident = adjacency;
    if (state.get() != State.RESIDENT || resident == null || resident.residency().released()) {
      return -1;
    }
    return resident.residency().lastPinnedNanos();
  }

  /**
   * Releases the resident structure if no reader pins it and returns the slot to unbuilt; never
   * waits.
   *
   * @return the bytes released from the store's governor; 0 when nothing was released
   */
  long tryEvict() {
    TemporalAdjacency resident = adjacency;
    if (state.get() != State.RESIDENT || resident == null) {
      return 0;
    }
    if (!resident.residency().tryRelease()) {
      return 0;
    }
    adjacency = null;
    evicted = true;
    evictions = evictions + 1;
    state.compareAndSet(State.RESIDENT, State.UNBUILT);
    return resident.residency().bytes();
  }

  /** Releases the resident structure now if unpinned, else on its last unpin; ends the slot. */
  void close() {
    State previous = state.getAndSet(State.CLOSED);
    if (previous == State.RESIDENT) {
      closeResident();
    }
  }

  private void closeResident() {
    TemporalAdjacency resident = adjacency;
    if (resident != null) {
      resident.residency().releaseWhenUnpinned();
    }
  }

  /** A snapshot of the slot for disclosure and tests. */
  TemporalAdjacencyStore.SlotStatus status() {
    TemporalAdjacency resident = adjacency;
    State current = state.get();
    String reason =
        switch (current) {
          case RESIDENT -> residentReason;
          case FAILED -> failure;
          case UNBUILT -> evicted ? "evicted" : "";
          case BUILDING -> evicted ? REBUILT_REASON : BUILT_REASON;
          case CLOSED -> "closed";
        };
    return new TemporalAdjacencyStore.SlotStatus(
        key,
        current.name(),
        reason,
        resident == null || current != State.RESIDENT ? 0 : resident.bytes(),
        builds,
        evictions,
        lastBuildNanos);
  }

  /** The resident structure, without pinning; for tests. */
  TemporalAdjacency resident() {
    return adjacency;
  }
}
