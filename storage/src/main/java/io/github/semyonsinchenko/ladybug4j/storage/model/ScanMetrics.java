package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import java.util.Arrays;

/**
 * Per-scan decode accounting: the acceptance instrument proving that unprojected and
 * metadata-skipped data is never decoded. Counters are plain worker-local longs; one scan state is
 * driven by one worker, so no synchronization is needed and two identical scans report identical
 * snapshots.
 *
 * <p>Every copied byte names exactly one {@link CopyReason}, mirroring the common-memory rule that
 * no copy is recorded without attribution. Skipped pages carry the reason they were not read:
 * chunk-level or segment-level zone-map proof, an empty committed-visibility morsel, an empty
 * semi-mask range, or projection (a column that was never opened).
 *
 * <p>Lifetime: one scan state ({@code WORKER_LOCAL}); snapshots are immutable values.
 */
public final class ScanMetrics {

  /** Why pages or columns were not read. */
  public enum SkipReason {
    /** Merged or per-segment statistics proved the range cannot match a pushed predicate. */
    ZONE_MAP,
    /** Committed visibility left no visible row in the morsel. */
    VISIBILITY_EMPTY,
    /** The semi-mask range pre-check found no masked offset in the morsel. */
    SEMI_MASK_EMPTY,
    /** The column is outside the projection and was never opened. */
    PROJECTION,
  }

  private long pagesRead;
  private long pagePins;
  private long pageHits;
  private final long[] pagesSkipped = new long[SkipReason.values().length];
  private long chunkedGroupsSkipped;
  private long segmentsSkipped;
  private long bytesRead;
  private long bytesDecompressed;
  private long bytesDecodedToScratch;
  private final long[] bytesCopied = new long[CopyReason.values().length];
  private long valuesDecoded;
  private long rowsDroppedByVisibility;
  private long rowsDroppedByPredicates;
  private long dictionaryValuesEvaluated;
  private long valuesEvaluatedInPlace;
  private long rowsDroppedByNeighborMask;
  private long rowsDroppedBySemiMask;
  private long adjacencyEdgesSkipped;
  private long parentsServed;
  private long childrenEmitted;
  private long morselsEmitted;
  private long childBatches;
  // Test seam: the child batch at which recordChildBatch interrupts its thread; zero is never.
  private long interruptAtChildBatch;
  // Test seam: the int32 UTF-8 offset limit list scans preflight their string bytes against.
  private long utf8OffsetLimit = Integer.MAX_VALUE;

  /** Counts one page read from the file into a page-access frame (a frame miss). */
  public void recordPageRead() {
    pagesRead++;
  }

  /** Counts one page pin, whether it hit a resident frame or read the page. */
  public void recordPagePin() {
    pagePins++;
  }

  /** Counts one page pin served by an already resident frame. */
  public void recordPageHit() {
    pageHits++;
  }

  /** Counts {@code count} pages skipped for {@code reason}. */
  public void recordPagesSkipped(SkipReason reason, long count) {
    pagesSkipped[reason.ordinal()] += count;
  }

  /** Counts one chunked group skipped by the chunk-level zone-map check. */
  public void recordChunkedGroupSkipped() {
    chunkedGroupsSkipped++;
  }

  /** Counts one column segment skipped by a segment-level zone-map check. */
  public void recordSegmentSkipped() {
    segmentsSkipped++;
  }

  /** Counts page bytes read from the file. */
  public void recordBytesRead(long bytes) {
    bytesRead += bytes;
  }

  /** Counts bytes produced by decompression (bit-packing expansion, constant fill). */
  public void recordBytesDecompressed(long bytes) {
    bytesDecompressed += bytes;
  }

  /**
   * Counts bytes decoded from pages into reusable decode scratch (CSR header windows, dictionary
   * indexes and offsets) rather than into execution buffers.
   */
  public void recordBytesDecodedToScratch(long bytes) {
    bytesDecodedToScratch += bytes;
  }

  /** Attributes {@code bytes} of copying to {@code reason}. */
  public void recordBytesCopied(CopyReason reason, long bytes) {
    bytesCopied[reason.ordinal()] += bytes;
  }

  /**
   * Counts one bounded child batch of a list preflight or decode, each followed by a cancellation
   * check.
   */
  public void recordChildBatch() {
    childBatches++;
    if (childBatches == interruptAtChildBatch) {
      Thread.currentThread().interrupt();
    }
  }

  /** Child batches counted since the last reset. */
  public long childBatches() {
    return childBatches;
  }

  /**
   * Test seam: interrupts the recording thread when the {@code batch}-th child batch since the last
   * reset is counted, so a cancellation inside a long child traversal is deterministic.
   */
  public void interruptAtChildBatch(long batch) {
    interruptAtChildBatch = batch;
  }

  /** The UTF-8 offset limit a list scan's string elements must fit, normally the int32 range. */
  public long utf8OffsetLimit() {
    return utf8OffsetLimit;
  }

  /**
   * Test seam: lowers the UTF-8 offset limit, so a scan whose individually valid string ranges add
   * up past it is reachable without multi-gigabyte payloads.
   */
  public void limitUtf8OffsetsTo(long limit) {
    utf8OffsetLimit = limit;
  }

  /** Counts decoded values (including null markers). */
  public void recordValuesDecoded(long count) {
    valuesDecoded += count;
  }

  /** Counts rows removed from a morsel by committed visibility. */
  public void recordRowsDroppedByVisibility(long count) {
    rowsDroppedByVisibility += count;
  }

  /** Counts rows removed from a morsel by pushed predicates. */
  public void recordRowsDroppedByPredicates(long count) {
    rowsDroppedByPredicates += count;
  }

  /** Counts dictionary entries a dictionary stage evaluated instead of rows. */
  public void recordDictionaryValuesEvaluated(long count) {
    dictionaryValuesEvaluated += count;
  }

  /** Counts string values a stage evaluated on their stored bytes, without copying them. */
  public void recordValuesEvaluatedInPlace(long count) {
    valuesEvaluatedInPlace += count;
  }

  /** Counts rows removed by a neighbor semi mask. */
  public void recordRowsDroppedByNeighborMask(long count) {
    rowsDroppedByNeighborMask += count;
  }

  /** Counts node rows removed from a scanned range by a semi mask. */
  public void recordRowsDroppedBySemiMask(long count) {
    rowsDroppedBySemiMask += count;
  }

  /**
   * Counts committed edges of served bound nodes that a temporal adjacency proved outside an
   * extend's window, so the extend never read them.
   */
  public void recordAdjacencyEdgesSkipped(long count) {
    adjacencyEdgesSkipped += count;
  }

  /** Counts one served bound parent (a published parent slice). */
  public void recordParentsServed(long count) {
    parentsServed += count;
  }

  /** Counts emitted children (packed output rows). */
  public void recordChildrenEmitted(long count) {
    childrenEmitted += count;
  }

  /** Counts one emitted output batch. */
  public void recordMorselEmitted() {
    morselsEmitted++;
  }

  /** Pages read from the file; equal to page-access misses. */
  public long pagesRead() {
    return pagesRead;
  }

  /** Page pins, hits plus reads. */
  public long pagePins() {
    return pagePins;
  }

  /** Page pins served without a file read. */
  public long pageHits() {
    return pageHits;
  }

  /** Pages skipped for {@code reason}. */
  public long pagesSkipped(SkipReason reason) {
    return pagesSkipped[reason.ordinal()];
  }

  /** Chunked groups skipped by zone-map checks. */
  public long chunkedGroupsSkipped() {
    return chunkedGroupsSkipped;
  }

  /** Column segments skipped by segment-level zone-map checks. */
  public long segmentsSkipped() {
    return segmentsSkipped;
  }

  /** Page bytes read from the file. */
  public long bytesRead() {
    return bytesRead;
  }

  /** Bytes produced by decompression. */
  public long bytesDecompressed() {
    return bytesDecompressed;
  }

  /** Bytes decoded into decode scratch rather than execution buffers. */
  public long bytesDecodedToScratch() {
    return bytesDecodedToScratch;
  }

  /** Bytes copied for {@code reason}. */
  public long bytesCopied(CopyReason reason) {
    return bytesCopied[reason.ordinal()];
  }

  /** Decoded values, including null markers. */
  public long valuesDecoded() {
    return valuesDecoded;
  }

  /** Rows dropped by committed visibility. */
  public long rowsDroppedByVisibility() {
    return rowsDroppedByVisibility;
  }

  /** Rows dropped by pushed predicates. */
  public long rowsDroppedByPredicates() {
    return rowsDroppedByPredicates;
  }

  /** Dictionary entries evaluated by dictionary stages instead of rows. */
  public long dictionaryValuesEvaluated() {
    return dictionaryValuesEvaluated;
  }

  /** String values stages evaluated on their stored bytes, without copying them. */
  public long valuesEvaluatedInPlace() {
    return valuesEvaluatedInPlace;
  }

  /** Rows dropped by a neighbor semi mask. */
  public long rowsDroppedByNeighborMask() {
    return rowsDroppedByNeighborMask;
  }

  /** Committed edges a temporal adjacency kept the extend from reading. */
  public long adjacencyEdgesSkipped() {
    return adjacencyEdgesSkipped;
  }

  /** Node rows dropped by a semi mask. */
  public long rowsDroppedBySemiMask() {
    return rowsDroppedBySemiMask;
  }

  /** Served bound parents. */
  public long parentsServed() {
    return parentsServed;
  }

  /** Emitted children. */
  public long childrenEmitted() {
    return childrenEmitted;
  }

  /** Emitted output batches. */
  public long morselsEmitted() {
    return morselsEmitted;
  }

  /** An immutable point-in-time copy of every counter. */
  public Snapshot snapshot() {
    return new Snapshot(
        pagesRead,
        pagePins,
        pageHits,
        pagesSkipped.clone(),
        chunkedGroupsSkipped,
        segmentsSkipped,
        bytesRead,
        bytesDecompressed,
        bytesDecodedToScratch,
        bytesCopied.clone(),
        valuesDecoded,
        rowsDroppedByVisibility,
        rowsDroppedByPredicates,
        rowsDroppedByNeighborMask,
        rowsDroppedBySemiMask,
        parentsServed,
        childrenEmitted,
        morselsEmitted);
  }

  /** Adds every counter of {@code other} into this instance. */
  public void accumulate(ScanMetrics other) {
    pagesRead += other.pagesRead;
    pagePins += other.pagePins;
    pageHits += other.pageHits;
    for (int i = 0; i < pagesSkipped.length; i++) {
      pagesSkipped[i] += other.pagesSkipped[i];
    }
    chunkedGroupsSkipped += other.chunkedGroupsSkipped;
    segmentsSkipped += other.segmentsSkipped;
    bytesRead += other.bytesRead;
    bytesDecompressed += other.bytesDecompressed;
    bytesDecodedToScratch += other.bytesDecodedToScratch;
    for (int i = 0; i < bytesCopied.length; i++) {
      bytesCopied[i] += other.bytesCopied[i];
    }
    valuesDecoded += other.valuesDecoded;
    rowsDroppedByVisibility += other.rowsDroppedByVisibility;
    rowsDroppedByPredicates += other.rowsDroppedByPredicates;
    dictionaryValuesEvaluated += other.dictionaryValuesEvaluated;
    valuesEvaluatedInPlace += other.valuesEvaluatedInPlace;
    rowsDroppedByNeighborMask += other.rowsDroppedByNeighborMask;
    rowsDroppedBySemiMask += other.rowsDroppedBySemiMask;
    adjacencyEdgesSkipped += other.adjacencyEdgesSkipped;
    parentsServed += other.parentsServed;
    childrenEmitted += other.childrenEmitted;
    morselsEmitted += other.morselsEmitted;
    childBatches += other.childBatches;
  }

  /** Zeroes every counter so a scan state can run again with clean accounting. */
  public void reset() {
    pagesRead = 0;
    pagePins = 0;
    pageHits = 0;
    Arrays.fill(pagesSkipped, 0L);
    chunkedGroupsSkipped = 0;
    segmentsSkipped = 0;
    bytesRead = 0;
    bytesDecompressed = 0;
    bytesDecodedToScratch = 0;
    Arrays.fill(bytesCopied, 0L);
    valuesDecoded = 0;
    rowsDroppedByVisibility = 0;
    rowsDroppedByPredicates = 0;
    dictionaryValuesEvaluated = 0;
    valuesEvaluatedInPlace = 0;
    rowsDroppedByNeighborMask = 0;
    rowsDroppedBySemiMask = 0;
    adjacencyEdgesSkipped = 0;
    parentsServed = 0;
    childrenEmitted = 0;
    morselsEmitted = 0;
    childBatches = 0;
  }

  /** An immutable counter snapshot with value equality for reproducibility assertions. */
  public record Snapshot(
      long pagesRead,
      long pagePins,
      long pageHits,
      long[] pagesSkippedByReason,
      long chunkedGroupsSkipped,
      long segmentsSkipped,
      long bytesRead,
      long bytesDecompressed,
      long bytesDecodedToScratch,
      long[] bytesCopiedByReason,
      long valuesDecoded,
      long rowsDroppedByVisibility,
      long rowsDroppedByPredicates,
      long rowsDroppedByNeighborMask,
      long rowsDroppedBySemiMask,
      long parentsServed,
      long childrenEmitted,
      long morselsEmitted) {

    public Snapshot {
      pagesSkippedByReason = pagesSkippedByReason.clone();
      bytesCopiedByReason = bytesCopiedByReason.clone();
    }

    /** Skipped pages summed over every reason. */
    public long pagesSkippedTotal() {
      long total = 0;
      for (long count : pagesSkippedByReason) {
        total += count;
      }
      return total;
    }

    /** Copied bytes summed over every reason; zero means no copy happened. */
    public long bytesCopiedTotal() {
      long total = 0;
      for (long bytes : bytesCopiedByReason) {
        total += bytes;
      }
      return total;
    }

    @Override
    public boolean equals(Object other) {
      if (!(other instanceof Snapshot that)) {
        return false;
      }
      return pagesRead == that.pagesRead
          && pagePins == that.pagePins
          && pageHits == that.pageHits
          && Arrays.equals(pagesSkippedByReason, that.pagesSkippedByReason)
          && chunkedGroupsSkipped == that.chunkedGroupsSkipped
          && segmentsSkipped == that.segmentsSkipped
          && bytesRead == that.bytesRead
          && bytesDecompressed == that.bytesDecompressed
          && bytesDecodedToScratch == that.bytesDecodedToScratch
          && Arrays.equals(bytesCopiedByReason, that.bytesCopiedByReason)
          && valuesDecoded == that.valuesDecoded
          && rowsDroppedByVisibility == that.rowsDroppedByVisibility
          && rowsDroppedByPredicates == that.rowsDroppedByPredicates
          && rowsDroppedByNeighborMask == that.rowsDroppedByNeighborMask
          && parentsServed == that.parentsServed
          && childrenEmitted == that.childrenEmitted
          && morselsEmitted == that.morselsEmitted;
    }

    @Override
    public int hashCode() {
      int result = Long.hashCode(pagesRead);
      result = 31 * result + Long.hashCode(pagePins);
      result = 31 * result + Long.hashCode(pageHits);
      result = 31 * result + Arrays.hashCode(pagesSkippedByReason);
      result = 31 * result + Long.hashCode(chunkedGroupsSkipped);
      result = 31 * result + Long.hashCode(segmentsSkipped);
      result = 31 * result + Long.hashCode(bytesRead);
      result = 31 * result + Long.hashCode(bytesDecompressed);
      result = 31 * result + Long.hashCode(bytesDecodedToScratch);
      result = 31 * result + Arrays.hashCode(bytesCopiedByReason);
      result = 31 * result + Long.hashCode(valuesDecoded);
      result = 31 * result + Long.hashCode(rowsDroppedByVisibility);
      result = 31 * result + Long.hashCode(rowsDroppedByPredicates);
      result = 31 * result + Long.hashCode(rowsDroppedByNeighborMask);
      result = 31 * result + Long.hashCode(parentsServed);
      result = 31 * result + Long.hashCode(childrenEmitted);
      result = 31 * result + Long.hashCode(morselsEmitted);
      return result;
    }

    @Override
    public String toString() {
      return "Snapshot[pagesRead="
          + pagesRead
          + ", pagePins="
          + pagePins
          + ", pageHits="
          + pageHits
          + ", pagesSkipped="
          + pagesSkippedTotal()
          + ", chunkedGroupsSkipped="
          + chunkedGroupsSkipped
          + ", segmentsSkipped="
          + segmentsSkipped
          + ", bytesRead="
          + bytesRead
          + ", bytesDecompressed="
          + bytesDecompressed
          + ", bytesDecodedToScratch="
          + bytesDecodedToScratch
          + ", bytesCopied="
          + bytesCopiedTotal()
          + ", valuesDecoded="
          + valuesDecoded
          + ", rowsDroppedByVisibility="
          + rowsDroppedByVisibility
          + ", rowsDroppedByPredicates="
          + rowsDroppedByPredicates
          + ", rowsDroppedByNeighborMask="
          + rowsDroppedByNeighborMask
          + ", parentsServed="
          + parentsServed
          + ", childrenEmitted="
          + childrenEmitted
          + ", morselsEmitted="
          + morselsEmitted
          + "]";
    }
  }
}
