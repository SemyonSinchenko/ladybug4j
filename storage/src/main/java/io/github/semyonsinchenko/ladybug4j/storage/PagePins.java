package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/**
 * The worker-local page pins of one scan state over the database's shared {@link BufferManager}.
 * Decoders call {@link #pin}, {@link #page}, and {@link #unpin} once per decoded run. The first
 * local pin of a page in a scan window takes one shared pin; later local pins and unpins of that
 * page are plain {@code int} operations. {@link #endWindow()} returns every shared pin, so no pin
 * outlives its batch or helper call.
 *
 * <p>At most {@link #capacity()} pages are held at once. When the table is full, a page with no
 * local pin gives up its shared pin first; when every entry is locally pinned, the pin fails
 * deterministically. Misses read through one {@value NativeFormat#PAGE_SIZE}-byte staging page
 * allocated from the caller's governor. No method allocates or takes a lock on a hit, so the class
 * is not thread-safe: one scan state on one worker owns it.
 *
 * <p>Lifetime: one scan state ({@code WORKER_LOCAL}); {@link #close()} returns every shared pin and
 * releases the staging page.
 */
final class PagePins implements AutoCloseable {

  /** The default pin capacity of a scan state. */
  static final int DEFAULT_CAPACITY = 64;

  private static final int EMPTY = -1;

  private final BufferManager cache;
  private final PageFile file;
  private final long filePageCount;
  private final MemoryOwner stagingOwner;
  private final BufferLease stagingLease;
  private final BufferManager.Staging staging;
  private final ScanMetrics metrics;

  // One entry per held page: the page, its shared frame and view, and the local pin count.
  private final int[] entryPage;
  private final int[] entryFrame;
  private final MemorySegment[] entryView;
  private final int[] entryPins;
  private int entries;
  private int giveUpHand;

  // Open-addressing table from page index to entry.
  private final int[] tablePages;
  private final int[] tableEntries;
  private final int tableMask;

  private boolean closed;

  /**
   * Creates pins for at most {@code capacity} pages over {@code cache}, with a staging page
   * allocated through {@code governor} and registered in {@code scope}. Counters are recorded into
   * {@code metrics}.
   *
   * @throws MemoryLimitExceededException if the governor denies the staging page
   */
  PagePins(
      BufferManager cache,
      int capacity,
      MemoryGovernor governor,
      MemoryScope scope,
      ScanMetrics metrics) {
    if (capacity <= 0) {
      throw new IllegalArgumentException("pin capacity must be positive: " + capacity);
    }
    this.cache = cache;
    this.file = cache.file();
    this.filePageCount = file.filePageCount();
    this.metrics = metrics;
    MemoryOwner owner = ScratchBuffers.allocate(NativeFormat.PAGE_SIZE, governor, scope);
    BufferLease lease;
    try {
      lease = owner.lease();
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    this.stagingOwner = owner;
    this.stagingLease = lease;
    MemorySegment segment = lease.segment();
    this.staging = new BufferManager.Staging(segment.asByteBuffer(), segment);
    this.entryPage = new int[capacity];
    this.entryFrame = new int[capacity];
    this.entryView = new MemorySegment[capacity];
    this.entryPins = new int[capacity];
    int tableSize = Integer.highestOneBit(Math.max(4, capacity * 2 - 1)) << 1;
    this.tablePages = new int[tableSize];
    Arrays.fill(tablePages, EMPTY);
    this.tableEntries = new int[tableSize];
    this.tableMask = tableSize - 1;
  }

  /**
   * Pins page {@code pageIdx} and returns a local entry. The page must lie inside {@code allowed}
   * and the file.
   *
   * @throws FormatException if the page is outside {@code allowed} or the file, or the read is
   *     short
   * @throws MemoryLimitExceededException if every local entry is pinned, or every cache frame is
   */
  int pin(int pageIdx, PageRange allowed) {
    if (closed) {
      throw new IllegalStateException("page pins are closed; no new pins");
    }
    if (allowed.isAbsent()
        || pageIdx < allowed.startPageIdx()
        || pageIdx >= allowed.endPageExclusive()
        || pageIdx >= filePageCount) {
      throw new FormatException(
          "page "
              + pageIdx
              + " leaves the declared range "
              + allowed
              + " or the file's "
              + filePageCount
              + " pages");
    }
    int entry = lookup(pageIdx);
    if (entry != EMPTY) {
      entryPins[entry]++;
      metrics.recordPagePin();
      metrics.recordPageHit();
      return entry;
    }
    entry = entries < entryPage.length ? entries : giveUpUnpinned(pageIdx);
    int frame = cache.pin(pageIdx, staging, metrics);
    if (entry == entries) {
      entries++;
    }
    entryPage[entry] = pageIdx;
    entryFrame[entry] = frame;
    entryView[entry] = cache.view(frame);
    entryPins[entry] = 1;
    insert(pageIdx, entry);
    metrics.recordPagePin();
    return entry;
  }

  /** The read-only page bytes of a pinned entry; valid only until the matching unpin. */
  MemorySegment page(int entry) {
    return entryView[entry];
  }

  /** Releases one local pin of {@code entry}; the shared pin stays until {@link #endWindow()}. */
  void unpin(int entry) {
    if (entryPins[entry] <= 0) {
      throw new IllegalStateException("page entry " + entry + " is not pinned");
    }
    entryPins[entry]--;
  }

  /** Returns every shared pin of this window; called in a {@code finally} after each batch. */
  void endWindow() {
    if (entries == 0) {
      return;
    }
    for (int entry = 0; entry < entries; entry++) {
      int page = entryPage[entry];
      entryPage[entry] = EMPTY;
      entryView[entry] = null;
      entryPins[entry] = 0;
      if (page != EMPTY) {
        cache.unpin(page);
      }
    }
    entries = 0;
    giveUpHand = 0;
    Arrays.fill(tablePages, EMPTY);
  }

  /** The most pages held at once. */
  int capacity() {
    return entryPage.length;
  }

  /** Pages currently holding a shared pin. */
  int heldPages() {
    int held = 0;
    for (int entry = 0; entry < entries; entry++) {
      if (entryPage[entry] != EMPTY) {
        held++;
      }
    }
    return held;
  }

  /** Local pins not yet released. */
  int outstandingPins() {
    int pins = 0;
    for (int entry = 0; entry < entries; entry++) {
      pins += entryPins[entry];
    }
    return pins;
  }

  /**
   * Idempotently returns every shared pin, rejects new pins, and releases the staging page. Local
   * pins still outstanding are recorded as a leak on the {@link PageFile}.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    int leaked = outstandingPins();
    try {
      endWindow();
    } finally {
      try {
        stagingLease.close();
      } finally {
        stagingOwner.close();
      }
    }
    if (leaked > 0) {
      file.recordLeak("page pins closed with " + leaked + " outstanding local pin(s)");
    }
  }

  /**
   * Frees the next entry with no local pin, returning its shared pin.
   *
   * @throws MemoryLimitExceededException if every entry is locally pinned
   */
  private int giveUpUnpinned(int pageIdx) {
    for (int step = 0; step < entries; step++) {
      int entry = giveUpHand;
      giveUpHand = entry + 1 == entries ? 0 : entry + 1;
      if (entryPins[entry] == 0) {
        int page = entryPage[entry];
        if (page != EMPTY) {
          // Marked empty first, so a failed refill never returns this shared pin twice.
          entryPage[entry] = EMPTY;
          entryView[entry] = null;
          remove(page);
          cache.unpin(page);
        }
        return entry;
      }
    }
    throw new MemoryLimitExceededException(
        "page pin capacity of "
            + entryPage.length
            + " pages is exhausted: every held page is pinned while page "
            + pageIdx
            + " is requested");
  }

  private int lookup(int pageIdx) {
    int slot = hash(pageIdx);
    while (tablePages[slot] != EMPTY) {
      if (tablePages[slot] == pageIdx) {
        return tableEntries[slot];
      }
      slot = (slot + 1) & tableMask;
    }
    return EMPTY;
  }

  private void insert(int pageIdx, int entry) {
    int slot = hash(pageIdx);
    while (tablePages[slot] != EMPTY) {
      slot = (slot + 1) & tableMask;
    }
    tablePages[slot] = pageIdx;
    tableEntries[slot] = entry;
  }

  /** Linear-probing removal with backward shift, so lookups never need tombstones. */
  private void remove(int pageIdx) {
    int slot = hash(pageIdx);
    while (tablePages[slot] != pageIdx) {
      slot = (slot + 1) & tableMask;
    }
    int hole = slot;
    int next = (hole + 1) & tableMask;
    while (tablePages[next] != EMPTY) {
      int home = hash(tablePages[next]);
      // Move the entry back when its home slot does not lie cyclically in (hole, next].
      boolean homeAfterHole = ((next - home) & tableMask) >= ((next - hole) & tableMask);
      if (homeAfterHole) {
        tablePages[hole] = tablePages[next];
        tableEntries[hole] = tableEntries[next];
        hole = next;
      }
      next = (next + 1) & tableMask;
    }
    tablePages[hole] = EMPTY;
  }

  private int hash(int pageIdx) {
    int mixed = pageIdx * 0x9E3779B1;
    return (mixed ^ (mixed >>> 16)) & tableMask;
  }
}
