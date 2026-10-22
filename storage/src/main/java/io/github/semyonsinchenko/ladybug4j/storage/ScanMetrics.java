package io.github.semyonsinchenko.ladybug4j.storage;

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
  private final long[] pagesSkipped = new long[SkipReason.values().length];
  private long chunkedGroupsSkipped;
  private long segmentsSkipped;
  private long bytesRead;
  private long bytesDecompressed;
  private final long[] bytesCopied = new long[CopyReason.values().length];
  private long valuesDecoded;
  private long rowsDroppedByVisibility;
  private long rowsDroppedByPredicates;
  private long rowsDroppedByNeighborMask;
  private long parentsServed;
  private long childrenEmitted;
  private long morselsEmitted;

  /** Counts one read page. */
  public void recordPageRead() {
    pagesRead++;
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

  /** Attributes {@code bytes} of copying to {@code reason}. */
  public void recordBytesCopied(CopyReason reason, long bytes) {
    bytesCopied[reason.ordinal()] += bytes;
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

  /** Counts rows removed by a neighbor semi mask. */
  public void recordRowsDroppedByNeighborMask(long count) {
    rowsDroppedByNeighborMask += count;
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

  /** Pages read from the file. */
  public long pagesRead() {
    return pagesRead;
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

  /** Rows dropped by a neighbor semi mask. */
  public long rowsDroppedByNeighborMask() {
    return rowsDroppedByNeighborMask;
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
        pagesSkipped.clone(),
        chunkedGroupsSkipped,
        segmentsSkipped,
        bytesRead,
        bytesDecompressed,
        bytesCopied.clone(),
        valuesDecoded,
        rowsDroppedByVisibility,
        rowsDroppedByPredicates,
        rowsDroppedByNeighborMask,
        parentsServed,
        childrenEmitted,
        morselsEmitted);
  }

  /** Adds every counter of {@code other} into this instance. */
  public void accumulate(ScanMetrics other) {
    pagesRead += other.pagesRead;
    for (int i = 0; i < pagesSkipped.length; i++) {
      pagesSkipped[i] += other.pagesSkipped[i];
    }
    chunkedGroupsSkipped += other.chunkedGroupsSkipped;
    segmentsSkipped += other.segmentsSkipped;
    bytesRead += other.bytesRead;
    bytesDecompressed += other.bytesDecompressed;
    for (int i = 0; i < bytesCopied.length; i++) {
      bytesCopied[i] += other.bytesCopied[i];
    }
    valuesDecoded += other.valuesDecoded;
    rowsDroppedByVisibility += other.rowsDroppedByVisibility;
    rowsDroppedByPredicates += other.rowsDroppedByPredicates;
    rowsDroppedByNeighborMask += other.rowsDroppedByNeighborMask;
    parentsServed += other.parentsServed;
    childrenEmitted += other.childrenEmitted;
    morselsEmitted += other.morselsEmitted;
  }

  /** Zeroes every counter so a scan state can run again with clean accounting. */
  public void reset() {
    pagesRead = 0;
    Arrays.fill(pagesSkipped, 0L);
    chunkedGroupsSkipped = 0;
    segmentsSkipped = 0;
    bytesRead = 0;
    bytesDecompressed = 0;
    Arrays.fill(bytesCopied, 0L);
    valuesDecoded = 0;
    rowsDroppedByVisibility = 0;
    rowsDroppedByPredicates = 0;
    rowsDroppedByNeighborMask = 0;
    parentsServed = 0;
    childrenEmitted = 0;
    morselsEmitted = 0;
  }

  /** An immutable counter snapshot with value equality for reproducibility assertions. */
  public record Snapshot(
      long pagesRead,
      long[] pagesSkippedByReason,
      long chunkedGroupsSkipped,
      long segmentsSkipped,
      long bytesRead,
      long bytesDecompressed,
      long[] bytesCopiedByReason,
      long valuesDecoded,
      long rowsDroppedByVisibility,
      long rowsDroppedByPredicates,
      long rowsDroppedByNeighborMask,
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
          && Arrays.equals(pagesSkippedByReason, that.pagesSkippedByReason)
          && chunkedGroupsSkipped == that.chunkedGroupsSkipped
          && segmentsSkipped == that.segmentsSkipped
          && bytesRead == that.bytesRead
          && bytesDecompressed == that.bytesDecompressed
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
      result = 31 * result + Arrays.hashCode(pagesSkippedByReason);
      result = 31 * result + Long.hashCode(chunkedGroupsSkipped);
      result = 31 * result + Long.hashCode(segmentsSkipped);
      result = 31 * result + Long.hashCode(bytesRead);
      result = 31 * result + Long.hashCode(bytesDecompressed);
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
