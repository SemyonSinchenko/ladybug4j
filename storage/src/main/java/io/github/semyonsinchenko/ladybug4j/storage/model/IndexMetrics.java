package io.github.semyonsinchenko.ladybug4j.storage.model;

/**
 * Accounting for index loads and reads. Native and rebuilt readers report the same counter set so a
 * query can separate page/slot work from rebuild cost and attribute a repeated read
 * deterministically.
 *
 * <p>Native counterpart: no single native class; the counters mirror the work performed by {@code
 * HashIndex::lookupInPersistentIndex}, {@code ArtPrimaryKeyIndex::collectDiskRange}, and the
 * rebuild scan used when binary compatibility is not claimed.
 *
 * <p>Lifetime and threading: single writer. Each index slot owns one instance written only under
 * its load lock, while it loads, rebuilds, or is evicted (load pages, rebuild entries/bytes/nanos,
 * rebuild, eviction, denial, and retry counts, access mode), and each {@link IndexReadContext} owns
 * one instance for its worker's reads (read counters, the denials its lookups met, the lookups a
 * denied rebuild served by scanning, and {@code SCAN} once one did). Counters are therefore never
 * shared between concurrent writers; {@link #snapshot()} returns an immutable value.
 */
public final class IndexMetrics {

  private long pagesRead;
  private long slotsProbed;
  private long chainSlotsVisited;
  private long keysCompared;
  private long entriesReturned;
  private long entriesHidden;
  private long rangeNodesVisited;
  private long truncations;
  private long rebuildEntries;
  private long rebuildBytes;
  private long rebuildNanos;
  private long rebuilds;
  private long evictions;
  private long rebuildDenials;
  private long rebuildRetries;
  private long scanLookups;
  private volatile IndexAccessMode mode;

  /** Zeroes the read counters; rebuild accounting and the access mode are retained. */
  public void reset() {
    pagesRead = 0;
    slotsProbed = 0;
    chainSlotsVisited = 0;
    keysCompared = 0;
    entriesReturned = 0;
    entriesHidden = 0;
    rangeNodesVisited = 0;
    truncations = 0;
  }

  /** The immutable snapshot of the current counters. */
  public Snapshot snapshot() {
    return new Snapshot(
        pagesRead,
        slotsProbed,
        chainSlotsVisited,
        keysCompared,
        entriesReturned,
        entriesHidden,
        rangeNodesVisited,
        truncations,
        rebuildEntries,
        rebuildBytes,
        rebuildNanos,
        rebuilds,
        evictions,
        rebuildDenials,
        rebuildRetries,
        scanLookups,
        mode);
  }

  public void recordPageRead() {
    pagesRead++;
  }

  void recordPagesRead(long pages) {
    if (pages < 0) {
      throw new IllegalArgumentException("negative page count");
    }
    pagesRead += pages;
  }

  public void recordSlotProbe() {
    slotsProbed++;
  }

  public void recordChainSlot() {
    chainSlotsVisited++;
  }

  public void recordKeyComparison() {
    keysCompared++;
  }

  public void recordEntryReturned() {
    entriesReturned++;
  }

  public void recordEntryHidden() {
    entriesHidden++;
  }

  public void recordRangeNode() {
    rangeNodesVisited++;
  }

  public void recordTruncation() {
    truncations++;
  }

  /** Records one completed rebuild: its entries, bytes, and elapsed time. */
  public void recordRebuild(long entries, long bytes, long nanos) {
    if (entries < 0 || bytes < 0 || nanos < 0) {
      throw new IllegalArgumentException("negative rebuild accounting");
    }
    rebuildEntries = entries;
    rebuildBytes = bytes;
    rebuildNanos = nanos;
    rebuilds++;
  }

  /** Records one eviction; the index holds no bytes until it is rebuilt. */
  public void recordEviction() {
    evictions++;
    rebuildBytes = 0;
  }

  /** Records one rebuild the budget or an entry limit denied. */
  public void recordRebuildDenial() {
    rebuildDenials++;
  }

  /** The denials recorded so far; read by the single writer. */
  public long rebuildDenialCount() {
    return rebuildDenials;
  }

  /** Records one retry of a denied rebuild. */
  public void recordRebuildRetry() {
    rebuildRetries++;
  }

  /** Records one lookup answered by scanning the key column of a denied rebuild. */
  public void recordScanLookup() {
    scanLookups++;
  }

  public void setMode(IndexAccessMode mode) {
    this.mode = mode;
  }

  /** One immutable, attributable counter snapshot. */
  public record Snapshot(
      long pagesRead,
      long slotsProbed,
      long chainSlotsVisited,
      long keysCompared,
      long entriesReturned,
      long entriesHidden,
      long rangeNodesVisited,
      long truncations,
      long rebuildEntries,
      long rebuildBytes,
      long rebuildNanos,
      long rebuilds,
      long evictions,
      long rebuildDenials,
      long rebuildRetries,
      long scanLookups,
      IndexAccessMode mode) {}
}
