package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryBudgetExceededException;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One lazy index slot: owns the loaded native/rebuilt index and its rebuild memory, and publishes
 * the effective access mode only after a successful load. A failed native load stays failed; it is
 * never silently converted into a rebuild while the capability gate is open. A cancelled load or
 * rebuild publishes nothing and may be retried by a later caller, and so does one that finds the
 * database file changed: a load refuses a stale database before its first read and validates the
 * checkpoint fingerprint after its last read, before it publishes.
 *
 * <p>A rebuilt index is evictable: {@link #tryEvict()} releases it while no reader pins it and
 * returns the slot to its before-first-use state, so the next use rebuilds it. A rebuild denied by
 * the budget first asks the store to evict its other idle rebuilt indexes and retries once; a
 * second denial ends in the disclosed SCAN fallback, whose lookups the store answers by scanning
 * the key column ({@link IndexScanLookup}). A budget denial is retried by {@link #retryIfDue()},
 * which the planner's access-path read calls, once the store's back-off has passed since the denial
 * and the store's pool has at least the denied bytes free; an entry-limit denial is never retried.
 *
 * <p>Concurrency: the first caller loads under {@code loadLock}; concurrent callers wait at most
 * the store's load-wait timeout and then fail deterministically. Eviction only ever {@code
 * tryLock}s, so it never waits. The descriptor and the published index are volatile, so descriptor
 * reads and lookups on a loaded index never wait.
 */
final class IndexSlot implements AutoCloseable {

  private final IndexStore store;
  private final NodeTable table;
  private final IndexMetrics metrics = new IndexMetrics();
  private final ReentrantLock loadLock = new ReentrantLock();
  private final Duration loadWaitTimeout;
  private volatile IndexDescriptor descriptor;
  private volatile OwnedIndex index;
  private volatile boolean failed;
  private volatile boolean closed;
  private volatile String failure;
  // Guarded by loadLock.
  private boolean attempted;
  // Guarded by loadLock: the next rebuild follows an eviction.
  private boolean evicted;
  // Guarded by loadLock: the next rebuild retries a denied one.
  private boolean retrying;
  // Written under loadLock; the last denied rebuild while its SCAN fallback is published.
  private volatile Denial denial;

  /**
   * A denied rebuild: when it was denied on the store's clock, the free bytes a retry waits for,
   * the descriptor before and after the denial, and the denial message. Only a budget denial is
   * retryable.
   */
  private record Denial(
      long deniedAtNanos,
      long bytes,
      boolean retryable,
      IndexDescriptor before,
      IndexDescriptor fallback,
      String message) {}

  IndexSlot(IndexStore store, IndexDescriptor descriptor, NodeTable table, Duration loadWait) {
    this.store = store;
    this.descriptor = descriptor;
    this.table = table;
    this.loadWaitTimeout = loadWait;
  }

  /**
   * The current descriptor. While a retryable denial's fallback is published, its access-path
   * reason states the remaining back-off, computed at the call.
   */
  IndexDescriptor descriptor() {
    IndexDescriptor current = descriptor;
    Denial denied = denial;
    if (denied == null || denied.fallback() != current || !denied.retryable()) {
      return current;
    }
    return current.withDeniedRebuild(retryReason(denied));
  }

  /** Whether lookups are answered by scanning the key column of a denied rebuild. */
  boolean scanLookups() {
    return descriptor.scanLookups();
  }

  /** The index whose key column a scan lookup reads; the slot's table. */
  NodeTable table() {
    return table;
  }

  /**
   * Rejects a lookup on a declaration-level placeholder before it can be mistaken for a miss. SCAN
   * fallbacks (for example a denied rebuild) are not placeholders and remain reportable.
   */
  void requireLookupSupported() {
    IndexDescriptor current = descriptor;
    if (current.placeholder()) {
      String reason =
          current.unavailableReason().isEmpty()
              ? current.accessPath().reason()
              : current.unavailableReason();
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_INDEX,
          "index " + current.info().name() + " is unavailable: " + reason);
    }
  }

  /**
   * The index for a lookup, pinned for {@code context}'s window when it is rebuilt; loads or
   * rebuilds it on first use and after an eviction, rejecting placeholder declarations first;
   * {@code null} for a disclosed SCAN fallback.
   *
   * <p>A published index is pinned without the load lock, and that pin can lose to an eviction. The
   * lookup then pins under the load lock, which every eviction needs, so a load or rebuild followed
   * by its pin can never lose: concurrent eviction alone never fails a lookup.
   */
  OwnedIndex lookupIndex(IndexReadContext context) {
    requireLookupSupported();
    OwnedIndex published = index;
    if (published != null && !failed && !closed && !storeClosed() && pin(published, context)) {
      return published;
    }
    lockForLoad();
    try {
      long denials = metrics.rebuildDenialCount();
      OwnedIndex loaded = getLocked();
      if (metrics.rebuildDenialCount() != denials) {
        context.metrics().recordRebuildDenial();
      }
      if (loaded != null && !pin(loaded, context)) {
        // Unreachable through eviction, which needs the load lock held here.
        throw new IllegalStateException(
            "index " + descriptor.info().name() + " was released while its load lock was held");
      }
      return loaded;
    } finally {
      loadLock.unlock();
    }
  }

  private static boolean pin(OwnedIndex index, IndexReadContext context) {
    RebuiltIndexResidency residency = index.residency();
    return residency == null || context.pin(residency);
  }

  /**
   * The loaded index, loading or rebuilding it on first use; {@code null} when the slot is a
   * placeholder or a disclosed SCAN fallback.
   */
  OwnedIndex get() {
    OwnedIndex published = index;
    if (published != null && !failed && !closed && !storeClosed()) {
      return published;
    }
    lockForLoad();
    try {
      return getLocked();
    } finally {
      loadLock.unlock();
    }
  }

  /** The locked part of {@link #get()}; callers hold the load lock. */
  private OwnedIndex getLocked() {
    if (closed) {
      throw new FormatException("index store is closed");
    }
    if (storeClosed()) {
      throw new FormatException("index store or owning scope is closed");
    }
    if (failed) {
      throw new FormatException("index " + descriptor.info().name() + " is unusable: " + failure);
    }
    if (index != null) {
      return index;
    }
    if (!descriptor.selectable() || attempted) {
      if (!descriptor.selectable()) {
        metrics.setMode(IndexAccessMode.SCAN);
      }
      return null;
    }
    attempted = true;
    return load();
  }

  private OwnedIndex load() {
    try {
      store.file().requireNotStale();
      OwnedIndex loaded;
      IndexDescriptor next;
      if (descriptor.plannedMode() == IndexAccessMode.NATIVE) {
        loaded = loadNative();
        next =
            descriptor
                .withStorageEntries(loaded.storageEntries())
                .withEffectiveMode(
                    IndexAccessMode.NATIVE,
                    "loaded from validated native " + descriptor.info().indexType() + " pages");
      } else if (descriptor.plannedMode() == IndexAccessMode.REBUILT) {
        loaded = rebuild();
        String reason;
        if (retrying) {
          reason = "rebuilt on retry after a denied rebuild";
        } else if (evicted) {
          reason = "rebuilt after eviction";
        } else if (descriptor.accessPath().reason().isEmpty()) {
          reason = "rebuilt from committed node scan";
        } else {
          reason = descriptor.accessPath().reason();
        }
        next = descriptor.withEffectiveMode(IndexAccessMode.REBUILT, reason);
      } else {
        return null;
      }
      if (closed) {
        loaded.release();
        throw new FormatException(
            "index store closed while index " + descriptor.info().name() + " was loading");
      }
      try {
        store.afterLoadReads().run();
        store.snapshot().requireUnchanged();
      } catch (RuntimeException | Error changed) {
        loaded.release();
        throw changed;
      }
      descriptor = next;
      evicted = false;
      retrying = false;
      index = loaded;
      return loaded;
    } catch (IndexCancellation.IndexCancelledException cancelled) {
      attempted = false;
      retrying = false;
      throw cancelled;
    } catch (IndexRebuildDeniedException denied) {
      retrying = false;
      recordDenial(denied);
      return null;
    } catch (UnsupportedFeatureException unsupported) {
      if (descriptor.plannedMode() == IndexAccessMode.NATIVE) {
        throw unsupported;
      }
      descriptor =
          descriptor.withScanFallback(
              "unsupported rebuild path; scan fallback: " + unsupported.getMessage());
      metrics.setMode(IndexAccessMode.SCAN);
      return null;
    } catch (FormatException corruption) {
      markFailed(corruption);
      throw corruption;
    } catch (RuntimeException | Error transientFailure) {
      // Pending artifacts, a changed database file, lock timeouts, and resource exhaustion say
      // nothing about the index bytes: nothing was published, and a later caller may retry.
      attempted = false;
      retrying = false;
      throw transientFailure;
    }
  }

  /**
   * Rebuilds from the committed node scan. A budget denial first evicts the store's other idle
   * rebuilt indexes, without waiting, and retries once if that released anything; an entry-limit
   * denial, or a second denial, propagates and ends in SCAN.
   */
  private OwnedIndex rebuild() {
    try {
      return IndexRebuilder.rebuild(
          store.snapshot(), descriptor.info(), table, store.governor(), store.scope(), metrics);
    } catch (IndexRebuildDeniedException denied) {
      if (!denied.budgetDenial()
          || store.evictIdle(this, Math.max(1, descriptor.estimatedRebuildBytes())) == 0) {
        throw denied;
      }
      return IndexRebuilder.rebuild(
          store.snapshot(), descriptor.info(), table, store.governor(), store.scope(), metrics);
    }
  }

  /**
   * Publishes the SCAN fallback of a denied rebuild, whose lookups scan the key column. A budget
   * denial waits for the bytes its manager-backed reservation requested, or else for the
   * descriptor's rebuild estimate.
   */
  private void recordDenial(IndexRebuildDeniedException denied) {
    IndexDescriptor before = descriptor;
    long bytes = Math.max(1, before.estimatedRebuildBytes());
    for (Throwable cause = denied.getCause(); cause != null; cause = cause.getCause()) {
      if (cause instanceof MemoryBudgetExceededException budget) {
        bytes = Math.max(1, budget.requestedBytes());
        break;
      }
    }
    String message = denied.getMessage();
    boolean retryable = denied.budgetDenial();
    IndexDescriptor fallback =
        before.withDeniedRebuild(
            retryable
                ? retryReason(store.backoffNanos(), bytes, message)
                : "rebuild denied; not retried, lookups scan the key column: " + message);
    descriptor = fallback;
    denial = new Denial(store.nanoTime(), bytes, retryable, before, fallback, message);
    metrics.recordRebuildDenial();
    metrics.setMode(IndexAccessMode.SCAN);
  }

  private String retryReason(Denial denied) {
    long remaining = store.backoffNanos() - (store.nanoTime() - denied.deniedAtNanos());
    return retryReason(Math.max(0, remaining), denied.bytes(), denied.message());
  }

  private String retryReason(long remainingNanos, long bytes, String message) {
    return "rebuild denied; retry after "
        + TimeUnit.NANOSECONDS.toMillis(remainingNanos + 999_999)
        + " ms once "
        + bytes
        + " bytes are free in "
        + store.governor().holder().pool()
        + "; lookups scan the key column: "
        + message;
  }

  /**
   * Retries a denied budget rebuild once the store's back-off has passed since the denial and the
   * store's pool has at least the denied bytes free; for the planner's access-path read. Never
   * waits: a busy load lock skips the retry. A retry denied again publishes a new denial and starts
   * a new back-off; a successful one publishes {@code REBUILT}.
   *
   * @return whether a retry ran
   */
  boolean retryIfDue() {
    Denial denied = denial;
    if (denied == null
        || !denied.retryable()
        || closed
        || failed
        || storeClosed()
        || store.nanoTime() - denied.deniedAtNanos() < store.backoffNanos()
        || store.freeBytes() < denied.bytes()) {
      return false;
    }
    if (!loadLock.tryLock()) {
      return false;
    }
    try {
      if (denial != denied || descriptor != denied.fallback() || index != null || closed) {
        return false;
      }
      denial = null;
      descriptor = denied.before();
      retrying = true;
      attempted = true;
      metrics.recordRebuildRetry();
      load();
      return true;
    } finally {
      loadLock.unlock();
    }
  }

  /**
   * When the published rebuilt index was last pinned, for the store's least-recently-pinned order;
   * {@code -1} when the slot holds no evictable index.
   */
  long evictionStamp() {
    OwnedIndex published = index;
    RebuiltIndexResidency residency = published == null ? null : published.residency();
    return residency == null || residency.released() ? -1 : residency.lastPinnedNanos();
  }

  /**
   * Releases the published rebuilt index if no reader pins it and returns the slot to its
   * before-first-use state. Never waits: a busy load lock, a pinned index, or a native index
   * releases nothing.
   *
   * @return the bytes released from the store's governor; 0 when nothing was released
   */
  long tryEvict() {
    if (loadLock.isHeldByCurrentThread() || !loadLock.tryLock()) {
      return 0;
    }
    try {
      OwnedIndex published = index;
      if (published == null || closed || failed) {
        return 0;
      }
      RebuiltIndexResidency residency = published.residency();
      if (residency == null || !residency.tryRelease()) {
        return 0;
      }
      index = null;
      attempted = false;
      evicted = true;
      descriptor = descriptor.withEvicted();
      metrics.recordEviction();
      metrics.setMode(IndexAccessMode.SCAN);
      return residency.bytes();
    } finally {
      loadLock.unlock();
    }
  }

  /** The slot's own load and rebuild counters. */
  IndexMetrics.Snapshot metrics() {
    return metrics.snapshot();
  }

  /** The published index, without loading; for tests. */
  OwnedIndex published() {
    return index;
  }

  /** Marks a loaded index unusable after a deterministic read failure such as corruption. */
  void fail(RuntimeException readFailure) {
    if (!failed) {
      markFailed(readFailure);
    }
  }

  private void markFailed(Throwable cause) {
    String message = cause.getMessage() == null ? cause.toString() : cause.getMessage();
    failure = message;
    descriptor = descriptor.withFailure(message);
    metrics.setMode(IndexAccessMode.SCAN);
    failed = true;
  }

  private boolean storeClosed() {
    return store.isClosed() || store.scope().isClosed();
  }

  private void lockForLoad() {
    boolean acquired;
    try {
      acquired = loadLock.tryLock(loadWaitTimeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IndexCancellation.IndexCancelledException(
          "interrupted while waiting for index " + descriptor.info().name() + " to load");
    }
    if (!acquired) {
      throw new IllegalStateException(
          "timed out after "
              + loadWaitTimeout
              + " waiting for another worker to load index "
              + descriptor.info().name());
    }
  }

  /**
   * Acquires the load lock for close even on an interrupted thread: cleanup must not be skipped
   * because the closing worker was cancelled. The interrupt status is restored afterwards.
   */
  private void lockForClose() {
    long deadline = System.nanoTime() + loadWaitTimeout.toNanos();
    boolean interrupted = false;
    try {
      while (true) {
        long remaining = deadline - System.nanoTime();
        try {
          if (loadLock.tryLock(Math.max(0, remaining), TimeUnit.NANOSECONDS)) {
            return;
          }
          throw new IllegalStateException(
              "timed out after "
                  + loadWaitTimeout
                  + " closing index "
                  + descriptor.info().name()
                  + " while another worker loads it; that load releases its result itself");
        } catch (InterruptedException ignored) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private OwnedIndex loadNative() {
    IndexInfo info = descriptor.info();
    int columnId = info.columnId();
    int logicalCode =
        columnId >= 0 && columnId < table.columnCount()
            ? IndexKeyEncoding.logicalCode(table.columnType(columnId))
            : IndexKeyEncoding.UNKNOWN_LOGICAL;
    IndexKeyEncoding keyType = IndexKeyEncoding.of(descriptor.keyTypeCode(), logicalCode);
    if (descriptor.storageInfo() instanceof IndexStorageInfo.Hash hash) {
      if (!store.capabilities().nativeHash()) {
        throw new FormatException(IndexType.HASH.capability().publishedName() + " gate is closed");
      }
      return HashIndexLoader.load(
          info, hash, keyType, table.cardinality(), store.file(), store.scope(), metrics);
    }
    if (descriptor.storageInfo() instanceof IndexStorageInfo.Art art) {
      if (!store.capabilities().nativeArt()) {
        throw new FormatException(IndexType.ART.capability().publishedName() + " gate is closed");
      }
      return ArtIndexLoader.load(
          info, art, keyType, table.cardinality(), store.file(), store.scope(), metrics);
    }
    throw new FormatException(
        "index " + info.name() + " has no native loader for " + descriptor.storageInfo().form());
  }

  /** Test seam: the lock held while this slot loads or rebuilds. */
  ReentrantLock loadLock() {
    return loadLock;
  }

  /**
   * Idempotently releases the loaded index. If another worker is still loading, close waits at most
   * the load-wait timeout; that loader observes the closed flag and releases its result itself, so
   * nothing is published after close either way.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    lockForClose();
    try {
      OwnedIndex loaded = index;
      index = null;
      if (loaded != null) {
        loaded.release();
      }
    } finally {
      loadLock.unlock();
    }
  }
}
