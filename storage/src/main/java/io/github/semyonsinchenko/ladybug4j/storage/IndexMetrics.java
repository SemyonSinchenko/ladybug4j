package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * Worker-local accounting for one index load or lookup. Native and rebuilt readers report the same
 * counter set so a query can separate page/slot work from rebuild cost and attribute a repeated
 * read deterministically.
 *
 * <p>Native counterpart: no single native class; the counters mirror the work performed by {@code
 * HashIndex::lookupInPersistentIndex}, {@code ArtPrimaryKeyIndex::collectDiskRange}, and the
 * rebuild scan used when binary compatibility is not claimed.
 *
 * <p>Lifetime: one index slot or one caller-owned read ({@code WORKER_LOCAL}). The counter object
 * is mutable; {@link #snapshot()} returns an immutable value.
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
  private IndexAccessMode mode;

  /** Zeroes every counter while retaining the selected access mode. */
  public void reset() {
    pagesRead = 0;
    slotsProbed = 0;
    chainSlotsVisited = 0;
    keysCompared = 0;
    entriesReturned = 0;
    entriesHidden = 0;
    rangeNodesVisited = 0;
    truncations = 0;
    rebuildEntries = 0;
    rebuildBytes = 0;
    rebuildNanos = 0;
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
        mode);
  }

  void recordPageRead() {
    pagesRead++;
  }

  void recordPagesRead(long pages) {
    if (pages < 0) {
      throw new IllegalArgumentException("negative page count");
    }
    pagesRead += pages;
  }

  void recordSlotProbe() {
    slotsProbed++;
  }

  void recordChainSlot() {
    chainSlotsVisited++;
  }

  void recordKeyComparison() {
    keysCompared++;
  }

  void recordEntryReturned() {
    entriesReturned++;
  }

  void recordEntryHidden() {
    entriesHidden++;
  }

  void recordRangeNode() {
    rangeNodesVisited++;
  }

  void recordTruncation() {
    truncations++;
  }

  void recordRebuild(long entries, long bytes, long nanos) {
    if (entries < 0 || bytes < 0 || nanos < 0) {
      throw new IllegalArgumentException("negative rebuild accounting");
    }
    rebuildEntries = entries;
    rebuildBytes = bytes;
    rebuildNanos = nanos;
  }

  void setMode(IndexAccessMode mode) {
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
      IndexAccessMode mode) {}
}
